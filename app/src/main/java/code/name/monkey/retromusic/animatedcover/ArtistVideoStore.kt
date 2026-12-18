/*
 * Keeps the artist header video on the device, the way the album page does it:
 *  - the whole HLS video is downloaded once into the same permanent ExoPlayer cache the album
 *    page uses (filesDir, so "clear cache" does not remove it) and then plays offline;
 *  - the video's first picture is saved as a JPEG, and the artist page shows that picture as the
 *    header at once, so the page does not wait for the video. The video fades in over it.
 *
 * What is stored for an artist: the video address (the quality that was downloaded), whether the
 * download finished, and Apple's colour for the first picture. Nothing here goes stale on its
 * own: the entry stays until the address changes or stops working.
 */
package code.name.monkey.retromusic.animatedcover

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.LruCache
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.offline.HlsDownloader
import code.name.monkey.retromusic.fragments.albums.AlbumDetailsFragment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale

@androidx.annotation.OptIn(UnstableApi::class)
object ArtistVideoStore {

    private const val PREFS = "artist_video_store"

    /** [url] is the master playlist until the download picks one quality, then that quality. */
    class Entry(
        val url: String,
        val master: String,
        val ready: Boolean,
        val background: Int?,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val posterMemory = LruCache<String, Bitmap>(2)

    /** A file-name-safe key for an artist (the name is not safe to use as it is). */
    fun keyFor(name: String): String {
        val normalized = name.trim().lowercase(Locale.ROOT)
        return MessageDigest.getInstance("SHA-1").digest(normalized.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    // ------------------------------------------------------------------ entries

    fun entry(context: Context, key: String): Entry? {
        val raw = prefs(context).getString("v_$key", null) ?: return null
        return try {
            val o = JSONObject(raw)
            Entry(
                url = o.getString("url"),
                master = o.getString("master"),
                ready = o.optBoolean("ready", false),
                background = if (o.has("bg")) o.getInt("bg") else null,
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun write(context: Context, key: String, e: Entry) {
        val o = JSONObject()
            .put("url", e.url)
            .put("master", e.master)
            .put("ready", e.ready)
        e.background?.let { o.put("bg", it) }
        prefs(context).edit().putString("v_$key", o.toString()).apply()
    }

    /**
     * The artist has this video (found online). Saves it and starts the download in the
     * background if it is not complete yet. A different address than before means a new video:
     * the old picture and download are dropped.
     */
    fun remember(context: Context, key: String, masterUrl: String, background: Int?) {
        val app = context.applicationContext
        val existing = entry(app, key)
        if (existing != null && existing.master == masterUrl) {
            if (existing.background != background && background != null) {
                write(app, key, Entry(existing.url, existing.master, existing.ready, background))
            }
        } else {
            posterFile(app, key).delete()
            posterMemory.remove(key)
            write(app, key, Entry(masterUrl, masterUrl, false, background))
        }
        ensureDownloaded(app, key)
    }

    /** The saved address stopped working (404/403): forget it so it is fetched again. */
    fun forget(context: Context, key: String) {
        val app = context.applicationContext
        prefs(app).edit().remove("v_$key").apply()
        posterFile(app, key).delete()
        posterMemory.remove(key)
    }

    // ------------------------------------------------------------------ download

    /**
     * Downloads the whole video (playlist and all pieces) into the permanent cache, in the
     * background and not tied to any page, so leaving the page does not stop it. Offline: it
     * simply fails and is tried again the next time the page is opened.
     */
    fun ensureDownloaded(context: Context, key: String) {
        val app = context.applicationContext
        val e = entry(app, key) ?: return
        if (e.ready) return
        if (!inFlight.add(key)) return
        scope.launch {
            try {
                val variant = AlbumDetailsFragment.sharedResolveVariant(
                    e.master, app.resources.displayMetrics.widthPixels
                )
                HlsDownloader(MediaItem.fromUri(variant), AlbumDetailsFragment.sharedCacheFactory(app))
                    .download(null)
                val current = entry(app, key)
                if (current != null && current.master == e.master) {
                    write(app, key, Entry(variant, current.master, true, current.background))
                }
            } catch (ex: Exception) {
                ex.printStackTrace() // most likely offline; tried again next time
            } finally {
                inFlight.remove(key)
            }
        }
    }

    // ------------------------------------------------------------------ first picture

    private fun posterFile(context: Context, key: String): File =
        File(File(context.applicationContext.filesDir, "artist_posters"), "$key.jpg")

    fun hasPoster(context: Context, key: String): Boolean {
        val f = posterFile(context, key)
        return f.exists() && f.length() > 0
    }

    /** The saved first picture, decoded no larger than [maxSide] px (and kept in memory). */
    fun loadPoster(context: Context, key: String, maxSide: Int): Bitmap? {
        posterMemory.get(key)?.let { return it }
        val file = posterFile(context, key)
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val bitmap = BitmapFactory.decodeFile(
            file.path, BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return null
        posterMemory.put(key, bitmap)
        return bitmap
    }

    /**
     * Saves the first picture of the video. Call from a background thread. A black picture (the
     * video has not drawn yet) is not saved. Returns true when a picture was saved.
     */
    fun savePoster(context: Context, key: String, frame: Bitmap): Boolean {
        if (isMostlyBlack(frame)) return false
        val app = context.applicationContext
        if (entry(app, key) == null) return false
        val file = posterFile(app, key)
        return try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "$key.tmp")
            FileOutputStream(tmp).use { frame.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            if (!tmp.renameTo(file)) {
                tmp.delete()
                return false
            }
            posterMemory.remove(key)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            file.delete()
            false
        }
    }

    private fun isMostlyBlack(bitmap: Bitmap): Boolean {
        val stepX = maxOf(bitmap.width / 12, 1)
        val stepY = maxOf(bitmap.height / 12, 1)
        var sum = 0L
        var count = 0
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val c = bitmap.getPixel(x, y)
                sum += (Color.red(c) + Color.green(c) + Color.blue(c)) / 3
                count++
                x += stepX
            }
            y += stepY
        }
        return count == 0 || sum / count < 8
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
