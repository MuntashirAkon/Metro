/*
 * Vocal removal by Spleeter (Deezer, MIT), run over a whole song.
 *
 * The STFT layout and the soft mask follow the separation code of Square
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
 *
 * [estimate] is the model: magnitudes laid out channel, frame, bin
 * (2 x [BLOCK] x [MODEL_BINS]) in, the voice's and the band's estimates out,
 * laid out the same.
 */
class VocalRemover(
    private val estimate: (magnitude: FloatArray, voice: FloatArray, band: FloatArray) -> Unit,
    private val emit: (music: FloatArray, vocals: FloatArray, frames: Int) -> Unit,
) {
    private val fft = Fft(N_FFT)
    private val window = FloatArray(N_FFT) { (0.5 - 0.5 * cos(2.0 * PI * it / N_FFT)).toFloat() }
    private val re = FloatArray(N_FFT)
    private val im = FloatArray(N_FFT)

    /** The music, from absolute frame [mixBase]. */
    private var mix = FloatArray(1 shl 19)
    private var mixBase = 0L
    private var received = 0L

    /** The voice, overlap-added, from absolute frame [emitted]. */
    private var voice = FloatArray((CORE * HOP + 2 * N_FFT) * 2)
    private var emitted = 0L
    private var blocks = 0

    private val spectra = Array(BLOCK) { FloatArray(4 * BINS) }
    private val magnitude = FloatArray(2 * BLOCK * MODEL_BINS)
    private val voiceEstimate = FloatArray(magnitude.size)
    private val bandEstimate = FloatArray(magnitude.size)

    fun push(samples: FloatArray, frames: Int) {
        var done = 0
        while (done < frames) {
            val take = minOf(frames - done, HOP * 8)
            append(samples, done, take)
            done += take
            // Frames the next block has to have heard before it can run.
            while (received >= ((blocks + 1L) * CORE + CONTEXT - 1) * HOP + HALF) runBlock()
        }
    }

    fun finish() {
        while (emitted < received) runBlock()
    }

    private fun append(samples: FloatArray, from: Int, frames: Int) {
        var used = ((received - mixBase) * 2).toInt()
        if (used + frames * 2 > mix.size) {
            // Drop what neither the next block nor the output still reads.
            val nextStart = (blocks.toLong() * CORE - CONTEXT) * HOP - HALF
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
        val first = blocks * CORE - CONTEXT
        for (t in 0 until BLOCK) {
            val spectrum = spectra[t]
            val j = first + t
            if (j < -1) spectrum.fill(0f) else analyse(j, spectrum)
            for (c in 0 until 2) {
                val to = (c * BLOCK + t) * MODEL_BINS
                for (f in 0 until MODEL_BINS) {
                    val a = spectrum[2 * c * BINS + f]
                    val b = spectrum[(2 * c + 1) * BINS + f]
                    magnitude[to + f] = sqrt(a * a + b * b)
                }
            }
        }
        estimate(magnitude, voiceEstimate, bandEstimate)
        // The first block also owns the frame that starts before the song does.
        val from = if (blocks == 0) CONTEXT - 1 else CONTEXT
        for (t in from until CONTEXT + CORE) {
            mask(t)
            synthesise(first + t, spectra[t])
        }
        blocks++
        flush(minOf(received, blocks.toLong() * CORE * HOP - HALF))
    }

    /** Frame [j]: both channels through one transform, left real, right imaginary. */
    private fun analyse(j: Int, out: FloatArray) {
        val start = j.toLong() * HOP - HALF
        for (n in 0 until N_FFT) {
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
            val m = (N_FFT - k) % N_FFT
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

    /** Leaves only the voice in frame [t] of the block. */
    private fun mask(t: Int) {
        val spectrum = spectra[t]
        for (c in 0 until 2) {
            val from = (c * BLOCK + t) * MODEL_BINS
            val real = 2 * c * BINS
            val imaginary = real + BINS
            var top = 0f
            for (f in 0 until MODEL_BINS) {
                val v = voiceEstimate[from + f] * voiceEstimate[from + f]
                val b = bandEstimate[from + f] * bandEstimate[from + f]
                val mask = (v + EPSILON / 2) / (v + b + EPSILON)
                if (f >= MODEL_BINS - TOP_BINS) top += mask
                spectrum[real + f] *= mask
                spectrum[imaginary + f] *= mask
            }
            // The model stops at 11 kHz; its highest bins' mask carries on up.
            top /= TOP_BINS
            for (f in MODEL_BINS until BINS) {
                spectrum[real + f] *= top
                spectrum[imaginary + f] *= top
            }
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
                re[N_FFT - k] = lr + ri
                im[N_FFT - k] = -li + rr
            }
        }
        fft.transform(re, im, inverse = true)
        val start = j.toLong() * HOP - HALF
        for (n in 0 until N_FFT) {
            val at = start + n - emitted
            if (at < 0) continue
            val i = (at * 2).toInt()
            voice[i] += re[n] * window[n] * NORMALISE
            voice[i + 1] += im[n] * window[n] * NORMALISE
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

    /** Radix-2 complex FFT; the inverse is left unscaled. */
    private class Fft(private val size: Int) {
        private val cosines = FloatArray(size / 2) { cos(2.0 * PI * it / size).toFloat() }
        private val sines = FloatArray(size / 2) { sin(2.0 * PI * it / size).toFloat() }

        fun transform(re: FloatArray, im: FloatArray, inverse: Boolean) {
            var j = 0
            for (i in 1 until size) {
                var bit = size shr 1
                while (j and bit != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
                if (i < j) {
                    re[i] = re[j].also { re[j] = re[i] }
                    im[i] = im[j].also { im[j] = im[i] }
                }
            }
            var length = 2
            while (length <= size) {
                val step = size / length
                for (start in 0 until size step length) {
                    for (k in 0 until length / 2) {
                        val wr = cosines[k * step]
                        val wi = if (inverse) sines[k * step] else -sines[k * step]
                        val a = start + k
                        val b = a + length / 2
                        val xr = re[b] * wr - im[b] * wi
                        val xi = re[b] * wi + im[b] * wr
                        re[b] = re[a] - xr
                        im[b] = im[a] - xi
                        re[a] += xr
                        im[a] += xi
                    }
                }
                length = length shl 1
            }
        }
    }

    companion object {
        const val BLOCK = 128
        const val MODEL_BINS = 1024
        private const val N_FFT = 4096
        private const val HOP = 1024
        private const val HALF = N_FFT / 2
        private const val BINS = 2048
        private const val CORE = 96
        private const val CONTEXT = 16
        private const val TOP_BINS = 128
        private const val EPSILON = 1e-10f
        /** 1/N of the inverse transform, over Hann² summed at this hop (1.5). */
        private const val NORMALISE = 1f / (N_FFT * 1.5f)
    }
}
