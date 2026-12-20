package code.name.monkey.retromusic.service

import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.audiofx.EnvironmentalReverb
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/**
 * The Reverb and 8D sliders of the effects panel.
 *
 * Reverb is one global aux reverb that every player (MediaPlayer or AudioTrack) sends part of its
 * signal to. 8D is an automatic pan: the left and right volume swing slowly around the listener,
 * and every player multiplies its volume by [left] and [right].
 */
object SpatialFx {

    private const val PERIOD_MS = 8000.0
    private const val MAX_SIDE_CUT = 0.9f
    private const val FAST_TICK_MS = 40L
    private const val IDLE_TICK_MS = 400L

    @Volatile
    var reverbLevel = 0
        private set

    @Volatile
    var eightDLevel = 0
        private set

    /** Called on the main thread on every tick; returns true while music is playing. */
    var refresh: (() -> Boolean)? = null

    /** Called once on the main thread when this device refuses the reverb effect. */
    var onReverbUnsupported: (() -> Unit)? = null

    private var reverb: EnvironmentalReverb? = null
    private var reverbBroken = false
    private var reverbWarned = false
    private val players = Collections.newSetFromMap(WeakHashMap<MediaPlayer, Boolean>())
    private val tracks = Collections.newSetFromMap(WeakHashMap<AudioTrack, Boolean>())
    private val handler = Handler(Looper.getMainLooper())
    private var looping = false

    private val tick = object : Runnable {
        override fun run() {
            val playing = runCatching { refresh?.invoke() }.getOrNull() ?: false
            if (eightDLevel > 0) {
                handler.postDelayed(this, if (playing) FAST_TICK_MS else IDLE_TICK_MS)
            } else {
                looping = false
            }
        }
    }

    fun left(): Float = pan().first

    fun right(): Float = pan().second

    private fun pan(): Pair<Float, Float> {
        val depth = eightDLevel / 100f
        if (depth <= 0f) return 1f to 1f
        val t = (SystemClock.elapsedRealtime() % PERIOD_MS.toLong()) / PERIOD_MS
        val p = sin(2 * PI * t).toFloat() * depth
        return (1f - max(0f, p) * MAX_SIDE_CUT) to (1f - max(0f, -p) * MAX_SIDE_CUT)
    }

    @Synchronized
    fun setLevels(reverb: Int, eightD: Int) {
        val reverbChanged = reverb != reverbLevel
        reverbLevel = reverb.coerceIn(0, 100)
        eightDLevel = eightD.coerceIn(0, 100)
        if (reverbChanged) applyReverbLevel()
        if (!looping) {
            looping = true
            handler.post(tick)
        }
    }

    @Synchronized
    fun attach(player: MediaPlayer) {
        players.add(player)
        if (reverbLevel <= 0 && reverb == null) return
        val effect = ensureReverb() ?: return
        runCatching {
            player.attachAuxEffect(effect.id)
            player.setAuxEffectSendLevel(sendLevel())
        }
    }

    @Synchronized
    fun attach(track: AudioTrack) {
        tracks.add(track)
        if (reverbLevel <= 0 && reverb == null) return
        val effect = ensureReverb() ?: return
        runCatching {
            track.attachAuxEffect(effect.id)
            track.setAuxEffectSendLevel(sendLevel())
        }
    }

    private fun sendLevel() = reverbLevel / 100f

    private fun applyReverbLevel() {
        if (reverbLevel > 0) {
            val effect = ensureReverb() ?: return
            players.toList().forEach {
                runCatching {
                    it.attachAuxEffect(effect.id)
                    it.setAuxEffectSendLevel(sendLevel())
                }
            }
            tracks.toList().forEach {
                runCatching {
                    it.attachAuxEffect(effect.id)
                    it.setAuxEffectSendLevel(sendLevel())
                }
            }
        } else {
            players.toList().forEach { runCatching { it.setAuxEffectSendLevel(0f) } }
            tracks.toList().forEach { runCatching { it.setAuxEffectSendLevel(0f) } }
        }
    }

    private fun ensureReverb(): EnvironmentalReverb? {
        reverb?.let { return it }
        if (reverbBroken) return null
        return try {
            EnvironmentalReverb(0, 0).also {
                // A big, smooth hall: this is the "slowed + reverb" sound.
                it.decayTime = 2800
                it.decayHFRatio = 700
                it.density = 1000
                it.diffusion = 1000
                it.reverbLevel = 0
                it.reverbDelay = 40
                it.reflectionsLevel = -1200
                it.reflectionsDelay = 20
                it.roomLevel = 0
                it.roomHFLevel = -300
                it.enabled = true
                reverb = it
            }
        } catch (e: Throwable) {
            e.printStackTrace()
            reverbBroken = true
            if (!reverbWarned) {
                reverbWarned = true
                handler.post { onReverbUnsupported?.invoke() }
            }
            null
        }
    }
}
