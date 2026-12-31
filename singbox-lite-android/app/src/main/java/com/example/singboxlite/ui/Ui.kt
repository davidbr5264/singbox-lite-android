package com.example.singboxlite.ui

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.example.singboxlite.R

/** The few widgets the app is built from, so that spacing, type and colour are decided in one place. */

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

fun Context.text(value: CharSequence = "", size: Float = 14f, color: Int = R.color.ink, medium: Boolean = false) =
    TextView(this).apply {
        text = value
        textSize = size
        setTextColor(getColor(color))
        if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

fun Context.rounded(fill: Int, radius: Int = 12, stroke: Int? = null) = GradientDrawable().apply {
    setColor(getColor(fill))
    cornerRadius = dp(radius).toFloat()
    stroke?.let { setStroke(dp(1), getColor(it)) }
}

/** Adds touch feedback to a background (or to nothing). */
fun Context.touchable(content: Drawable?, radius: Int = 12) = RippleDrawable(
    ColorStateList.valueOf((getColor(R.color.primary) and 0x00FFFFFF) or 0x33000000),
    content,
    rounded(R.color.ink, radius)
)

enum class ButtonKind { FILLED, TONAL, TEXT }

fun Context.button(label: String, kind: ButtonKind = ButtonKind.TEXT, onClick: () -> Unit) = Button(this).apply {
    text = label
    isAllCaps = false
    stateListAnimator = null
    textSize = if (kind == ButtonKind.FILLED) 17f else 14f
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    minWidth = 0
    minimumWidth = 0
    minHeight = dp(48)
    minimumHeight = dp(48)
    setPadding(dp(14), 0, dp(14), 0)
    val fg = getColor(if (kind == ButtonKind.FILLED) R.color.on_primary else if (kind == ButtonKind.TONAL) R.color.on_tint else R.color.primary)
    setTextColor(ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
        intArrayOf(getColor(R.color.muted), fg)
    ))
    val fill = when (kind) {
        ButtonKind.FILLED -> rounded(R.color.primary, 24)
        ButtonKind.TONAL -> rounded(R.color.tint, 24)
        ButtonKind.TEXT -> null
    }
    background = touchable(fill, 24)
    setOnClickListener { onClick() }
}

fun Context.field(value: String, hintText: String, lines: Int = 1) = EditText(this).apply {
    setText(value)
    hint = hintText
    textSize = 14f
    setTextColor(getColor(R.color.ink))
    setHintTextColor(getColor(R.color.muted))
    var type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    if (lines > 1) {
        type = type or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = lines
        maxLines = lines + 4
        gravity = Gravity.TOP or Gravity.START
    }
    inputType = type
    // Links, domains and passwords must not end up in the keyboard's learned words or in autofill.
    imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
    background = rounded(R.color.bg, 4, R.color.outline)
    setPadding(dp(12), dp(12), dp(12), dp(12))
}

fun Context.column(padding: Int = 0) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
}

fun Context.row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

fun Context.params(width: Int = MATCH, height: Int = WRAP, weight: Float = 0f, top: Int = 0) =
    LinearLayout.LayoutParams(width, height, weight).apply { topMargin = dp(top) }

/** Title on the left and one text action on the right, like every xraylite screen. */
fun Context.header(title: String, action: String, onClick: () -> Unit) = row().apply {
    addView(text(title, 22f).apply {
        if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    }, params(width = 0, weight = 1f))
    addView(button(action, onClick = onClick), params(width = WRAP))
}

/**
 * A dialog has its own window, which does not inherit the Activity's FLAG_SECURE. Every dialog goes
 * through here so that links and passwords stay out of screenshots and the recent-apps preview.
 */
fun AlertDialog.Builder.showSecure(): AlertDialog = create().apply {
    window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    show()
}
