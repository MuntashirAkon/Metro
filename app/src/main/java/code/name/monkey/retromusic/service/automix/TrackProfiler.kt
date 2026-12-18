package code.name.monkey.retromusic.service.automix

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.util.Log
import android.util.LruCache
import androidx.core.net.toUri
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Measures the loudness of the first and last part of a song, which is all a
 * transition ever touches. Works on one background thread and keeps the results.
 */
object TrackProfiler {

    private const val TAG = "AutoMix"
    private const val HEAD_US = 20_000_000L
    private const val TAIL_US = 30_000_000L
    private const val BASS_CUTOFF_HZ = 150.0
    private const val TIMEOUT_US = 10_000L

    private val cache = LruCache<String, TrackProfile>(60)
    private val pending: MutableSet<String> = Collections.synchronizedSet(HashSet())

    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "automix-analysis")
    }

    /** The profile if it has been worked out already. Never blocks. */
    fun get(path: String): TrackProfile? = cache.get(path)

    fun request(context: Context, path: String) {
        if (cache.get(path) != null || !pending.add(path)) return
        val app = context.applicationContext
        worker.execute {
            try {
                analyze(app, path)?.let { cache.put(path, it) }
            } catch (e: Exception) {
                // The transition falls back to a plain fade.
                Log.w(TAG, "Could not analyze $path", e)
            } finally {
                pending.remove(path)
            }
        }
    }

    private fun analyze(context: Context, path: String): TrackProfile? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            if (path.startsWith("content://")) {
                extractor.setDataSource(context, path.toUri(), null)
            } else {
                extractor.setDataSource(path)
            }
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            val format = extractor.getTrackFormat(track)
            if (!format.containsKey(MediaFormat.KEY_DURATION)) return null
            val durationUs = format.getLong(MediaFormat.KEY_DURATION)
            extractor.selectTrack(track)

            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()

            val head = decode(extractor, codec, format, 0, min(HEAD_US, durationUs)) ?: return null
            codec.flush()
            val tail = decode(extractor, codec, format, (durationUs - TAIL_US).coerceAtLeast(0), durationUs)
                ?: return null
            return TrackProfile(durationUs / 1000, head, tail)
        } finally {
            try {
                codec?.release()
            } finally {
                extractor.release()
            }
        }
    }

    private fun decode(
        extractor: MediaExtractor,
        codec: MediaCodec,
        inputFormat: MediaFormat,
        fromUs: Long,
        toUs: Long,
    ): LevelWindow? {
        extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

        val frames = ((toUs - fromUs) / 1000 / LevelWindow.FRAME_MS).toInt() + 1
        val squares = DoubleArray(frames)
        val bassSquares = DoubleArray(frames)
        val counts = IntArray(frames)

        var rate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var isFloat = false
        var low = 0.0

        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var idle = 0
        while (true) {
            if (!inputDone) {
                val index = codec.dequeueInputBuffer(TIMEOUT_US)
                if (index >= 0) {
                    val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
                    val time = extractor.sampleTime
                    if (size < 0 || time > toUs) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(index, 0, size, time, 0)
                        extractor.advance()
                    }
                }
            }

            val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val output = codec.outputFormat
                rate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                isFloat = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                    output.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                    output.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            } else if (index >= 0) {
                idle = 0
                val buffer = codec.getOutputBuffer(index)!!
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                buffer.order(ByteOrder.nativeOrder())
                val floats = if (isFloat) buffer.asFloatBuffer() else null
                val shorts = if (isFloat) null else buffer.asShortBuffer()
                val samples = (floats?.remaining() ?: shorts!!.remaining()) / channels
                // One-pole low-pass, enough to tell how much kick and bass there is.
                val alpha = 1.0 - exp(-2.0 * Math.PI * BASS_CUTOFF_HZ / rate)
                for (i in 0 until samples) {
                    var mono = 0.0
                    for (c in 0 until channels) {
                        mono += floats?.get() ?: (shorts!!.get() / 32768f)
                    }
                    mono /= channels
                    low += alpha * (mono - low)
                    val timeUs = info.presentationTimeUs + i * 1_000_000L / rate
                    if (timeUs < fromUs || timeUs >= toUs) continue
                    val frame = ((timeUs - fromUs) / 1000 / LevelWindow.FRAME_MS).toInt()
                    squares[frame] += mono * mono
                    bassSquares[frame] += low * low
                    counts[frame]++
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            } else if (inputDone && ++idle > 200) {
                break
            }
        }

        val used = counts.indexOfLast { it > 0 } + 1
        if (used == 0) return null
        fun level(sums: DoubleArray) = FloatArray(used) {
            if (counts[it] == 0) 0f else sqrt(sums[it] / counts[it]).toFloat()
        }
        return LevelWindow(fromUs / 1000, level(squares), level(bassSquares))
    }
}
