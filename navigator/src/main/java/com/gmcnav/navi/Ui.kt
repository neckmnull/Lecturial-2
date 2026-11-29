package com.gmcnav.navi

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Material 3 colour roles of the app opening the navigator (Lecturial passes its current theme, dark or light, custom or
 * built in). Bundled as plain ARGB ints, so the navigator needs no Compose.
 */
data class NaviColors(
    val primary: Int, val onPrimary: Int, val primaryContainer: Int, val onPrimaryContainer: Int,
    val secondaryContainer: Int, val onSecondaryContainer: Int,
    val tertiary: Int, val onTertiary: Int, val tertiaryContainer: Int, val onTertiaryContainer: Int,
    val error: Int, val errorContainer: Int, val onErrorContainer: Int,
    val surface: Int, val surfaceContainerLow: Int, val surfaceContainer: Int, val surfaceContainerHigh: Int,
    val surfaceContainerHighest: Int, val onSurface: Int, val onSurfaceVariant: Int, val outlineVariant: Int,
    val dark: Boolean,
) {
    fun toBundle() = android.os.Bundle().apply {
        putIntArray(KEY, intArrayOf(primary, onPrimary, primaryContainer, onPrimaryContainer, secondaryContainer, onSecondaryContainer,
            tertiary, onTertiary, tertiaryContainer, onTertiaryContainer, error, errorContainer, onErrorContainer, surface, surfaceContainerLow,
            surfaceContainer, surfaceContainerHigh, surfaceContainerHighest, onSurface, onSurfaceVariant, outlineVariant))
        putBoolean(KEY_DARK, dark)
    }

    companion object {
        /** Intent extra holding [toBundle]. */
        const val EXTRA = "com.gmcnav.navi.extra.COLORS"
        private const val KEY = "roles"
        private const val KEY_DARK = "dark"

        fun fromBundle(b: android.os.Bundle?): NaviColors? {
            val c = b?.getIntArray(KEY)?.takeIf { it.size == 21 } ?: return null
            return NaviColors(c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7], c[8], c[9], c[10], c[11], c[12], c[13], c[14], c[15],
                c[16], c[17], c[18], c[19], c[20], b.getBoolean(KEY_DARK))
        }
    }
}

/**
 * The screen's colours as Material 3 roles: the theme of the app that opened the navigator ([apply]), or a light
 * baseline. The names stay from the Yandex-style palette they replaced (BLUE is the primary colour).
 */
object Ya {
    var dark = false; private set
    var BLUE = 0xFF415F91.toInt(); private set           // primary: buttons, selected route card
    var ON_BLUE = Color.WHITE; private set
    var ON_BLUE_DIM = 0xCCFFFFFF.toInt(); private set
    var PLATE = 0xFF415F91.toInt(); private set          // maneuver plate
    var PLATE_DARK = 0xFF284777.toInt(); private set
    var ON_PLATE = Color.WHITE; private set
    var GREEN = 0xFF415F91.toInt(); private set          // progress
    var TRACK = 0xFFDAE2F9.toInt(); private set
    var RED = 0xFFBA1A1A.toInt(); private set
    var RED_BG = 0xFFFFDAD6.toInt(); private set
    var WARN = 0xFF705575.toInt(); private set           // tertiary: «no passage», scan limits
    var WARN_BG = 0xFFFAD8FD.toInt(); private set
    var ON_WARN = Color.WHITE; private set
    var ACCENT_BG = 0xFFDAE2F9.toInt(); private set      // secondary container: a switched-on option
    var TEXT = 0xFF191C20.toInt(); private set
    var TEXT2 = 0xFF44474E.toInt(); private set
    var ICON = 0xFF44474E.toInt(); private set
    var SURFACE = 0xFFF3F3FA.toInt(); private set        // sheets, panels, map buttons
    var SURFACE_FLOAT = 0xF2E7E8EE.toInt(); private set  // chips over the map
    var CARD = 0xFFE7E8EE.toInt(); private set           // surface container high: cards, unselected routes
    var BG = 0xFFEDEDF4.toInt(); private set
    var FIELD = 0xFFE2E2E9.toInt(); private set          // search field, segmented track
    var DIVIDER = 0xFFC4C6D0.toInt(); private set
    var RIPPLE = 0x1F191C20; private set
    /** Outdoor ground of the map. */
    var MAP_BG = 0xFFECEFEA.toInt(); private set

    private var regular: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    private var medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private var fontsLoaded = false

    fun typeface(bold: Boolean): Typeface = if (bold) medium else regular

    private var current: NaviColors? = null

    /** Takes the theme's colours; false when they are the ones already in use. */
    fun apply(c: NaviColors): Boolean {
        if (c == current) return false
        current = c
        dark = c.dark
        BLUE = c.primary; ON_BLUE = c.onPrimary; ON_BLUE_DIM = (c.onPrimary and 0x00FFFFFF) or (0xCC shl 24)
        PLATE = c.primary; PLATE_DARK = c.onPrimaryContainer; ON_PLATE = c.onPrimary
        GREEN = c.primary; TRACK = c.secondaryContainer
        RED = c.error; RED_BG = c.errorContainer
        WARN = c.tertiary; WARN_BG = c.tertiaryContainer; ON_WARN = c.onTertiary
        ACCENT_BG = c.secondaryContainer
        TEXT = c.onSurface; TEXT2 = c.onSurfaceVariant; ICON = c.onSurfaceVariant
        SURFACE = c.surfaceContainerLow; SURFACE_FLOAT = (c.surfaceContainerHigh and 0x00FFFFFF) or (0xF2 shl 24)
        CARD = c.surfaceContainerHigh; BG = c.surfaceContainer; FIELD = c.surfaceContainerHighest
        DIVIDER = c.outlineVariant; RIPPLE = (c.onSurface and 0x00FFFFFF) or (0x1F shl 24)
        MAP_BG = if (c.dark) c.surface else 0xFFECEFEA.toInt()
        return true
    }

    /** Lecturial's Manrope (its font resources share the app's package); the system sans otherwise. */
    fun loadFonts(ctx: Context) {
        if (fontsLoaded) return
        fun font(name: String): Typeface? = ctx.resources.getIdentifier(name, "font", ctx.packageName).takeIf { it != 0 }
            ?.let { runCatching { ctx.resources.getFont(it) }.getOrNull() }
        font("manrope_medium")?.let { regular = it }
        font("manrope_bold")?.let { medium = it }
        fontsLoaded = true
    }
}

fun Context.dp(v: Number): Int = (v.toFloat() * resources.displayMetrics.density + 0.5f).toInt()

fun Context.round(color: Int, radiusDp: Number, stroke: Int = 0, strokeDp: Number = 0): GradientDrawable =
    GradientDrawable().apply { setColor(color); cornerRadius = dp(radiusDp).toFloat(); if (stroke != 0) setStroke(dp(strokeDp), stroke) }

fun Context.ripple(color: Int, radiusDp: Number): RippleDrawable =
    RippleDrawable(ColorStateList.valueOf(Ya.RIPPLE), round(color, radiusDp), null)

fun Context.text(s: String, sp: Number, color: Int = Ya.TEXT, bold: Boolean = false): TextView = TextView(this).apply {
    text = s; textSize = sp.toFloat(); setTextColor(color)
    typeface = Ya.typeface(bold)
    includeFontPadding = false
}

fun Context.icon(res: Int, sizeDp: Int, tint: Int? = Ya.ICON): ImageView = ImageView(this).apply {
    setImageResource(res); scaleType = ImageView.ScaleType.FIT_CENTER
    if (tint != null) imageTintList = ColorStateList.valueOf(tint)
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
}

/** Floating map button, a Material 3 FAB: surface colour, 16 dp corners (a circle when [round]), level-3 elevation. */
fun Context.mapButton(res: Int, tint: Int = Ya.ICON, round: Boolean = false, onClick: () -> Unit): FrameLayout = FrameLayout(this).apply {
    minimumWidth = dp(48); minimumHeight = dp(48); isFocusable = true
    background = ripple(Ya.SURFACE, if (round) 28 else 16)
    elevation = dp(3).toFloat()
    addView(ImageView(context).apply { setImageResource(res); imageTintList = ColorStateList.valueOf(tint) },
        FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
    setOnClickListener { onClick() }
}

/** A Material 3 common button: fully rounded, at least 48 dp tall. [radius] is kept for the callers and no longer used. */
@Suppress("UNUSED_PARAMETER")
fun Context.textButton(s: String, bg: Int, fg: Int, radius: Int = 16, sp: Number = 16, onClick: () -> Unit): TextView = text(s, sp, fg, true).apply {
    gravity = Gravity.CENTER; background = ripple(bg, 100); setPadding(dp(24), dp(12), dp(24), dp(12))
    minHeight = dp(48)
    setOnClickListener { onClick() }
}

fun lp(w: Int, h: Int, g: Int = Gravity.NO_GRAVITY) = FrameLayout.LayoutParams(w, h, g)
fun llp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)
const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun View.margins(l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0): View {
    (layoutParams as? ViewGroup.MarginLayoutParams)?.setMargins(l, t, r, b); return this
}

fun fmtDist(m: Double): String = when {
    m < 10 -> "${m.toInt().coerceAtLeast(1)} м"
    m < 1000 -> "${(Math.round(m / 5.0) * 5).toInt()} м"
    else -> "%.1f км".format(m / 1000)
}

fun fmtMin(s: Double): String { val m = Math.round(s / 60.0).toInt(); return "${m.coerceAtLeast(1)} мин" }

/** Let elevation shadows of children fade out instead of being cut at this container's edges. */
fun android.view.ViewGroup.noClip() { clipChildren = false; clipToPadding = false }

/** One-line button text that shrinks a little instead of wrapping. */
fun TextView.single(): TextView = apply { maxLines = 1; setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END
    setAutoSizeTextTypeUniformWithConfiguration(12, textSize.let { (it / resources.displayMetrics.scaledDensity).toInt().coerceAtLeast(13) }, 1, android.util.TypedValue.COMPLEX_UNIT_SP) }
