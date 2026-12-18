package code.name.monkey.retromusic.karaoke

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.io.IOException
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit

/**
 * Separates the song while it plays, like Square does: a thread decodes ahead
 * and runs the (light) model, a few seconds in front of what is heard. Nothing
 * is kept on disk. [model] is closed with the source.
 *
 * While both levels are at full ([Karaoke.lowered] is false) nothing is
 * separated: the song is only decoded, which costs almost nothing. Lowering a
 * level starts the model from where the song is, the original playing until
 * the first separated sound is ready.
 */
class LiveSource(
    context: Context,
    uri: Uri,
    /** Loads the model; called on the worker thread, which is the one that runs it (a GPU rule). */
    private val opener: () -> Separator,
) : StemSource {

    /** Interleaved stereo, one entry per part, from the seek numbered [gen]. */
    private class Chunk(val gen: Int, val music: ShortArray, val voice: ShortArray)

    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val sourceRate: Int
    private val halve: Boolean
    override val rate: Int
    override val durationMs: Int

    /** The model, timed for a moment so the phone can be told whether it keeps up. */
    private var model: Separator? = null
    private var engine: Separator? = null
    private val app = context.applicationContext

    private val queue = LinkedBlockingQueue<Chunk>()
    private val queued = AtomicInteger()
    @Volatile private var gen = 0
    @Volatile private var released = false
    @Volatile private var endedGen = -1
    @Volatile private var pendingSeek = -1L
    /** Frames of the song the player has taken, counted from its start. */
    @Volatile private var playedFrames = 0L
    private val worker: Thread

    // Consumer side (the player's thread).
    private var current: Chunk? = null
    private var offset = 0

    // Worker side.
    private var myGen = 0
    private var separating = false
    private var remover: VocalRemover? = null
    /** The original is played for this many more frames, until the model has caught up. */
    private var bypassLeft = 0L
    private var bypassed = 0L
    private var sepPos = 0L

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
        if (chunk != null && chunk.gen != gen) {
            current = null
            chunk = null
        }
        if (chunk == null || offset >= chunk.music.size) {
            current = null
            var next = take(20)
            while (next != null && next.gen != gen) next = take(0)
            if (next == null) {
                return if (endedGen == gen && queue.isEmpty()) -1 else 0
            }
            current = next
            offset = 0
            chunk = next
        }
        val count = minOf(frames * 2, chunk.music.size - offset)
        System.arraycopy(chunk.music, offset, music, 0, count)
        System.arraycopy(chunk.voice, offset, voice, 0, count)
        offset += count
        playedFrames += count / 2
        return count / 2
    }

    private fun take(waitMs: Long): Chunk? {
        val chunk = (if (waitMs > 0) queue.poll(waitMs, TimeUnit.MILLISECONDS) else queue.poll()) ?: return null
        queued.addAndGet(-chunk.music.size / 2)
        return chunk
    }

    private fun drain() {
        while (take(0) != null) Unit
    }

    override fun seek(us: Long) {
        gen++
        current = null
        offset = 0
        playedFrames = us * rate / 1_000_000
        drain()
        pendingSeek = us
    }

    override fun release() {
        released = true
        worker.join(2000)
        runCatching { codec.stop() }
        codec.release()
        extractor.release()
    }

    private fun newRemover(g: Int) = VocalRemover(model!!) { rest, sung, frames ->
        // What the original already covered is not played twice.
        val covered = (bypassed - sepPos).coerceIn(0, frames.toLong()).toInt()
        sepPos += frames
        if (covered < frames) {
            bypassLeft = 0
            put(Chunk(g, toShorts(rest, covered, frames), toShorts(sung, covered, frames)))
        }
    }

    private fun toShorts(from: FloatArray, start: Int, end: Int) =
        ShortArray((end - start) * 2) { (from[start * 2 + it] * 32768f).toInt().coerceIn(-32768, 32767).toShort() }

    /** Waits for room (about 7 s ahead), unless the chunk is already out of date. */
    private fun put(chunk: Chunk) {
        // A level lowered while this waits: the model is wanted now, not after the wait.
        while (!released && chunk.gen == gen && pendingSeek < 0 && !(Karaoke.lowered() && !separating)) {
            if (queued.get() < rate * 7) {
                queue.add(chunk)
                queued.addAndGet(chunk.music.size / 2)
                return
            }
            Thread.sleep(20)
        }
    }

    private fun work() {
        try {
            val loaded = opener()
            engine = loaded
            model = TimedSeparator(loaded, rate) {
                android.widget.Toast.makeText(app, it, android.widget.Toast.LENGTH_LONG).show()
            }
            val info = MediaCodec.BufferInfo()
            var output = codec.outputFormat
            var carry = FloatArray(0)
            var skipUs = 0L
            var inputDone = false
            var finished = false
            var fullSince = 0L

            fun reposition(us: Long, warm: Boolean) {
                extractor.seekTo(maxOf(0, us - 100_000), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                codec.flush()
                inputDone = false
                finished = false
                skipUs = us
                carry = FloatArray(0)
                myGen = gen
                bypassed = 0
                sepPos = 0
                // The big model is slower to catch up, so the original plays longer.
                bypassLeft = if (separating && warm) rate * (if (engine is MdxModel) 8L else 4L) else 0L
                remover = if (separating) newRemover(myGen) else null
            }

            separating = Karaoke.lowered()
            remover = if (separating) newRemover(myGen) else null

            while (!released) {
                val request = pendingSeek
                if (request >= 0) {
                    pendingSeek = -1
                    reposition(request, false)
                    continue
                }
                // Separating costs a lot, so it only runs while a level is lowered.
                val now = System.currentTimeMillis()
                if (Karaoke.lowered()) fullSince = 0 else if (fullSince == 0L) fullSince = now
                val want = if (Karaoke.lowered()) true else if (now - fullSince > 1_500) false else separating
                if (want != separating) {
                    separating = want
                    gen++
                    drain()
                    reposition(playedFrames * 1_000_000 / rate, true)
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
                    val frames = stereo.size / 2
                    if (frames > 0) {
                        val live = remover
                        val original = if (live == null) frames else minOf(bypassLeft, frames.toLong()).toInt()
                        if (original > 0) {
                            put(Chunk(myGen, toShorts(stereo, 0, original), ShortArray(original * 2)))
                            bypassLeft -= original
                            bypassed += original
                        }
                        live?.push(stereo, frames)
                    }
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    if (pendingSeek < 0 && myGen == gen) {
                        remover?.finish()
                        if (myGen == gen && pendingSeek < 0) endedGen = myGen
                    }
                    finished = true
                }
            }
        } catch (e: InterruptedException) {
            // Released.
        } catch (e: Throwable) {
            Log.e("Karaoke", "live separation failed", e)
            val why = e.message ?: e.javaClass.simpleName
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(app, "Live karaoke failed: $why", android.widget.Toast.LENGTH_LONG).show()
            }
            // Ends the song instead of leaving it silent.
            endedGen = gen
        } finally {
            runCatching { model?.close() }
        }
    }
}
