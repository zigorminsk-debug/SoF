package dev.sof.messenger.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Мелкие помощники для программного UI (никаких XML-layout'ов — меньше поводов сломать сборку). */
object Ui {

    const val BG = 0xFF12161C.toInt()
    const val SURFACE = 0xFF1B2029.toInt()
    const val ACCENT = 0xFF2E9E7E.toInt()
    const val OUT_BUBBLE = 0xFF1F5E4C.toInt()
    const val IN_BUBBLE = 0xFF242A34.toInt()
    const val TEXT = 0xFFE6EDF3.toInt()
    const val MUTED = 0xFF8B98A5.toInt()
    const val DANGER = 0xFFD9534F.toInt()

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun text(context: Context, value: String, sizeSp: Float = 14f, color: Int = TEXT, bold: Boolean = false): TextView {
        val view = TextView(context)
        view.text = value
        view.textSize = sizeSp
        view.setTextColor(color)
        if (bold) view.setTypeface(view.typeface, android.graphics.Typeface.BOLD)
        return view
    }

    fun button(context: Context, label: String, tint: Int = SURFACE, onClick: () -> Unit): Button {
        val button = Button(context)
        button.text = label
        button.isAllCaps = false
        button.textSize = 13f
        button.setTextColor(TEXT)
        button.backgroundTintList = ColorStateList.valueOf(tint)
        button.setOnClickListener { onClick() }
        return button
    }

    fun edit(context: Context, hint: String, multiline: Boolean = false, numeric: Boolean = false): EditText {
        val input = EditText(context)
        input.hint = hint
        input.setTextColor(TEXT)
        input.setHintTextColor(MUTED)
        input.textSize = 13f
        if (multiline) {
            input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            input.minLines = 2
            input.gravity = Gravity.START or Gravity.TOP
        }
        if (numeric) input.inputType = InputType.TYPE_CLASS_NUMBER
        return input
    }

    fun column(context: Context): LinearLayout {
        val layout = LinearLayout(context)
        layout.orientation = LinearLayout.VERTICAL
        return layout
    }

    fun row(context: Context): LinearLayout {
        val layout = LinearLayout(context)
        layout.orientation = LinearLayout.HORIZONTAL
        layout.gravity = Gravity.CENTER_VERTICAL
        return layout
    }

    fun card(context: Context): LinearLayout {
        val layout = column(context)
        layout.background = rounded(SURFACE, 12, context)
        val pad = dp(context, 10)
        layout.setPadding(pad, pad, pad, pad)
        return layout
    }

    fun rounded(color: Int, radiusDp: Int, context: Context): GradientDrawable {
        val drawable = GradientDrawable()
        drawable.setColor(color)
        drawable.cornerRadius = dp(context, radiusDp).toFloat()
        return drawable
    }

    fun spacer(context: Context, heightDp: Int): View {
        val view = View(context)
        view.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, heightDp))
        return view
    }

    fun fullWidth(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    fun weight(weight: Float = 1f): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
}
