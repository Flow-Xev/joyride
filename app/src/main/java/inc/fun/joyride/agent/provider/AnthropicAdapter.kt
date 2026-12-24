package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.auth.Credentials
import inc.`fun`.joyride.agent.core.*
import org.json.JSONArray
import org.json.JSONObject

/** Anthropic Messages API: tool_use / tool_result blocks, strictly alternating roles. */
class AnthropicAdapter(override val config: ProviderConfig, private val creds: Credentials) : ChatProvider {

    override suspend fun chat(request: ChatRequest): ChatResponse {
        val turns = ArrayList<Pair<String, JSONArray>>()
        fun add(role: String, blocks: List<JSONObject>) {
            if (blocks.isEmpty()) return
            val last = turns.lastOrNull()
            if (last != null && last.first == role) blocks.forEach(last.second::put)
            else turns += role to JSONArray(blocks)
        }
        for (m in request.messages) when (m.role) {
            Role.USER -> add("user", m.parts.map(::block))
            Role.TOOL -> add("user", listOf(json("type" to "tool_result", "tool_use_id" to m.toolCallId, "content" to m.text.ifBlank { "ok" })))
            Role.ASSISTANT -> {
                val raw = m.raw?.takeIf { m.rawKind == KIND }?.let { JSONArray(it) }
                if (raw != null) add("assistant", (0 until raw.length()).map(raw::getJSONObject))
                else add("assistant", m.parts.filterIsInstance<Part.Text>().filter { it.text.isNotBlank() }.map(::block) +
                    m.toolCalls.map { json("type" to "tool_use", "id" to it.id, "name" to it.name, "input" to it.arguments) })
            }
        }
        val body = json("model" to request.model, "max_tokens" to request.maxTokens,
            "messages" to JSONArray(turns.map { json("role" to it.first, "content" to it.second) }))
        if (request.system.isNotBlank()) body.put("system", request.system)
        request.temperature?.let { body.put("temperature", it) }
        if (request.tools.isNotEmpty()) body.put("tools", JSONArray(request.tools.map {
            json("name" to it.name, "description" to it.description, "input_schema" to it.parameters)
        }))
        Providers.mergeExtra(config, body)
        val headers = creds.headers(config).toMutableMap()
        if (headers.keys.none { it.equals("anthropic-version", true) }) headers["anthropic-version"] = "2023-06-01"
        val o = Http.parse(Http.request(creds.url(config, Providers.base(config) + "/messages"), headers = headers, body = body.toString()))
        val content = o.optJSONArray("content") ?: JSONArray()
        val texts = ArrayList<Part>()
        val calls = ArrayList<ToolCall>()
        for (i in 0 until content.length()) {
            val b = content.getJSONObject(i)
            when (b.optString("type")) {
                "text" -> texts += Part.Text(b.optString("text"))
                "tool_use" -> calls += ToolCall(b.getString("id"), b.getString("name"), b.optJSONObject("input") ?: JSONObject())
            }
        }
        val usage = o.optJSONObject("usage")
        return ChatResponse(Message(Role.ASSISTANT, texts, calls, raw = content.toString(), rawKind = KIND),
            o.optString("stop_reason"), usage?.optInt("input_tokens"), usage?.optInt("output_tokens"))
    }

    private fun block(p: Part): JSONObject = when (p) {
        is Part.Text -> json("type" to "text", "text" to p.text.ifBlank { " " })
        is Part.Image -> json("type" to "image", "source" to json("type" to "base64", "media_type" to p.mime, "data" to p.base64))
    }

    override suspend fun listModels(): List<String> {
        val headers = creds.headers(config).toMutableMap()
        if (headers.keys.none { it.equals("anthropic-version", true) }) headers["anthropic-version"] = "2023-06-01"
        val o = Http.parse(Http.request(creds.url(config, Providers.base(config) + "/models?limit=100"), "GET", headers))
        val data = o.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { data.optJSONObject(it)?.optString("id")?.ifBlank { null } }
    }

    companion object { const val KIND = "anthropic" }
}
