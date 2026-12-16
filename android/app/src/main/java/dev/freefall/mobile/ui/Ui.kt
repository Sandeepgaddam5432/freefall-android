package dev.freefall.mobile.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/** Tiny UI toolkit: plain framework views, no AndroidX/Material dependency. */
object Ui {
    const val BG = 0xFF0B1020.toInt()
    const val SURFACE = 0xFF141B2E.toInt()
    const val SURFACE2 = 0xFF1E2744.toInt()
    const val ACCENT = 0xFF5B8CFF.toInt()
    const val TEXT = 0xFFEEF2FF.toInt()
    const val MUTED = 0xFF9AA6C4.toInt()
    const val GOOD = 0xFF3DDC97.toInt()
    const val WARN = 0xFFFFB84D.toInt()
    const val BAD = 0xFFFF5C6C.toInt()

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    fun rounded(ctx: Context, color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(ctx, 1), strokeColor)
        }

    fun text(ctx: Context, s: CharSequence, sizeSp: Float = 15f, color: Int = TEXT, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            text = s
            textSize = sizeSp
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }

    fun button(ctx: Context, label: String, bg: Int = ACCENT, fg: Int = Color.WHITE, onClick: (View) -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 15f
            setTextColor(fg)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(ctx, bg, 14)
            setPadding(dp(ctx, 16), dp(ctx, 13), dp(ctx, 16), dp(ctx, 13))
            isClickable = true
            isFocusable = true
            setOnClickListener(onClick)
        }

    fun outlineButton(ctx: Context, label: String, onClick: (View) -> Unit): TextView =
        button(ctx, label, SURFACE2, TEXT, onClick).apply { background = rounded(ctx, SURFACE, 14, 0xFF33406A.toInt()) }

    fun chip(ctx: Context, label: String, bg: Int, fg: Int = Color.WHITE): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 11f
            setTextColor(fg)
            typeface = Typeface.DEFAULT_BOLD
            background = rounded(ctx, bg, 8)
            setPadding(dp(ctx, 7), dp(ctx, 3), dp(ctx, 7), dp(ctx, 3))
        }

    fun card(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(ctx, SURFACE, 18)
        setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14))
    }

    fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f) =
        LinearLayout.LayoutParams(w, h, weight)

    fun LinearLayout.LayoutParams.margins(ctx: Context, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0): LinearLayout.LayoutParams {
        setMargins(dp(ctx, l), dp(ctx, t), dp(ctx, r), dp(ctx, b))
        return this
    }
}
