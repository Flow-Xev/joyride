package inc.`fun`.joyride.agent.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/** Black, white and silver, with soft translucent "glass" surfaces. Plain views, no extra libraries. */
object Glass {
    const val BG = Color.BLACK
    const val TEXT = Color.WHITE
    val SILVER = Color.parseColor("#B8BCC4")
    val DIM = Color.parseColor("#7C818A")
    val ERROR = Color.parseColor("#FF8A80")
    val FILL = Color.parseColor("#14FFFFFF")
    val FILL_STRONG = Color.parseColor("#22FFFFFF")
    val STROKE = Color.parseColor("#2EFFFFFF")

    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    fun surface(c: Context, radius: Int = 20, fill: Int = FILL, stroke: Int = STROKE): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(c, radius).toFloat()
            // A faint top-to-bottom sheen reads as glass on pure black.
            colors = intArrayOf(lighten(fill), fill)
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            setStroke(dp(c, 1), stroke)
        }

    private fun lighten(c: Int) = Color.argb((Color.alpha(c) * 1.6f).toInt().coerceAtMost(255), 255, 255, 255)

    fun pressable(c: Context, base: GradientDrawable) =
        RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), base, null)

    fun text(c: Context, s: CharSequence, size: Float = 15f, color: Int = TEXT, bold: Boolean = false) = TextView(c).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setLineSpacing(0f, 1.15f)
    }

    fun title(c: Context, s: String) = text(c, s, 26f, TEXT, true).apply { letterSpacing = -0.01f }
    fun label(c: Context, s: String) = text(c, s.uppercase(), 11f, DIM, true).apply {
        letterSpacing = 0.08f; setPadding(dp(c, 4), dp(c, 18), 0, dp(c, 6))
    }
    fun note(c: Context, s: String) = text(c, s, 13f, DIM).apply { setPadding(dp(c, 4), dp(c, 4), dp(c, 4), dp(c, 4)) }

    fun button(c: Context, s: String, primary: Boolean = false, onClick: () -> Unit) = Button(c).apply {
        text = s; isAllCaps = false; textSize = 15f; stateListAnimator = null
        minHeight = dp(c, 44); minimumHeight = dp(c, 44)
        setPadding(dp(c, 18), 0, dp(c, 18), 0)
        if (primary) {
            setTextColor(Color.BLACK)
            background = pressable(c, GradientDrawable().apply { cornerRadius = dp(c, 22).toFloat(); setColor(Color.WHITE) })
        } else {
            setTextColor(TEXT)
            background = pressable(c, surface(c, 22, FILL_STRONG))
        }
        setOnClickListener { onClick() }
    }

    fun field(c: Context, hint: String, value: String = "", secret: Boolean = false, multiline: Boolean = false) = EditText(c).apply {
        setText(value); this.hint = hint; textSize = 15f
        setTextColor(TEXT); setHintTextColor(DIM)
        background = surface(c, 14)
        setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12))
        inputType = when {
            secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        if (multiline) { minLines = 3; gravity = Gravity.TOP or Gravity.START } else isSingleLine = true
    }

    fun toggle(c: Context, s: String, on: Boolean, onChange: (Boolean) -> Unit = {}) = Switch(c).apply {
        text = s; isChecked = on; textSize = 15f; setTextColor(TEXT)
        setPadding(dp(c, 4), dp(c, 8), dp(c, 4), dp(c, 8))
        setOnCheckedChangeListener { _, v -> onChange(v) }
    }

    /** A tappable glass row with a title and a silver subtitle. */
    fun row(c: Context, title: String, subtitle: String = "", onLong: (() -> Unit)? = null, onClick: (() -> Unit)? = null) =
        LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 14))
            background = pressable(c, surface(c, 18))
            addView(text(c, title, 16f, TEXT, true))
            if (subtitle.isNotBlank()) addView(text(c, subtitle, 13f, SILVER))
            onClick?.let { f -> setOnClickListener { f() } }
            onLong?.let { f -> setOnLongClickListener { f(); true } }
        }

    fun column(c: Context) = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
    fun hrow(c: Context) = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    fun gap(c: Context, v: Int = 10) = View(c).apply { layoutParams = ViewGroup.LayoutParams(1, dp(c, v)) }

    fun LinearLayout.add(v: View, gapDp: Int = 10): View {
        addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = Glass.dp(context, gapDp) })
        return v
    }
}
