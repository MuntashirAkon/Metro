package code.name.monkey.retromusic.karaoke

import android.content.Context
import org.tensorflow.lite.Interpreter
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Spleeter's two stems, converted to TensorFlow Lite by the Square project and
 * published with its releases. Fetched once, checked against its hash, and
 * kept in the app's files.
 */
class SpleeterModel private constructor(
    private val voice: Interpreter,
    private val band: Interpreter,
) : AutoCloseable {

    private val size = 2 * VocalRemover.BLOCK * VocalRemover.MODEL_BINS * 4
    private val input = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
    private val output = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())

    fun estimate(magnitude: FloatArray, voiceOut: FloatArray, bandOut: FloatArray) {
        input.clear()
        input.asFloatBuffer().put(magnitude)
        run(voice, voiceOut)
        run(band, bandOut)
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
        private const val URL_ =
            "https://github.com/Lelonio/Square/releases/download/stems-1/spleeter_2stems_128.bin"
        private const val SIZE = 39_339_964L
        private const val SHA256 = "170273945af2a6398717797e0ca900e95875ccf3ae0b874816e67038632eb0c3"
        private const val THREADS = 2

        /** Downloads the model if it is not here yet, and loads it. */
        fun open(context: Context, checkCancelled: () -> Unit, onDownload: (Float) -> Unit): SpleeterModel {
            val directory = File(context.filesDir, "karaoke-model").apply { mkdirs() }
            val voice = File(directory, "voice.tflite")
            val band = File(directory, "band.tflite")
            val done = File(directory, "ready")
            if (!done.exists() || !voice.exists() || !band.exists()) {
                val packed = File(directory, "download")
                try {
                    download(packed, checkCancelled, onDownload)
                    unpack(packed, listOf(voice, band))
                    done.createNewFile()
                } finally {
                    packed.delete()
                }
            }
            fun load(file: File) = Interpreter(file, Interpreter.Options().apply { setNumThreads(THREADS) })
            val first = load(voice)
            return try {
                SpleeterModel(first, load(band))
            } catch (e: Throwable) {
                first.close()
                throw e
            }
        }

        private fun download(into: File, checkCancelled: () -> Unit, onProgress: (Float) -> Unit) {
            val connection = URL(URL_).openConnection() as HttpURLConnection
            connection.connectTimeout = 20_000
            connection.readTimeout = 30_000
            try {
                if (connection.responseCode != 200) throw IOException("HTTP ${connection.responseCode}")
                val digest = MessageDigest.getInstance("SHA-256")
                connection.inputStream.use { input ->
                    into.outputStream().use { output ->
                        val buffer = ByteArray(1 shl 16)
                        var total = 0L
                        while (true) {
                            checkCancelled()
                            val read = input.read(buffer)
                            if (read < 0) break
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                            total += read
                            onProgress(total.toFloat() / SIZE)
                        }
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                if (hash != SHA256) throw IOException("The downloaded model is damaged")
            } finally {
                connection.disconnect()
            }
        }

        /** "SQSTEMS1", a count, each model's length (little-endian), then the models. */
        private fun unpack(packed: File, into: List<File>) {
            DataInputStream(packed.inputStream().buffered()).use { input ->
                val magic = ByteArray(8).also { input.readFully(it) }
                if (String(magic) != "SQSTEMS1") throw IOException("Unknown model file")
                if (Integer.reverseBytes(input.readInt()) != into.size) throw IOException("Unknown model file")
                val sizes = into.map { java.lang.Long.reverseBytes(input.readLong()) }
                into.zip(sizes).forEach { (file, length) ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(1 shl 16)
                        var left = length
                        while (left > 0) {
                            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                            if (read < 0) throw IOException("The model ends early")
                            output.write(buffer, 0, read)
                            left -= read
                        }
                    }
                }
            }
        }
    }
}
