package inc.`fun`.joyride.agent.core

import org.json.JSONObject

/** Provider-neutral conversation model. Each adapter translates it to its own wire protocol. */
enum class Role { USER, ASSISTANT, TOOL }

sealed class Part {
    data class Text(val text: String) : Part()
    /** A JPEG or PNG picture, base64 without a data: prefix. */
    data class Image(val base64: String, val mime: String = "image/jpeg") : Part()
}

data class ToolCall(val id: String, val name: String, val arguments: JSONObject)

data class Message(
    val role: Role,
    val parts: List<Part> = emptyList(),
    val toolCalls: List<ToolCall> = emptyList(),
    /** For [Role.TOOL]: the call this result answers. */
    val toolCallId: String? = null,
    val toolName: String? = null,
    /**
     * The provider's own copy of an assistant turn (Gemini thought signatures, Claude thinking
     * blocks). Replayed verbatim only to the adapter that produced it.
     */
    val raw: String? = null,
    val rawKind: String? = null,
) {
    val text: String get() = parts.filterIsInstance<Part.Text>().joinToString("\n") { it.text }
    fun withoutImages(note: String = "[earlier screenshot omitted]"): Message =
        if (parts.none { it is Part.Image }) this
        else copy(parts = parts.map { if (it is Part.Image) Part.Text(note) else it })

    companion object {
        fun user(text: String) = Message(Role.USER, listOf(Part.Text(text)))
        fun assistant(text: String) = Message(Role.ASSISTANT, listOf(Part.Text(text)))
        fun tool(call: ToolCall, result: String) =
            Message(Role.TOOL, listOf(Part.Text(result)), toolCallId = call.id, toolName = call.name)
    }
}

/** A tool the model may call. [parameters] is a JSON Schema object using only portable keywords. */
data class ToolSpec(val name: String, val description: String, val parameters: JSONObject)

data class ChatRequest(
    val system: String,
    val messages: List<Message>,
    val tools: List<ToolSpec>,
    val model: String,
    val maxTokens: Int,
    val temperature: Double?,
)

data class ChatResponse(
    val message: Message,
    val stopReason: String?,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
)

/** What a model can do. Never assumed: set by preset or by the user, and checked before use. */
data class Capabilities(val vision: Boolean, val tools: Boolean)

class ProviderException(
    message: String,
    val status: Int? = null,
    val kind: Kind = Kind.OTHER,
) : Exception(message) {
    enum class Kind { AUTH, RATE_LIMIT, NETWORK, SERVER, BAD_REQUEST, UNSUPPORTED, OTHER }
    val retryable get() = kind == Kind.RATE_LIMIT || kind == Kind.NETWORK || kind == Kind.SERVER
}

fun JSONObject.obj(vararg pairs: Pair<String, Any?>): JSONObject {
    pairs.forEach { (k, v) -> put(k, v) }
    return this
}

fun json(vararg pairs: Pair<String, Any?>) = JSONObject().obj(*pairs)
