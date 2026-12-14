package code.name.monkey.retromusic.karaoke

import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Spleeter's two stems, converted to TensorFlow Lite by the Square project.
 * It estimates the magnitudes of the voice and of the band up to 11 kHz; the
 * voice is the mix under the soft mask the two make.
 */
class SpleeterModel private constructor(
    private val voice: Interpreter,
    private val band: Interpreter,
) : Separator {

    override val nFft = 4096
    override val core = 96
    override val context = 16

    private val size = 2 * block * MODEL_BINS
    private val magnitude = FloatArray(size)
    private val voiceEstimate = FloatArray(size)
    private val bandEstimate = FloatArray(size)
    private val input = ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder())
    private val output = ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder())

    override fun separate(spectra: Array<FloatArray>) {
        for (t in 0 until block) {
            val spectrum = spectra[t]
            for (c in 0 until 2) {
                val to = (c * block + t) * MODEL_BINS
                for (f in 0 until MODEL_BINS) {
                    val a = spectrum[2 * c * BINS + f]
                    val b = spectrum[(2 * c + 1) * BINS + f]
                    magnitude[to + f] = sqrt(a * a + b * b)
                }
            }
        }
        input.clear()
        input.asFloatBuffer().put(magnitude)
        run(voice, voiceEstimate)
        run(band, bandEstimate)
        for (t in 0 until block) mask(spectra[t], t)
    }

    private fun mask(spectrum: FloatArray, t: Int) {
        for (c in 0 until 2) {
            val from = (c * block + t) * MODEL_BINS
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

    private fun run(model: Interpreter, into: FloatArray) {
        input.rewind()
        output.clear()
        model.run(input, output)
        output.rewind()
        output.asFloatBuffer().get(into)
    }

    override fun close() {
        voice.close()
        band.close()
    }

    companion object {
        private const val BINS = VocalRemover.BINS
        private const val MODEL_BINS = 1024
        private const val TOP_BINS = 128
        private const val EPSILON = 1e-10f
        private const val THREADS = 2

        fun load(files: List<File>): SpleeterModel {
            fun load(file: File) = Interpreter(file, Interpreter.Options().apply { setNumThreads(THREADS) })
            val first = load(files[0])
            return try {
                SpleeterModel(first, load(files[1]))
            } catch (e: Throwable) {
                first.close()
                throw e
            }
        }
    }
}
