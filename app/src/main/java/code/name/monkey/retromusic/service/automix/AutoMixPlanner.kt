package code.name.monkey.retromusic.service.automix

/**
 * Decides where a transition between two songs starts, how long it lasts and
 * how it sounds. Pure logic over [TrackProfile]; nothing here touches audio.
 *
 * The idea of choosing a transition from what the two songs actually contain
 * follows BitChord's Automix (https://github.com/kushagrasinghx/BitChord); the
 * code is written for Metro and does no beat matching.
 */

/** Loudness measured every [FRAME_MS] over one stretch of a song. */
class LevelWindow(
    val startMs: Long,
    /** RMS of the whole signal, 0..1, one per frame. */
    val rms: FloatArray,
    /** RMS below about 150 Hz (kick and bass), one per frame. */
    val bass: FloatArray,
) {
    val endMs: Long get() = startMs + rms.size * FRAME_MS

    companion object {
        const val FRAME_MS = 100L
    }
}

class TrackProfile(val durationMs: Long, val head: LevelWindow, val tail: LevelWindow)

enum class AutoMixMode(val value: String) {
    OFF("off"),

    /** Picks the length and the style from the two songs. */
    AUTO("auto"),

    /** Always a smooth overlap, the bass left alone. */
    BLEND("blend"),

    /** Always hands the bass over from one song to the other half way. */
    BASS_SWAP("bass_swap");

    companion object {
        fun from(value: String?) = values().firstOrNull { it.value == value } ?: OFF
    }
}

data class MixPlan(
    /** Position in the outgoing song where the incoming one starts to play. */
    val startMs: Long,
    val fadeMs: Long,
    /** Position the incoming song starts from. */
    val cueMs: Long,
    val bassSwap: Boolean,
    /** The outgoing song is dying down by itself, so it is not turned down as well. */
    val holdOutgoing: Boolean = false,
)

object AutoMixPlanner {

    /** For a song that stops while still loud: short, so its last words are not buried. */
    private const val ABRUPT_FADE_MS = 2_000L
    private const val MIN_FADE_MS = 2_000L
    private const val MAX_FADE_MS = 8_000L

    /** Blend and bass swap were picked to be heard, so they overlap at least this long. */
    private const val MIN_CHOSEN_FADE_MS = 5_000L

    /** An ending shorter than this is an abrupt one. */
    private const val ABRUPT_OUTRO_MS = 1_500L

    /** An ending at least this long is a song fading out on its own. */
    private const val FADE_OUT_MS = 3_000L

    /** For two songs that follow each other on an album: no audible mix. */
    private const val GAPLESS_FADE_MS = 300L

    /** A song shorter than this would spend too much of itself being mixed. */
    private const val MIN_DURATION_MS = 45_000L

    /** Below this share of a song's loudest part is silence: about -40 dB. */
    private const val SILENCE_RATIO = 0.01f

    /** The outro is where the song stays under this share of its usual level. */
    private const val OUTRO_RATIO = 0.55f

    /** Under this share of its usual level (about -22 dB) an ending is as good as over. */
    private const val FADED_AWAY_RATIO = 0.08f

    /**
     * @param outgoing null if the song could not be analyzed
     * @param incoming null if the song could not be analyzed
     * @param albumSequence the two are neighbours on one album
     * @return null when the songs should simply follow each other
     */
    fun plan(
        mode: AutoMixMode,
        outgoingDurationMs: Long,
        outgoing: TrackProfile?,
        incoming: TrackProfile?,
        albumSequence: Boolean,
    ): MixPlan? {
        if (mode == AutoMixMode.OFF || outgoingDurationMs < MIN_DURATION_MS) return null
        if (incoming != null && incoming.durationMs < MIN_DURATION_MS) return null

        // Where the sound really ends and starts, without the silence around it.
        val endMs = outgoing?.tail?.let(::musicEndMs)?.coerceAtMost(outgoingDurationMs)
            ?: outgoingDurationMs
        val cueMs = incoming?.head?.let(::soundStartMs) ?: 0L

        if (mode == AutoMixMode.AUTO && albumSequence) {
            return MixPlan((endMs - GAPLESS_FADE_MS).coerceAtLeast(0), GAPLESS_FADE_MS, cueMs, false)
        }

        // Without an analysis of the ending, keep it short rather than guess.
        val outroMs = outgoing?.tail?.let { outroLengthMs(it, endMs) }
        var fadeMs = when {
            outroMs == null || outroMs < ABRUPT_OUTRO_MS -> ABRUPT_FADE_MS
            else -> outroMs.coerceIn(MIN_FADE_MS, MAX_FADE_MS)
        }
        if (mode != AutoMixMode.AUTO) fadeMs = fadeMs.coerceAtLeast(MIN_CHOSEN_FADE_MS)
        val startMs = (endMs - fadeMs).coerceAtLeast(0)
        val holdOutgoing = outroMs != null && outroMs >= FADE_OUT_MS

        // Cutting the bass with the phone's equalizer is clearly audible, so only on request.
        return MixPlan(startMs, fadeMs, cueMs, mode == AutoMixMode.BASS_SWAP, holdOutgoing)
    }

    /** Volume of the two songs at [progress] (0..1): constant power, no dip in the middle. */
    fun gains(progress: Float, holdOutgoing: Boolean = false): Pair<Float, Float> {
        val p = progress.coerceIn(0f, 1f)
        // A held song stays up and is only let go over the last part.
        val outProgress = if (holdOutgoing) ((p - 0.7f) / 0.3f).coerceIn(0f, 1f) else p
        return Math.cos(outProgress * (Math.PI / 2)).toFloat() to
                Math.sin(p * (Math.PI / 2)).toFloat()
    }

    /**
     * How much of each song's bass is left at [progress]: the outgoing one keeps
     * it until the middle, then the incoming one takes it, so two kicks never
     * play at full strength together.
     */
    fun bassLevels(progress: Float): Pair<Float, Float> {
        val handover = ((progress - 0.4f) / 0.2f).coerceIn(0f, 1f)
        return (1f - handover) to handover
    }

    private fun silenceThreshold(window: LevelWindow) =
        (window.rms.maxOrNull() ?: 0f) * SILENCE_RATIO

    /** Where the music is over, leaving out silence and the last faint part of a fade out. */
    private fun musicEndMs(window: LevelWindow): Long? {
        val silence = silenceThreshold(window)
        val heard = window.rms.filter { it > silence }.sorted()
        if (heard.isEmpty()) return null
        val threshold = maxOf(silence, heard[heard.size * 3 / 4] * FADED_AWAY_RATIO)
        val last = window.rms.indexOfLast { it > threshold }
        return if (last < 0) null else window.startMs + (last + 1) * LevelWindow.FRAME_MS
    }

    private fun soundStartMs(window: LevelWindow): Long? {
        val threshold = silenceThreshold(window)
        val first = window.rms.indexOfFirst { it > threshold }
        return if (first < 0) null else window.startMs + first * LevelWindow.FRAME_MS
    }

    /** How long before [endMs] the song has already died down. */
    private fun outroLengthMs(window: LevelWindow, endMs: Long): Long {
        val end = ((endMs - window.startMs) / LevelWindow.FRAME_MS).toInt()
            .coerceIn(0, window.rms.size)
        if (end == 0) return 0
        val usual = window.rms.copyOfRange(0, end).also { it.sort() }[end * 3 / 4]
        // Averaged over a second, so the gaps between beats are not an outro.
        val span = (1_000L / LevelWindow.FRAME_MS).toInt()
        var loudEnd = end
        while (loudEnd > 0) {
            val from = (loudEnd - span).coerceAtLeast(0)
            var sum = 0f
            for (i in from until loudEnd) sum += window.rms[i]
            if (sum / (loudEnd - from) >= usual * OUTRO_RATIO) break
            loudEnd--
        }
        return (end - loudEnd) * LevelWindow.FRAME_MS
    }
}
