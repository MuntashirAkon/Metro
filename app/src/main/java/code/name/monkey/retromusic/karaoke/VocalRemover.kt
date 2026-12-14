/*
 * Vocal removal, by Spleeter (Deezer) or MDX-Net (KUIELab), both MIT, run over a whole song.
 *
 * The STFT layout and the FFT follow the separation code of Square
 * (https://github.com/Lelonio/Square, GPL-3.0).
 */
package code.name.monkey.retromusic.karaoke

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Takes interleaved stereo floats in with [push] and hands the same audio,
 * split into the music and the singing, to [emit], in order and at the same
 * length once [finish] has been called.
 */
class VocalRemover(
    private val model: Separator,
    private val emit: (music: FloatArray, vocals: FloatArray, frames: Int) -> Unit,
) {
    private val nFft = model.nFft
    private val half = nFft / 2
    private val core = model.core
    private val context = model.context
    private val block = model.block
    /** Frames centred before the song that still reach into it. */
    private val lead = nFft / (2 * HOP) - 1
    /** 1/N of the inverse transform, over Hann² summed at this hop (3N/8 a hop). */
    private val normalise = 1f / (nFft * (0.375f * nFft / HOP))

    private val fft = Fft(nFft)
    private val window = FloatArray(nFft) { (0.5 - 0.5 * cos(2.0 * PI * it / nFft)).toFloat() }
    private val re = FloatArray(nFft)
    private val im = FloatArray(nFft)

    /** The music, from absolute frame [mixBase]. */
    private var mix = FloatArray(1 shl 19)
    private var mixBase = 0L
    private var received = 0L

    /** The voice, overlap-added, from absolute frame [emitted]. */
    private var voice = FloatArray((core * HOP + 2 * nFft) * 2)
    private var emitted = 0L
    private var blocks = 0

    private val spectra = Array(block) { FloatArray(4 * BINS) }

    fun push(samples: FloatArray, frames: Int) {
        var done = 0
        while (done < frames) {
            val take = minOf(frames - done, HOP * 8)
            append(samples, done, take)
            done += take
            // Frames the next block has to have heard before it can run.
            while (received >= ((blocks + 1L) * core + context - 1) * HOP + half) runBlock()
        }
    }

    fun finish() {
        while (emitted < received) runBlock()
    }

    private fun append(samples: FloatArray, from: Int, frames: Int) {
        var used = ((received - mixBase) * 2).toInt()
        if (used + frames * 2 > mix.size) {
            // Drop what neither the next block nor the output still reads.
            val nextStart = (blocks.toLong() * core - context) * HOP - half
            val keep = maxOf(mixBase, minOf(emitted, nextStart))
            val drop = ((keep - mixBase) * 2).toInt()
            System.arraycopy(mix, drop, mix, 0, used - drop)
            mixBase = keep
            used -= drop
            if (used + frames * 2 > mix.size) mix = mix.copyOf((used + frames * 2) * 2)
        }
        System.arraycopy(samples, from * 2, mix, used, frames * 2)
        received += frames
    }

    private fun runBlock() {
        val first = blocks * core - context
        for (t in 0 until block) {
            val j = first + t
            if (j < -lead) spectra[t].fill(0f) else analyse(j, spectra[t])
        }
        model.separate(spectra)
        // The first block also owns the frames that start before the song does.
        val from = if (blocks == 0) context - lead else context
        for (t in from until context + core) synthesise(first + t, spectra[t])
        blocks++
        flush(minOf(received, blocks.toLong() * core * HOP - half))
    }

    /** Frame [j]: both channels through one transform, left real, right imaginary. */
    private fun analyse(j: Int, out: FloatArray) {
        val start = j.toLong() * HOP - half
        for (n in 0 until nFft) {
            val at = start + n
            if (at >= 0 && at < received) {
                val i = ((at - mixBase) * 2).toInt()
                re[n] = mix[i] * window[n]
                im[n] = mix[i + 1] * window[n]
            } else {
                re[n] = 0f
                im[n] = 0f
            }
        }
        fft.transform(re, im, inverse = false)
        for (k in 0 until BINS) {
            val m = (nFft - k) % nFft
            val zr = re[k]
            val zi = im[k]
            val cr = re[m]
            val ci = -im[m]
            out[k] = (zr + cr) * 0.5f
            out[BINS + k] = (zi + ci) * 0.5f
            out[2 * BINS + k] = (zi - ci) * 0.5f
            out[3 * BINS + k] = -(zr - cr) * 0.5f
        }
    }

    private fun synthesise(j: Int, spectrum: FloatArray) {
        re.fill(0f)
        im.fill(0f)
        for (k in 0 until BINS) {
            val lr = spectrum[k]
            val li = spectrum[BINS + k]
            val rr = spectrum[2 * BINS + k]
            val ri = spectrum[3 * BINS + k]
            re[k] = lr - ri
            im[k] = li + rr
            if (k > 0) {
                re[nFft - k] = lr + ri
                im[nFft - k] = -li + rr
            }
        }
        fft.transform(re, im, inverse = true)
        val start = j.toLong() * HOP - half
        for (n in 0 until nFft) {
            val at = start + n - emitted
            if (at < 0) continue
            val i = (at * 2).toInt()
            voice[i] += re[n] * window[n] * normalise
            voice[i + 1] += im[n] * window[n] * normalise
        }
    }

    /** Hands out the music minus the voice, and the voice, up to absolute frame [until]. */
    private fun flush(until: Long) {
        val frames = (until - emitted).toInt()
        if (frames <= 0) return
        val at = ((emitted - mixBase) * 2).toInt()
        val out = FloatArray(frames * 2) { mix[at + it] - voice[it] }
        val sung = voice.copyOf(frames * 2)
        System.arraycopy(voice, frames * 2, voice, 0, voice.size - frames * 2)
        voice.fill(0f, voice.size - frames * 2, voice.size)
        emitted = until
        emit(out, sung, frames)
    }

    companion object {
        const val HOP = 1024
        /** Frequency bins per channel that a [Separator] is handed. */
        const val BINS = 2048
    }
}
