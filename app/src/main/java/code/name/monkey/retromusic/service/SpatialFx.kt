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
    var onReverbUnsupported: ((String) -> Unit)? = null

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

    /** Not used by the reverb any more (it is global); kept because callers still set it. */
    var sessionProvider: (() -> Int)? = null

    /** Sends this player's signal to the global reverb. Call it after every prepare. */
    @Synchronized
    fun attach(player: MediaPlayer) {
        players.add(player)
        if (reverbLevel > 0) ensureReverb()
        sendTo(player)
    }

    @Synchronized
    fun attach(track: AudioTrack) {
        tracks.add(track)
        if (reverbLevel > 0) ensureReverb()
        sendTo(track)
    }

    private fun sendTo(player: MediaPlayer) {
        runCatching {
            val effect = reverb
            if (effect != null && reverbLevel > 0) {
                player.attachAuxEffect(effect.id)
                player.setAuxEffectSendLevel(1f)
            } else {
                player.setAuxEffectSendLevel(0f)
            }
        }
    }

    private fun sendTo(track: AudioTrack) {
        runCatching {
            val effect = reverb
            if (effect != null && reverbLevel > 0) {
                track.attachAuxEffect(effect.id)
                track.setAuxEffectSendLevel(1f)
            } else {
                track.setAuxEffectSendLevel(0f)
            }
        }
    }

    private fun applyReverbLevel() {
        val effect = if (reverbLevel > 0) ensureReverb() else reverb
        if (effect != null) {
            runCatching {
                if (reverbLevel <= 0) {
                    effect.enabled = false
                } else {
                    // Wet level: -3000 mB (faint) up to 0 mB (full) over the slider.
                    effect.reverbLevel = (-3000 + reverbLevel * 30).toShort()
                    effect.reflectionsLevel = (-3200 + reverbLevel * 20).toShort()
                    effect.enabled = true
                }
            }
        }
        players.toList().forEach { sendTo(it) }
        tracks.toList().forEach { sendTo(it) }
    }

    /**
     * EnvironmentalReverb is an AUXILIARY effect: Android only allows it on the output mix
     * (session 0) and it has to be fed with attachAuxEffect() + setAuxEffectSendLevel().
     * Creating it on the player's own session (as an insert effect) is refused by most devices.
     */
    private fun ensureReverb(): EnvironmentalReverb? {
        if (reverb != null) return reverb
        if (reverbBroken) return null
        return try {
            EnvironmentalReverb(0, 0).also {
                // A big, smooth hall: this is the "slowed + reverb" sound.
                it.decayTime = 2800
                it.decayHFRatio = 700
                it.density = 1000
                it.diffusion = 1000
                it.reverbDelay = 40
                it.reflectionsDelay = 20
                it.roomLevel = 0
                it.roomHFLevel = -300
                reverb = it
            }
        } catch (e: Throwable) {
            e.printStackTrace()
            reverbBroken = true
            if (!reverbWarned) {
                reverbWarned = true
                val code = Regex("Error: ?(-?\\d+)").find(e.message ?: "")?.groupValues?.get(1)
                val found = runCatching {
                    android.media.audiofx.AudioEffect.queryEffects()
                        ?.filter {
                            it.type == android.media.audiofx.AudioEffect.EFFECT_TYPE_ENV_REVERB ||
                                it.type == android.media.audiofx.AudioEffect.EFFECT_TYPE_PRESET_REVERB
                        }?.map { it.name }
                }.getOrNull()
                android.util.Log.e("SpatialFx", "reverb init failed: ${e.message}", e)
                val why = "code=${code ?: "?"} | reverb effects on device: " +
                    (found?.takeIf { it.isNotEmpty() }?.joinToString() ?: "none")
                handler.post { onReverbUnsupported?.invoke(why) }
            }
            null
        }
    }
}
