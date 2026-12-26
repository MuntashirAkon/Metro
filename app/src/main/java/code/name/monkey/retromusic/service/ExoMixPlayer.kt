package code.name.monkey.retromusic.service

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.getSystemService
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.extensions.showToast
import code.name.monkey.retromusic.extensions.uri
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.karaoke.Karaoke
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.service.automix.AutoMixMode
import code.name.monkey.retromusic.service.automix.AutoMixPlanner
import code.name.monkey.retromusic.service.automix.MixPlan
import code.name.monkey.retromusic.service.automix.TrackProfiler
import code.name.monkey.retromusic.service.fx.FxAudioProcessor
import code.name.monkey.retromusic.service.playback.Playback.PlaybackCallbacks
import code.name.monkey.retromusic.util.PreferenceUtil
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min

/**
 * The player for Crossfade and Auto Mix, built on two ExoPlayers that take turns.
 *
 * What it does on top of the plain crossfade:
 *  - with a clear beat in both songs, the incoming one is sped up or slowed down a little so that
 *    its tempo equals the outgoing one's, and the mix starts on a beat. The incoming song is
 *    started silently a moment early, its beats are compared with the outgoing ones and it is
 *    nudged until they fall together, and only then is it faded in;
 *  - the bass is handed over from one song to the other in software, so two kicks never play at
 *    full strength together;
 *  - the Reverb / Echo / 8D sliders work here too, as in the normal player.
 *
 * Everything here runs on the main thread (ExoPlayer insists on it); calls from other threads are
 * handed over.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class ExoMixPlayer(context: Context) : LocalPlayback(context) {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var userSpeed = PreferenceUtil.playbackSpeed
    private var userPitch = PreferenceUtil.playbackPitch

    /** One audio session for both players, so it does not change when they swap. */
    private val fxSession: Int =
        context.getSystemService<AudioManager>()?.generateAudioSessionId() ?: C.AUDIO_SESSION_ID_UNSET

    /** One of the two players, with its own audio effects. */
    private inner class Voice {
        val fx = FxAudioProcessor()
        val player: ExoPlayer = buildPlayer(fx)

        /** Called once, when what was loaded is ready to play (or failed). */
        var onReady: ((Boolean) -> Unit)? = null

        /** Speed factor that makes this song's beat match the other song's during a mix. */
        var tempo = 1f

        init {
            player.addListener(listenerFor(this))
        }
    }

    private val voiceA = Voice()
    private val voiceB = Voice()

    /** The song that is playing (or, during a mix, the one coming in). */
    private var cur: Voice = voiceA
    private val idle: Voice get() = if (cur === voiceA) voiceB else voiceA

    override var callbacks: PlaybackCallbacks? = null

    @Volatile
    private var initialized = false

    private var hasDataSource = false

    @Volatile
    private var currentSong: Song? = null

    @Volatile
    private var nextDataSource: String? = null

    @Volatile
    private var failedPath: String? = null

    private var baseVolume = 1f

    @Volatile
    private var crossFadeDuration = PreferenceUtil.crossFadeDuration

    private enum class Phase { IDLE, ARMING, ARMED, PREROLL, MIXING }

    @Volatile
    private var phase = Phase.IDLE
    private var plan: MixPlan? = null
    private var armedPath: String? = null

    /** How long the incoming song plays silently before the fade starts; 0 without beat matching. */
    private var prerollMs = 0L
    private var prerollStartedAt = 0L
    private var locked = false

    val isCrossFading: Boolean get() = phase == Phase.MIXING

    private val tick = object : Runnable {
        override fun run() {
            try {
                onTick()
            } catch (e: Exception) {
                Log.w(TAG, "tick failed", e)
            }
            mainHandler.postDelayed(
                this,
                when (phase) {
                    Phase.MIXING -> 30L
                    Phase.PREROLL -> 40L
                    Phase.ARMED -> 50L
                    else -> 250L
                }
            )
        }
    }

    /** After a beat-matched mix the song is brought back to its own tempo, a little at a time. */
    private val ease = object : Runnable {
        override fun run() {
            val voice = cur
            val diff = 1f - voice.tempo
            if (abs(diff) <= EASE_STEP) {
                voice.tempo = 1f
                applySpeed(voice)
                return
            }
            voice.tempo += if (diff > 0) EASE_STEP else -EASE_STEP
            applySpeed(voice)
            mainHandler.postDelayed(this, EASE_INTERVAL_MS)
        }
    }

    init {
        mainHandler.post(tick)
    }

    // ---------------------------------------------------------------- setup

    private fun buildPlayer(fx: FxAudioProcessor): ExoPlayer {
        val factory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
                enableOffload: Boolean
            ): AudioSink? = DefaultAudioSink.Builder()
                .setAudioCapabilities(AudioCapabilities.getCapabilities(context))
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(fx))
                .build()
        }
        val player = ExoPlayer.Builder(context, factory)
            .setHandleAudioBecomingNoisy(false) // LocalPlayback already does it
            .setWakeMode(C.WAKE_MODE_LOCAL)
            // Local files: start after 250 ms of audio, same as ExoPlayback
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                        DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                        250,
                        500
                    )
                    .build()
            )
            .build()
        player.setAudioAttributes(
            androidx.media3.common.AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            false // LocalPlayback handles the audio focus
        )
        if (fxSession != C.AUDIO_SESSION_ID_UNSET) player.audioSessionId = fxSession
        player.playbackParameters = PlaybackParameters(userSpeed, userPitch)
        return player
    }

    private fun listenerFor(voice: Voice) = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_READY -> {
                    val done = voice.onReady
                    if (done != null) {
                        voice.onReady = null
                        done(true)
                    }
                }

                Player.STATE_ENDED -> onVoiceEnded(voice)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "player error", error)
            onVoiceError(voice)
        }
    }

    // ---------------------------------------------------------------- threads

    /** Runs [block] on the main thread without waiting for it. */
    private fun post(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching(block).onFailure { Log.w(TAG, "call failed", it) }
        } else {
            mainHandler.post { runCatching(block).onFailure { Log.w(TAG, "call failed", it) } }
        }
    }

    /** Runs [block] on the main thread and returns what it returns. */
    private fun <T> onMain(fallback: T, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return runCatching(block).getOrDefault(fallback)
        val task = FutureTask { runCatching(block).getOrDefault(fallback) }
        mainHandler.post(task)
        return try {
            task.get(500, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            fallback
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun mediaItem(path: String): MediaItem {
        val uri = if (path.contains("://")) Uri.parse(path) else Uri.fromFile(File(path))
        return MediaItem.fromUri(uri)
    }

    private fun applySpeed(voice: Voice) {
        runCatching {
            voice.player.playbackParameters = PlaybackParameters(userSpeed * voice.tempo, userPitch)
        }
    }

    private fun load(voice: Voice, path: String, done: (Boolean) -> Unit) {
        voice.onReady = done
        voice.tempo = 1f
        voice.fx.bassLevel = 1f
        voice.player.playWhenReady = false
        voice.player.stop()
        voice.player.clearMediaItems()
        applySpeed(voice)
        voice.player.setMediaItem(mediaItem(path))
        voice.player.prepare()
    }

    /** Empties a player and sets it back to normal. */
    private fun resetVoice(voice: Voice) {
        voice.onReady = null
        voice.player.playWhenReady = false
        voice.player.stop()
        voice.player.clearMediaItems()
        voice.player.volume = 1f
        voice.fx.bassLevel = 1f
        voice.tempo = 1f
        applySpeed(voice)
    }

    private fun cancelEase() {
        mainHandler.removeCallbacks(ease)
    }

    private val autoMixMode: AutoMixMode
        get() = PreferenceUtil.autoMixMode

    // ---------------------------------------------------------------- Playback

    override val isInitialized: Boolean
        get() = initialized

    override val isPlaying: Boolean
        get() = initialized && onMain(false) {
            cur.player.playWhenReady && cur.player.playbackState != Player.STATE_ENDED
        }

    override fun setDataSource(song: Song, force: Boolean, completion: (success: Boolean) -> Unit) {
        post {
            currentSong = song
            if (force) {
                endTransition()
                cancelEase()
                hasDataSource = false
            }
            initialized = false
            if (autoMixMode != AutoMixMode.OFF) {
                TrackProfiler.request(context, song.uri.toString())
            }
            if (hasDataSource) {
                // The mix has loaded this song already and it is playing.
                initialized = true
                mainHandler.post { completion(true) }
            } else {
                hasDataSource = true
                load(cur, song.uri.toString()) { success ->
                    initialized = success
                    completion(success)
                }
            }
        }
    }

    override fun setNextDataSource(path: String?) {
        // Kept in case the service is gone (the app was cleared from the background).
        nextDataSource = path
        failedPath = null
        if (path != null && autoMixMode != AutoMixMode.OFF) {
            TrackProfiler.request(context, path)
        }
    }

    override fun start(): Boolean {
        super.start()
        post {
            cur.player.playWhenReady = true
            if (phase == Phase.PREROLL || phase == Phase.MIXING) idle.player.playWhenReady = true
        }
        return true
    }

    override fun pause(): Boolean {
        super.pause()
        post {
            cur.player.playWhenReady = false
            idle.player.playWhenReady = false
        }
        return true
    }

    override fun stop() {
        super.stop()
        initialized = false
        post {
            endTransition()
            cancelEase()
            resetVoice(cur)
            hasDataSource = false
        }
    }

    override fun release() {
        stop()
        post {
            mainHandler.removeCallbacks(tick)
            cancelEase()
            voiceA.player.release()
            voiceB.player.release()
        }
    }

    override fun duration(): Int = if (!initialized) -1 else onMain(-1) {
        val d = cur.player.duration
        if (d == C.TIME_UNSET) -1 else d.toInt()
    }

    override fun position(): Int = if (!initialized) -1 else onMain(-1) {
        cur.player.currentPosition.toInt()
    }

    override fun seek(whereto: Int, force: Boolean): Int {
        post {
            endTransition()
            cur.player.seekTo(whereto.toLong())
        }
        return whereto
    }

    override fun setVolume(vol: Float): Boolean {
        post {
            if (phase == Phase.MIXING) endTransition()
            baseVolume = vol
            // The 8D pan is done in the audio processor, so only the plain volume goes here
            cur.player.volume = vol.coerceIn(0f, 1f)
        }
        return true
    }

    override fun setAudioSessionId(sessionId: Int): Boolean {
        if (sessionId == fxSession) return true
        post {
            voiceA.player.audioSessionId = sessionId
            voiceB.player.audioSessionId = sessionId
        }
        return true
    }

    override val audioSessionId: Int
        get() = if (fxSession != C.AUDIO_SESSION_ID_UNSET) fxSession else onMain(0) { cur.player.audioSessionId }

    override fun setCrossFadeDuration(duration: Int) {
        crossFadeDuration = duration
    }

    override fun setPlaybackSpeedPitch(speed: Float, pitch: Float) {
        post {
            userSpeed = speed
            userPitch = pitch
            applySpeed(voiceA)
            applySpeed(voiceB)
        }
    }

    // Required by LocalPlayback's MediaPlayer listeners; this engine does not use MediaPlayer.
    override fun onError(mp: MediaPlayer, what: Int, extra: Int): Boolean = false

    override fun onCompletion(mp: MediaPlayer) {}

    // ---------------------------------------------------------------- end and errors

    private fun onVoiceEnded(voice: Voice) {
        if (voice === cur) {
            when (phase) {
                Phase.ARMED, Phase.PREROLL -> {
                    // Ended a little before the planned point: go straight to the next song.
                    startMix()
                    endTransition()
                    callbacks?.onTrackEndedWithCrossfade()
                }

                else -> {
                    endTransition()
                    voice.player.playWhenReady = false
                    initialized = false
                    callbacks?.onTrackEnded()
                }
            }
        } else if (phase == Phase.MIXING) {
            // The outgoing song is over, so is the transition.
            endTransition()
        }
    }

    private fun onVoiceError(voice: Voice) {
        val pending = voice.onReady
        voice.onReady = null
        if (voice !== cur) {
            // The next song could not be played: leave the current one playing.
            if (pending != null) {
                pending(false)
            } else {
                failedPath = armedPath
                endTransition()
            }
            return
        }
        endTransition()
        initialized = false
        voice.player.stop()
        voice.player.clearMediaItems()
        context.showToast(R.string.unplayable_file)
        if (pending != null) pending(false) else callbacks?.onTrackEnded()
    }

    // ---------------------------------------------------------------- the mix

    /** The song to go to, or null when this one should not lead into another. */
    private fun upcomingPath(): String? {
        val service = MusicPlayerRemote.musicService
        if (service != null) {
            // The sleep timer or the end of the queue stops playback after this song.
            if (service.pendingQuit) return null
            if (service.repeatMode == MusicService.REPEAT_MODE_NONE &&
                service.position == service.playingQueue.size - 1
            ) return null
        }
        val nextSong = MusicPlayerRemote.nextSong
        // An empty song can be because the app was cleared from background and
        // MusicPlayerRemote don't have access to MusicService, so we have to use
        // the previously stored nextDataSource value
        val path = if (nextSong != null && nextSong != Song.emptySong) {
            nextSong.uri.toString()
        } else {
            nextDataSource
        }
        // A karaoke song plays from its stems, after this one ends: no transition.
        return path?.takeUnless { it.isEmpty() || Karaoke.isActive(it) }
    }

    private fun planFor(path: String, total: Int): MixPlan? {
        val mode = autoMixMode
        if (mode == AutoMixMode.OFF) {
            val fade = crossFadeDuration * 1000L
            return if (fade > 0 && total > fade) MixPlan(total - fade, fade, 0, false) else null
        }
        val song = currentSong ?: return null
        val next = MusicPlayerRemote.nextSong
        val albumSequence = next != null && next.albumId == song.albumId &&
                next.trackNumber == song.trackNumber + 1
        return AutoMixPlanner.plan(
            mode,
            total.toLong(),
            TrackProfiler.get(song.uri.toString()),
            TrackProfiler.get(path),
            albumSequence
        )
    }

    /** Called a few times a second (more often during a mix). */
    private fun onTick() {
        if (!initialized) return
        if (phase == Phase.MIXING) {
            stepFade()
            return
        }
        if (!(cur.player.playWhenReady && cur.player.playbackState == Player.STATE_READY)) return
        val position = cur.player.currentPosition
        val total = cur.player.duration
        if (total == C.TIME_UNSET || total <= 0) return

        val path = upcomingPath()
        if (phase != Phase.IDLE && path != armedPath) endTransition()
        if (path == null || path == failedPath) return

        if (phase == Phase.IDLE) {
            val planned = planFor(path, total.toInt()) ?: return
            if (position >= planned.startMs - ARM_LEAD_MS && position < total - 500) {
                arm(path, planned)
            }
            return
        }

        val armed = plan ?: return
        if (position < armed.startMs - ARM_LEAD_MS - 1000) {
            // Sought back.
            endTransition()
            return
        }
        when (phase) {
            Phase.ARMED -> if (position >= armed.startMs - prerollMs) {
                if (prerollMs > 0) {
                    startPreroll()
                } else {
                    // Near the end after a seek, there is less time left than planned.
                    plan = armed.copy(fadeMs = armed.fadeMs.coerceAtMost((total - position).coerceAtLeast(300)))
                    startMix()
                    callbacks?.onTrackEndedWithCrossfade()
                }
            }

            Phase.PREROLL -> {
                if (!locked && position >= armed.startMs - LOCK_LEAD_MS) lockBeats(armed)
                if (position >= armed.startMs) {
                    startMix()
                    callbacks?.onTrackEndedWithCrossfade()
                }
            }

            else -> {}
        }
    }

    /** Loads the next song into the idle player, ready to start. */
    private fun arm(path: String, planned: MixPlan) {
        val incoming = idle
        phase = Phase.ARMING
        armedPath = path
        plan = planned
        load(incoming, path) { success ->
            if (phase != Phase.ARMING || armedPath != path || incoming !== idle) return@load
            if (!success) {
                failedPath = path
                endTransition()
                return@load
            }
            prepareIncoming(incoming, planned)
            phase = Phase.ARMED
        }
    }

    private fun prepareIncoming(incoming: Voice, planned: MixPlan) {
        val beatMatched = planned.inBeats != null && planned.outBeats != null
        incoming.tempo = if (beatMatched) planned.tempo else 1f
        applySpeed(incoming)
        incoming.player.volume = 0f
        // The bass of the incoming song stays out until it is handed over.
        incoming.fx.bassLevel = if (planned.bassSwap) 0f else 1f

        // Starts a moment before the mix, silently, to be lined up with the beats of the other one.
        val wanted = if (beatMatched) min(PREROLL_MS, (planned.cueMs / incoming.tempo).toLong()) else 0L
        prerollMs = if (wanted >= MIN_PREROLL_MS) wanted else 0L
        locked = false
        val from = planned.cueMs - (prerollMs * incoming.tempo).toLong()
        if (from > 0) incoming.player.seekTo(from)
    }

    private fun startPreroll() {
        val incoming = idle
        incoming.player.volume = 0f
        incoming.player.playWhenReady = true
        prerollStartedAt = SystemClock.elapsedRealtime()
        phase = Phase.PREROLL
    }

    /**
     * Compares where the beats of the two playing songs fall and moves the incoming one so that
     * they fall together. Done once, while the incoming song is still silent.
     */
    private fun lockBeats(armed: MixPlan) {
        locked = true
        if (SystemClock.elapsedRealtime() - prerollStartedAt < MIN_LOCK_AGE_MS) return
        val outBeats = armed.outBeats ?: return
        val inBeats = armed.inBeats ?: return
        val incoming = idle
        val outPos = cur.player.currentPosition.toDouble()
        val inPos = incoming.player.currentPosition.toDouble()
        val tempo = armed.tempo.toDouble()

        // How far past its last beat each song is; the incoming one in the outgoing one's time.
        val outOffset = wrap(outPos - outBeats.firstBeatMs, outBeats.periodMs)
        val inOffset = wrap(inPos - inBeats.firstBeatMs, inBeats.periodMs)
        val error = wrap(inOffset / tempo - outOffset, outBeats.periodMs)
        Log.d(TAG, "beat lock: off by %.0f ms".format(error))
        if (abs(error) > LOCK_TOLERANCE_MS) {
            incoming.player.seekTo((inPos - error * tempo).toLong().coerceAtLeast(0L))
        }
    }

    private fun wrap(value: Double, period: Double): Double = value - period * Math.rint(value / period)

    /** Starts the incoming song's fade and makes it the current one. */
    private fun startMix() {
        val incoming = idle
        incoming.player.playWhenReady = true
        cur = incoming
        phase = Phase.MIXING
    }

    private fun stepFade() {
        val armed = plan ?: return
        val outgoing = idle
        val incoming = cur
        val outPosition = outgoing.player.currentPosition
        val progress = if (armed.fadeMs > 0) (outPosition - armed.startMs).toFloat() / armed.fadeMs else 1f
        if (progress >= 1f) {
            endTransition()
            return
        }
        val p = progress.coerceAtLeast(0f)
        val (out, into) = AutoMixPlanner.gains(p, armed.holdOutgoing)
        outgoing.player.volume = (out * baseVolume).coerceIn(0f, 1f)
        incoming.player.volume = (into * baseVolume).coerceIn(0f, 1f)
        if (armed.bassSwap) {
            val (outBass, inBass) = AutoMixPlanner.bassLevels(p)
            outgoing.fx.bassLevel = outBass
            incoming.fx.bassLevel = inBass
        }
    }

    /** Finishes a running transition, or drops a prepared one. Safe to call at any time. */
    private fun endTransition() {
        if (phase == Phase.IDLE) return
        val wasMixing = phase == Phase.MIXING
        phase = Phase.IDLE
        plan = null
        armedPath = null
        prerollMs = 0
        locked = false
        // The other player: the outgoing song, or the one that was only prepared.
        resetVoice(idle)
        cur.fx.bassLevel = 1f
        if (wasMixing) {
            baseVolume = 1f
            cur.player.volume = 1f
        }
        // A song that was sped up or slowed down to match the other goes back to its own tempo.
        cancelEase()
        if (cur.tempo != 1f) mainHandler.postDelayed(ease, EASE_START_DELAY_MS)
    }

    companion object {
        private const val TAG = "ExoMixPlayer"

        /** How long before a transition the next song is loaded. */
        private const val ARM_LEAD_MS = 5_000L

        /** The incoming song plays silently this long before the fade, to be lined up. */
        private const val PREROLL_MS = 900L
        private const val MIN_PREROLL_MS = 400L

        /** The beats are compared this long before the fade starts. */
        private const val LOCK_LEAD_MS = 300L

        /** The incoming song must have played this long before its position can be trusted. */
        private const val MIN_LOCK_AGE_MS = 350L

        /** Closer than this, the beats are close enough. */
        private const val LOCK_TOLERANCE_MS = 12.0

        private const val EASE_START_DELAY_MS = 2_000L
        private const val EASE_INTERVAL_MS = 1_000L
        private const val EASE_STEP = 0.015f
    }
}
