package inc.`fun`.joyride.agent.control

import android.graphics.Rect

/** One element the model can refer to by [index]. Bounds are in screen pixels. */
data class UiElement(
    val index: Int,
    val type: String,
    val label: String,
    val resourceId: String,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val focused: Boolean,
    val enabled: Boolean,
    val password: Boolean,
    val selected: Boolean,
) {
    fun describe(scale: Float = 1f): String = buildString {
        append('[').append(index).append("] ").append(type)
        if (label.isNotBlank()) append(" \"").append(label.take(80).replace('\n', ' ')).append('"')
        if (resourceId.isNotBlank()) append(" id=").append(resourceId)
        val flags = listOfNotNull(
            "click".takeIf { clickable }, "edit".takeIf { editable }, "scroll".takeIf { scrollable },
            (if (checked) "checked" else "unchecked").takeIf { checkable }, "focused".takeIf { focused },
            "disabled".takeIf { !enabled }, "password".takeIf { password }, "selected".takeIf { selected },
        )
        if (flags.isNotEmpty()) append(" {").append(flags.joinToString(",")).append('}')
        append(" @").append((bounds.centerX() / scale).toInt()).append(',').append((bounds.centerY() / scale).toInt())
    }
}

data class Screenshot(val base64Jpeg: String, val width: Int, val height: Int)

data class Observation(
    val app: String,
    val appLabel: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val elements: List<UiElement>,
    val keyboardVisible: Boolean,
    val screenshot: Screenshot?,
    val screenshotError: String?,
    val signature: Int,
    val blocked: String?,
) {
    /** Screen pixels per coordinate unit the model sees. */
    val scale: Float get() = screenshot?.let { screenWidth.toFloat() / it.width } ?: 1f

    fun describe(): String = buildString {
        append("Foreground app: ").append(appLabel).append(" (").append(app).append(")\n")
        append("Screen: ").append(screenWidth).append('x').append(screenHeight).append(" px")
        if (keyboardVisible) append(", keyboard open")
        append('\n')
        if (blocked != null) append("NOTE: ").append(blocked).append('\n')
        screenshot?.let { append("Screenshot attached (").append(it.width).append('x').append(it.height)
            .append("). All x,y coordinates, in this list and in tools, are screenshot pixels.\n") }
        screenshotError?.let { append("Screenshot unavailable: ").append(it).append('\n') }
        append("Elements (prefer tap_element with an index):\n")
        if (elements.isEmpty()) append("(no accessible elements; use the screenshot and tap by coordinates)\n")
        elements.forEach { append(it.describe(scale)).append('\n') }
    }
}
