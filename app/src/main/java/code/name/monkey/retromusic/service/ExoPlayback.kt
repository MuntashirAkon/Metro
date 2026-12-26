package code.name.monkey.retromusic.service

import androidx.media3.exoplayer.DefaultLoadControl
import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.getSystemService
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.extensions.showToast
import code.name.monkey.retromusic.extensions.uri
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.service.fx.FxAudioProcessor
import code.name.monkey.retromusic.service.playback.Playback.PlaybackCallbacks
import code.name.monkey.retromusic.util.PreferenceUtil.isGapLessPlayback
import code.name.monkey.retromusic.util.PreferenceUtil.playbackPitch
import code.name.monkey.retromusic.util.PreferenceUtil.playbackSpeed
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * The normal player (no crossfade, no Auto Mix), built on ExoPlayer instead of MediaPlayer.
 *
 * The point of it: the Reverb, Echo and 8D sliders are done by [FxAudioProcessor] inside the audio
 * pipeline, so they do not need the device's audio effects (which many phones refuse).
 *
 * The playlist holds the current song and, when gapless is on, the next one, so the switch between
 * them is seamless.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class ExoPlayback(context: Context) : LocalPlayback(context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val fx = FxAudioProcessor()

    private val player: ExoPlayer = ExoPlayer.Builder(context, object : DefaultRenderersFactory(context) {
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
    })
        .setHandleAudioBecomingNoisy(false) // LocalPlayback already does it
        .setWakeMode(C.WAKE_MODE_LOCAL)
        // The songs are local files: start after 250 ms of audio instead of the streaming default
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

    private val sessionId: Int =
        context.getSystemService<AudioManager>()?.generateAudioSessionId() ?: C.AUDIO_SESSION_ID_UNSET

    override var callbacks: PlaybackCallbacks? = null

    @Volatile
    override var isInitialized = false
        private set

    private var pendingCompletion: ((Boolean) -> Unit)? = null
    private var lastVolume = 1f

    init {
        player.setAudioAttributes(
            androidx.media3.common.AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            false // LocalPlayback handles the audio focus
        )
        if (sessionId != C.AUDIO_SESSION_ID_UNSET) player.audioSessionId = sessionId
        player.playbackParameters = PlaybackParameters(playbackSpeed, playbackPitch)
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> {
                        if (!isInitialized && pendingCompletion != null) {
                            isInitialized = true
                            val done = pendingCompletion
                            pendingCompletion = null
                            done?.invoke(true)
                        }
                    }

                    Player.STATE_ENDED -> {
                        if (isInitialized) {
                            player.playWhenReady = false
                            isInitialized = false
                            callbacks?.onTrackEnded()
                        }
                    }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    // Drop the song that just finished, keep the list short
                    if (player.currentMediaItemIndex > 0) {
                        player.removeMediaItems(0, player.currentMediaItemIndex)
                    }
                    callbacks?.onTrackWentToNext()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val done = pendingCompletion
                pendingCompletion = null
                val wasInitialized = isInitialized
                isInitialized = false
                player.stop()
                player.clearMediaItems()
                this@ExoPlayback.context.showToast(R.string.unplayable_file)
                if (done != null) {
                    done.invoke(false)
                } else if (wasInitialized) {
                    // Same as before: an unplayable file counts as an ended one, so the queue moves on
                    callbacks?.onTrackEnded()
                }
            }
        })
    }

    /** ExoPlayer may only be used on the thread it was made on (main); other threads are bridged. */
    private fun <T> onMain(fallback: T, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return runCatching(block).getOrDefault(fallback)
        val task = FutureTask { runCatching(block).getOrDefault(fallback) }
        mainHandler.post(task)
        return try {
            task.get(1, TimeUnit.SECONDS)
        } catch (e: Exception) {
            fallback
        }
    }

    private fun mediaItem(path: String): MediaItem {
        val uri = if (path.contains("://")) Uri.parse(path) else Uri.fromFile(File(path))
        return MediaItem.fromUri(uri)
    }

    override fun setDataSource(song: Song, force: Boolean, completion: (success: Boolean) -> Unit) {
        isInitialized = false
        val load = Runnable {
            isInitialized = false
            pendingCompletion = completion
            player.playWhenReady = false
            player.stop()
            player.clearMediaItems()
            player.setMediaItem(mediaItem(song.uri.toString()))
            player.prepare()
        }
        // Never wait for the main thread here: the caller holds the service lock, and the main
        // thread may be waiting for that same lock
        if (Looper.myLooper() == Looper.getMainLooper()) load.run() else mainHandler.post(load)
    }

    /** The song that goes on right after the current one, with no gap. */
    override fun setNextDataSource(path: String?) {
        onMain(Unit) {
            if (!isInitialized) return@onMain
            val keep = player.currentMediaItemIndex + 1
            if (player.mediaItemCount > keep) {
                player.removeMediaItems(keep, player.mediaItemCount)
            }
            if (path != null && isGapLessPlayback) {
                player.addMediaItem(mediaItem(path))
            }
        }
    }

    override fun start(): Boolean {
        super.start()
        return onMain(false) {
            player.playWhenReady = true
            true
        }
    }

    override fun pause(): Boolean {
        super.pause()
        return onMain(false) {
            player.playWhenReady = false
            true
        }
    }

    override fun stop() {
        super.stop()
        onMain(Unit) {
            pendingCompletion = null
            isInitialized = false
            player.stop()
            player.clearMediaItems()
        }
    }

    override fun release() {
        stop()
        onMain(Unit) { player.release() }
    }

    override val isPlaying: Boolean
        get() = isInitialized && onMain(false) {
            player.playWhenReady && player.playbackState != Player.STATE_ENDED
        }

    override fun duration(): Int = if (!isInitialized) -1 else onMain(-1) {
        val d = player.duration
        if (d == C.TIME_UNSET) -1 else d.toInt()
    }

    override fun position(): Int = if (!isInitialized) -1 else onMain(-1) {
        player.currentPosition.toInt()
    }

    override fun seek(whereto: Int, force: Boolean): Int = onMain(-1) {
        player.seekTo(whereto.toLong())
        whereto
    }

    override fun setVolume(vol: Float): Boolean {
        lastVolume = vol
        return onMain(false) {
            // The 8D pan is done in the audio processor, so only the plain volume goes here
            player.volume = vol.coerceIn(0f, 1f)
            true
        }
    }

    override fun setAudioSessionId(sessionId: Int): Boolean = onMain(false) {
        player.audioSessionId = sessionId
        true
    }

    override val audioSessionId: Int
        get() = if (sessionId != C.AUDIO_SESSION_ID_UNSET) sessionId else onMain(0) { player.audioSessionId }

    override fun setCrossFadeDuration(duration: Int) {}

    override fun setPlaybackSpeedPitch(speed: Float, pitch: Float) {
        onMain(Unit) { player.playbackParameters = PlaybackParameters(speed, pitch) }
    }

    // Required by LocalPlayback's MediaPlayer listeners; this engine does not use MediaPlayer.
    override fun onError(mp: MediaPlayer, what: Int, extra: Int): Boolean = false

    override fun onCompletion(mp: MediaPlayer) {}
}
