package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.auth.Credentials
import inc.`fun`.joyride.agent.core.Capabilities
import inc.`fun`.joyride.agent.core.ChatRequest
import inc.`fun`.joyride.agent.core.ChatResponse
import org.json.JSONObject

/** One adapter per protocol. The agent engine and Android control layer only see this interface. */
interface ChatProvider {
    val config: ProviderConfig
    val capabilities: Capabilities get() = Capabilities(config.vision, config.tools)
    suspend fun chat(request: ChatRequest): ChatResponse
    suspend fun listModels(): List<String>
}

object Providers {
    fun create(config: ProviderConfig, credentials: Credentials): ChatProvider = when (config.protocol) {
        Protocol.OPENAI_CHAT -> OpenAiAdapter(config, credentials)
        Protocol.ANTHROPIC -> AnthropicAdapter(config, credentials)
        Protocol.GEMINI -> GeminiAdapter(config, credentials)
        Protocol.CUSTOM_HTTP -> CustomHttpAdapter(config, credentials)
    }

    internal fun base(config: ProviderConfig) = config.baseUrl.trim().trimEnd('/')

    internal fun mergeExtra(config: ProviderConfig, body: JSONObject): JSONObject {
        if (config.extraBody.isBlank()) return body
        val extra = runCatching { JSONObject(config.extraBody) }.getOrNull() ?: return body
        extra.keys().forEach { body.put(it, extra.get(it)) }
        return body
    }
}
