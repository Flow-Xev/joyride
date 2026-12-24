package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.auth.Credentials
import inc.`fun`.joyride.agent.core.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * Any HTTP endpoint that takes a prompt and returns text. The body template may use
 * {{model}}, {{system}}, {{prompt}} (the transcript as plain text) and {{messages}} (an OpenAI-style
 * JSON array). The answer is read from a dotted path such as "choices.0.message.content".
 * Without native tool calling the engine uses its JSON action protocol, so no tools are sent here.
 */
class CustomHttpAdapter(override val config: ProviderConfig, private val creds: Credentials) : ChatProvider {
    override val capabilities get() = Capabilities(vision = config.vision, tools = false)

    override suspend fun chat(request: ChatRequest): ChatResponse {
        val transcript = request.messages.joinToString("\n\n") { m ->
            val who = when (m.role) { Role.USER -> "User"; Role.ASSISTANT -> "Assistant"; Role.TOOL -> "Tool" }
            "$who: ${m.text}"
        }
        val messages = JSONArray().apply {
            if (request.system.isNotBlank()) put(json("role" to "system", "content" to request.system))
            request.messages.forEach { put(json("role" to if (it.role == Role.ASSISTANT) "assistant" else "user", "content" to it.text)) }
        }
        val template = config.customBodyTemplate.ifBlank {
            """{"model":"{{model}}","messages":{{messages}},"max_tokens":${request.maxTokens}}"""
        }
        val body = template
            .replace("{{messages}}", messages.toString())
            .replace("{{model}}", esc(request.model))
            .replace("{{system}}", esc(request.system))
            .replace("{{prompt}}", esc(transcript))
        val r = Http.check(Http.request(creds.url(config, Providers.base(config)), headers = creds.headers(config), body = body))
        val path = config.customResponsePath.ifBlank { "choices.0.message.content" }
        val text = runCatching { read(JSONObject(r.body), path) }.getOrNull() ?: r.body
        return ChatResponse(Message.assistant(text), null)
    }

    override suspend fun listModels(): List<String> = listOfNotNull(config.model.ifBlank { null })

    private fun esc(s: String) = JSONObject.quote(s).let { it.substring(1, it.length - 1) }

    private fun read(root: Any, path: String): String? {
        var cur: Any? = root
        for (seg in path.split('.').filter { it.isNotBlank() }) {
            cur = when (cur) {
                is JSONObject -> cur.opt(seg)
                is JSONArray -> seg.toIntOrNull()?.let { cur.opt(it) }
                else -> null
            }
        }
        return cur?.toString()
    }
}
