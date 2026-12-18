package code.name.monkey.retromusic.karaoke

import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

/**
 * KUIELab's MDX-Net vocals model, in the six pieces the Square project cut it
 * into. Runs on the GPU when it gives the same answer as the processor,
 * otherwise on the processor, which is several times slower.
 */
class MdxModel private constructor(private val engine: Engine, val usesGpu: Boolean) : Separator {

    override val nFft = 6144
    override val core = 88
    override val context = 4

    private val packed = FloatArray(SIZE)
    private val result = FloatArray(SIZE)

    override fun separate(spectra: Array<FloatArray>) {
        // The model's layout: bin, then frame, then the four parts.
        for (t in 0 until BLOCK) {
            for (c in 0 until 4) {
                for (f in 0 until BINS) packed[(f * BLOCK + t) * 4 + c] = spectra[t][c * BINS + f]
            }
        }
        engine.run(packed, result)
        for (t in 0 until BLOCK) {
            for (c in 0 until 4) {
                for (f in 0 until BINS) spectra[t][c * BINS + f] = result[(f * BLOCK + t) * 4 + c]
            }
        }
    }

    override fun close() = engine.close()

    /** The pieces and the buffers that carry one's output to the next. */
    private class Engine(files: List<File>, gpu: Boolean) : AutoCloseable {
        private val delegates = ArrayList<GpuDelegate>()
        private val pieces = ArrayList<Interpreter>()
        private val buffers = HashMap<String, ByteBuffer>()

        init {
            try {
                files.forEach { file ->
                    val options = Interpreter.Options()
                    if (gpu) options.addDelegate(GpuDelegate().also { delegates.add(it) })
                    else options.setNumThreads(THREADS)
                    pieces.add(Interpreter(file, options))
                }
            } catch (e: Throwable) {
                close()
                throw e
            }
        }

        private fun buffer(name: String, floats: Int) = buffers.getOrPut(name) {
            ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder())
        }

        private fun floats(name: String): FloatBuffer = buffers.getValue(name).run {
            rewind()
            asFloatBuffer()
        }

        fun run(input: FloatArray, output: FloatArray) {
            buffer("input", SIZE)
            floats("input").put(input)
            pieces.forEachIndexed { i, piece ->
                val (takes, gives) = PLAN[i]
                val inputs = Array<Any>(takes.size) { buffers.getValue(takes[it]).apply { rewind() } }
                val outputs = HashMap<Int, Any>()
                gives.forEachIndexed { index, name ->
                    val elements = piece.getOutputTensor(index).numElements()
                    outputs[index] = buffer(name, elements).apply { rewind() }
                }
                piece.runForMultipleInputsOutputs(inputs, outputs)
                // A breath between pieces, so the screen can draw its frames.
                if (delegates.isNotEmpty()) Thread.sleep(PAUSE_MS)
            }
            floats("output").get(output)
        }

        override fun close() {
            pieces.forEach { it.close() }
            delegates.forEach { it.close() }
        }
    }

    companion object {
        private const val TAG = "Karaoke"

        /** Why the GPU was or was not used, for the speed note live karaoke shows. */
        @Volatile var gpuNote = ""
        private const val BINS = VocalRemover.BINS
        private const val BLOCK = 96
        private const val SIZE = 4 * BINS * BLOCK
        private const val THREADS = 4
        private const val PAUSE_MS = 8L

        /** What each piece takes and gives, in its tensors' order. */
        private val PLAN = listOf(
            listOf("input") to listOf("455", "459"),
            listOf("459", "455") to listOf("464", "476"),
            listOf("476") to listOf("485", "506", "527", "548", "557"),
            listOf("557", "548", "527", "506", "485") to listOf("642"),
            listOf("642", "464") to listOf("664"),
            listOf("664") to listOf("output"),
        )

        /** Must be called on the thread that will run the model (a GPU rule). */
        fun load(files: List<File>): MdxModel {
            val gpu = tryGpu(files)
            return MdxModel(gpu ?: Engine(files, gpu = false), gpu != null)
        }

        /** The GPU, only if it agrees with the processor on a test block. */
        private fun tryGpu(files: List<File>): Engine? {
            var engine: Engine? = null
            return try {
                val probe = FloatArray(SIZE) { ((it * 7919) % 1000) / 500f - 1f }
                val expected = FloatArray(SIZE)
                Engine(files, gpu = false).use { it.run(probe, expected) }
                val got = FloatArray(SIZE)
                engine = Engine(files, gpu = true)
                engine.run(probe, got)
                var error = 0.0
                var energy = 0.0
                for (i in 0 until SIZE) {
                    val d = (expected[i] - got[i]).toDouble()
                    error += d * d
                    energy += expected[i].toDouble() * expected[i]
                }
                // The root-mean-square difference over the root-mean-square of the answer: one
                // odd value from the GPU's half precision does not throw the GPU out.
                val relative = Math.sqrt(error / energy)
                Log.i(TAG, "GPU differs by $relative (rms)")
                gpuNote = String.format(java.util.Locale.US, "GPU differs by %.1f%%", relative * 100)
                // Written so that NaN fails too.
                if (relative <= 0.05) engine else null.also { engine.close() }
            } catch (e: Throwable) {
                Log.w(TAG, "no GPU for karaoke", e)
                gpuNote = "GPU failed: " + (e.message ?: e.javaClass.simpleName).take(70)
                engine?.close()
                null
            }
        }
    }
}
