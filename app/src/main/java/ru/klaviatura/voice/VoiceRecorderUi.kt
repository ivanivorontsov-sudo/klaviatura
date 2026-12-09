// SPDX-License-Identifier: GPL-3.0-only
package ru.klaviatura.voice

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.widget.Button
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import helium314.keyboard.latin.R
import helium314.keyboard.latin.common.ColorType
import helium314.keyboard.latin.settings.Settings

/**
 * 1.6.0: colours of the voice tools page. They are taken from the active keyboard theme (so the page
 * looks like the keyboard it was opened from) with Material 3 roles, and fall back to the app's
 * day/night resources. Every text colour is checked for contrast against its background.
 */
class VoicePalette(
    val background: Int, val surface: Int, val surfaceHigh: Int, val onSurface: Int, val onSurfaceWeak: Int,
    val primary: Int, val onPrimary: Int, val danger: Int, val dark: Boolean
) {
    companion object {
        private fun opaque(c: Int) = c or (0xFF shl 24)
        private fun contrast(a: Int, b: Int) = ColorUtils.calculateContrast(opaque(a), opaque(b))
        private fun readable(fg: Int, bg: Int, min: Double = 4.5): Int =
            if (contrast(fg, bg) >= min) opaque(fg) else if (ColorUtils.calculateLuminance(opaque(bg)) > 0.4) 0xFF1C1B1F.toInt() else 0xFFF4EFF4.toInt()

        fun systemDark(context: Context) =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

        /** keyboard theme colours, or null when the settings are not loaded yet */
        private fun keyboardColors(): Triple<Int, Int, Int>? = runCatching {
            val c = Settings.getValues()?.mColors ?: return null
            Triple(c.get(ColorType.MAIN_BACKGROUND), c.get(ColorType.KEY_BACKGROUND), c.get(ColorType.ACTION_KEY_BACKGROUND))
        }.getOrNull()

        fun resolve(context: Context, useKeyboardTheme: Boolean = true): VoicePalette {
            val fallbackBg = ContextCompat.getColor(context, R.color.setup_background)
            val kb = if (useKeyboardTheme) keyboardColors() else null
            // a transparent / image keyboard background has no usable colour: use the app background
            val bg = kb?.first?.takeIf { Color.alpha(it) > 0x80 }?.let(::opaque) ?: opaque(fallbackBg)
            val dark = ColorUtils.calculateLuminance(bg) < 0.4
            val keyBg = kb?.second?.takeIf { Color.alpha(it) > 0x40 }?.let { opaque(ColorUtils.compositeColors(it, bg)) }
            // surface containers: slightly lighter (dark theme) or darker (light theme) than the page
            val tint = if (dark) Color.WHITE else Color.BLACK
            val surface = keyBg?.takeIf { contrast(it, bg) in 1.08..3.0 } ?: ColorUtils.blendARGB(bg, tint, if (dark) 0.07f else 0.045f)
            val surfaceHigh = ColorUtils.blendARGB(surface, tint, if (dark) 0.06f else 0.04f)
            val onSurface = readable(if (dark) 0xFFE6E1E5.toInt() else 0xFF1C1B1F.toInt(), surface, 7.0)
            val onSurfaceWeak = readable(if (dark) 0xFFCAC4D0.toInt() else 0xFF49454F.toInt(), bg)
            val accentRes = ContextCompat.getColor(context, R.color.accent)
            val primary0 = kb?.third?.takeIf { Color.alpha(it) > 0x80 && contrast(it, bg) >= 1.6 }?.let(::opaque) ?: opaque(accentRes)
            val primary = if (contrast(primary0, bg) >= 1.6) primary0 else if (dark) 0xFFD0BCFF.toInt() else 0xFF6750A4.toInt()
            val onPrimary = if (contrast(Color.WHITE, primary) >= contrast(0xFF1C1B1F.toInt(), primary)) Color.WHITE else 0xFF1C1B1F.toInt()
            val danger = if (dark) 0xFFF2B8B5.toInt() else 0xFFB3261E.toInt()
            return VoicePalette(bg, surface, surfaceHigh, onSurface, onSurfaceWeak, primary, onPrimary, danger, dark)
        }
    }
}

/** small Material-3-like building blocks for the programmatic voice page (no AppCompat in this activity) */
class VoiceUi(private val context: Context, val p: VoicePalette) {
    private val density = context.resources.displayMetrics.density
    fun dp(v: Int) = (v * density + 0.5f).toInt()
    fun dpf(v: Float) = v * density

    fun rounded(color: Int, radiusDp: Float, strokeColor: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dpf(radiusDp)
        if (strokeColor != null) setStroke(dp(1), strokeColor)
    }

    private fun ripple(color: Int, radiusDp: Float, rippleOn: Int, stroke: Int? = null) =
        RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(rippleOn, 0x33)), rounded(color, radiusDp, stroke), rounded(Color.WHITE, radiusDp))

    enum class Kind { FILLED, TONAL, OUTLINED, TEXT, DANGER }

    /** a full-width or weighted button; [Kind.FILLED] 56 dp tall for the main action, the rest 48 dp */
    fun button(label: String, kind: Kind = Kind.TONAL, small: Boolean = false, onClick: () -> Unit): Button = Button(context).apply {
        text = label
        isAllCaps = false
        stateListAnimator = null
        elevation = 0f
        textSize = if (small) 13f else 15f
        setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        minWidth = 0; minimumWidth = 0
        val h = if (kind == Kind.FILLED && !small) 56 else if (small) 40 else 48
        minHeight = dp(h); minimumHeight = dp(h)
        setPadding(dp(if (small) 8 else 20), 0, dp(if (small) 8 else 20), 0)
        val radius = h / 2f
        val (bg, fg) = when (kind) {
            Kind.FILLED -> p.primary to p.onPrimary
            Kind.TONAL -> p.surfaceHigh to p.onSurface
            Kind.OUTLINED -> Color.TRANSPARENT to p.primary
            Kind.TEXT -> Color.TRANSPARENT to p.primary
            Kind.DANGER -> p.surfaceHigh to p.danger
        }
        background = ripple(bg, radius, fg, if (kind == Kind.OUTLINED) ColorUtils.setAlphaComponent(p.onSurfaceWeak, 0x80) else null)
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(ColorUtils.setAlphaComponent(fg, 0x61), fg)))
        setOnClickListener { onClick() }
    }

    fun setEnabledLook(b: Button, enabled: Boolean) { b.isEnabled = enabled; b.alpha = if (enabled) 1f else 0.6f }

    /** recolour the main button while recording (red "stop") and back */
    fun setRecording(b: Button, recording: Boolean) {
        val bg = if (recording) (if (p.dark) 0xFF8C1D18.toInt() else 0xFFB3261E.toInt()) else p.primary
        val fg = if (recording) Color.WHITE else p.onPrimary
        b.background = ripple(bg, 28f, fg)
        b.setTextColor(fg)
    }

    fun text(value: CharSequence, sizeSp: Float, color: Int = p.onSurface, bold: Boolean = false) = TextView(context).apply {
        text = value
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        setLineSpacing(0f, 1.15f)
    }
}
