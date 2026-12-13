package code.name.monkey.retromusic.util

import android.graphics.Color
import androidx.core.graphics.ColorUtils

/**
 * A page colour that is so light the page's text turns black (the pages switch to black text
 * above [TEXT_TURNS_BLACK]) is darkened with a see-through black layer, just far enough that the
 * text stays white. Any other colour is left exactly as it is: no hue, saturation or lightness
 * is changed, only black is laid over it.
 */
object PageTone {

    /** The pages use black text above this luminance (same number as in the fragments). */
    private const val TEXT_TURNS_BLACK = 0.45f

    /**
     * How light the page may still be after the black layer. 0.35 is a 3:1 contrast with white
     * text, which is what Apple uses; 0.45 would be the very least that keeps the text white,
     * but white on that is hard to read.
     */
    private const val MAX_LUMINANCE = 0.35f

    fun keepWhiteText(color: Int): Int {
        if (ColorUtils.calculateLuminance(color) <= TEXT_TURNS_BLACK) return color
        // The smallest black opacity that brings the colour down to MAX_LUMINANCE
        var low = 0f
        var high = 1f
        repeat(16) {
            val mid = (low + high) / 2f
            if (ColorUtils.calculateLuminance(withBlack(color, mid)) > MAX_LUMINANCE) low = mid else high = mid
        }
        return withBlack(color, high)
    }

    /** [color] under a black layer of opacity [alpha] (0..1). */
    private fun withBlack(color: Int, alpha: Float): Int {
        val keep = 1f - alpha
        return Color.rgb(
            (Color.red(color) * keep).toInt(),
            (Color.green(color) * keep).toInt(),
            (Color.blue(color) * keep).toInt()
        )
    }
}
