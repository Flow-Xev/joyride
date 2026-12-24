package inc.`fun`.joyride.agent.engine

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.delay

/** Finds the accessibility service, whose overlay windows float above every app. */
object SkydiveOverlayHost {
    fun create(): AgentOverlay? = SkydiveWindows.instance?.let { AgentOverlay(it) }
}

/**
 * A small status pill with Stop, and an Allow / Deny card for sensitive actions, shown over
 * whatever app the agent is using. Uses TYPE_ACCESSIBILITY_OVERLAY; no overlay permission needed.
 */
class AgentOverlay(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)!!
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val text = TextView(context).apply {
        setTextColor(Color.WHITE); textSize = 13f; maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = dp(240)
    }
    private val pill = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(8), dp(8), dp(8))
        background = glass(dp(22).toFloat())
        addView(dot())
        addView(text, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8); marginEnd = dp(10) })
        addView(button("Stop", false) { AgentRuntime.stop() })
    }
    private var card: View? = null
    private val pillParams = params(Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { y = dp(36) }

    init { runCatching { wm.addView(pill, pillParams) } }

    fun status(s: String) { text.text = s }

    suspend fun hide() {
        pill.visibility = View.INVISIBLE; card?.visibility = View.INVISIBLE
        delay(120)
    }

    suspend fun show() { pill.visibility = View.VISIBLE; card?.visibility = View.VISIBLE }

    fun confirm(action: String, answer: (Boolean) -> Unit) {
        clearConfirm()
        val v = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = glass(dp(26).toFloat())
            addView(TextView(context).apply { setTextColor(0xFFB8BCC4.toInt()); textSize = 12f; text = "Joy wants to" })
            addView(TextView(context).apply { setTextColor(Color.WHITE); textSize = 17f; text = action; setPadding(0, dp(4), 0, dp(14)) })
            addView(LinearLayout(context).apply {
                gravity = Gravity.END
                addView(button("Deny", false) { answer(false) })
                addView(View(context), LinearLayout.LayoutParams(dp(10), 1))
                addView(button("Allow", true) { answer(true) })
            })
        }
        card = v
        runCatching { wm.addView(v, params(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { y = dp(48); width = dp(320) }) }
    }

    fun clearConfirm() { card?.let { runCatching { wm.removeViewImmediate(it) } }; card = null }

    fun close() { clearConfirm(); runCatching { wm.removeViewImmediate(pill) } }

    private fun params(gravity: Int) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply { this.gravity = gravity }

    private fun glass(r: Float) = GradientDrawable().apply {
        cornerRadius = r
        colors = intArrayOf(0xE61C1C1E.toInt(), 0xF20A0A0A.toInt())
        orientation = GradientDrawable.Orientation.TOP_BOTTOM
        setStroke(dp(1), 0x40FFFFFF)
    }

    private fun dot() = View(context).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFFE8E8EA.toInt()) }
        layoutParams = LinearLayout.LayoutParams(dp(8), dp(8))
        animate().alpha(0.3f).setDuration(700).withEndAction(object : Runnable {
            override fun run() { animate().alpha(if (alpha < 0.5f) 1f else 0.3f).setDuration(700).withEndAction(this) }
        })
    }

    private fun button(label: String, primary: Boolean, click: () -> Unit) = TextView(context).apply {
        text = label; textSize = 14f; gravity = Gravity.CENTER
        setTextColor(if (primary) Color.BLACK else Color.WHITE)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(if (primary) Color.WHITE else 0x26FFFFFF)
        }
        setOnClickListener { click() }
    }
}
