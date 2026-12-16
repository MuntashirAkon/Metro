package code.name.monkey.retromusic.karaoke

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.model.Song
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.concurrent.CancellationException

/** What the player's Karaoke menu item does. */
object KaraokeToggle {

    fun toggle(context: Context) {
        val song = MusicPlayerRemote.currentSong
        if (song == Song.emptySong) return
        val app = context.applicationContext
        val running = Karaoke.job
        when {
            Karaoke.isOn(song) -> {
                Karaoke.turnOff(song)
                reload()
                toast(app, app.getString(R.string.karaoke_off))
            }

            Karaoke.liveEnabled(app) -> {
                if (Karaoke.turnOnLive(app, song)) {
                    Karaoke.vocalLevel = 0f
                    reload()
                    toast(app, app.getString(R.string.karaoke_on))
                } else if (running == null) {
                    Karaoke.prepareLive(app, song) { finished -> liveFetched(app, finished, true) }
                    showProgress(context, Karaoke.job ?: return)
                } else {
                    toast(app, app.getString(R.string.karaoke_busy, running.song.title))
                }
            }

            Karaoke.turnOn(app, song) -> {
                // No sliders from the menu: it takes the singing out.
                Karaoke.vocalLevel = 0f
                reload()
                toast(app, app.getString(R.string.karaoke_on))
            }

            running == null -> {
                Karaoke.prepare(app, song) { finished -> onDone(app, finished) }
                showProgress(context, Karaoke.job ?: return)
            }

            running.song.id == song.id && !running.cancelled -> showProgress(context, running)

            else -> toast(app, app.getString(R.string.karaoke_busy, running.song.title))
        }
    }

    /** For work started from the lyrics button: says how it ended. */
    fun report(context: Context, job: Karaoke.Job) {
        val error = job.error
        if (error is CancellationException) return
        if (error != null) {
            toast(context, context.getString(R.string.karaoke_failed, error.localizedMessage ?: error.javaClass.simpleName))
        } else {
            toast(context, context.getString(R.string.karaoke_ready, job.song.title))
        }
    }

    /** The light model is here: live karaoke starts if that song is still playing. */
    fun liveFetched(context: Context, job: Karaoke.Job, silenceVoice: Boolean) {
        if (job.error == null && MusicPlayerRemote.currentSong.id == job.song.id &&
            Karaoke.turnOnLive(context, job.song)
        ) {
            if (silenceVoice) Karaoke.vocalLevel = 0f
            reload()
            toast(context, context.getString(R.string.karaoke_on))
        } else {
            report(context, job)
        }
    }

    private fun onDone(context: Context, job: Karaoke.Job) {
        // Switched over only if that song is still the one playing.
        if (job.error == null && MusicPlayerRemote.currentSong.id == job.song.id &&
            Karaoke.turnOn(context, job.song)
        ) {
            Karaoke.vocalLevel = 0f
            reload()
            toast(context, context.getString(R.string.karaoke_on))
        } else {
            report(context, job)
        }
    }

    private fun reload() {
        MusicPlayerRemote.musicService?.reloadCurrentSource()
    }

    private fun toast(context: Context, text: String) {
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    }

    private fun showProgress(context: Context, job: Karaoke.Job) {
        val padding = (24 * context.resources.displayMetrics.density).toInt()
        val label = TextView(context)
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
            addView(label)
            addView(bar, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.karaoke)
            .setView(content)
            .setPositiveButton(R.string.karaoke_background, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> job.cancelled = true }
            .show()

        val handler = Handler(Looper.getMainLooper())
        val update = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                if (job.finished) {
                    runCatching { dialog.dismiss() }
                    return
                }
                val percent = (job.progress * 100).toInt().coerceIn(0, 100)
                bar.progress = percent
                label.text = context.getString(
                    if (job.stage == Karaoke.Stage.DOWNLOADING) R.string.karaoke_downloading
                    else R.string.karaoke_preparing,
                    percent,
                )
                handler.postDelayed(this, 300)
            }
        }
        update.run()
    }
}
