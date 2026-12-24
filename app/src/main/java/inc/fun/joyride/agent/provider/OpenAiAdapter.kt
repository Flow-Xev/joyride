package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.auth.Credentials
import inc.`fun`.joyride.agent.core.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * Chat Completions, as served by OpenAI, DeepSeek, OpenRouter, TokenRouter, Groq, Mistral, xAI,
 * Ollama's /v1, LM Studio and other compatible servers. Tool results go back as role "tool";
 * pictures only ever ride on user turns, because most servers reject images in tool messages.
 */
class OpenAiAdapter(override val config: ProviderConfig, private val creds: Credentials) : ChatProvider {

    override suspend fun chat(request: ChatRequest): ChatResponse {
        val messages = JSONArray()
        if (request.system.isNotBlank()) messages.put(json("role" to "system", "content" to request.system))
        for (m in request.messages) messages.put(encode(m))
        val body = json("model" to request.model, "messages" to messages)
        // Newer OpenAI models take max_completion_tokens; everyone else takes max_tokens.
        if (config.preset == "openai") body.put("max_completion_tokens", request.maxTokens)
        else body.put("max_tokens", request.maxTokens)
        request.temperature?.let { body.put("temperature", it) }
        if (request.tools.isNotEmpty()) {
            body.put("tools", JSONArray(request.tools.map {
                json("type" to "function", "function" to json("name" to it.name, "description" to it.description, "parameters" to it.parameters))
            }))
            body.put("tool_choice", "auto")
        }
        Providers.mergeExtra(config, body)
        val url = creds.url(config, Providers.base(config) + "/chat/completions")
        val o = Http.parse(Http.request(url, headers = creds.headers(config), body = body.toString()))
        val choice = o.optJSONArray("choices")?.optJSONObject(0)
            ?: throw ProviderException("No choices in the response: ${o.toString().take(200)}")
        val msg = choice.getJSONObject("message")
        val calls = msg.optJSONArray("tool_calls")?.let { a ->
            (0 until a.length()).map { i ->
                val c = a.getJSONObject(i)
                val fn = c.getJSONObject("function")
                ToolCall(c.optString("id").ifBlank { "call_$i" }, fn.getString("name"), parseArgs(fn.opt("arguments")))
            }
        } ?: emptyList()
        val text = when (val c = msg.opt("content")) {
            is String -> c
            is JSONArray -> (0 until c.length()).joinToString("") { c.optJSONObject(it)?.optString("text").orEmpty() }
            else -> ""
        }
        val usage = o.optJSONObject("usage")
        return ChatResponse(
            Message(Role.ASSISTANT, if (text.isBlank()) emptyList() else listOf(Part.Text(text)), calls),
            choice.optString("finish_reason"),
            usage?.optInt("prompt_tokens"), usage?.optInt("completion_tokens"),
        )
    }

    private fun encode(m: Message): JSONObject = when (m.role) {
        Role.TOOL -> json("role" to "tool", "tool_call_id" to m.toolCallId, "content" to m.text)
        Role.ASSISTANT -> json("role" to "assistant", "content" to m.text.ifBlank { null }).apply {
            if (m.toolCalls.isNotEmpty()) put("tool_calls", JSONArray(m.toolCalls.map {
                json("id" to it.id, "type" to "function", "function" to json("name" to it.name, "arguments" to it.arguments.toString()))
            }))
            if (!has("content")) put("content", "")
        }
        Role.USER -> if (m.parts.none { it is Part.Image }) json("role" to "user", "content" to m.text)
        else json("role" to "user", "content" to JSONArray(m.parts.map {
            when (it) {
                is Part.Text -> json("type" to "text", "text" to it.text)
                is Part.Image -> json("type" to "image_url", "image_url" to json("url" to "data:${it.mime};base64,${it.base64}"))
            }
        }))
    }

    override suspend fun listModels(): List<String> {
        val url = creds.url(config, Providers.base(config) + "/models")
        val o = Http.parse(Http.request(url, "GET", creds.headers(config)))
        val data = o.optJSONArray("data") ?: o.optJSONArray("models") ?: return emptyList()
        return (0 until data.length()).mapNotNull { data.optJSONObject(it)?.optString("id")?.ifBlank { null } }.sorted()
    }

    companion object {
        fun parseArgs(raw: Any?): JSONObject = when (raw) {
            is JSONObject -> raw
            is String -> runCatching { JSONObject(raw.ifBlank { "{}" }) }.getOrElse { JSONObject().put("_raw", raw) }
            else -> JSONObject()
        }
    }
}
