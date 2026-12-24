package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.auth.Credentials
import inc.`fun`.joyride.agent.core.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * Gemini generateContent. Function calls come back as functionCall parts; the whole model turn
 * (including thought signatures) is replayed verbatim, which newer Gemini models require.
 */
class GeminiAdapter(override val config: ProviderConfig, private val creds: Credentials) : ChatProvider {

    override suspend fun chat(request: ChatRequest): ChatResponse {
        val contents = ArrayList<Pair<String, JSONArray>>()
        fun add(role: String, parts: List<JSONObject>) {
            if (parts.isEmpty()) return
            val last = contents.lastOrNull()
            if (last != null && last.first == role) parts.forEach(last.second::put) else contents += role to JSONArray(parts)
        }
        for (m in request.messages) when (m.role) {
            Role.USER -> add("user", m.parts.map(::part))
            Role.TOOL -> add("user", listOf(json("functionResponse" to json("name" to m.toolName,
                "response" to json("result" to m.text)))))
            Role.ASSISTANT -> {
                val raw = m.raw?.takeIf { m.rawKind == KIND }?.let { JSONArray(it) }
                if (raw != null) add("model", (0 until raw.length()).map(raw::getJSONObject))
                else add("model", m.parts.filterIsInstance<Part.Text>().filter { it.text.isNotBlank() }.map(::part) +
                    m.toolCalls.map { json("functionCall" to json("name" to it.name, "args" to it.arguments)) })
            }
        }
        val body = json("contents" to JSONArray(contents.map { json("role" to it.first, "parts" to it.second) }),
            "generationConfig" to json("maxOutputTokens" to request.maxTokens).apply {
                request.temperature?.let { put("temperature", it) }
            })
        if (request.system.isNotBlank()) body.put("systemInstruction", json("parts" to JSONArray().put(json("text" to request.system))))
        if (request.tools.isNotEmpty()) body.put("tools", JSONArray().put(json("functionDeclarations" to JSONArray(request.tools.map {
            json("name" to it.name, "description" to it.description, "parameters" to it.parameters)
        }))))
        Providers.mergeExtra(config, body)
        val model = request.model.removePrefix("models/")
        val url = creds.url(config, Providers.base(config) + "/models/$model:generateContent")
        val o = Http.parse(Http.request(url, headers = creds.headers(config), body = body.toString()))
        val cand = o.optJSONArray("candidates")?.optJSONObject(0)
        if (cand == null) {
            val block = o.optJSONObject("promptFeedback")?.optString("blockReason")
            throw ProviderException("Gemini returned no answer" + (block?.let { " (blocked: $it)" } ?: ""))
        }
        val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        val texts = ArrayList<Part>()
        val calls = ArrayList<ToolCall>()
        for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            if (p.optBoolean("thought")) continue
            p.optString("text").takeIf { p.has("text") && it.isNotBlank() }?.let { texts += Part.Text(it) }
            p.optJSONObject("functionCall")?.let {
                calls += ToolCall("gc_${i}_${System.nanoTime()}", it.getString("name"), it.optJSONObject("args") ?: JSONObject())
            }
        }
        val usage = o.optJSONObject("usageMetadata")
        return ChatResponse(Message(Role.ASSISTANT, texts, calls, raw = parts.toString(), rawKind = KIND),
            cand.optString("finishReason"), usage?.optInt("promptTokenCount"), usage?.optInt("candidatesTokenCount"))
    }

    private fun part(p: Part): JSONObject = when (p) {
        is Part.Text -> json("text" to p.text.ifBlank { " " })
        is Part.Image -> json("inlineData" to json("mimeType" to p.mime, "data" to p.base64))
    }

    override suspend fun listModels(): List<String> {
        val o = Http.parse(Http.request(creds.url(config, Providers.base(config) + "/models?pageSize=200"), "GET", creds.headers(config)))
        val data = o.optJSONArray("models") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            val m = data.optJSONObject(i) ?: return@mapNotNull null
            val methods = m.optJSONArray("supportedGenerationMethods")
            val gen = methods == null || (0 until methods.length()).any { methods.optString(it) == "generateContent" }
            m.optString("name").removePrefix("models/").takeIf { gen && it.isNotBlank() }
        }
    }

    companion object { const val KIND = "gemini" }
}
