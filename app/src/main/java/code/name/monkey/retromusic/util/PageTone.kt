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

    /**
     * Chroma (max channel - min channel, 0..1) under which a colour is a grey as far as the eye
     * is concerned, and above which it is a real colour. In between the tint fades in.
     *
     * Not HSL saturation: near white (and near black) HSL saturation is relative to the tiny
     * range left, so an off-white such as #E9E3F1 reads as 40% saturated although its channels
     * differ by 5%. Pulled down to a dark page, that faint cast turns into a clear purple.
     */
    private const val NEUTRAL_CHROMA = 0.04f
    private const val CHROMATIC_CHROMA = 0.12f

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
        if (dark) tone(color, 0.10f, 0.62f) { 0.18f }
        else tone(color, 0.08f, 0.50f) { 0.91f }

    fun wash(color: Int, dark: Boolean): Int =
        if (dark) tone(color, 0.10f, 0.58f) { it.coerceIn(0.16f, 0.26f) }
        else tone(color, 0.08f, 0.46f) { it.coerceIn(0.78f, 0.90f) }

    /**
     * How strongly the saturation is kept, by how far the lightness has to travel. A pastel pink
     * is light only because it is mixed with white; carrying its saturation down to a dark page
     * gives a deep maroon that looks nothing like the cover. The further the colour is darkened
     * (or, in a light theme, lightened), the more of its saturation is let go, which is what
     * leaves a pink cover with a muted mauve page. A colour that is already near the target
     * keeps nearly all of it.
     */
    private const val SATURATION_FALLOFF = 0.65

    private inline fun tone(color: Int, minSat: Float, maxSat: Float, lightness: (Float) -> Float): Int {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(color, hsl)
        val hi = maxOf(Color.red(color), Color.green(color), Color.blue(color))
        val lo = minOf(Color.red(color), Color.green(color), Color.blue(color))
        val chroma = (hi - lo) / 255f
        val tint = ((chroma - NEUTRAL_CHROMA) / (CHROMATIC_CHROMA - NEUTRAL_CHROMA)).coerceIn(0f, 1f)

        val from = hsl[2]
        val to = lightness(from).coerceIn(0f, 1f)
        val travel = when {
            to < from -> to / from.coerceAtLeast(0.0001f)
            to > from -> (1f - to) / (1f - from).coerceAtLeast(0.0001f)
            else -> 1f
        }.coerceIn(0f, 1f)
        val kept = Math.pow(travel.toDouble(), SATURATION_FALLOFF).toFloat()

        // A grey stays a grey; a real colour is held inside [minSat, maxSat]
        hsl[1] = (hsl[1] * kept).coerceIn(minSat, maxSat) * tint
        hsl[2] = to
        return ColorUtils.HSLToColor(hsl) or (0xFF shl 24)
    }
}
