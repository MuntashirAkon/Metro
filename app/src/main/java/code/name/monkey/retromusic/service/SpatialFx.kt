package code.name.monkey.retromusic.service

import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.audiofx.EnvironmentalReverb
import android.media.audiofx.PresetReverb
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

    @Volatile
    var echoLevel = 0
        private set

    /** Called on the main thread on every tick; returns true while music is playing. */
    var refresh: (() -> Boolean)? = null

    /** Called once on the main thread when this device refuses the reverb effect. */
    var onReverbUnsupported: ((String) -> Unit)? = null

    private var env: EnvironmentalReverb? = null
    private var preset: PresetReverb? = null

    /** 0 = preset reverb is global (aux); > 0 = it is an insert effect on that audio session. */
    private var presetSession = 0
    private var reverbBroken = false
    private var reverbWarned = false
    private val players = Collections.newSetFromMap(WeakHashMap<MediaPlayer, Boolean>())
    private val tracks = Collections.newSetFromMap(WeakHashMap<AudioTrack, Boolean>())
    private val handler = Handler(Looper.getMainLooper())
    private var looping = false

    private val tick = object : Runnable {
        override fun run() {
            if (reverbLevel > 0 && preset != null && presetSession != 0 &&
                presetSession != (sessionProvider?.invoke() ?: 0)
            ) {
                releaseReverb()
                applyReverbLevel()
            }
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
    fun setLevels(reverb: Int, eightD: Int, echo: Int = echoLevel) {
        val reverbChanged = reverb != reverbLevel
        reverbLevel = reverb.coerceIn(0, 100)
        eightDLevel = eightD.coerceIn(0, 100)
        echoLevel = echo.coerceIn(0, 100)
        if (reverbChanged) applyReverbLevel()
        if (!looping) {
            looping = true
            handler.post(tick)
        }
    }

    /** Supplies the audio session the players use (only needed for the insert fallback). */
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

    private fun auxId(): Int? = env?.id ?: preset?.takeIf { presetSession == 0 }?.id

    /** The Environmental reverb has its own wet level; the preset one is mixed by the send level. */
    private fun sendLevel(): Float = when {
        reverbLevel <= 0 -> 0f
        env != null -> 1f
        else -> reverbLevel / 100f
    }

    private fun sendTo(player: MediaPlayer) {
        runCatching {
            val id = auxId() ?: return
            player.attachAuxEffect(id)
            player.setAuxEffectSendLevel(sendLevel())
        }
    }

    private fun sendTo(track: AudioTrack) {
        runCatching {
            val id = auxId() ?: return
            track.attachAuxEffect(id)
            track.setAuxEffectSendLevel(sendLevel())
        }
    }

    private fun releaseReverb() {
        runCatching { env?.release() }
        runCatching { preset?.release() }
        env = null
        preset = null
        presetSession = 0
    }

    private fun applyReverbLevel() {
        // The ExoPlayer engine does its own reverb; the system one is only for MediaPlayer/AudioTrack
        if (reverbLevel > 0 && (players.isNotEmpty() || tracks.isNotEmpty())) ensureReverb()
        env?.let { e ->
            runCatching {
                if (reverbLevel <= 0) {
                    e.enabled = false
                } else {
                    // Wet level: -3000 mB (faint) up to 0 mB (full) over the slider.
                    e.reverbLevel = (-3000 + reverbLevel * 30).toShort()
                    e.reflectionsLevel = (-3200 + reverbLevel * 20).toShort()
                    e.enabled = true
                }
            }
        }
        preset?.let { p ->
            runCatching {
                if (reverbLevel <= 0) {
                    p.enabled = false
                } else {
                    p.preset = PresetReverb.PRESET_LARGEHALL
                    p.enabled = true
                }
            }
        }
        players.toList().forEach { sendTo(it) }
        tracks.toList().forEach { sendTo(it) }
    }

    private fun code(e: Throwable): String =
        Regex("Error: ?(-?\\d+)").find(e.message ?: "")?.groupValues?.get(1)
            ?: e.javaClass.simpleName

    /**
     * Tries, in order: Environmental reverb on the output mix, Preset reverb on the output mix
     * (both are auxiliary effects fed by attachAuxEffect) and finally Preset reverb as an insert
     * effect on the player's own session (on/off only). Some devices only ship one of them.
     */
    private fun ensureReverb() {
        if (env != null || preset != null || reverbBroken) return
        val problems = mutableListOf<String>()
        try {
            env = EnvironmentalReverb(0, 0).also {
                // A big, smooth hall: this is the "slowed + reverb" sound.
                it.decayTime = 2800
                it.decayHFRatio = 700
                it.density = 1000
                it.diffusion = 1000
                it.reverbDelay = 40
                it.reflectionsDelay = 20
                it.roomLevel = 0
                it.roomHFLevel = -300
            }
            return
        } catch (e: Throwable) {
            runCatching { env?.release() }
            env = null
            problems += "env-aux " + code(e)
        }
        try {
            preset = PresetReverb(0, 0)
            presetSession = 0
            return
        } catch (e: Throwable) {
            preset = null
            problems += "preset-aux " + code(e)
        }
        val session = sessionProvider?.invoke() ?: 0
        if (session <= 0) return // no player yet: try again later
        try {
            preset = PresetReverb(0, session)
            presetSession = session
            return
        } catch (e: Throwable) {
            preset = null
            problems += "preset-insert " + code(e)
        }
        reverbBroken = true
        android.util.Log.e("SpatialFx", "reverb init failed: $problems")
        if (!reverbWarned) {
            reverbWarned = true
            val why = problems.joinToString(" | ")
            handler.post { onReverbUnsupported?.invoke(why) }
        }
    }
}
