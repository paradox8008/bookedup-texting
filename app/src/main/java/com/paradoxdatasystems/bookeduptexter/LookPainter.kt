package com.paradoxdatasystems.bookeduptexter

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputLayout

/**
 * Repaints the screen in the business's look: every colour that comes from the app's own theme (pink) is
 * swapped for the matching colour from BookedUp's Customize look, and big headings use the business's font.
 * Colours that mean something (green sent, red error) are left alone.
 */
class LookPainter(context: Context, private val look: Protocol.Look) {

    private val accent = Color.parseColor(look.accent)
    private val onAccent = Color.parseColor(look.onAccent)
    private val accentText = Color.parseColor(look.accentText)
    val bg = Color.parseColor(look.bg)
    private val surface = Color.parseColor(look.surface)
    private val ink = Color.parseColor(look.ink)
    private val muted = Color.parseColor(look.muted)
    private val border = Color.parseColor(look.border)
    private val tint = Color.parseColor(look.tint)
    private val tintInk = Color.parseColor(look.tintInk)
    private val heading: Typeface? = Fonts.typeface(context, look)
    private val headingMinPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 22f, context.resources.displayMetrics)

    /** Theme colour (RGB) -> business colour, for text and icons. */
    private val fg = HashMap<Int, Int>()
    /** Theme colour (RGB) -> business colour, for backgrounds, strokes and tracks. */
    private val fill = HashMap<Int, Int>()

    init {
        fun attr(a: Int): Int? = MaterialColors.getColorOrNull(context, a)
        fun map(m: HashMap<Int, Int>, a: Int, to: Int) {
            val from = attr(a) ?: return
            m.putIfAbsent(from and RGB, to and RGB)
        }
        val primary = androidx.appcompat.R.attr.colorPrimary
        map(fg, primary, accentText)
        map(fg, com.google.android.material.R.attr.colorOnPrimary, onAccent)
        map(fg, com.google.android.material.R.attr.colorOnPrimaryContainer, tintInk)
        map(fg, com.google.android.material.R.attr.colorOnSecondaryContainer, tintInk)
        map(fg, com.google.android.material.R.attr.colorSecondary, muted)
        map(fg, com.google.android.material.R.attr.colorOnSurface, ink)
        map(fg, com.google.android.material.R.attr.colorOnSurfaceVariant, muted)
        map(fg, com.google.android.material.R.attr.colorOutline, border)

        map(fill, primary, accent)
        map(fill, com.google.android.material.R.attr.colorPrimaryContainer, tint)
        map(fill, com.google.android.material.R.attr.colorSecondaryContainer, tint)
        map(fill, com.google.android.material.R.attr.colorSurface, bg)
        map(fill, android.R.attr.colorBackground, bg)
        map(fill, com.google.android.material.R.attr.colorSurfaceContainerLowest, surface)
        map(fill, com.google.android.material.R.attr.colorSurfaceContainerLow, surface)
        map(fill, com.google.android.material.R.attr.colorSurfaceContainer, surface)
        map(fill, com.google.android.material.R.attr.colorSurfaceContainerHigh, surface)
        map(fill, com.google.android.material.R.attr.colorSurfaceContainerHighest, surface)
        map(fill, com.google.android.material.R.attr.colorSurfaceVariant, surface)
        map(fill, com.google.android.material.R.attr.colorOutline, border)
        map(fill, com.google.android.material.R.attr.colorOutlineVariant, border)
        map(fill, com.google.android.material.R.attr.colorOnPrimary, onAccent)   // switch thumb when on
        map(fill, com.google.android.material.R.attr.colorOnSurfaceVariant, muted) // switch thumb when off
    }

    fun paint(v: View) {
        (v.background as? ColorDrawable)?.let { v.setBackgroundColor(swap(it.color, fill)) }
        when (v) {
            is MaterialSwitch -> {
                v.thumbTintList = swap(v.thumbTintList, fill)
                v.trackTintList = swap(v.trackTintList, fill)
                v.trackDecorationTintList = swap(v.trackDecorationTintList, fill)
                v.setTextColor(swap(v.textColors, fg))
            }
            is MaterialButton -> {
                v.backgroundTintList = swap(v.backgroundTintList, fill)
                v.setTextColor(swap(v.textColors, fg))
                v.strokeColor = swap(v.strokeColor, fill)
                v.iconTint = swap(v.iconTint, fg)
                v.rippleColor = swap(v.rippleColor, fill)
            }
            is TextView -> {
                v.setTextColor(swap(v.textColors, fg))
                v.backgroundTintList?.let { v.backgroundTintList = swap(it, fill) }
                if (heading != null && v.textSize >= headingMinPx && v.id != R.id.sentToday) {
                    v.typeface = heading
                    v.isAllCaps = look.fontUpper
                }
            }
            is TextInputLayout -> {
                v.setBoxStrokeColorStateList(ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(accent, border)))
                v.hintTextColor = swap(v.hintTextColor, fg)
                v.defaultHintTextColor = swap(v.defaultHintTextColor, fg)
                v.setEndIconTintList(ColorStateList.valueOf(muted))
            }
            is MaterialCardView -> {
                v.setCardBackgroundColor(swap(v.cardBackgroundColor, fill))
                v.setStrokeColor(swap(v.strokeColorStateList, fill))
            }
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) paint(v.getChildAt(i))
    }

    /** The colour used for numbers and small accents drawn in code (badges). */
    val accentColor: Int get() = accent
    val onAccentColor: Int get() = onAccent
    val accentTextColor: Int get() = accentText

    private fun swap(c: Int, m: Map<Int, Int>): Int {
        val to = m[c and RGB] ?: return c
        return (c and ALPHA) or to
    }

    private fun swap(csl: ColorStateList?, m: Map<Int, Int>): ColorStateList? {
        if (csl == null) return null
        val colors = IntArray(STATES.size) { swap(csl.getColorForState(STATES[it], csl.defaultColor), m) }
        return ColorStateList(STATES, colors)
    }

    private companion object {
        const val RGB = 0x00FFFFFF
        const val ALPHA = -0x1000000
        /** First match wins, so the plain state comes last. */
        val STATES = arrayOf(
            intArrayOf(-android.R.attr.state_enabled),
            intArrayOf(android.R.attr.state_checked),
            intArrayOf(android.R.attr.state_pressed),
            intArrayOf(android.R.attr.state_focused),
            intArrayOf(android.R.attr.state_activated),
            intArrayOf(),
        )
    }
}
