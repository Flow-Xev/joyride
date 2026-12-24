package inc.`fun`.joyride.agent.tools

import inc.`fun`.joyride.agent.control.DeviceController
import kotlinx.coroutines.delay
import org.json.JSONObject

/** Built-in phone tools backed by [DeviceController]. Each one reports its real outcome. */
object DeviceTools {
    private val SENSITIVE = Regex(
        "\\b(send|pay|buy|purchase|order|checkout|place order|book|transfer|delete|remove|uninstall|confirm|post|publish|share|subscribe|call|reset|erase|sign out|log out|accept)\\b",
        RegexOption.IGNORE_CASE)

    fun all(d: DeviceController): List<Tool> = listOf(
        object : Tool {
            override val group = "Phone"
            override val spec = spec("tap_element", "Tap an on-screen element by its [index] from the latest observation. Preferred over coordinates.") {
                int("index", "Element index"); bool("long_press", "Long-press instead of tap")
            }
            override fun describe(args: JSONObject) = runCatching { "Tapping \"" + d.element(args.getInt("index")).first.label.take(40) + "\"" }.getOrDefault("Tapping")
            override suspend fun sensitivity(args: JSONObject): String? {
                val label = runCatching { d.element(args.getInt("index")).first.label }.getOrNull() ?: return null
                return if (SENSITIVE.containsMatchIn(label)) "Tap \"${label.take(60)}\"" else null
            }
            override suspend fun run(args: JSONObject) = ToolResult(true, d.tapElement(args.getInt("index"), args.optBoolean("long_press")), changedScreen = true)
        },
        object : Tool {
            override val group = "Phone"
            override val spec = spec("tap", "Tap at x,y (coordinates as shown in the observation). Use when the element list lacks the target.") {
                int("x", "X"); int("y", "Y"); bool("long_press", "Long-press instead of tap")
            }
            override fun describe(args: JSONObject) = "Tapping at ${args.optInt("x")},${args.optInt("y")}"
            override suspend fun run(args: JSONObject): ToolResult {
                val x = d.toScreen(args.getInt("x")); val y = d.toScreen(args.getInt("y"))
                val ok = if (args.optBoolean("long_press")) d.longPress(x, y) else d.tap(x, y)
                return ToolResult(ok, if (ok) "tap delivered" else "Android rejected the tap", changedScreen = ok)
            }
        },
        object : Tool {
            override val group = "Phone"
            override val spec = spec("swipe", "Swipe from one point to another (observation coordinates).") {
                int("x1", "Start X"); int("y1", "Start Y"); int("x2", "End X"); int("y2", "End Y")
                int("duration_ms", "Duration, 80 to 3000", req = false)
            }
            override fun describe(args: JSONObject) = "Swiping"
            override suspend fun run(args: JSONObject): ToolResult {
                val ok = d.swipe(d.toScreen(args.getInt("x1")), d.toScreen(args.getInt("y1")), d.toScreen(args.getInt("x2")),
                    d.toScreen(args.getInt("y2")), args.optLong("duration_ms", 350))
                return ToolResult(ok, if (ok) "swipe delivered" else "Android rejected the swipe", changedScreen = ok)
            }
        },
        object : Tool {
            override val group = "Phone"
            override val spec = spec("scroll", "Scroll the screen or a scrollable element to reveal more content.") {
                str("direction", "Direction content moves into view", enum = listOf("down", "up", "left", "right"))
                int("index", "Scrollable element index (optional)", req = false)
            }
            override fun describe(args: JSONObject) = "Scrolling ${args.optString("direction")}"
            override suspend fun run(args: JSONObject) = ToolResult(true, d.scroll(args.getString("direction"), args.intOrNull("index")), changedScreen = true)
        },
        object : Tool {
            override val group = "Phone"
            override val spec = spec("type_text", "Type into a text field. Give the field's index, or omit it to use the focused field. Never for passwords.") {
                str("text", "Text to enter"); int("index", "Text field index", req = false)
                str("mode", "replace (default) or append", req = false, enum = listOf("replace", "append"))
                bool("submit", "Press the keyboard's action key (search/go/send) afterwards")
            }
            override fun describe(args: JSONObject) = "Typing \"" + args.optString("text").take(30) + "\""
            override suspend fun sensitivity(args: JSONObject) =
                if (args.optBoolean("submit") && runCatching { args.intOrNull("index")?.let { d.element(it).first.label } }.getOrNull()
                        ?.let { SENSITIVE.containsMatchIn(it) || it.contains("message", true) } == true) "Type and send \"${args.optString("text").take(60)}\"" else null
            override suspend fun run(args: JSONObject) = ToolResult(true,
                d.typeText(args.getString("text"), args.intOrNull("index"), args.optString("mode", "replace"), args.optBoolean("submit")), changedScreen = true)
        },
        object : Tool {
            override val group = "Phone"
            override val spec = spec("navigate", "System navigation.") {
                str("action", "Which", enum = listOf("back", "home", "recents", "notifications", "quick_settings"))
            }
            override fun describe(args: JSONObject) = "Going ${args.optString("action")}"
            override suspend fun run(args: JSONObject): ToolResult {
                val ok = d.global(args.getString("action"))
                return ToolResult(ok, if (ok) "${args.getString("action")} done" else "Android refused ${args.getString("action")}", changedScreen = ok)
            }
        },
        object : Tool {
            override val group = "Phone"
            override val spec = spec("open_app", "Launch an installed app by name or package.") { str("app", "App name or package") }
            override fun describe(args: JSONObject) = "Opening ${args.optString("app")}"
            override suspend fun run(args: JSONObject) = ToolResult(true, d.openApp(args.getString("app")), changedScreen = true)
        },
        object : Tool {
            override val group = "Phone"
            override val spec = spec("list_apps", "List installed launchable apps.")
            override fun describe(args: JSONObject) = "Listing apps"
            override suspend fun run(args: JSONObject) = ToolResult(true, d.installedApps().joinToString("\n") { "${it.label} (${it.pkg})" })
        },
        object : Tool {
            override val group = "Phone"
            override val spec = spec("open_url", "Open a web link (or geo:, mailto:, tel: which only dials).") { str("url", "URL") }
            override fun describe(args: JSONObject) = "Opening link"
            override suspend fun run(args: JSONObject) = ToolResult(true, d.openUrl(args.getString("url")), changedScreen = true)
        },
        object : Tool {
            override val group = "Phone"
            override val spec = spec("wait", "Wait for content to load.") { int("ms", "Milliseconds, up to 10000") }
            override fun describe(args: JSONObject) = "Waiting"
            override suspend fun run(args: JSONObject): ToolResult {
                delay(args.optLong("ms", 1000).coerceIn(100, 10_000)); return ToolResult(true, "waited", changedScreen = true)
            }
        },
    )

    /** Control flow tools the engine always offers. */
    fun control(): List<Tool> = listOf(
        object : Tool {
            override val group = "Agent"
            override val spec = spec("finish", "End the task. Call only after verifying the result on screen.") {
                bool("success", "Whether the goal was achieved", req = true); str("summary", "What was done and verified, for the user")
            }
            override fun describe(args: JSONObject) = "Finishing"
            override suspend fun run(args: JSONObject) = ToolResult(args.optBoolean("success", true), args.optString("summary"), finish = true)
        },
        object : Tool {
            override val group = "Agent"
            override val spec = spec("ask_user", "Stop and ask the user a question (missing info, a choice, or a step only they can do such as a password).") {
                str("question", "The question")
            }
            override fun describe(args: JSONObject) = "Asking you"
            override suspend fun run(args: JSONObject) = ToolResult(true, args.optString("question"), askUser = true)
        },
    )
}
