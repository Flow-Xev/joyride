package inc.`fun`.joyride.agent.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import inc.`fun`.joyride.skydive.SkydiveEditor
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * Android control through the supported Accessibility APIs only: window content, gestures,
 * global actions, ACTION_SET_TEXT and takeScreenshot. Every action reports what actually happened.
 * Password fields, the permission controller and the package installer are never operated.
 */
class DeviceController(private val context: Context) {
    class ControlException(message: String) : Exception(message)

    private val service: SkydiveWindows
        get() = SkydiveWindows.instance ?: throw ControlException(
            "Joyride Controls is off. Turn it on in Settings → Accessibility → Joyride Controls.")

    val available get() = SkydiveWindows.instance != null

    /** Nodes from the last observation, by element index. */
    private var nodes: List<AccessibilityNodeInfo> = emptyList()
    private var last: Observation? = null
    /** Hides the agent's own overlay while a screenshot is taken. */
    var beforeScreenshot: (suspend () -> Unit)? = null
    var afterScreenshot: (suspend () -> Unit)? = null

    // ── Observe ──────────────────────────────────────────────────────────────────────────────

    /**
     * [commit] makes this the observation element indexes refer to. Settling checks pass false,
     * so the indexes the model last saw stay valid.
     */
    suspend fun observe(screenshot: Boolean, commit: Boolean = true): Observation {
        val ax = service
        val (elements, found, pkg, keyboard) = withContext(Dispatchers.Main) { collect(ax) }
        if (commit) nodes = found
        val size = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        var shot: Screenshot? = null
        var shotError: String? = null
        if (screenshot) {
            try { shot = capture(ax) } catch (e: Exception) { shotError = e.message }
        }
        val blocked = when {
            pkg in BLOCKED -> "This is a protected system screen (permissions or installer). Joyride will not operate it; ask the user to do this step."
            elements.any { it.password && it.focused } -> "A password field is focused. Joyride never types passwords; ask the user to enter it."
            else -> null
        }
        val label = appLabel(pkg)
        val obs = Observation(pkg, label, size.width(), size.height(), elements, keyboard, shot, shotError,
            signature(elements, pkg), blocked)
        if (commit) last = obs
        return obs
    }

    private data class Collected(val elements: List<UiElement>, val nodes: List<AccessibilityNodeInfo>, val pkg: String, val keyboard: Boolean)

    private fun collect(ax: SkydiveWindows): Collected {
        val windows = ax.windows
        val keyboard = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val ordered = windows
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
            .sortedByDescending { it.layer }
        val focused = windows.firstOrNull { it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?: ordered.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val pkg = focused?.root?.packageName?.toString() ?: ax.rootInActiveWindow?.packageName?.toString() ?: "unknown"
        val screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val out = ArrayList<UiElement>()
        val kept = ArrayList<AccessibilityNodeInfo>()
        for (w in ordered) {
            val root = w.root ?: continue
            if (root.packageName?.toString() == context.packageName) continue
            walk(root, screen, out, kept, 0)
            if (out.size >= MAX_ELEMENTS) break
        }
        return Collected(out, kept, pkg, keyboard)
    }

    private fun walk(n: AccessibilityNodeInfo, screen: Rect, out: MutableList<UiElement>, kept: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (out.size >= MAX_ELEMENTS || depth > 40 || !n.isVisibleToUser) return
        val r = Rect().also(n::getBoundsInScreen)
        if (!r.intersect(screen) || r.width() <= 1 || r.height() <= 1) return
        val text = n.text?.toString().orEmpty()
        val desc = n.contentDescription?.toString().orEmpty()
        val hint = n.hintText?.toString().orEmpty()
        val label = when {
            n.isPassword -> if (text.isNotEmpty()) "•••• (password)" else hint.ifBlank { "password" }
            text.isNotBlank() -> text
            desc.isNotBlank() -> desc
            hint.isNotBlank() -> "hint: $hint"
            else -> ""
        }
        val interesting = n.isClickable || n.isLongClickable || n.isEditable || n.isScrollable || n.isCheckable || label.isNotBlank()
        if (interesting) {
            out += UiElement(
                index = out.size, type = n.className?.toString()?.substringAfterLast('.') ?: "View",
                label = label, resourceId = n.viewIdResourceName?.substringAfterLast('/').orEmpty(), bounds = r,
                clickable = n.isClickable || n.isLongClickable, editable = n.isEditable, scrollable = n.isScrollable,
                checkable = n.isCheckable, checked = n.isChecked, focused = n.isFocused, enabled = n.isEnabled,
                password = n.isPassword, selected = n.isSelected,
            )
            kept += n
        }
        for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, screen, out, kept, depth + 1) }
    }

    private fun signature(elements: List<UiElement>, pkg: String): Int {
        var h = pkg.hashCode()
        for (e in elements) h = 31 * h + (e.label.hashCode() xor e.bounds.hashCode() xor (if (e.checked) 1 else 0) xor (if (e.focused) 2 else 0))
        return h
    }

    private suspend fun capture(ax: SkydiveWindows): Screenshot {
        beforeScreenshot?.invoke()
        try {
            val bitmap = suspendCancellableCoroutine<Bitmap> { cont ->
                ax.takeScreenshot(Display.DEFAULT_DISPLAY, context.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        result.hardwareBuffer.close()
                        if (soft == null) cont.resumeWith(Result.failure(ControlException("Could not read the screenshot")))
                        else cont.resume(soft)
                    }
                    override fun onFailure(code: Int) {
                        val why = when (code) {
                            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "screenshots requested too quickly"
                            AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "this app blocks screenshots (secure window)"
                            AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "screenshot permission missing; turn Joyride Controls off and on again"
                            else -> "error $code"
                        }
                        cont.resumeWith(Result.failure(ControlException(why)))
                    }
                })
            }
            return withContext(Dispatchers.Default) {
                val scale = MAX_SHOT_EDGE.toFloat() / maxOf(bitmap.width, bitmap.height)
                val scaled = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true) else bitmap
                val bytes = ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
                Screenshot(Base64.encodeToString(bytes, Base64.NO_WRAP), scaled.width, scaled.height)
            }
        } finally {
            afterScreenshot?.invoke()
        }
    }

    // ── Act ──────────────────────────────────────────────────────────────────────────────────

    private fun guard() {
        val pkg = last?.app
        if (pkg in BLOCKED) throw ControlException("Refused: protected system screen ($pkg). Ask the user to do this step.")
    }

    /** Converts coordinates the model gave (screenshot pixels) to screen pixels. */
    fun toScreen(v: Int): Int = ((last?.scale ?: 1f) * v).toInt()

    fun element(index: Int): Pair<UiElement, AccessibilityNodeInfo> {
        val obs = last ?: throw ControlException("Observe the screen first.")
        val e = obs.elements.getOrNull(index) ?: throw ControlException("No element [$index] on the current screen.")
        return e to nodes[index]
    }

    suspend fun tap(x: Int, y: Int, durationMs: Long = 60): Boolean {
        guard(); checkBounds(x, y)
        return gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, durationMs)
    }

    suspend fun longPress(x: Int, y: Int) = tap(x, y, 750)

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 350): Boolean {
        guard(); checkBounds(x1, y1); checkBounds(x2, y2)
        return gesture(Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }, durationMs.coerceIn(80, 3000))
    }

    suspend fun tapElement(index: Int, long: Boolean = false): String {
        guard()
        val (e, node) = element(index)
        if (!e.enabled) throw ControlException("Element [$index] is disabled.")
        val acted = withContext(Dispatchers.Main) {
            node.refresh()
            var target: AccessibilityNodeInfo? = node
            while (target != null && !(if (long) target.isLongClickable else target.isClickable)) target = target.parent
            target?.performAction(if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK) == true
        }
        if (acted) return "performed ${if (long) "long-click" else "click"} on [$index]"
        val ok = if (long) longPress(e.bounds.centerX(), e.bounds.centerY()) else tap(e.bounds.centerX(), e.bounds.centerY())
        if (!ok) throw ControlException("Android rejected the tap on [$index].")
        return "tapped center of [$index] at ${e.bounds.centerX()},${e.bounds.centerY()}"
    }

    suspend fun scroll(direction: String, index: Int?): String {
        guard()
        val obs = last ?: throw ControlException("Observe the screen first.")
        val forward = direction == "down" || direction == "right"
        val node = index?.let { element(it).second }
            ?: obs.elements.filter { it.scrollable }.maxByOrNull { it.bounds.width() * it.bounds.height() }?.let { nodes[it.index] }
        if (node != null) {
            val ok = withContext(Dispatchers.Main) {
                node.refresh()
                val action = when (direction) {
                    "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
                    "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
                    "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
                    else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
                }
                node.performAction(action.id) ||
                    node.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            }
            if (ok) return "scrolled $direction"
        }
        val w = obs.screenWidth; val h = obs.screenHeight
        val ok = when (direction) {
            "down" -> swipe(w / 2, h * 3 / 4, w / 2, h / 4)
            "up" -> swipe(w / 2, h / 4, w / 2, h * 3 / 4)
            "right" -> swipe(w * 4 / 5, h / 2, w / 5, h / 2)
            else -> swipe(w / 5, h / 2, w * 4 / 5, h / 2)
        }
        if (!ok) throw ControlException("Scroll gesture was rejected.")
        return "swiped to scroll $direction"
    }

    suspend fun typeText(text: String, index: Int?, mode: String, submit: Boolean): String {
        guard()
        if (text.length > 8192) throw ControlException("Text too long.")
        val ax = service
        val node = withContext(Dispatchers.Main) {
            val n = index?.let { element(it).second }?.also {
                it.refresh()
                if (!it.isFocused) { it.performAction(AccessibilityNodeInfo.ACTION_FOCUS); it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            }
            n ?: ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }
        if (node != null) {
            val result = withContext(Dispatchers.Main) {
                node.refresh()
                if (node.isPassword || SkydiveEditor.sensitive(node.inputType))
                    throw ControlException("Refused: that is a password field. Ask the user to type it.")
                if (!node.isEditable) throw ControlException("Element is not a text field. Tap the field first.")
                val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
                val next = if (mode == "append") existing + text else text
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next)
                })
            }
            if (!result) {
                if (!commitThroughIme(ax, text, mode)) throw ControlException("The field did not accept the text.")
            }
        } else if (!commitThroughIme(ax, text, mode)) {
            throw ControlException("No focused text field. Tap a field first.")
        }
        if (submit) submit(ax)
        return "typed ${text.length} characters" + if (submit) " and submitted" else ""
    }

    private suspend fun commitThroughIme(ax: SkydiveWindows, text: String, mode: String): Boolean = withContext(Dispatchers.Main) {
        val ime = ax.inputMethod ?: return@withContext false
        val info = ime.currentInputEditorInfo ?: return@withContext false
        if (SkydiveEditor.sensitive(info.inputType)) throw ControlException("Refused: that is a password field.")
        val c = ime.currentInputConnection ?: return@withContext false
        if (mode != "append") c.performContextMenuAction(android.R.id.selectAll)
        c.commitText(text, 1, null)
        true
    }

    private suspend fun submit(ax: SkydiveWindows) = withContext(Dispatchers.Main) {
        val ime = ax.inputMethod
        val c = ime?.currentInputConnection
        val info = ime?.currentInputEditorInfo
        if (c != null && info != null) {
            val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
            if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) c.performEditorAction(action)
            else {
                val now = android.os.SystemClock.uptimeMillis()
                c.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0))
                c.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0))
            }
        } else {
            ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
    }

    fun global(action: String): Boolean {
        val id = when (action) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            else -> throw ControlException("Unknown navigation action $action")
        }
        return service.performGlobalAction(id)
    }

    data class AppInfo(val label: String, val pkg: String)

    fun installedApps(): List<AppInfo> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            .map { AppInfo(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .filter { it.pkg != context.packageName }
            .distinctBy { it.pkg }.sortedBy { it.label.lowercase() }
    }

    fun openApp(query: String): String {
        val q = query.trim().lowercase()
        val apps = installedApps()
        val match = apps.firstOrNull { it.pkg.equals(q, true) } ?: apps.firstOrNull { it.label.lowercase() == q }
            ?: apps.firstOrNull { it.label.lowercase().startsWith(q) } ?: apps.firstOrNull { it.label.lowercase().contains(q) }
            ?: throw ControlException("No installed app matches \"$query\". Use list_apps to see what is installed.")
        if (match.pkg in BLOCKED) throw ControlException("Refused: protected system app.")
        val launch = context.packageManager.getLaunchIntentForPackage(match.pkg)
            ?: throw ControlException("${match.label} has no launcher entry.")
        service.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        return "launched ${match.label} (${match.pkg})"
    }

    fun openUrl(url: String): String {
        val uri = Uri.parse(url)
        if (uri.scheme !in setOf("http", "https", "geo", "tel", "mailto", "market")) throw ControlException("Unsupported link scheme.")
        // tel: only dials; the user still presses Call.
        val intent = if (uri.scheme == "tel") Intent(Intent.ACTION_DIAL, uri) else Intent(Intent.ACTION_VIEW, uri)
        service.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "opened $url"
    }

    /** Waits for the UI to stop changing, then reports whether it changed at all. */
    suspend fun settle(before: Int?, maxMs: Long = 3000): Pair<Boolean, Observation> {
        delay(250)
        var prev = observe(false, commit = false)
        var stableSince = System.currentTimeMillis()
        val end = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < end) {
            delay(200)
            val cur = observe(false, commit = false)
            if (cur.signature != prev.signature) stableSince = System.currentTimeMillis()
            prev = cur
            if (System.currentTimeMillis() - stableSince >= 500) break
        }
        return (before == null || prev.signature != before) to prev
    }

    private fun checkBounds(x: Int, y: Int) {
        val b = service.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        if (!b.contains(x, y)) throw ControlException("Point $x,$y is outside the ${b.width()}x${b.height()} screen.")
    }

    private suspend fun gesture(path: Path, durationMs: Long): Boolean = withContext(Dispatchers.Main) {
        val ax = service
        suspendCancellableCoroutine { cont ->
            val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
            val ok = ax.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(d: GestureDescription) { if (cont.isActive) cont.resume(true) }
                override fun onCancelled(d: GestureDescription) { if (cont.isActive) cont.resume(false) }
            }, null)
            if (!ok && cont.isActive) cont.resume(false)
        }
    }

    private fun appLabel(pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0)).loadLabel(pm).toString()
    }.getOrDefault(pkg)

    companion object {
        private const val MAX_ELEMENTS = 160
        private const val MAX_SHOT_EDGE = 1280
        val BLOCKED = setOf(
            "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.android.packageinstaller", "com.google.android.packageinstaller",
        )
    }
}
