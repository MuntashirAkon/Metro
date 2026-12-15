package code.name.monkey.retromusic.karaoke

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.io.IOException
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Separates the song while it plays, like Square does: a thread decodes ahead
 * and runs the (light) model, a few seconds in front of what is heard. Nothing
 * is kept on disk. [model] is closed with the source.
 */
class LiveSource(
    context: Context,
    uri: Uri,
    private val model: Separator,
) : StemSource {

    /** Interleaved stereo, one entry per part, from the seek numbered [gen]. */
    private class Chunk(val gen: Int, val music: ShortArray, val voice: ShortArray)

    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val sourceRate: Int
    private val halve: Boolean
    override val rate: Int
    override val durationMs: Int

    private val queue = ArrayBlockingQueue<Chunk>(3)
    @Volatile private var gen = 0
    @Volatile private var released = false
    @Volatile private var endedGen = -1
    @Volatile private var pendingSeek = -1L
    private val worker: Thread

    // Consumer side (the player's thread).
    private var current: Chunk? = null
    private var offset = 0

    init {
        extractor.setDataSource(context, uri, null)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: throw IOException("No audio in this file")
        val format = extractor.getTrackFormat(track)
        extractor.selectTrack(track)
        sourceRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        halve = sourceRate > 48_000
        rate = if (halve) sourceRate / 2 else sourceRate
        durationMs =
            if (format.containsKey(MediaFormat.KEY_DURATION)) (format.getLong(MediaFormat.KEY_DURATION) / 1000).toInt()
            else -1
        codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        worker = Thread({ work() }, "karaoke-live").apply {
            priority = Thread.NORM_PRIORITY - 1
            start()
        }
    }

    override fun read(music: ShortArray, voice: ShortArray, frames: Int): Int {
        var chunk = current
        if (chunk == null || offset >= chunk.music.size) {
            current = null
            var next: Chunk? = queue.poll(20, TimeUnit.MILLISECONDS)
            while (next != null && next.gen != gen) next = queue.poll()
            if (next == null) {
                return if (endedGen == gen && queue.isEmpty()) -1 else 0
            }
            current = next
            offset = 0
            chunk = next
        }
        val take = minOf(frames * 2, chunk.music.size - offset)
        System.arraycopy(chunk.music, offset, music, 0, take)
        System.arraycopy(chunk.voice, offset, voice, 0, take)
        offset += take
        return take / 2
    }

    override fun seek(us: Long) {
        gen++
        current = null
        offset = 0
        queue.clear()
        pendingSeek = us
    }

    override fun release() {
        released = true
        worker.join(2000)
        runCatching { codec.stop() }
        codec.release()
        extractor.release()
        runCatching { model.close() }
    }

    private fun newRemover(g: Int) = VocalRemover(model) { rest, sung, frames ->
        put(Chunk(g, toShorts(rest, frames), toShorts(sung, frames)))
    }

    private fun toShorts(from: FloatArray, frames: Int) =
        ShortArray(frames * 2) { (from[it] * 32768f).toInt().coerceIn(-32768, 32767).toShort() }

    /** Waits for room, unless the chunk is already out of date. */
    private fun put(chunk: Chunk) {
        while (!released && chunk.gen == gen && pendingSeek < 0) {
            if (queue.offer(chunk, 50, TimeUnit.MILLISECONDS)) return
        }
    }

    private fun work() {
        try {
            val info = MediaCodec.BufferInfo()
            var remover = newRemover(gen)
            var output = codec.outputFormat
            var carry = FloatArray(0)
            var skipUs = 0L
            var inputDone = false
            var finished = false
            while (!released) {
                val request = pendingSeek
                if (request >= 0) {
                    pendingSeek = -1
                    extractor.seekTo(maxOf(0, request - 100_000), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    codec.flush()
                    inputDone = false
                    finished = false
                    skipUs = request
                    carry = FloatArray(0)
                    remover = newRemover(gen)
                    continue
                }
                if (finished) {
                    Thread.sleep(20)
                    continue
                }
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(5_000)
                    if (index >= 0) {
                        val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val index = codec.dequeueOutputBuffer(info, 5_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    output = codec.outputFormat
                    continue
                }
                if (index < 0) continue
                if (info.size > 0) {
                    val channels = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val buffer = codec.getOutputBuffer(index)!!
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    var stereo = KaraokeRenderer.toStereo(buffer.slice().order(ByteOrder.nativeOrder()), output, channels)
                    // After a seek the decoder starts a little early: drop up to the target.
                    val early = ((skipUs - info.presentationTimeUs) * sourceRate / 1_000_000)
                        .coerceIn(0, (stereo.size / 2).toLong()).toInt()
                    if (early > 0) stereo = stereo.copyOfRange(early * 2, stereo.size)
                    if (halve) {
                        val all = carry + stereo
                        val pairs = all.size / 4
                        stereo = FloatArray(pairs * 2) { (all[it / 2 * 4 + it % 2] + all[it / 2 * 4 + 2 + it % 2]) / 2 }
                        carry = all.copyOfRange(pairs * 4, all.size)
                    }
                    if (stereo.isNotEmpty()) remover.push(stereo, stereo.size / 2)
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    val g = gen
                    if (pendingSeek < 0) {
                        remover.finish()
                        if (g == gen && pendingSeek < 0) endedGen = g
                    }
                    finished = true
                }
            }
        } catch (e: InterruptedException) {
            // Released.
        } catch (e: Throwable) {
            Log.e("Karaoke", "live separation failed", e)
            // Ends the song instead of leaving it silent.
            endedGen = gen
        }
    }
}
