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
    private const val MAX_CACHE_BYTES = 500L * 1024 * 1024

    enum class Stage { DOWNLOADING, PREPARING }

    class Job(val song: Song) {
        @Volatile var stage = Stage.PREPARING
        @Volatile var progress = 0f
        @Volatile var cancelled = false
        /** Set once, on the main thread; null with [finished] means it worked. */
        var error: Throwable? = null
        var finished = false
    }

    /** The two files of a separated song. */
    data class Stems(val music: File, val vocals: File)

    /** Original uri -> its stems, for the songs karaoke is on for. */
    private val active = ConcurrentHashMap<String, Stems>()

    /** Songs karaoke is on for in the live way: separated as they play, nothing saved. */
    private val live = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    const val LIVE = "karaoke_live"

    /** Whether a level is below full: only then is anything actually separated. */
    fun lowered(): Boolean = musicLevel < 0.99f || vocalLevel < 0.99f

    fun liveEnabled(context: Context): Boolean =
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).getBoolean(LIVE, false)

    fun isLive(uri: String): Boolean = live.contains(uri)

    private fun lightModelHere(context: Context) =
        File(context.filesDir, "karaoke-model/ready").exists()

    /** True if live karaoke is on now; false if the light model has to be fetched first. */
    fun turnOnLive(context: Context, song: Song): Boolean {
        if (!lightModelHere(context)) return false
        live.add(song.uri.toString())
        return true
    }

    /** Fetches the light model for live karaoke, with progress in [job]. */
    fun prepareLive(context: Context, song: Song, onDone: (Job) -> Unit) {
        val app = context.applicationContext
        val current = Job(song)
        job = current
        Thread({
            var failure: Throwable? = null
            try {
                val checkCancelled = { if (current.cancelled) throw CancellationException() }
                current.stage = Stage.DOWNLOADING
                KaraokeModel.LIGHT.open(app, checkCancelled) { current.progress = it }.close()
            } catch (e: Throwable) {
                Log.w(TAG, "live karaoke failed", e)
                failure = e
            }
            main.post {
                current.error = failure
                current.finished = true
                if (job === current) job = null
                onDone(current)
            }
        }, "karaoke-model").start()
    }

    /** The levels the two parts are mixed at, 0..1. */
    @Volatile var musicLevel = 1f
    @Volatile var vocalLevel = 1f
    private val main = Handler(Looper.getMainLooper())

    var job: Job? = null
        private set

    fun isActive(uri: String): Boolean = activeStems(uri) != null || isLive(uri)

    fun activeStems(uri: String): Stems? =
        active[uri]?.takeIf { it.music.exists() && it.vocals.exists() }

    fun isOn(song: Song): Boolean = isActive(song.uri.toString())

    /** Another model was chosen: songs go back to the original until asked again. */
    fun modelChanged() {
        active.clear()
        live.clear()
    }

    fun turnOff(song: Song) {
        active.remove(song.uri.toString())
        live.remove(song.uri.toString())
    }

    /** Stems that could not be played. */
    fun discard(stems: Stems) {
        active.entries.removeAll { it.value == stems }
        stems.music.delete()
        stems.vocals.delete()
    }

    fun isReady(context: Context, song: Song): Boolean =
        filesFor(context, song, KaraokeModel.chosen(context))
            .let { it.music.exists() && it.vocals.exists() }

    /** Turns karaoke on if this song has already been separated. */
    fun turnOn(context: Context, song: Song): Boolean {
        if (!isReady(context, song)) return false
        val stems = filesFor(context, song, KaraokeModel.chosen(context))
        stems.music.setLastModified(System.currentTimeMillis())
        stems.vocals.setLastModified(System.currentTimeMillis())
        active[song.uri.toString()] = stems
        return true
    }

    private fun filesFor(context: Context, song: Song, model: KaraokeModel): Stems {
        val directory = File(context.filesDir, "karaoke")
        val name = "${song.id}-${song.dateModified}${model.suffix}"
        return Stems(File(directory, "$name.music.m4a"), File(directory, "$name.vocals.m4a"))
    }

    /** Makes the version on a thread of its own; [onDone] runs on the main thread. */
    fun prepare(context: Context, song: Song, onDone: (Job) -> Unit) {
        val app = context.applicationContext
        val current = Job(song)
        job = current
        val chosen = KaraokeModel.chosen(app)
        Thread({
            val lock = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Metro:karaoke")
            lock.acquire(60 * 60 * 1000L)
            val target = filesFor(app, song, chosen)
            val music = File(target.music.path + ".part")
            val vocals = File(target.vocals.path + ".part")
            var failure: Throwable? = null
            try {
                target.music.parentFile?.mkdirs()
                val checkCancelled = { if (current.cancelled) throw CancellationException() }
                chosen.open(app, checkCancelled) {
                    current.stage = Stage.DOWNLOADING
                    current.progress = it
                }.use { model ->
                    current.progress = 0f
                    current.stage = Stage.PREPARING
                    KaraokeRenderer(app, model, checkCancelled) { current.progress = it }
                        .render(song.uri, music, vocals)
                }
                if (!music.renameTo(target.music) || !vocals.renameTo(target.vocals)) {
                    throw java.io.IOException("Could not save the files")
                }
                trim(target)
            } catch (e: Throwable) {
                Log.w(TAG, "karaoke failed", e)
                failure = e
            } finally {
                music.delete()
                vocals.delete()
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

    /** Oldest songs go first once they take too much room. */
    private fun trim(newest: Stems) {
        val files = newest.music.parentFile?.listFiles() ?: return
        // Left by the first version of karaoke, which kept one file.
        files.filter { !it.name.endsWith(".music.m4a") && !it.name.endsWith(".vocals.m4a") }
            .forEach { if (!it.name.endsWith(".part")) it.delete() }
        var total = 0L
        files.filter { it.name.endsWith(".music.m4a") }
            .sortedByDescending { it.lastModified() }
            .forEach { music ->
                val stems = Stems(music, File(music.path.removeSuffix(".music.m4a") + ".vocals.m4a"))
                total += stems.music.length() + stems.vocals.length()
                if (total > MAX_CACHE_BYTES && stems != newest && !active.containsValue(stems)) {
                    stems.music.delete()
                    stems.vocals.delete()
                }
            }
    }
}
