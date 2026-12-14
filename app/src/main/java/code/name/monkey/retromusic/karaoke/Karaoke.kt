package code.name.monkey.retromusic.karaoke

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import code.name.monkey.retromusic.extensions.uri
import code.name.monkey.retromusic.model.Song
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CancellationException

/**
 * Karaoke versions of songs: made once, kept on the phone, and played in place
 * of the original while turned on for that song.
 */
object Karaoke {
    private const val TAG = "Karaoke"
    private const val MAX_CACHE_BYTES = 300L * 1024 * 1024

    enum class Stage { DOWNLOADING, PREPARING }

    class Job(val song: Song) {
        @Volatile var stage = Stage.PREPARING
        @Volatile var progress = 0f
        @Volatile var cancelled = false
        /** Set once, on the main thread; null with [finished] means it worked. */
        var error: Throwable? = null
        var finished = false
    }

    /** Original uri -> karaoke file, for the songs it is turned on for. */
    private val active = ConcurrentHashMap<String, File>()
    private val main = Handler(Looper.getMainLooper())

    var job: Job? = null
        private set

    /** What the player should open for [path]. */
    fun resolve(path: String): String = active[path]?.takeIf { it.exists() }?.absolutePath ?: path

    fun isOn(song: Song): Boolean = active.containsKey(song.uri.toString())

    fun turnOff(song: Song) {
        active.remove(song.uri.toString())
    }

    /** Turns karaoke on if this song's version is already made. */
    fun turnOnIfReady(context: Context, song: Song): Boolean {
        val file = fileFor(context, song)
        if (!file.exists()) return false
        file.setLastModified(System.currentTimeMillis())
        active[song.uri.toString()] = file
        return true
    }

    private fun fileFor(context: Context, song: Song) =
        File(File(context.filesDir, "karaoke"), "${song.id}-${song.dateModified}.m4a")

    /** Makes the version on a thread of its own; [onDone] runs on the main thread. */
    fun prepare(context: Context, song: Song, onDone: (Job) -> Unit) {
        val app = context.applicationContext
        val current = Job(song)
        job = current
        Thread({
            val lock = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Metro:karaoke")
            lock.acquire(20 * 60 * 1000L)
            val target = fileFor(app, song)
            val part = File(target.path + ".part")
            var failure: Throwable? = null
            try {
                target.parentFile?.mkdirs()
                val checkCancelled = { if (current.cancelled) throw CancellationException() }
                SpleeterModel.open(app, checkCancelled) {
                    current.stage = Stage.DOWNLOADING
                    current.progress = it
                }.use { model ->
                    current.progress = 0f
                    current.stage = Stage.PREPARING
                    KaraokeRenderer(app, model, checkCancelled) { current.progress = it }
                        .render(song.uri, part)
                }
                if (!part.renameTo(target)) throw java.io.IOException("Could not save the file")
                trim(target)
            } catch (e: Throwable) {
                Log.w(TAG, "karaoke failed", e)
                failure = e
            } finally {
                part.delete()
                if (lock.isHeld) lock.release()
            }
            main.post {
                current.error = failure
                current.finished = true
                if (job === current) job = null
                onDone(current)
            }
        }, "karaoke").apply { priority = Thread.NORM_PRIORITY - 1 }.start()
    }

    /** Oldest versions go first once they take too much room. */
    private fun trim(newest: File) {
        val files = newest.parentFile?.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        var total = 0L
        files.forEach { file ->
            total += file.length()
            if (total > MAX_CACHE_BYTES && file != newest && !active.containsValue(file)) file.delete()
        }
    }
}
