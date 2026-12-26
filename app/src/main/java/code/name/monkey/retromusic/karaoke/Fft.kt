// From Square (https://github.com/Lelonio/Square), GPL-3.0.
package code.name.monkey.retromusic.karaoke

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * A complex FFT of 2^k or 3 × 2^k points, in place, unnormalised both ways.
 *
 * MDX-Net was trained on a 6144-point STFT, which is no power of two: three
 * radix-2 transforms of the thirds, joined by one radix-3 step. Spleeter's
 * 4096 points are a plain radix-2 transform.
 */
internal class Fft(val size: Int) {
    private val triple = size % 3 == 0
    private val third = if (triple) size / 3 else size
    private val bits = Integer.numberOfTrailingZeros(third)
    private val cosTable = FloatArray(size) { cos(2.0 * PI * it / size).toFloat() }
    private val sinTable = FloatArray(size) { sin(2.0 * PI * it / size).toFloat() }
    private val subRe = Array(3) { FloatArray(third) }
    private val subIm = Array(3) { FloatArray(third) }
    private val reverse = IntArray(third) { Integer.reverse(it) ushr (32 - bits) }

    init {
        require(Integer.bitCount(third) == 1) { "size must be 2^k or 3 × 2^k" }
    }

    /** Forward when [inverse] is false (e^-i), else e^+i; no 1/N either way. */
    fun transform(re: FloatArray, im: FloatArray, inverse: Boolean) {
        val sign = if (inverse) 1f else -1f
        if (!triple) {
            val sr = subRe[0]
            val si = subIm[0]
            for (n in 0 until size) {
                sr[reverse[n]] = re[n]
                si[reverse[n]] = im[n]
            }
            radix2(sr, si, sign)
            System.arraycopy(sr, 0, re, 0, size)
            System.arraycopy(si, 0, im, 0, size)
            return
        }
        for (r in 0 until 3) {
            val sr = subRe[r]
            val si = subIm[r]
            for (n in 0 until third) {
                val at = reverse[n]
                sr[at] = re[3 * n + r]
                si[at] = im[3 * n + r]
            }
            radix2(sr, si, sign)
        }
        for (k in 0 until third) {
            for (q in 0 until 3) {
                val out = k + q * third
                var accRe = 0f
                var accIm = 0f
                for (r in 0 until 3) {
                    val t = (r * out) % size
                    val c = cosTable[t]
                    val s = sign * sinTable[t]
                    val a = subRe[r][k]
                    val b = subIm[r][k]
                    accRe += a * c - b * s
                    accIm += a * s + b * c
                }
                re[out] = accRe
                im[out] = accIm
            }
        }
    }

    /** Iterative radix-2 on data already in bit-reversed order. */
    private fun radix2(re: FloatArray, im: FloatArray, sign: Float) {
        var len = 2
        while (len <= third) {
            val step = size / len
            val half = len / 2
            var start = 0
            while (start < third) {
                for (j in 0 until half) {
                    val t = j * step
                    val c = cosTable[t]
                    val s = sign * sinTable[t]
                    val a = start + j
                    val b = a + half
                    val xr = re[b] * c - im[b] * s
                    val xi = re[b] * s + im[b] * c
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                }
                start += len
            }
            len *= 2
        }
    }
}
