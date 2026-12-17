package code.name.monkey.retromusic.service.automix

import android.media.audiofx.Equalizer
import android.util.Log

/**
 * Turns down the bass of one player for the length of a transition, with the
 * system equalizer on its audio session. Where a phone refuses the effect the
 * mix simply keeps its bass.
 */
class BassCut(sessionId: Int) {

    private var equalizer: Equalizer? = try {
        Equalizer(0, sessionId)
    } catch (e: Exception) {
        Log.w("AutoMix", "No equalizer for bass handover", e)
        null
    }

    /** @param level how much bass is left: 1 untouched, 0 cut as far as the phone allows. */
    fun setBass(level: Float) {
        val eq = equalizer ?: return
        try {
            val cut = eq.bandLevelRange[0] * (1f - level.coerceIn(0f, 1f))
            for (band in 0 until eq.numberOfBands) {
                if (eq.getCenterFreq(band.toShort()) <= BASS_LIMIT_MILLIHERTZ) {
                    eq.setBandLevel(band.toShort(), cut.toInt().toShort())
                }
            }
            eq.enabled = level < 1f
        } catch (e: Exception) {
            Log.w("AutoMix", "Bass handover failed", e)
            release()
        }
    }

    fun release() {
        try {
            equalizer?.release()
        } catch (e: Exception) {
            Log.w("AutoMix", "Could not release equalizer", e)
        }
        equalizer = null
    }

    private companion object {
        const val BASS_LIMIT_MILLIHERTZ = 250_000
    }
}
