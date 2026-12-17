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
)

object AutoMixPlanner {

    private const val MIN_FADE_MS = 4_000L
    private const val MAX_FADE_MS = 10_000L

    /** For two songs that follow each other on an album: no audible mix. */
    private const val GAPLESS_FADE_MS = 300L

    /** A song shorter than this would spend too much of itself being mixed. */
    private const val MIN_DURATION_MS = 45_000L

    /** Below this share of a song's loudest part is silence: about -40 dB. */
    private const val SILENCE_RATIO = 0.01f

    /** The outro is where the song stays under this share of its usual level. */
    private const val OUTRO_RATIO = 0.55f

    /** Bass counts as present when it is at least this share of the whole. */
    private const val BASS_RATIO = 0.3f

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
        val endMs = outgoing?.tail?.let(::soundEndMs)?.coerceAtMost(outgoingDurationMs)
            ?: outgoingDurationMs
        val cueMs = incoming?.head?.let(::soundStartMs) ?: 0L

        if (mode == AutoMixMode.AUTO && albumSequence) {
            return MixPlan((endMs - GAPLESS_FADE_MS).coerceAtLeast(0), GAPLESS_FADE_MS, cueMs, false)
        }

        val outroMs = outgoing?.tail?.let { outroLengthMs(it, endMs) } ?: 6_000L
        val fadeMs = outroMs.coerceIn(MIN_FADE_MS, MAX_FADE_MS)
        val startMs = (endMs - fadeMs).coerceAtLeast(0)

        val bassSwap = when (mode) {
            AutoMixMode.BASS_SWAP -> true
            AutoMixMode.AUTO ->
                outgoing != null && incoming != null &&
                    hasBass(outgoing.tail, startMs, endMs) &&
                    hasBass(incoming.head, cueMs, cueMs + fadeMs)
            else -> false
        }
        return MixPlan(startMs, fadeMs, cueMs, bassSwap)
    }

    /** Volume of the two songs at [progress] (0..1): constant power, no dip in the middle. */
    fun gains(progress: Float): Pair<Float, Float> {
        val angle = progress.coerceIn(0f, 1f) * (Math.PI / 2)
        return Math.cos(angle).toFloat() to Math.sin(angle).toFloat()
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

    private fun soundEndMs(window: LevelWindow): Long? {
        val threshold = silenceThreshold(window)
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

    private fun hasBass(window: LevelWindow, fromMs: Long, toMs: Long): Boolean {
        val from = ((fromMs - window.startMs) / LevelWindow.FRAME_MS).toInt().coerceIn(0, window.rms.size)
        val to = ((toMs - window.startMs) / LevelWindow.FRAME_MS).toInt().coerceIn(from, window.rms.size)
        var whole = 0f
        var bass = 0f
        for (i in from until to) {
            whole += window.rms[i]
            bass += window.bass[i]
        }
        return whole > 0f && bass / whole >= BASS_RATIO
    }
}
