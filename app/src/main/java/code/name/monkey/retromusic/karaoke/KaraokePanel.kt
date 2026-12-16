package code.name.monkey.retromusic.karaoke

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.TextView
import android.widget.Toast
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.model.Song

/**
 * The karaoke button beside the lyrics, and the two levels it opens.
 *
 * A tap on a song not separated yet starts the work: the button pulses like the
 * translate button and counts the percentage. Once done, a tap opens the
 * levels of the voice and of the music.
 */
class KaraokePanel(
    private val button: View,
    private val icon: View,
    private val percent: TextView,
    private val levels: View,
    private val vocals: KaraokeLevelView,
    private val music: KaraokeLevelView,
) {
    private val context = button.context
    private var pulse: ObjectAnimator? = null
    private var expanded = false
    private var shownSongId = -1L

    private val tick = Runnable { update() }
    private val collapse = Runnable { setExpanded(false) }

    /** Whether the lyrics are on screen; the button is only there then. */
    var panelVisible = false
        set(value) {
            field = value
            if (!value) setExpanded(false)
            update()
        }

    init {
        button.setOnClickListener { tap() }
        // A long press stops a separation that is running.
        button.setOnLongClickListener {
            val job = runningJob()
            if (job != null) {
                job.cancelled = true
                toast(context.getString(R.string.karaoke_cancelled))
            }
            job != null
        }
        vocals.setIcon(R.drawable.ic_mic)
        music.setIcon(R.drawable.ic_audiotrack)
        vocals.onChanged = {
            Karaoke.vocalLevel = it
            update()
        }
        music.onChanged = {
            Karaoke.musicLevel = it
            update()
        }
        val hold: (Boolean) -> Unit = { touching ->
            button.removeCallbacks(collapse)
            if (!touching) button.postDelayed(collapse, IDLE_MS)
        }
        vocals.onTouching = hold
        music.onTouching = hold
        button.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = update()
            override fun onViewDetachedFromWindow(v: View) = release()
        })
    }

    fun onSongChanged() {
        if (MusicPlayerRemote.currentSong.id != shownSongId) setExpanded(false)
        update()
    }

    fun release() {
        button.removeCallbacks(tick)
        button.removeCallbacks(collapse)
        stopPulse()
    }

    private fun runningJob(): Karaoke.Job? = Karaoke.job?.takeIf {
        it.song.id == MusicPlayerRemote.currentSong.id && !it.cancelled
    }

    private fun tap() {
        val song = MusicPlayerRemote.currentSong
        if (song == Song.emptySong) return
        if (runningJob() != null) return
        if (expanded) {
            setExpanded(false)
            return
        }
        if (Karaoke.isOn(song)) {
            setExpanded(true)
        } else if (Karaoke.liveEnabled(context)) {
            if (Karaoke.turnOnLive(context, song)) {
                MusicPlayerRemote.musicService?.reloadCurrentSource()
                setExpanded(true)
            } else {
                val other = Karaoke.job
                if (other != null) {
                    toast(context.getString(R.string.karaoke_busy, other.song.title))
                    return
                }
                val app = context.applicationContext
                Karaoke.prepareLive(app, song) { job -> KaraokeToggle.liveFetched(app, job, false) }
            }
        } else if (Karaoke.turnOn(context, song)) {
            MusicPlayerRemote.musicService?.reloadCurrentSource()
            setExpanded(true)
        } else {
            val other = Karaoke.job
            if (other != null) {
                toast(context.getString(R.string.karaoke_busy, other.song.title))
                return
            }
            val app = context.applicationContext
            Karaoke.prepare(app, song) { job -> KaraokeToggle.report(app, job) }
        }
        update()
    }

    private fun setExpanded(value: Boolean) {
        if (value == expanded) return
        expanded = value
        button.removeCallbacks(collapse)
        levels.animate().cancel()
        if (value) {
            vocals.level = Karaoke.vocalLevel
            music.level = Karaoke.musicLevel
            levels.visibility = View.VISIBLE
            levels.alpha = 0f
            levels.scaleY = 0.6f
            levels.post { levels.pivotY = levels.height.toFloat() }
            levels.animate().alpha(1f).scaleY(1f).setDuration(220).withEndAction(null).start()
            button.postDelayed(collapse, IDLE_MS)
        } else {
            levels.animate().alpha(0f).scaleY(0.6f).setDuration(160)
                .withEndAction { levels.visibility = View.GONE }.start()
        }
    }

    private fun update() {
        button.removeCallbacks(tick)
        val song = MusicPlayerRemote.currentSong
        shownSongId = song.id
        button.visibility = if (panelVisible && song != Song.emptySong) View.VISIBLE else View.GONE
        val job = runningJob()
        if (job != null) {
            startPulse()
            icon.visibility = View.INVISIBLE
            percent.visibility = View.VISIBLE
            percent.text = context.getString(
                R.string.karaoke_percent, (job.progress * 100).toInt().coerceIn(0, 100)
            )
        } else {
            stopPulse()
            icon.visibility = View.VISIBLE
            percent.visibility = View.GONE
            // Lit while a level is lowered; dark otherwise (and nothing is separated).
            button.alpha = if (Karaoke.isOn(song) && Karaoke.lowered()) 1f else 0.4f
        }
        // Polled: the work may be started or finished elsewhere.
        if (panelVisible) button.postDelayed(tick, if (job != null) 250 else 1000)
    }

    private fun startPulse() {
        if (pulse?.isRunning == true) return
        pulse = ObjectAnimator.ofPropertyValuesHolder(
            button,
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.35f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.88f, 1.1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.88f, 1.1f)
        ).apply {
            duration = 650
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopPulse() {
        pulse?.cancel()
        pulse = null
        button.scaleX = 1f
        button.scaleY = 1f
    }

    private fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    private companion object {
        const val IDLE_MS = 5_000L
    }
}
