package code.name.monkey.retromusic.service

import android.content.Context
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.PowerManager
import android.os.SystemClock
import code.name.monkey.appthemehelper.util.VersionUtils.hasMarshmallow
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.extensions.showToast
import code.name.monkey.retromusic.extensions.uri
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.karaoke.Karaoke
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.service.automix.AutoMixMode
import code.name.monkey.retromusic.service.automix.AutoMixPlanner
import code.name.monkey.retromusic.service.automix.BassCut
import code.name.monkey.retromusic.service.automix.MixPlan
import code.name.monkey.retromusic.service.automix.TrackProfiler
import code.name.monkey.retromusic.service.playback.Playback.PlaybackCallbacks
import code.name.monkey.retromusic.util.PreferenceUtil
import code.name.monkey.retromusic.util.logE
import kotlinx.coroutines.*

/** @author Prathamesh M */

/*
* To make Crossfade work we need two MediaPlayer's
* Basically, we switch back and forth between those two mp's
* e.g. When song is about to end (Reaches Crossfade duration) we let current mediaplayer
* play but with decreasing volume and start the player with the next song with increasing volume
* and vice versa for upcoming song and so on.
*
* Where the transition starts and how it sounds comes from [AutoMixPlanner] when Auto Mix
* is on, and from the crossfade duration otherwise. The next song is prepared a few seconds
* ahead, so that it starts on time.
*/
class CrossFadePlayer(context: Context) : LocalPlayback(context) {

    private var currentPlayer: CurrentPlayer = CurrentPlayer.NOT_SET
    private var player1 = MediaPlayer()
    private var player2 = MediaPlayer()
    private var durationListener = DurationListener()
    private var mIsInitialized = false
    private var hasDataSource: Boolean = false /* Whether first player has DataSource */
    private var nextDataSource: String? = null
    override var callbacks: PlaybackCallbacks? = null
    private var crossFadeDuration = PreferenceUtil.crossFadeDuration

    private var phase = Phase.IDLE
    private var currentSong: Song? = null

    /* The transition being prepared or running, only meaningful outside Phase.IDLE */
    private var plan: MixPlan? = null
    private var armedPath: String? = null
    private var failedPath: String? = null
    private var fadedMs = 0f
    private var lastStep = 0L
    private var outgoingBass: BassCut? = null
    private var incomingBass: BassCut? = null

    val isCrossFading: Boolean
        get() = phase == Phase.MIXING

    init {
        player1.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
        player2.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
        currentPlayer = CurrentPlayer.PLAYER_ONE
    }

    @Synchronized
    override fun start(): Boolean {
        super.start()
        lastStep = SystemClock.elapsedRealtime()
        durationListener.start()
        return try {
            getCurrentPlayer()?.start()
            if (isCrossFading) {
                getNextPlayer()?.start()
            }
            true
        } catch (e: IllegalStateException) {
            e.printStackTrace()
            false
        }
    }

    @Synchronized
    override fun release() {
        stop()
        durationListener.cancel()
        getCurrentPlayer()?.release()
        getNextPlayer()?.release()
    }

    @Synchronized
    override fun stop() {
        super.stop()
        endTransition()
        getCurrentPlayer()?.reset()
        mIsInitialized = false
    }

    @Synchronized
    override fun pause(): Boolean {
        super.pause()
        durationListener.stop()
        getCurrentPlayer()?.let {
            if (it.isPlaying) {
                it.pause()
            }
        }
        if (isCrossFading) {
            getNextPlayer()?.let {
                if (it.isPlaying) {
                    it.pause()
                }
            }
        }
        return true
    }

    @Synchronized
    override fun seek(whereto: Int, force: Boolean): Int {
        endTransition()
        return try {
            getCurrentPlayer()?.seekExact(whereto)
            whereto
        } catch (e: java.lang.IllegalStateException) {
            e.printStackTrace()
            -1
        }
    }

    private var baseVolume = 1f

    private fun MediaPlayer.setVolumeFx(vol: Float) {
        setVolume(vol * SpatialFx.left(), vol * SpatialFx.right())
    }

    override fun refreshSpatialEffects() {
        if (phase != Phase.IDLE) return
        try {
            getCurrentPlayer()?.setVolumeFx(baseVolume)
        } catch (_: Exception) {
        }
    }

    @Synchronized
    override fun setVolume(vol: Float): Boolean {
        if (isCrossFading) endTransition()
        baseVolume = vol
        return try {
            getCurrentPlayer()?.setVolumeFx(vol)
            true
        } catch (e: IllegalStateException) {
            e.printStackTrace()
            false
        }
    }

    override val isInitialized: Boolean
        get() = mIsInitialized

    override val isPlaying: Boolean
        get() = mIsInitialized && getCurrentPlayer()?.isPlaying == true

    override fun setDataSource(
        song: Song,
        force: Boolean,
        completion: (success: Boolean) -> Unit,
    ) {
        // The player to load, or null when the transition has loaded the song already.
        val target = synchronized(this) {
            currentSong = song
            if (force) {
                endTransition()
                hasDataSource = false
            }
            mIsInitialized = false
            if (hasDataSource) {
                mIsInitialized = true
                null
            } else {
                hasDataSource = true
                getCurrentPlayer()
            }
        }
        if (autoMixMode != AutoMixMode.OFF) {
            TrackProfiler.request(context, song.uri.toString())
        }
        if (target == null) {
            completion(true)
        } else {
            setDataSourceImpl(target, song.uri.toString()) { success ->
                mIsInitialized = success
                completion(success)
            }
        }
    }

    @Synchronized
    override fun setNextDataSource(path: String?) {
        // Store the next song path in nextDataSource, we'll need this just in case
        // if the user closes the app, then we can't get the nextSong from musicService
        // As MusicPlayerRemote won't have access to the musicService
        nextDataSource = path
        failedPath = null
        if (path != null && autoMixMode != AutoMixMode.OFF) {
            TrackProfiler.request(context, path)
        }
    }

    override fun setAudioSessionId(sessionId: Int): Boolean {
        return try {
            getCurrentPlayer()?.audioSessionId = sessionId
            true
        } catch (e: IllegalArgumentException) {
            e.printStackTrace()
            false
        } catch (e: IllegalStateException) {
            e.printStackTrace()
            false
        }
    }

    override val audioSessionId: Int
        get() = getCurrentPlayer()?.audioSessionId!!

    /**
     * Gets the duration of the file.
     *
     * @return The duration in milliseconds
     */
    override fun duration(): Int {
        return if (!mIsInitialized) {
            -1
        } else try {
            getCurrentPlayer()?.duration!!
        } catch (e: IllegalStateException) {
            e.printStackTrace()
            -1
        }
    }

    /**
     * Gets the current position in audio.
     * @return The position in milliseconds
     */
    override fun position(): Int {
        return if (!mIsInitialized) {
            -1
        } else try {
            getCurrentPlayer()?.currentPosition!!
        } catch (e: IllegalStateException) {
            e.printStackTrace()
            -1
        }
    }

    override fun onCompletion(mp: MediaPlayer?) {
        var mixed = false
        var ended = false
        synchronized(this) {
            if (mp == getCurrentPlayer()) {
                if (phase == Phase.ARMED) {
                    // Ended a little before the planned point: go straight to the next song.
                    startMix()
                    endTransition()
                    mixed = true
                } else {
                    endTransition()
                    ended = true
                }
            } else if (isCrossFading) {
                // The outgoing song is over, so is the transition.
                endTransition()
            }
        }
        if (mixed) callbacks?.onTrackEndedWithCrossfade()
        if (ended) callbacks?.onTrackEnded()
    }

    private fun getCurrentPlayer(): MediaPlayer? {
        return when (currentPlayer) {
            CurrentPlayer.PLAYER_ONE -> {
                player1
            }
            CurrentPlayer.PLAYER_TWO -> {
                player2
            }
            CurrentPlayer.NOT_SET -> {
                null
            }
        }
    }

    private fun getNextPlayer(): MediaPlayer? {
        return when (currentPlayer) {
            CurrentPlayer.PLAYER_ONE -> {
                player2
            }
            CurrentPlayer.PLAYER_TWO -> {
                player1
            }
            CurrentPlayer.NOT_SET -> {
                null
            }
        }
    }

    private val autoMixMode: AutoMixMode
        get() = PreferenceUtil.autoMixMode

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

    /** Called a few times a second while playing. */
    @Synchronized
    private fun onTick(): Boolean {
        if (isCrossFading) {
            stepFade()
            return false
        }
        if (!isPlaying) return false
        val progress = position()
        val total = duration()
        if (progress < 0 || total <= 0) return false

        val path = upcomingPath()
        if (phase != Phase.IDLE && path != armedPath) endTransition()
        if (path == null || path == failedPath) return false

        if (phase == Phase.IDLE) {
            val planned = planFor(path, total) ?: return false
            if (progress >= planned.startMs - ARM_LEAD_MS && progress < total - 500) {
                arm(path, planned)
            }
            return false
        }

        val armed = plan ?: return false
        if (progress < armed.startMs - ARM_LEAD_MS - 1000) {
            // Sought back.
            endTransition()
        } else if (phase == Phase.ARMED && progress >= armed.startMs) {
            // Near the end after a seek, there is less time left than planned.
            plan = armed.copy(fadeMs = armed.fadeMs.coerceAtMost((total - progress).toLong()))
            startMix()
            return true
        }
        return false
    }

    /** Loads the next song into the idle player, ready to start. */
    private fun arm(path: String, planned: MixPlan) {
        val incoming = getNextPlayer() ?: return
        phase = Phase.ARMING
        armedPath = path
        plan = planned
        setDataSourceImpl(incoming, path) { success ->
            synchronized(this) {
                if (phase != Phase.ARMING || armedPath != path || incoming != getNextPlayer()) {
                    return@synchronized
                }
                if (success) {
                    try {
                        // Setting the playback speed starts some players on their own.
                        if (incoming.isPlaying) incoming.pause()
                        if (planned.cueMs > 0) incoming.seekExact(planned.cueMs.toInt())
                        incoming.setVolume(0f, 0f)
                        phase = Phase.ARMED
                    } catch (e: IllegalStateException) {
                        e.printStackTrace()
                        failedPath = path
                        endTransition()
                    }
                } else {
                    failedPath = path
                    endTransition()
                }
            }
        }
    }

    /** Starts the armed song and makes it the current one. */
    private fun startMix() {
        val outgoing = getCurrentPlayer() ?: return
        val incoming = getNextPlayer() ?: return
        val armed = plan ?: return
        if (armed.bassSwap && outgoing.audioSessionId != incoming.audioSessionId) {
            outgoingBass = BassCut(outgoing.audioSessionId)
            incomingBass = BassCut(incoming.audioSessionId).also { it.setBass(0f) }
        }
        incoming.start()
        currentPlayer =
            if (currentPlayer == CurrentPlayer.PLAYER_ONE || currentPlayer == CurrentPlayer.NOT_SET) {
                CurrentPlayer.PLAYER_TWO
            } else {
                CurrentPlayer.PLAYER_ONE
            }
        phase = Phase.MIXING
        fadedMs = 0f
        lastStep = SystemClock.elapsedRealtime()
    }

    private fun stepFade() {
        val armed = plan ?: return
        val now = SystemClock.elapsedRealtime()
        // Counted in song time, so that a faster playback speed fades faster.
        fadedMs += (now - lastStep) * PreferenceUtil.playbackSpeed
        lastStep = now
        val progress = if (armed.fadeMs > 0) fadedMs / armed.fadeMs else 1f
        if (progress >= 1f) {
            endTransition()
            return
        }
        val (out, into) = AutoMixPlanner.gains(progress, armed.holdOutgoing)
        getNextPlayer()?.setVolumeFx(out)
        getCurrentPlayer()?.setVolumeFx(into)
        val (outBass, inBass) = AutoMixPlanner.bassLevels(progress)
        outgoingBass?.setBass(outBass)
        incomingBass?.setBass(inBass)
    }

    /** Finishes a running transition, or drops a prepared one. Safe to call at any time. */
    private fun endTransition() {
        if (phase == Phase.IDLE) return
        val wasMixing = phase == Phase.MIXING
        phase = Phase.IDLE
        plan = null
        armedPath = null
        outgoingBass?.release()
        incomingBass?.release()
        outgoingBass = null
        incomingBass = null
        // The other player: the outgoing song, or the one that was only prepared.
        getNextPlayer()?.reset()
        if (wasMixing) {
            baseVolume = 1f
            getCurrentPlayer()?.setVolumeFx(1f)
        }
    }

    override fun onError(mp: MediaPlayer?, what: Int, extra: Int): Boolean {
        logE(what.toString() + extra)
        synchronized(this) {
            if (mp != getCurrentPlayer()) {
                // The next song could not be prepared: leave the current one playing.
                failedPath = armedPath
                endTransition()
                mp?.reset()
                return true
            }
            endTransition()
            mIsInitialized = false
            mp?.release()
            player1 = MediaPlayer()
            player2 = MediaPlayer()
            player1.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
            player2.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
            mIsInitialized = true
        }
        context.showToast(R.string.unplayable_file)
        return false
    }

    enum class CurrentPlayer {
        PLAYER_ONE,
        PLAYER_TWO,
        NOT_SET
    }

    private enum class Phase {
        IDLE,
        ARMING,
        ARMED,
        MIXING
    }

    inner class DurationListener : CoroutineScope by crossFadeScope() {

        private var job: Job? = null

        fun start() {
            job?.cancel()
            job = launch {
                while (isActive) {
                    delay(
                        when (phase) {
                            Phase.MIXING -> 30L
                            Phase.ARMED -> 50L
                            else -> 250L
                        }
                    )
                    // Outside the lock: the service takes its own.
                    if (onTick()) callbacks?.onTrackEndedWithCrossfade()
                }
            }
        }

        fun stop() {
            job?.cancel()
        }
    }

    override fun setCrossFadeDuration(duration: Int) {
        crossFadeDuration = duration
    }

    @Synchronized
    override fun setPlaybackSpeedPitch(speed: Float, pitch: Float) {
        getCurrentPlayer()?.setPlaybackSpeedPitch(speed, pitch)
        if (getNextPlayer()?.isPlaying == true) {
            getNextPlayer()?.setPlaybackSpeedPitch(speed, pitch)
        }
    }

    companion object {
        val TAG: String = CrossFadePlayer::class.java.simpleName

        /** How long before a transition the next song is loaded. */
        private const val ARM_LEAD_MS = 3_000L
    }
}

internal fun crossFadeScope(): CoroutineScope = CoroutineScope(Job() + Dispatchers.Main)

fun MediaPlayer.setPlaybackSpeedPitch(speed: Float, pitch: Float) {
    if (hasMarshmallow()) {
        val wasPlaying = isPlaying
        playbackParams = PlaybackParams().setSpeed(speed).setPitch(pitch)
        if (!wasPlaying) {
            pause()
        }
    }
}
