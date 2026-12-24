package inc.`fun`.joyride.agent.engine

import inc.`fun`.joyride.agent.control.DeviceController
import inc.`fun`.joyride.agent.control.Observation
import inc.`fun`.joyride.agent.core.*
import inc.`fun`.joyride.agent.provider.ChatProvider
import inc.`fun`.joyride.agent.store.AgentProfile
import inc.`fun`.joyride.agent.store.ChatLine
import inc.`fun`.joyride.agent.store.Conversation
import inc.`fun`.joyride.agent.tools.Tool
import inc.`fun`.joyride.agent.tools.ToolResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import kotlin.coroutines.coroutineContext

interface AgentListener {
    fun status(step: Int, text: String)
    fun line(line: ChatLine)
    /** Suspends until the user allows or denies [action]. */
    suspend fun confirm(action: String): Boolean
}

data class Outcome(val success: Boolean, val summary: String, val askedUser: Boolean = false)

/**
 * Observe → understand → plan → act → verify, with any [ChatProvider].
 * The model sees the screen (element list, plus a screenshot when the model takes images), picks
 * a tool, the engine runs it, waits for the UI to settle and tells the model whether the screen
 * actually changed. Nothing is assumed to have worked.
 */
class AgentEngine(
    private val provider: ChatProvider,
    private val profile: AgentProfile,
    private val model: String,
    private val tools: List<Tool>,
    private val device: DeviceController,
    private val listener: AgentListener,
) {
    private var vision = provider.capabilities.vision && profile.screenshots
    private var nativeTools = provider.capabilities.tools
    private val byName = tools.associateBy { it.spec.name }

    suspend fun run(conversation: Conversation, task: String): Outcome {
        val history = conversation.history
        val started = System.currentTimeMillis()
        var failures = 0
        var nudged = false
        var lastSignature: Int? = null
        var pendingNote: String? = null

        for (step in 1..profile.maxSteps) {
            coroutineContext.ensureActive()
            if (System.currentTimeMillis() - started > profile.maxMinutes * 60_000L)
                return Outcome(false, "Stopped: reached the ${profile.maxMinutes}-minute limit.")

            listener.status(step, "Looking at the screen")
            val obs = observeSafely()
            lastSignature = obs?.signature
            val intro = if (step == 1) "Task: $task\n\n" else ""
            val note = pendingNote?.let { "$it\n\n" }.orEmpty()
            pendingNote = null
            val parts = ArrayList<Part>()
            parts += Part.Text(intro + note + "Step $step observation\n" + (obs?.describe() ?: "Screen unavailable: Joyride Controls is off."))
            obs?.screenshot?.takeIf { vision }?.let { parts += Part.Image(it.base64Jpeg) }
            history += Message(Role.USER, parts)

            listener.status(step, "Thinking")
            val reply = think(history)
            history += reply.message
            reply.message.text.takeIf { it.isNotBlank() }?.let { listener.line(ChatLine(ChatLine.Kind.STEP, it.trim().take(400))) }

            val calls = if (nativeTools) reply.message.toolCalls else parseTextCall(reply.message.text)
            if (calls.isEmpty()) {
                if (!nudged) {
                    nudged = true
                    pendingNote = "You replied without a tool call. Act with a tool, or call finish (or ask_user) if the task is complete or blocked."
                    continue
                }
                return Outcome(true, reply.message.text.ifBlank { "Done." })
            }
            nudged = false

            for (call in calls) {
                coroutineContext.ensureActive()
                val tool = byName[call.name]
                val result = if (tool == null) ToolResult(false, "Unknown tool ${call.name}. Available: ${byName.keys.joinToString()}")
                else execute(step, tool, call.arguments, lastSignature)
                record(history, call, result)
                if (result.finish) return Outcome(result.ok, result.text.ifBlank { if (result.ok) "Done." else "Couldn't finish." })
                if (result.askUser) return Outcome(true, result.text, askedUser = true)
                failures = if (result.ok) 0 else failures + 1
            }
            if (failures >= 3) pendingNote = "The last $failures actions failed. Change approach: re-read the screen, scroll, go back, or ask_user."
            if (failures >= 6) return Outcome(false, "Stopped after repeated failures. The last error: ${history.last().text.take(200)}")
        }
        return Outcome(false, "Stopped: reached the ${profile.maxSteps}-step limit.")
    }

    private suspend fun observeSafely(): Observation? = try {
        device.observe(vision)
    } catch (e: CancellationException) { throw e } catch (e: Exception) { null }

    private suspend fun execute(step: Int, tool: Tool, args: JSONObject, before: Int?): ToolResult {
        val label = runCatching { tool.describe(args) }.getOrDefault(tool.spec.name)
        listener.status(step, label)
        listener.line(ChatLine(ChatLine.Kind.STEP, "→ $label"))
        if (profile.confirmSensitive) {
            val reason = if (tool.alwaysConfirm) label else runCatching { tool.sensitivity(args) }.getOrNull()
            if (reason != null && !listener.confirm(reason)) {
                listener.line(ChatLine(ChatLine.Kind.STEP, "✕ You declined: $reason"))
                return ToolResult(false, "The user declined this action. Do not retry it; choose another path or ask_user.")
            }
        }
        val result = try { tool.run(args) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { ToolResult(false, "Error: ${e.message ?: e.javaClass.simpleName}") }
        if (!result.changedScreen || !result.ok || !device.available) return result
        // Verify instead of assuming: wait for the UI to settle and compare.
        listener.status(step, "Checking the result")
        val (changed, after) = runCatching { device.settle(before) }.getOrNull() ?: return result
        val verdict = if (changed) "Screen changed. Now in ${after.appLabel}."
        else "Screen did NOT change after this action; it may not have worked. Check the next observation before continuing."
        return result.copy(text = "${result.text}\n$verdict")
    }

    private fun record(history: MutableList<Message>, call: ToolCall, result: ToolResult) {
        if (!result.ok && !result.finish) listener.line(ChatLine(ChatLine.Kind.STEP, "✕ ${result.text.lineSequence().first().take(200)}"))
        if (nativeTools) history.add(Message.tool(call, (if (result.ok) "" else "FAILED: ") + result.text))
        else history.add(Message.user("Result of ${call.name}: " + (if (result.ok) "" else "FAILED: ") + result.text))
    }

    /** Calls the model with retries, and falls back when a capability turns out to be missing. */
    private suspend fun think(history: MutableList<Message>): ChatResponse {
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            try {
                return provider.chat(ChatRequest(systemPrompt(), window(history), if (nativeTools) tools.map { it.spec } else emptyList(),
                    model, provider.config.maxTokens, provider.config.temperature))
            } catch (e: ProviderException) {
                val msg = e.message.orEmpty().lowercase()
                when {
                    e.kind == ProviderException.Kind.BAD_REQUEST && vision && (msg.contains("image") || msg.contains("vision") || msg.contains("multimodal")) -> {
                        vision = false
                        listener.line(ChatLine(ChatLine.Kind.STEP, "This model doesn't accept screenshots; continuing with screen text only."))
                        stripImages(history)
                    }
                    e.kind == ProviderException.Kind.BAD_REQUEST && nativeTools && (msg.contains("tool") || msg.contains("function")) -> {
                        nativeTools = false
                        listener.line(ChatLine(ChatLine.Kind.STEP, "This model doesn't support tool calling; switching to the JSON action protocol."))
                        flattenTools(history)
                    }
                    e.retryable && attempt < 3 -> {
                        attempt++
                        listener.line(ChatLine(ChatLine.Kind.STEP, "Provider busy (${e.message?.take(80)}). Retrying…"))
                        delay(listOf(2_000L, 5_000L, 12_000L)[attempt - 1])
                    }
                    else -> throw e
                }
            }
        }
    }

    /** Old pictures are dropped and long histories trimmed, always cutting at a user turn. */
    private fun window(history: List<Message>): List<Message> {
        val lastUser = history.indexOfLast { it.role == Role.USER }
        var msgs = history.mapIndexed { i, m -> if (i == lastUser) m else m.withoutImages() }
        if (msgs.size > MAX_MESSAGES) {
            var start = msgs.size - MAX_MESSAGES
            while (start < msgs.size && msgs[start].role != Role.USER) start++
            val firstTask = msgs.first()
            msgs = listOf(Message.user("Original task context:\n" + firstTask.text.take(2000))) +
                listOf(Message.assistant("Understood, continuing.")) + msgs.drop(start)
        }
        return msgs
    }

    private fun stripImages(history: MutableList<Message>) { for (i in history.indices) history[i] = history[i].withoutImages("[screenshot not supported]") }

    /** Rewrites native tool turns as plain text so a tool-less model can follow the history. */
    private fun flattenTools(history: MutableList<Message>) {
        for (i in history.indices) {
            val m = history[i]
            history[i] = when {
                m.role == Role.TOOL -> Message.user("Result of ${m.toolName}: ${m.text}")
                m.role == Role.ASSISTANT && m.toolCalls.isNotEmpty() -> Message.assistant(
                    (m.text + "\n" + m.toolCalls.joinToString("\n") { JSONObject().put("tool", it.name).put("args", it.arguments).toString() }).trim())
                m.role == Role.ASSISTANT -> m.copy(raw = null, rawKind = null)
                else -> m
            }
        }
    }

    private fun systemPrompt(): String = buildString {
        append(profile.systemPrompt.ifBlank { DEFAULT_PROMPT })
        if (!nativeTools) {
            append("\n\nYou cannot call tools natively. Reply with ONE JSON object and nothing else:\n")
            append("{\"thought\":\"short reasoning\",\"tool\":\"<name>\",\"args\":{...}}\nTools:\n")
            tools.forEach { append("- ").append(it.spec.name).append(": ").append(it.spec.description).append(" args=").append(it.spec.parameters.optJSONObject("properties")?.toString() ?: "{}").append('\n') }
        }
    }

    private fun parseTextCall(text: String): List<ToolCall> {
        val start = text.indexOf('{')
        if (start < 0) return emptyList()
        var depth = 0; var inStr = false; var esc = false
        for (i in start until text.length) {
            val c = text[i]
            if (inStr) { if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false; continue }
            when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> if (--depth == 0) {
                    val o = runCatching { JSONObject(text.substring(start, i + 1)) }.getOrNull() ?: return emptyList()
                    val name = o.optString("tool").ifBlank { o.optString("name") }
                    if (name.isBlank()) return emptyList()
                    return listOf(ToolCall("text_${System.nanoTime()}", name, o.optJSONObject("args") ?: o.optJSONObject("arguments") ?: JSONObject()))
                }
            }
        }
        return emptyList()
    }

    companion object {
        private const val MAX_MESSAGES = 48
        val DEFAULT_PROMPT = """
            You are Joy, an agent that operates the user's Android phone to complete their task.
            Each turn you get an observation: the foreground app, a numbered list of on-screen elements and, when available, a screenshot.
            Work in a loop: understand the screen, plan the next single step, act with exactly one tool, then check the next observation to verify it worked.
            Rules:
            - Prefer tap_element with an index; use tap with coordinates only when the element list lacks the target.
            - Never assume success. Confirm from the next observation; if the screen did not change, try another way.
            - Use open_app to launch apps instead of hunting on the home screen.
            - Never type passwords, card numbers or one-time codes. Use ask_user for anything only the user can do or decide.
            - Before anything irreversible (sending, paying, deleting, posting), make sure it is what the user asked for.
            - Be efficient. When the task is complete and verified, call finish with a short summary of what you did.
        """.trimIndent()
    }
}
