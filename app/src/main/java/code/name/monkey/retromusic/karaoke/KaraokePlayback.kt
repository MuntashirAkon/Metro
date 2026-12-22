package code.name.monkey.retromusic.karaoke

import android.content.Context
import code.name.monkey.retromusic.extensions.uri
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.service.playback.Playback

/**
 * The player the service sees: [engine] (the usual one) for songs as they
 * are, a [StemPlayer] for those karaoke is on for.
 */
class KaraokePlayback(context: Context, val engine: Playback) : Playback {

    private val stems = StemPlayer(context)
    private var current: Playback = engine

    val isOnStems get() = current === stems

    override var callbacks: Playback.PlaybackCallbacks?
        get() = engine.callbacks
        set(value) {
            engine.callbacks = value
            stems.callbacks = value
        }

    override val isInitialized get() = current.isInitialized
    override val isPlaying get() = current.isPlaying
    override val audioSessionId get() = engine.audioSessionId

    override fun setDataSource(song: Song, force: Boolean, completion: (success: Boolean) -> Unit) {
        if (Karaoke.isActive(song.uri.toString())) {
            if (current === engine) {
                // Paused and emptied, so it cannot go on to a next song by itself.
                if (engine.isPlaying) engine.pause()
                if (engine.isInitialized) engine.setNextDataSource(null)
                engine.stop()
                current = stems
            }
            stems.sessionId = engine.audioSessionId
            stems.setDataSource(song, force, completion)
        } else {
            val leaving = current === stems
            if (leaving) {
                stems.stop()
                current = engine
                engine.setPlaybackSpeedPitch(stems.speed, stems.pitch)
            }
            engine.setDataSource(song, force || leaving, completion)
        }
    }

    override fun setNextDataSource(path: String?) {
        if (current !== engine) return
        // A karaoke song is not handed to the usual player ahead of time: it
        // comes through setDataSource when this one ends.
        engine.setNextDataSource(if (path != null && Karaoke.isActive(path)) null else path)
    }

    override fun start() = current.start()
    override fun pause() = current.pause()
    override fun stop() = current.stop()

    override fun release() {
        stems.release()
        engine.release()
    }

    override fun duration() = current.duration()
    override fun position() = current.position()
    override fun seek(whereto: Int, force: Boolean) = current.seek(whereto, force)
    override fun setVolume(vol: Float) = current.setVolume(vol)
    override fun refreshSpatialEffects() {
        engine.refreshSpatialEffects()
    }
    override fun setAudioSessionId(sessionId: Int) = engine.setAudioSessionId(sessionId)
    override fun setCrossFadeDuration(duration: Int) = engine.setCrossFadeDuration(duration)

    override fun setPlaybackSpeedPitch(speed: Float, pitch: Float) {
        stems.setPlaybackSpeedPitch(speed, pitch)
        // Always, so the usual player is right when a song without karaoke comes next
        engine.setPlaybackSpeedPitch(speed, pitch)
    }
}
