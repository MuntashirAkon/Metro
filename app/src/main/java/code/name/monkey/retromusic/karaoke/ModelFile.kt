package code.name.monkey.retromusic.karaoke

import android.content.Context
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * A model published with the Square project's releases: fetched once, checked
 * against its hash, and unpacked into the app's files.
 */
class ModelFile(private val name: String, private val size: Long, private val sha256: String) {

    fun fetch(
        context: Context,
        folder: String,
        parts: List<String>,
        checkCancelled: () -> Unit,
        onDownload: (Float) -> Unit,
    ): List<File> {
        val directory = File(context.filesDir, folder).apply { mkdirs() }
        val files = parts.map { File(directory, "$it.tflite") }
        val done = File(directory, "ready")
        if (!done.exists() || !files.all { it.exists() }) {
            val packed = File(directory, "download")
            try {
                download(packed, checkCancelled, onDownload)
                unpack(packed, files)
                done.createNewFile()
            } finally {
                packed.delete()
            }
        }
        return files
    }

    private fun download(into: File, checkCancelled: () -> Unit, onProgress: (Float) -> Unit) {
        val connection = URL(RELEASE + name).openConnection() as HttpURLConnection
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
                        onProgress(total.toFloat() / size)
                    }
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (hash != sha256) throw IOException("The downloaded model is damaged")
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

    private companion object {
        const val RELEASE = "https://github.com/Lelonio/Square/releases/download/stems-1/"
    }
}
