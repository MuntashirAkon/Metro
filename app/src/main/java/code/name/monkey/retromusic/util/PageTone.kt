package code.name.monkey.retromusic.util

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import androidx.core.graphics.ColorUtils

/**
 * How a colour taken from artwork becomes the colour of a page, so that the page stays readable
 * in the app's current theme and is still clearly that artwork's colour. Same treatment as
 * BitChord's ArtworkPalette: the colour's hue is kept, the lightness is set to a fixed band and
 * the saturation is held in a range. A dark theme gives a deep tint of the hue, a light theme a
 * pale wash of it.
 *
 *  - [background]: an album page (the page is one flat tint).
 *  - [wash]: an artist page, whose colour carries on under the photograph. It follows the
 *    colour's own brightness inside a narrow band, so a bright photo does not end on a black page.
 */
object PageTone {

    /** Below this a colour is grey for practical purposes: raising its saturation would invent a hue. */
    private const val CHROMATIC_SATURATION = 0.12f

    /** The theme's own dark/light, read the way the pages read it (colorSurface). */
    fun isDarkTheme(context: Context): Boolean {
        val tv = TypedValue()
        val surface = if (context.theme.resolveAttribute(
                com.google.android.material.R.attr.colorSurface, tv, true
            )
        ) tv.data else Color.BLACK
        return ColorUtils.calculateLuminance(surface) < 0.5
    }

    fun background(color: Int, dark: Boolean): Int =
        if (dark) tone(color, 0.20f, 0.62f) { 0.13f }
        else tone(color, 0.14f, 0.50f) { 0.91f }

    fun wash(color: Int, dark: Boolean): Int =
        if (dark) tone(color, 0.18f, 0.58f) { it.coerceIn(0.14f, 0.24f) }
        else tone(color, 0.12f, 0.46f) { it.coerceIn(0.78f, 0.90f) }

    private inline fun tone(color: Int, minSat: Float, maxSat: Float, lightness: (Float) -> Float): Int {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(color, hsl)
        hsl[1] = if (hsl[1] < CHROMATIC_SATURATION) hsl[1] else hsl[1].coerceIn(minSat, maxSat)
        hsl[2] = lightness(hsl[2]).coerceIn(0f, 1f)
        return ColorUtils.HSLToColor(hsl) or (0xFF shl 24)
    }
}
