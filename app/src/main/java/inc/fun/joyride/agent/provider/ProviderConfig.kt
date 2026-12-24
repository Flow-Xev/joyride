package inc.`fun`.joyride.agent.provider

import org.json.JSONObject
import java.util.UUID

/** The wire protocol an adapter speaks. Providers that share one protocol share one adapter. */
enum class Protocol(val label: String) {
    OPENAI_CHAT("OpenAI Chat Completions"),
    ANTHROPIC("Anthropic Messages"),
    GEMINI("Google Gemini generateContent"),
    CUSTOM_HTTP("Custom HTTP endpoint"),
}

enum class AuthMethod(val label: String) {
    NONE("None (local model)"),
    BEARER("Bearer token"),
    HEADER("API key in a header"),
    QUERY("API key in the URL query"),
    OAUTH2("OAuth 2.0"),
}

/** Non-secret settings. Keys, tokens, client secrets and header values live in SecretStore. */
data class ProviderConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val preset: String,
    val protocol: Protocol,
    val baseUrl: String,
    val auth: AuthMethod,
    /** Header name for [AuthMethod.HEADER], query parameter for [AuthMethod.QUERY]. */
    val authParam: String = "",
    val model: String = "",
    val vision: Boolean = true,
    val tools: Boolean = true,
    val temperature: Double? = null,
    val maxTokens: Int = 2048,
    /** Names of extra headers; their values are secrets. */
    val headerNames: List<String> = emptyList(),
    // OAuth 2.0 (authorization code with PKCE, or client credentials).
    val oauthAuthUrl: String = "",
    val oauthTokenUrl: String = "",
    val oauthClientId: String = "",
    val oauthScope: String = "",
    val oauthGrant: String = "authorization_code",
    // Custom HTTP only.
    val customBodyTemplate: String = "",
    val customResponsePath: String = "",
    /** Provider-specific extras merged into each request body (e.g. {"provider":{"sort":"price"}}). */
    val extraBody: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("preset", preset); put("protocol", protocol.name)
        put("baseUrl", baseUrl); put("auth", auth.name); put("authParam", authParam); put("model", model)
        put("vision", vision); put("tools", tools); temperature?.let { put("temperature", it) }
        put("maxTokens", maxTokens); put("headerNames", org.json.JSONArray(headerNames))
        put("oauthAuthUrl", oauthAuthUrl); put("oauthTokenUrl", oauthTokenUrl)
        put("oauthClientId", oauthClientId); put("oauthScope", oauthScope); put("oauthGrant", oauthGrant)
        put("customBodyTemplate", customBodyTemplate); put("customResponsePath", customResponsePath)
        put("extraBody", extraBody)
    }

    companion object {
        fun fromJson(o: JSONObject) = ProviderConfig(
            id = o.getString("id"), name = o.optString("name"), preset = o.optString("preset", "custom"),
            protocol = runCatching { Protocol.valueOf(o.getString("protocol")) }.getOrDefault(Protocol.OPENAI_CHAT),
            baseUrl = o.optString("baseUrl"),
            auth = runCatching { AuthMethod.valueOf(o.getString("auth")) }.getOrDefault(AuthMethod.BEARER),
            authParam = o.optString("authParam"), model = o.optString("model"),
            vision = o.optBoolean("vision", true), tools = o.optBoolean("tools", true),
            temperature = if (o.has("temperature")) o.getDouble("temperature") else null,
            maxTokens = o.optInt("maxTokens", 2048),
            headerNames = o.optJSONArray("headerNames")?.let { a -> (0 until a.length()).map(a::getString) } ?: emptyList(),
            oauthAuthUrl = o.optString("oauthAuthUrl"), oauthTokenUrl = o.optString("oauthTokenUrl"),
            oauthClientId = o.optString("oauthClientId"), oauthScope = o.optString("oauthScope"),
            oauthGrant = o.optString("oauthGrant", "authorization_code"),
            customBodyTemplate = o.optString("customBodyTemplate"), customResponsePath = o.optString("customResponsePath"),
            extraBody = o.optString("extraBody"),
        )
    }
}

/** Starting points. Every field stays editable; capabilities are defaults, not promises. */
data class Preset(
    val key: String, val name: String, val protocol: Protocol, val baseUrl: String,
    val auth: AuthMethod, val authParam: String = "", val model: String = "",
    val vision: Boolean = true, val tools: Boolean = true, val keyUrl: String = "",
    val fixedHeaders: Map<String, String> = emptyMap(),
) {
    fun create() = ProviderConfig(
        name = name, preset = key, protocol = protocol, baseUrl = baseUrl, auth = auth,
        authParam = authParam, model = model, vision = vision, tools = tools,
        headerNames = fixedHeaders.keys.toList(),
    )
}

object Presets {
    val all = listOf(
        Preset("openai", "OpenAI", Protocol.OPENAI_CHAT, "https://api.openai.com/v1", AuthMethod.BEARER,
            model = "gpt-4.1-mini", keyUrl = "https://platform.openai.com/api-keys"),
        Preset("gemini", "Google Gemini", Protocol.GEMINI, "https://generativelanguage.googleapis.com/v1beta",
            AuthMethod.HEADER, "x-goog-api-key", model = "gemini-2.5-flash", keyUrl = "https://aistudio.google.com/apikey"),
        Preset("anthropic", "Anthropic Claude", Protocol.ANTHROPIC, "https://api.anthropic.com/v1",
            AuthMethod.HEADER, "x-api-key", model = "claude-sonnet-4-5", keyUrl = "https://console.anthropic.com/settings/keys",
            fixedHeaders = mapOf("anthropic-version" to "2023-06-01")),
        Preset("deepseek", "DeepSeek", Protocol.OPENAI_CHAT, "https://api.deepseek.com/v1", AuthMethod.BEARER,
            model = "deepseek-chat", vision = false, keyUrl = "https://platform.deepseek.com/api_keys"),
        Preset("openrouter", "OpenRouter", Protocol.OPENAI_CHAT, "https://openrouter.ai/api/v1", AuthMethod.BEARER,
            model = "google/gemini-2.5-flash", keyUrl = "https://openrouter.ai/keys",
            fixedHeaders = mapOf("HTTP-Referer" to "https://github.com/Flow-Xev/joyride", "X-Title" to "Joyride")),
        Preset("tokenrouter", "TokenRouter", Protocol.OPENAI_CHAT, "https://api.tokenrouter.com/v1", AuthMethod.BEARER,
            model = "", keyUrl = "https://tokenrouter.com/console/token"),
        Preset("groq", "Groq", Protocol.OPENAI_CHAT, "https://api.groq.com/openai/v1", AuthMethod.BEARER,
            model = "meta-llama/llama-4-scout-17b-16e-instruct", keyUrl = "https://console.groq.com/keys"),
        Preset("mistral", "Mistral", Protocol.OPENAI_CHAT, "https://api.mistral.ai/v1", AuthMethod.BEARER,
            model = "mistral-medium-latest", keyUrl = "https://console.mistral.ai/api-keys"),
        Preset("xai", "xAI Grok", Protocol.OPENAI_CHAT, "https://api.x.ai/v1", AuthMethod.BEARER,
            model = "grok-4", keyUrl = "https://console.x.ai"),
        Preset("together", "Together AI", Protocol.OPENAI_CHAT, "https://api.together.xyz/v1", AuthMethod.BEARER,
            keyUrl = "https://api.together.ai/settings/api-keys"),
        Preset("fireworks", "Fireworks", Protocol.OPENAI_CHAT, "https://api.fireworks.ai/inference/v1", AuthMethod.BEARER),
        Preset("cerebras", "Cerebras", Protocol.OPENAI_CHAT, "https://api.cerebras.ai/v1", AuthMethod.BEARER, vision = false),
        Preset("nvidia", "NVIDIA NIM", Protocol.OPENAI_CHAT, "https://integrate.api.nvidia.com/v1", AuthMethod.BEARER),
        Preset("moonshot", "Moonshot Kimi", Protocol.OPENAI_CHAT, "https://api.moonshot.ai/v1", AuthMethod.BEARER),
        Preset("ollama", "Ollama (local)", Protocol.OPENAI_CHAT, "http://192.168.1.10:11434/v1", AuthMethod.NONE,
            model = "qwen2.5vl:7b"),
        Preset("lmstudio", "LM Studio (local)", Protocol.OPENAI_CHAT, "http://192.168.1.10:1234/v1", AuthMethod.NONE),
        Preset("compatible", "OpenAI-compatible", Protocol.OPENAI_CHAT, "https://", AuthMethod.BEARER),
        Preset("custom", "Custom HTTP", Protocol.CUSTOM_HTTP, "https://", AuthMethod.BEARER, tools = false, vision = false),
    )

    fun byKey(key: String) = all.firstOrNull { it.key == key }
}
