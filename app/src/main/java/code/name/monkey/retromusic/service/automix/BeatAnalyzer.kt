package code.name.monkey.retromusic.service.automix

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Where the beats of one stretch of a song fall: [firstBeatMs] is one beat, the others are a whole
 * number of [periodMs] away from it (before or after).
 */
class BeatGrid(
    val firstBeatMs: Double,
    val periodMs: Double,
    /** How much the beats stand out of the rest of the sound; about 1 means "no clear beat". */
    val confidence: Float,
) {
    val bpm: Double get() = 60_000.0 / periodMs

    /** The first beat at or after [ms]. */
    fun beatAtOrAfter(ms: Double): Double =
        firstBeatMs + ceil((ms - firstBeatMs) / periodMs - 1e-6) * periodMs

    /** The beat closest to [ms]. */
    fun nearestBeat(ms: Double): Double =
        firstBeatMs + Math.rint((ms - firstBeatMs) / periodMs) * periodMs
}

/**
 * Finds the tempo and the beat positions from how the loudness of the kick (low band) and of the
 * snare/hats (high band) jumps. Plain Kotlin, no models: good on music with a steady beat, and it
 * says so ([BeatGrid.confidence]) when there is none, so the mix can fall back to a plain fade.
 */
object BeatAnalyzer {

    /** Time resolution of the onset curve. */
    const val HOP_MS = 5

    private const val MIN_BPM = 70.0
    private const val MAX_BPM = 170.0
    private const val LOG_GAIN = 60.0

    /**
     * @param lowSq sum of squares of the low band per [HOP_MS] frame
     * @param hiSq sum of squares of the high band per frame
     * @param counts samples per frame
     */
    fun analyze(startMs: Long, lowSq: DoubleArray, hiSq: DoubleArray, counts: IntArray): BeatGrid? {
        // The first and last frames are usually partial.
        val from = 2
        val to = counts.indexOfLast { it > 0 } - 1
        val n = to - from
        if (n < 800) return null // under 4 seconds

        // Power per frame, lightly smoothed: a bass note is longer than one frame.
        fun power(sq: DoubleArray): DoubleArray {
            val raw = DoubleArray(n) { if (counts[from + it] > 0) sq[from + it] / counts[from + it] else 0.0 }
            return DoubleArray(n) {
                val a = raw[maxOf(0, it - 1)]
                val b = raw[it]
                val c = raw[minOf(n - 1, it + 1)]
                (a + 2 * b + c) / 4
            }
        }

        val low = power(lowSq)
        val hi = power(hiSq)

        val onset = FloatArray(n)
        var prevLow = ln(1.0 + LOG_GAIN * sqrt(low[0]))
        var prevHi = ln(1.0 + LOG_GAIN * sqrt(hi[0]))
        for (i in 1 until n) {
            val l = ln(1.0 + LOG_GAIN * sqrt(low[i]))
            val h = ln(1.0 + LOG_GAIN * sqrt(hi[i]))
            onset[i] = (max(0.0, l - prevLow) + max(0.0, h - prevHi)).toFloat()
            prevLow = l
            prevHi = h
        }

        // Only the sharp rises count: take away the slow trend (half a second).
        val trend = movingAverage(onset, 100)
        for (i in 0 until n) onset[i] = max(0f, onset[i] - trend[i])

        val minLag = (60_000.0 / MAX_BPM / HOP_MS).toInt()
        val maxLag = (60_000.0 / MIN_BPM / HOP_MS).toInt()
        val acfSize = 4 * maxLag + 1
        if (n <= acfSize) return null

        // How well the curve repeats itself after each delay.
        val acf = DoubleArray(acfSize)
        for (lag in 1 until acfSize) {
            var sum = 0.0
            for (i in 0 until n - lag) sum += onset[i] * onset[i + lag]
            acf[lag] = sum / (n - lag)
        }

        // The beat period repeats at 2x and 4x too, which separates it from a half-speed guess.
        var bestLag = 0
        var bestScore = 0.0
        for (lag in minLag..maxLag) {
            val bpm = 60_000.0 / (lag * HOP_MS)
            val octaves = ln(bpm / 125.0) / ln(2.0)
            val prior = exp(-0.5 * (octaves / 0.7) * (octaves / 0.7))
            val score = (acf[lag] + 0.5 * acf[2 * lag] + 0.25 * acf[4 * lag]) * prior
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }
        if (bestLag == 0) return null

        // Fine search: the tempo within 3% and where the beats start, by how much onset the beats hit.
        val smooth = FloatArray(n) {
            (onset[maxOf(0, it - 1)] + 2 * onset[it] + onset[minOf(n - 1, it + 1)]) / 4f
        }
        var bestFit = -1.0
        var bestPeriod = bestLag.toDouble()
        var bestPhase = 0
        for (k in -40..40) {
            val period = bestLag * (1.0 + k * 0.0008)
            val phases = ceil(period).toInt()
            for (phase in 0 until phases) {
                var sum = 0.0
                var count = 0
                var pos = phase.toDouble()
                while (pos < n - 1) {
                    sum += smooth[pos.roundToInt()]
                    count++
                    pos += period
                }
                if (count == 0) continue
                val fit = sum / count
                if (fit > bestFit) {
                    bestFit = fit
                    bestPeriod = period
                    bestPhase = phase
                }
            }
        }

        var mean = 0.0
        for (v in smooth) mean += v
        mean /= n
        if (mean <= 1e-9) return null
        val confidence = (bestFit / mean).toFloat()

        // Frame index to song time. `from` frames were cut off the front.
        val firstBeat = startMs + (from + bestPhase) * HOP_MS.toDouble()
        return BeatGrid(firstBeat, bestPeriod * HOP_MS, confidence)
    }

    private fun movingAverage(values: FloatArray, window: Int): FloatArray {
        val prefix = DoubleArray(values.size + 1)
        for (i in values.indices) prefix[i + 1] = prefix[i] + values[i]
        val half = window / 2
        return FloatArray(values.size) {
            val a = maxOf(0, it - half)
            val b = minOf(values.size, it + half + 1)
            ((prefix[b] - prefix[a]) / (b - a)).toFloat()
        }
    }
}
