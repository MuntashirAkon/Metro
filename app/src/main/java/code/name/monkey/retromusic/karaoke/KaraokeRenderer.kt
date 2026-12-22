package code.name.monkey.retromusic.karaoke

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.io.IOException
import java.nio.ByteOrder

/** Decodes a song and writes its music and its singing as two AAC files. */
class KaraokeRenderer(
    private val context: Context,
    private val model: Separator,
    private val checkCancelled: () -> Unit,
    private val onProgress: (Float) -> Unit,
) {

    fun render(source: Uri, music: File, vocals: File) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var musicWriter: AacWriter? = null
        var vocalWriter: AacWriter? = null
        try {
            extractor.setDataSource(context, source, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("No audio in this file")
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            val durationUs =
                if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L

            val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()

            var remover: VocalRemover? = null
            var output = codec.outputFormat
            var halve = false
            var carry = FloatArray(0)

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            while (true) {
                checkCancelled()
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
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
                val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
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
                    var stereo = toStereo(buffer.slice().order(ByteOrder.nativeOrder()), output, channels)

                    if (remover == null) {
                        var rate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        halve = rate > 48_000
                        if (halve) rate /= 2
                        val first = AacWriter(music, rate).also { musicWriter = it }
                        val second = AacWriter(vocals, rate).also { vocalWriter = it }
                        remover = VocalRemover(model) { rest, sung, frames ->
                            first.write(rest, frames)
                            second.write(sung, frames)
                        }
                    }
                    if (halve) {
                        // Hi-res files: AAC and the model both want 48 kHz at most.
                        val all = carry + stereo
                        val pairs = all.size / 4
                        stereo = FloatArray(pairs * 2) { (all[it / 2 * 4 + it % 2] + all[it / 2 * 4 + 2 + it % 2]) / 2 }
                        carry = all.copyOfRange(pairs * 4, all.size)
                    }
                    remover!!.push(stereo, stereo.size / 2)
                    if (durationUs > 0) {
                        onProgress((info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                    }
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            (remover ?: throw IOException("Nothing could be decoded")).finish()
            musicWriter!!.finish()
            vocalWriter!!.finish()
        } finally {
            runCatching { decoder?.stop() }
            decoder?.release()
            musicWriter?.release()
            vocalWriter?.release()
            extractor.release()
        }
    }

    /** Stereo floats into an .m4a. */
    private class AacWriter(target: File, private val rate: Int) {
        private val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        private val muxer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private val info = MediaCodec.BufferInfo()
        private var track = -1
        private var written = 0L
        /** The encoder delays the sound by this much; dropped here so lyrics stay in time. */
        private var skip = 2048

        init {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 16)
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
        }

        fun write(samples: FloatArray, frames: Int) {
            var done = minOf(skip, frames)
            skip -= done
            while (done < frames) {
                val index = encoder.dequeueInputBuffer(TIMEOUT_US)
                if (index >= 0) {
                    val buffer = encoder.getInputBuffer(index)!!
                    buffer.clear()
                    val pcm = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val take = minOf(frames - done, pcm.remaining() / 2)
                    for (i in done * 2 until (done + take) * 2) {
                        pcm.put((samples[i] * 32768f).coerceIn(-32768f, 32767f).toInt().toShort())
                    }
                    encoder.queueInputBuffer(index, 0, take * 4, written * 1_000_000 / rate, 0)
                    written += take
                    done += take
                }
                drain(false)
            }
        }

        fun finish() {
            var index = encoder.dequeueInputBuffer(TIMEOUT_US)
            while (index < 0) {
                drain(false)
                index = encoder.dequeueInputBuffer(TIMEOUT_US)
            }
            encoder.queueInputBuffer(index, 0, 0, written * 1_000_000 / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
            muxer.stop()
        }

        private fun drain(toEnd: Boolean) {
            while (true) {
                val index = encoder.dequeueOutputBuffer(info, if (toEnd) TIMEOUT_US else 0)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                } else if (index >= 0) {
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!config && info.size > 0) {
                        muxer.writeSampleData(track, encoder.getOutputBuffer(index)!!, info)
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                } else if (!toEnd) {
                    return
                }
            }
        }

        fun release() {
            runCatching { encoder.stop() }
            encoder.release()
            runCatching { muxer.release() }
        }
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
        // AudioFormat's constants for these arrived in API 31.
        private const val PCM_24BIT = 21
        private const val PCM_32BIT = 22

        fun toStereo(buffer: java.nio.ByteBuffer, format: MediaFormat, channels: Int): FloatArray {
            val encoding =
                if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else {
                    AudioFormat.ENCODING_PCM_16BIT
                }
            val width = when (encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_FLOAT, PCM_32BIT -> 4
                PCM_24BIT -> 3
                else -> throw IOException("Unsupported audio format $encoding")
            }
            val frames = buffer.remaining() / (width * channels)
            return FloatArray(frames * 2) { i ->
                // Mono goes to both sides; of surround, the front pair.
                val channel = if (channels == 1) 0 else i % 2
                val at = (i / 2 * channels + channel) * width
                when (encoding) {
                    AudioFormat.ENCODING_PCM_16BIT -> buffer.getShort(at) / 32768f
                    AudioFormat.ENCODING_PCM_FLOAT -> buffer.getFloat(at)
                    PCM_32BIT -> buffer.getInt(at) / 2147483648f
                    else -> (((buffer.get(at).toInt() and 0xff) shl 8) or
                        ((buffer.get(at + 1).toInt() and 0xff) shl 16) or
                        (buffer.get(at + 2).toInt() shl 24)) / 2147483648f
                }
            }
        }
    }
}
