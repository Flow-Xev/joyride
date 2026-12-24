package inc.`fun`.joyride.agent.tools

import android.content.Context
import inc.`fun`.joyride.agent.auth.SecretStore
import inc.`fun`.joyride.agent.control.DeviceController
import inc.`fun`.joyride.agent.core.ToolSpec
import inc.`fun`.joyride.agent.core.json
import inc.`fun`.joyride.agent.provider.Http
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID

data class McpServer(val id: String = UUID.randomUUID().toString(), val name: String, val url: String,
                     val enabled: Boolean = true, val trusted: Boolean = false)

/** A user-defined HTTP API exposed as a tool. {param} placeholders fill from the call's arguments. */
data class HttpTool(val id: String = UUID.randomUUID().toString(), val name: String, val description: String,
                    val method: String, val url: String, val body: String, val params: List<String>,
                    val enabled: Boolean = true, val confirm: Boolean = true)

class ToolStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("agent_tools", Context.MODE_PRIVATE)
    val secrets = SecretStore(context)

    var disabled: Set<String>
        get() = prefs.getStringSet("disabled", emptySet())!!
        set(v) = prefs.edit().putStringSet("disabled", v).apply()

    var mcpServers: List<McpServer>
        get() = arr("mcp").map { McpServer(it.getString("id"), it.getString("name"), it.getString("url"), it.optBoolean("enabled", true), it.optBoolean("trusted")) }
        set(v) = put("mcp", v.map { json("id" to it.id, "name" to it.name, "url" to it.url, "enabled" to it.enabled, "trusted" to it.trusted) })

    var httpTools: List<HttpTool>
        get() = arr("http").map {
            HttpTool(it.getString("id"), it.getString("name"), it.optString("description"), it.optString("method", "GET"),
                it.getString("url"), it.optString("body"), it.optJSONArray("params")?.let { a -> (0 until a.length()).map(a::getString) } ?: emptyList(),
                it.optBoolean("enabled", true), it.optBoolean("confirm", true))
        }
        set(v) = put("http", v.map { json("id" to it.id, "name" to it.name, "description" to it.description, "method" to it.method,
            "url" to it.url, "body" to it.body, "params" to JSONArray(it.params), "enabled" to it.enabled, "confirm" to it.confirm) })

    fun mcpToken(s: McpServer) = secrets.get("mcp:${s.id}:token")
    fun setMcpToken(s: McpServer, token: String?) = secrets.put("mcp:${s.id}:token", token)
    fun httpHeader(t: HttpTool) = secrets.get("http:${t.id}:auth")
    fun setHttpHeader(t: HttpTool, value: String?) = secrets.put("http:${t.id}:auth", value)

    private fun arr(key: String): List<JSONObject> = runCatching {
        val a = JSONArray(prefs.getString(key, "[]")); (0 until a.length()).map(a::getJSONObject)
    }.getOrDefault(emptyList())
    private fun put(key: String, list: List<JSONObject>) = prefs.edit().putString(key, JSONArray(list).toString()).apply()

    fun mcpClient(s: McpServer) = McpClient(s.url, mcpToken(s)?.let { mapOf("Authorization" to "Bearer $it") } ?: emptyMap())

    /** Every tool offered to the agent right now, minus the ones the user switched off. */
    suspend fun build(device: DeviceController, onWarning: (String) -> Unit = {}): List<Tool> {
        val out = ArrayList<Tool>()
        out += DeviceTools.all(device).filter { it.spec.name !in disabled }
        for (s in mcpServers.filter { it.enabled }) {
            val client = mcpClient(s)
            val specs = runCatching { client.listTools() }.getOrElse { onWarning("MCP ${s.name}: ${it.message}"); emptyList() }
            val prefix = s.name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(20).ifBlank { "mcp" }
            for (sp in specs) {
                val exposed = "${prefix}__${sp.name}".take(64)
                if (exposed in disabled) continue
                out += object : Tool {
                    override val group = "MCP · ${s.name}"
                    override val spec = ToolSpec(exposed, sp.description.ifBlank { sp.name }, sp.parameters)
                    override val alwaysConfirm = !s.trusted
                    override fun describe(args: JSONObject) = "Using ${s.name}: ${sp.name}"
                    override suspend fun run(args: JSONObject): ToolResult {
                        val (ok, text) = client.call(sp.name, args)
                        return ToolResult(ok, text)
                    }
                }
            }
        }
        for (t in httpTools.filter { it.enabled && it.name !in disabled }) out += httpTool(t)
        out += DeviceTools.control()
        return out
    }

    private fun httpTool(t: HttpTool) = object : Tool {
        override val group = "Custom API"
        override val spec = ToolSpec(t.name, t.description, Schema().apply { t.params.forEach { str(it, it) } }.build())
        override val alwaysConfirm = t.confirm
        override fun describe(args: JSONObject) = "Calling ${t.name}"
        override suspend fun run(args: JSONObject): ToolResult {
            fun fill(s: String, encode: Boolean) = t.params.fold(s) { acc, p ->
                val v = args.optString(p); acc.replace("{$p}", if (encode) URLEncoder.encode(v, "UTF-8") else JSONObject.quote(v).let { it.substring(1, it.length - 1) })
            }
            val headers = httpHeader(t)?.let { h ->
                val i = h.indexOf(':'); if (i > 0) mapOf(h.substring(0, i).trim() to h.substring(i + 1).trim()) else mapOf("Authorization" to h)
            } ?: emptyMap()
            val r = Http.request(fill(t.url, true), t.method.uppercase(), headers,
                if (t.method.uppercase() in setOf("GET", "DELETE")) null else fill(t.body, false), 60_000)
            return ToolResult(r.status in 200..299, "HTTP ${r.status}\n" + r.body.take(15_000))
        }
    }
}
