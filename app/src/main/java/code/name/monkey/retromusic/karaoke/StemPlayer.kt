package code.name.monkey.retromusic.karaoke

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import code.name.monkey.retromusic.service.fx.FxAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import code.name.monkey.retromusic.extensions.uri
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.service.LocalPlayback
import code.name.monkey.retromusic.service.SpatialFx
import code.name.monkey.retromusic.service.playback.Playback
import code.name.monkey.retromusic.util.PreferenceUtil
import java.io.File
import java.nio.ByteOrder

/**
 * Plays a song's two stems, the music and the voice, sample for sample through
 * one AudioTrack, each at its own level ([Karaoke.musicLevel] and
 * [Karaoke.vocalLevel]).
 */
@androidx.annotation.OptIn(UnstableApi::class)
class StemPlayer(context: Context) : LocalPlayback(context) {

    private val appContext = context.applicationContext

    private val main = Handler(Looper.getMainLooper())

    /** MediaPlayer holds one of these by itself; this player has to ask. */
    private val wakeLock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Metro:karaoke-play")
        .apply { setReferenceCounted(false) }

    @Volatile private var session: Session? = null
    private var volume = 1f

    override var callbacks: Playback.PlaybackCallbacks? = null
    var sessionId = 0
    var speed = PreferenceUtil.playbackSpeed
    var pitch = PreferenceUtil.playbackPitch

    override val isInitialized: Boolean
        get() = session?.ready == true

    override val isPlaying: Boolean
        get() = session?.let { it.ready && it.playing } == true

    override val audioSessionId: Int
        get() = sessionId

    fun load(stems: Karaoke.Stems, completion: (Boolean) -> Unit) {
        session?.release()
        session = Session(stems, null, completion).also { it.start() }
    }

    /** The song is separated as it plays; see [LiveSource]. */
    fun loadLive(context: Context, song: Song, completion: (Boolean) -> Unit) {
        session?.release()
        session = Session(null, { cancelled ->
            val chosen = KaraokeModel.chosen(context)
            // Downloaded here; loaded on the thread that will run it.
            val files = chosen.fetch(context, { if (cancelled()) throw java.util.concurrent.CancellationException() }) {}
            LiveSource(context, song.uri) {
                var model = chosen.load(files)
                if (model is MdxModel && !model.usesGpu) {
                    // On the processor the big model is far slower than the music: use the light one.
                    model.close()
                    main.post {
                        android.widget.Toast.makeText(
                            context, "GPU not available for the big model; using the light one", android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                    model = KaraokeModel.LIGHT.open(context, {}) {}
                }
                model
            }
        }, completion).also { it.start() }
    }

    /** The other players take songs; this one is normally given stems, see [load]. */
    override fun setDataSource(song: Song, force: Boolean, completion: (success: Boolean) -> Unit) {
        val uri = song.uri.toString()
        val stems = Karaoke.activeStems(uri)
        when {
            stems != null -> load(stems, completion)
            Karaoke.isLive(uri) -> loadLive(appContext, song, completion)
            else -> completion(false)
        }
    }

    override fun setNextDataSource(path: String?) = Unit

    override fun start(): Boolean {
        val current = session ?: return false
        super.start()
        wakeLock.acquire(60 * 60 * 1000L)
        current.playing = true
        return true
    }

    override fun pause(): Boolean {
        super.pause()
        releaseWakeLock()
        session?.let {
            it.playing = false
            it.pauseTrack()
        }
        return true
    }

    override fun stop() {
        super.stop()
        releaseWakeLock()
        session?.release()
        session = null
    }

    override fun release() = stop()

    private fun releaseWakeLock() {
        if (wakeLock.isHeld) wakeLock.release()
    }

    override fun duration(): Int = session?.takeIf { it.ready }?.durationMs ?: -1

    override fun position(): Int = session?.takeIf { it.ready }?.positionMs() ?: -1

    override fun seek(whereto: Int, force: Boolean): Int {
        val current = session ?: return -1
        current.seekTo = whereto
        return whereto
    }

    override fun setVolume(vol: Float): Boolean {
        volume = vol
        return true
    }

    override fun setAudioSessionId(sessionId: Int): Boolean {
        this.sessionId = sessionId
        return true
    }

    /** The user's lyrics timing for karaoke playback, in ms (added to the position). */
    private fun syncOffset(): Int = runCatching {
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext)
            .getString("karaoke_sync", "0")?.toInt()
    }.getOrNull() ?: 0

    override fun setCrossFadeDuration(duration: Int) = Unit

    override fun setPlaybackSpeedPitch(speed: Float, pitch: Float) {
        this.speed = speed
        this.pitch = pitch
        session?.paramsChanged = true
    }

    override fun onError(mp: MediaPlayer?, what: Int, extra: Int) = false

    override fun onCompletion(mp: MediaPlayer?) = Unit

    /** One loaded song, on a thread of its own that owns the decoders and the track. */
    private inner class Session(
        private val stems: Karaoke.Stems?,
        private val opener: (((() -> Boolean)) -> StemSource)?,
        private val completion: (Boolean) -> Unit,
    ) : Thread("karaoke-play") {

        @Volatile var ready = false
        @Volatile var playing = false
        @Volatile var seekTo = -1
        @Volatile var paramsChanged = true
        @Volatile var appliedSpeed = 1f
        @Volatile private var released = false
        @Volatile var durationMs = -1
            private set
        @Volatile private var track: AudioTrack? = null

        private var rate = 44_100
        /** The song's frame the track's playback head counts from. */
        @Volatile private var base = 0L

        fun release() {
            released = true
            pauseTrack()
        }

        /** Also from other threads: makes a blocked write return at once. */
        fun pauseTrack() {
            runCatching { track?.pause() }
        }

        /**
         * Frames actually heard: the track's head counts what the mixer has taken,
         * which runs ahead of the speaker by the output latency (a lot on
         * Bluetooth). The timestamp says what is playing now; never later than head.
         */
        private fun heard(head: Long): Long {
            val current = track ?: return head
            val stamp = AudioTimestamp()
            val ok = runCatching { current.getTimestamp(stamp) }.getOrDefault(false)
            if (!ok || stamp.framePosition < 0) return head
            var frames = stamp.framePosition
            if (playing) {
                val sinceNs = (System.nanoTime() - stamp.nanoTime).coerceIn(0, 500_000_000L)
                frames += (sinceNs * rate / 1_000_000_000L * appliedSpeed).toLong()
            }
            return frames.coerceIn(0, head)
        }

        fun positionMs(): Int {
            val pending = seekTo
            if (pending >= 0) return pending
            val head = (runCatching { track?.playbackHeadPosition }.getOrNull() ?: 0).toLong() and 0xffffffffL
            val position = ((base + heard(head)) * 1000 / rate).toInt()
            val shifted = (position + syncOffset()).coerceAtLeast(0)
            return if (durationMs > 0) shifted.coerceAtMost(durationMs) else shifted
        }

        override fun run() {
            var source: StemSource? = null
            try {
                val opened = if (stems != null) FileSource(stems) else opener!!.invoke { released }
                source = opened
                rate = opened.rate
                durationMs = opened.durationMs
                val output = createTrack().also { track = it; SpatialFx.attach(it) }
                ready = true
                main.post { if (!released) completion(true) }
                play(opened, output)
            } catch (e: Throwable) {
                Log.e("Karaoke", "playback failed", e)
                val wasReady = ready
                ready = false
                playing = false
                main.post {
                    if (released) return@post
                    // Unreadable stems are thrown away, to be made again.
                    if (stems != null) Karaoke.discard(stems)
                    if (wasReady) callbacks?.onPlayStateChanged() else completion(false)
                }
            } finally {
                source?.release()
                track?.let {
                    track = null
                    runCatching { it.release() }
                }
            }
        }

        private fun createTrack(): AudioTrack {
            val smallest = AudioTrack.getMinBufferSize(
                rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
            )
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(rate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            return AudioTrack(
                attributes,
                format,
                // About a fifth of a second: the sliders are heard at once.
                maxOf(smallest * 2, rate * 4 / 5),
                AudioTrack.MODE_STREAM,
                if (sessionId != 0) sessionId else android.media.AudioManager.AUDIO_SESSION_ID_GENERATE
            )
        }

        private fun play(source: StemSource, output: AudioTrack) {
            val a = ShortArray(CHUNK * 2)
            val b = ShortArray(CHUNK * 2)
            val mixed = ShortArray(CHUNK * 2)
            var from = 0
            var to = 0
            var written = 0L
            var ended = false
            var stalls = 0
            var musicGain = Karaoke.musicLevel
            var voiceGain = Karaoke.vocalLevel
            var appliedVolume = -1f
            // Reverb, echo and 8D, the same software ones as in the usual player
            val fx = FxAudioProcessor()
            fx.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_16BIT))
            fx.flush()
            val fxIn = ByteBuffer.allocateDirect(CHUNK * 4).order(ByteOrder.nativeOrder())
            var fxOn = false
            while (!released) {
                val target = seekTo
                if (target >= 0) {
                    output.pause()
                    output.flush()
                    source.seek(target * 1000L)
                    stalls = 0
                    fx.flush()
                    base = target.toLong() * rate / 1000
                    written = 0
                    from = 0
                    to = 0
                    ended = false
                    if (seekTo == target) seekTo = -1
                    continue
                }
                if (paramsChanged && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    paramsChanged = false
                    // Setting these can start a paused track, so put it back after.
                    runCatching {
                        output.playbackParams = PlaybackParams().setSpeed(speed).setPitch(pitch)
                        appliedSpeed = speed
                    }
                    if (!playing) output.pause()
                }
                if (!playing || ended) {
                    if (output.playState == AudioTrack.PLAYSTATE_PLAYING) output.pause()
                    sleep(15)
                    continue
                }
                if (appliedVolume != volume) {
                    appliedVolume = volume
                    output.setVolume(volume)
                }
                if (output.playState != AudioTrack.PLAYSTATE_PLAYING) output.play()
                if (from == to) {
                    val frames = source.read(a, b, CHUNK)
                    val others = frames
                    if (frames == 0) {
                        // Live work not caught up yet: silence, not the end.
                        continue
                    }
                    if (frames < 0) {
                        // Everything is written: wait for it to be heard.
                        val head = output.playbackHeadPosition.toLong() and 0xffffffffL
                        if (head < written - rate / 20 && stalls++ < 100) {
                            sleep(20)
                            continue
                        }
                        ended = true
                        playing = false
                        main.post { if (!released) callbacks?.onTrackEnded() }
                        continue
                    }
                    val musicTarget = Karaoke.musicLevel
                    val voiceTarget = Karaoke.vocalLevel
                    for (i in 0 until frames * 2) {
                        // Ramped over the chunk, so a moving slider does not click.
                        val t = i.toFloat() / (frames * 2)
                        val m = musicGain + (musicTarget - musicGain) * t
                        val v = voiceGain + (voiceTarget - voiceGain) * t
                        val other = if (i < others * 2) b[i] else 0
                        mixed[i] = (a[i] * m + other.toShort() * v).toInt().coerceIn(-32768, 32767).toShort()
                    }
                    musicGain = musicTarget
                    voiceGain = voiceTarget
                    val wanted = SpatialFx.reverbLevel > 0 || SpatialFx.echoLevel > 0 ||
                        SpatialFx.eightDLevel > 0
                    if (wanted) {
                        fxIn.clear()
                        fxIn.asShortBuffer().put(mixed, 0, frames * 2)
                        fxIn.limit(frames * 4)
                        fx.queueInput(fxIn)
                        val out = fx.getOutput().order(ByteOrder.nativeOrder()).asShortBuffer()
                        out.get(mixed, 0, minOf(out.remaining(), frames * 2))
                    } else if (fxOn) {
                        fx.flush()
                    }
                    fxOn = wanted
                    from = 0
                    to = frames * 2
                }
                val count = output.write(mixed, from, to - from)
                if (count < 0) throw IllegalStateException("AudioTrack error $count")
                from += count
                written += count / 2
                if (count == 0) sleep(10)
            }
        }
    }

    /** One stem's AAC, handed out as 16-bit stereo frames. */
    private class StemDecoder(file: File) {
        private val extractor = MediaExtractor()
        private val codec: MediaCodec
        private val info = MediaCodec.BufferInfo()
        private var inputDone = false
        private var outputDone = false
        private var skipToUs = 0L
        private var pending = ShortArray(0)
        private var offset = 0
        val rate: Int
        val durationMs: Int
        init {
            extractor.setDataSource(file.absolutePath)
            val format = extractor.getTrackFormat(0)
            extractor.selectTrack(0)
            rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            durationMs = (format.getLong(MediaFormat.KEY_DURATION) / 1000).toInt()
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()
        }

        fun seek(us: Long) {
            // A little early, for the decoder to have settled by the target.
            extractor.seekTo(maxOf(0, us - 100_000), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            codec.flush()
            inputDone = false
            outputDone = false
            skipToUs = us
            pending = ShortArray(0)
            offset = 0
        }

        /** Up to [frames] frames into [into]; fewer than that only at the end. */
        fun read(into: ShortArray, frames: Int): Int {
            var filled = 0
            var idle = 0
            while (filled < frames * 2) {
                if (offset < pending.size) {
                    val take = minOf(frames * 2 - filled, pending.size - offset)
                    System.arraycopy(pending, offset, into, filled, take)
                    offset += take
                    filled += take
                } else if (!outputDone && idle++ < 500) {
                    if (decode()) idle = 0
                } else {
                    break
                }
            }
            return filled / 2
        }

        private fun decode(): Boolean {
            if (!inputDone) {
                val index = codec.dequeueInputBuffer(0)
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
            if (index < 0) return false
            if (info.size > 0) {
                val buffer = codec.getOutputBuffer(index)!!
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                val samples = buffer.slice().order(ByteOrder.nativeOrder()).asShortBuffer()
                val early = ((skipToUs - info.presentationTimeUs) * rate / 1_000_000)
                    .coerceIn(0, (samples.remaining() / 2).toLong()).toInt()
                samples.position(early * 2)
                pending = ShortArray(samples.remaining())
                samples.get(pending)
                offset = 0
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            return true
        }

        fun release() {
            runCatching { codec.stop() }
            codec.release()
            extractor.release()
        }
    }

    /** The two saved stems. */
    private class FileSource(stems: Karaoke.Stems) : StemSource {
        private val music = StemDecoder(stems.music)
        private val voice = try {
            StemDecoder(stems.vocals)
        } catch (e: Throwable) {
            music.release()
            throw e
        }
        override val rate = music.rate
        override val durationMs = music.durationMs

        override fun read(music: ShortArray, voice: ShortArray, frames: Int): Int {
            val got = this.music.read(music, frames)
            if (got == 0) return -1
            this.voice.read(voice, got)
            return got
        }

        override fun seek(us: Long) {
            music.seek(us)
            voice.seek(us)
        }

        override fun release() {
            music.release()
            voice.release()
        }
    }

    private companion object {
        const val CHUNK = 1024
    }
}
