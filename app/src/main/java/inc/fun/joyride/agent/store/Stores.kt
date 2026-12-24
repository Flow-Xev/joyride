package inc.`fun`.joyride.agent.store

import android.content.Context
import inc.`fun`.joyride.agent.core.*
import inc.`fun`.joyride.agent.provider.ProviderConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class ProviderStore(context: Context) {
    private val prefs = context.getSharedPreferences("agent_providers", Context.MODE_PRIVATE)
    var all: List<ProviderConfig>
        get() = runCatching { JSONArray(prefs.getString("list", "[]")).let { a -> (0 until a.length()).map { ProviderConfig.fromJson(a.getJSONObject(it)) } } }.getOrDefault(emptyList())
        set(v) = prefs.edit().putString("list", JSONArray(v.map { it.toJson() }).toString()).apply()
    fun get(id: String?) = all.firstOrNull { it.id == id }
    fun save(p: ProviderConfig) { all = all.filter { it.id != p.id } + p }
    fun delete(id: String) { all = all.filter { it.id != id } }
}

/** An agent: which provider and model it thinks with, how it behaves, and its limits. */
data class AgentProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val providerId: String?,
    /** Overrides the provider's default model when set. */
    val model: String = "",
    val systemPrompt: String = "",
    val maxSteps: Int = 40,
    val maxMinutes: Int = 15,
    val screenshots: Boolean = true,
    val confirmSensitive: Boolean = true,
) {
    fun toJson() = json("id" to id, "name" to name, "providerId" to providerId, "model" to model, "systemPrompt" to systemPrompt,
        "maxSteps" to maxSteps, "maxMinutes" to maxMinutes, "screenshots" to screenshots, "confirmSensitive" to confirmSensitive)
    companion object {
        fun fromJson(o: JSONObject) = AgentProfile(o.getString("id"), o.optString("name", "Agent"),
            o.optString("providerId").ifBlank { null }, o.optString("model"), o.optString("systemPrompt"),
            o.optInt("maxSteps", 40), o.optInt("maxMinutes", 15), o.optBoolean("screenshots", true), o.optBoolean("confirmSensitive", true))
    }
}

class ProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("agent_profiles", Context.MODE_PRIVATE)
    var all: List<AgentProfile>
        get() {
            val list = runCatching { JSONArray(prefs.getString("list", "[]")).let { a -> (0 until a.length()).map { AgentProfile.fromJson(a.getJSONObject(it)) } } }.getOrDefault(emptyList())
            return list.ifEmpty { listOf(AgentProfile(id = "default", name = "Joy", providerId = null)) }
        }
        set(v) = prefs.edit().putString("list", JSONArray(v.map { it.toJson() }).toString()).apply()
    var currentId: String
        get() = prefs.getString("current", null)?.takeIf { id -> all.any { it.id == id } } ?: all.first().id
        set(v) = prefs.edit().putString("current", v).apply()
    val current get() = all.first { it.id == currentId }
    fun save(p: AgentProfile) { val list = all; all = if (list.any { it.id == p.id }) list.map { if (it.id == p.id) p else it } else list + p }
    fun delete(id: String) { all = all.filter { it.id != id } }
}

data class Workflow(val id: String = UUID.randomUUID().toString(), val name: String, val prompt: String)

class WorkflowStore(context: Context) {
    private val prefs = context.getSharedPreferences("agent_workflows", Context.MODE_PRIVATE)
    var all: List<Workflow>
        get() = runCatching { JSONArray(prefs.getString("list", "[]")).let { a -> (0 until a.length()).map { a.getJSONObject(it).let { o -> Workflow(o.getString("id"), o.getString("name"), o.getString("prompt")) } } } }.getOrDefault(emptyList())
        set(v) = prefs.edit().putString("list", JSONArray(v.map { json("id" to it.id, "name" to it.name, "prompt" to it.prompt) }).toString()).apply()
    fun save(w: Workflow) { val list = all; all = if (list.any { it.id == w.id }) list.map { if (it.id == w.id) w else it } else list + w }
    fun delete(id: String) { all = all.filter { it.id != id } }
}

/** One line in the chat transcript the user sees. */
data class ChatLine(val kind: Kind, val text: String, val time: Long = System.currentTimeMillis()) {
    enum class Kind { USER, AGENT, STEP, ERROR }
}

/**
 * A conversation keeps both the visible transcript and the model history (without pictures), so a
 * follow-up message continues the same task with its context.
 */
class Conversation(val id: String = UUID.randomUUID().toString(), var title: String = "New task") {
    val lines = ArrayList<ChatLine>()
    val history = ArrayList<Message>()
}

class ConversationStore(context: Context) {
    private val dir = File(context.filesDir, "conversations").apply { mkdirs() }

    fun list(): List<Pair<String, String>> = dir.listFiles { f -> f.extension == "json" }.orEmpty()
        .sortedByDescending { it.lastModified() }
        .mapNotNull { f -> runCatching { f.nameWithoutExtension to JSONObject(f.readText()).optString("title") }.getOrNull() }

    fun load(id: String): Conversation? = runCatching {
        val o = JSONObject(File(dir, "$id.json").readText())
        Conversation(id, o.optString("title")).apply {
            o.optJSONArray("lines")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let {
                lines += ChatLine(ChatLine.Kind.valueOf(it.getString("k")), it.getString("t"), it.optLong("at"))
            } }
            o.optJSONArray("history")?.let { a -> for (i in 0 until a.length()) history += decode(a.getJSONObject(i)) }
        }
    }.getOrNull()

    fun save(c: Conversation) {
        val o = json("title" to c.title,
            "lines" to JSONArray(c.lines.takeLast(400).map { json("k" to it.kind.name, "t" to it.text, "at" to it.time) }),
            "history" to JSONArray(c.history.takeLast(200).map { encode(it.withoutImages()) }))
        val f = File(dir, "${c.id}.json")
        val tmp = File(dir, "${c.id}.tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(f)
    }

    fun delete(id: String) { File(dir, "$id.json").delete() }

    private fun encode(m: Message) = json("role" to m.role.name, "text" to m.text,
        "calls" to JSONArray(m.toolCalls.map { json("id" to it.id, "name" to it.name, "args" to it.arguments) }),
        "callId" to m.toolCallId, "tool" to m.toolName)

    private fun decode(o: JSONObject) = Message(
        Role.valueOf(o.getString("role")),
        o.optString("text").takeIf { it.isNotEmpty() }?.let { listOf(Part.Text(it)) } ?: emptyList(),
        o.optJSONArray("calls")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).let { c -> ToolCall(c.getString("id"), c.getString("name"), c.optJSONObject("args") ?: JSONObject()) } } } ?: emptyList(),
        o.optString("callId").ifBlank { null }, o.optString("tool").ifBlank { null },
        // Raw turns may carry pictures; drop them from disk and fall back to the neutral form.
        null, null,
    )
}
