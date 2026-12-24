package inc.`fun`.joyride.agent.tools

import inc.`fun`.joyride.agent.core.ProviderException
import inc.`fun`.joyride.agent.core.ToolSpec
import inc.`fun`.joyride.agent.core.json
import inc.`fun`.joyride.agent.provider.Http
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * Model Context Protocol over Streamable HTTP (JSON-RPC 2.0 by POST; the reply may be JSON or an
 * SSE stream). Enough of the spec for tools: initialize, tools/list and tools/call.
 */
class McpClient(private val url: String, private val headers: Map<String, String>) {
    private val ids = AtomicInteger(1)
    private var session: String? = null
    private var ready = false

    private suspend fun rpc(method: String, params: JSONObject?, notify: Boolean = false): JSONObject? {
        val msg = json("jsonrpc" to "2.0", "method" to method).apply {
            params?.let { put("params", it) }
            if (!notify) put("id", ids.getAndIncrement())
        }
        val h = headers.toMutableMap()
        h["Accept"] = "application/json, text/event-stream"
        h["Content-Type"] = "application/json"
        h["MCP-Protocol-Version"] = VERSION
        session?.let { h["Mcp-Session-Id"] = it }
        val r = Http.check(Http.request(url, headers = h, body = msg.toString(), timeoutMs = 60_000))
        r.header("Mcp-Session-Id")?.let { session = it }
        if (notify) return null
        val body = r.body.trim()
        val reply = if (body.startsWith("{")) JSONObject(body) else body.lineSequence()
            .filter { it.startsWith("data:") }.map { it.removePrefix("data:").trim() }
            .mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
            .lastOrNull { it.has("result") || it.has("error") }
            ?: throw ProviderException("MCP server sent no reply to $method")
        reply.optJSONObject("error")?.let { throw ProviderException("MCP error: ${it.optString("message")}") }
        return reply.optJSONObject("result") ?: JSONObject()
    }

    private suspend fun ensure() {
        if (ready) return
        rpc("initialize", json("protocolVersion" to VERSION, "capabilities" to JSONObject(),
            "clientInfo" to json("name" to "Joyride", "version" to "1.0")))
        rpc("notifications/initialized", null, notify = true)
        ready = true
    }

    suspend fun listTools(): List<ToolSpec> {
        ensure()
        val out = ArrayList<ToolSpec>()
        var cursor: String? = null
        do {
            val res = rpc("tools/list", cursor?.let { json("cursor" to it) })!!
            val tools = res.optJSONArray("tools") ?: JSONArray()
            for (i in 0 until tools.length()) {
                val t = tools.getJSONObject(i)
                out += ToolSpec(t.getString("name"), t.optString("description"), clean(t.optJSONObject("inputSchema") ?: json("type" to "object")))
            }
            cursor = res.optString("nextCursor").ifBlank { null }
        } while (cursor != null && out.size < 500)
        return out
    }

    suspend fun call(name: String, args: JSONObject): Pair<Boolean, String> {
        ensure()
        val res = rpc("tools/call", json("name" to name, "arguments" to args))!!
        val content = res.optJSONArray("content") ?: JSONArray()
        val text = (0 until content.length()).joinToString("\n") { i ->
            val c = content.getJSONObject(i)
            when (c.optString("type")) {
                "text" -> c.optString("text")
                "image" -> "[image ${c.optString("mimeType")}]"
                "resource" -> c.optJSONObject("resource")?.optString("text") ?: "[resource]"
                else -> c.toString()
            }
        }.ifBlank { res.optJSONObject("structuredContent")?.toString() ?: "(no content)" }
        return !res.optBoolean("isError") to text.take(20_000)
    }

    companion object {
        const val VERSION = "2025-06-18"

        /** Gemini rejects $schema, additionalProperties and friends: keep the portable core. */
        fun clean(schema: JSONObject): JSONObject {
            val out = JSONObject()
            for (k in schema.keys()) {
                if (k in DROP) continue
                when (val v = schema.get(k)) {
                    is JSONObject -> out.put(k, if (k == "properties") JSONObject().also { p -> v.keys().forEach { pk -> p.put(pk, clean(v.getJSONObject(pk))) } } else clean(v))
                    is JSONArray -> out.put(k, JSONArray((0 until v.length()).map { i -> v.get(i).let { if (it is JSONObject) clean(it) else it } }))
                    else -> out.put(k, v)
                }
            }
            if (!out.has("type")) out.put("type", "object")
            return out
        }
        private val DROP = setOf("\$schema", "additionalProperties", "\$id", "\$ref", "\$defs", "definitions", "default", "examples", "title", "format", "pattern", "oneOf", "anyOf", "allOf", "not")
    }
}
