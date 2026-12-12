/*
 * What Apple Music's artist page shows at the top besides the photograph: the artist's title
 * logo (the name in the artist's own lettering, a transparent PNG), for some artists a looping
 * video, and Apple's own colours for that picture.
 *
 * The way of finding them comes from BitChord (kushagrasinghx/BitChord, GPL-3.0): the iTunes
 * search API turns the name into an Apple Music artist, and the artist's own music.apple.com
 * page carries the header art in the JSON it embeds for hydration. No token is needed. That
 * JSON is not an API Apple publishes, so every surprise is treated as "nothing found".
 * Keep the GPL-3.0 attribution if you publish this.
 *
 * A name is not an identity: Apple can have another artist with the same name. A same-named
 * Apple artist is only taken when the songs or albums that Apple lists for it share a title with
 * the artist's songs or albums in the local library.
 */
package code.name.monkey.retromusic.animatedcover

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit

class AppleArtistArtResolver private constructor(context: Context) {

    /**
     * [logoUrl] is a transparent PNG (null for the many artists without one), [logoAspect] its
     * width over its height. [videoUrl] is an HLS playlist (null for most artists).
     * [background] and [accent] are Apple's colours (ARGB) for the video's first picture, or
     * for the photograph when there is no video; null when Apple gives none.
     */
    data class Art(
        val logoUrl: String?,
        val logoAspect: Float,
        val videoUrl: String?,
        val background: Int?,
        val accent: Int?,
    )

    private class Hit(val art: Art?)

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val memory = object : LinkedHashMap<String, Hit>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Hit>) = size > 64
    }
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    init {
        prune()
    }

    /**
     * The header art of the artist [name], or null when Apple has no logo or video for it, or
     * none that provably belongs to this artist ([titles]: the artist's song and album titles in
     * the library; with none, nothing can be proved). Settled answers are saved; failures not.
     */
    suspend fun resolve(name: String, titles: Collection<String>): Art? =
        withContext(Dispatchers.IO) {
            val key = matchKey(name)
            if (key.isEmpty() || isUnknown(name)) return@withContext null
            readCache(key)?.let { return@withContext it.art }
            val titleKeys = titles.mapNotNullTo(HashSet()) { titleKey(it) }
            if (titleKeys.isEmpty()) return@withContext null
            try {
                val art = lookup(name, key, titleKeys) ?: return@withContext null
                writeCache(key, art.art)
                art.art
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "lookup failed: ${e.javaClass.simpleName}")
                null
            }
        }

    /** A [Hit] for a settled answer (found or really not there), null for a failed request. */
    private fun lookup(name: String, key: String, titleKeys: Set<String>): Hit? {
        val search = get(
            "https://itunes.apple.com/search?term=${URLEncoder.encode(name, "UTF-8")}" +
                "&entity=musicArtist&limit=5",
            MAX_JSON
        ) ?: return null
        val results = JSONObject(search).optJSONArray("results") ?: JSONArray()
        var page: String? = null
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            if (matchKey(r.optString("artistName")) != key) continue
            val id = r.optLong("artistId").takeIf { it > 0 } ?: continue
            // Every same-named candidate is checked, not just the first: the one Apple ranks
            // highest is often the wrong one of two.
            if (!sharesTitles(id, titleKeys)) continue
            page = r.optString("artistLinkUrl").substringBefore('?').takeIf { it.isNotBlank() }
                ?: "https://music.apple.com/us/artist/$id"
            break
        }
        if (page == null) return Hit(null)
        val html = get(page, MAX_HTML) ?: return null
        return Hit(parse(html))
    }

    /** Whether Apple artist [id] has a song or album whose title key is in [keys]. */
    private fun sharesTitles(id: Long, keys: Set<String>): Boolean {
        val body = get("https://itunes.apple.com/lookup?id=$id&entity=song&limit=200", MAX_JSON)
            ?: return false
        val rows = JSONObject(body).optJSONArray("results") ?: return false
        for (i in 0 until rows.length()) {
            val o = rows.optJSONObject(i) ?: continue
            for (field in listOf("trackName", "collectionName")) {
                val k = titleKey(o.optString(field)) ?: continue
                if (k in keys) return true
            }
        }
        return false
    }

    private fun parse(html: String): Art? {
        val marker = html.indexOf("id=\"serialized-server-data\"")
        if (marker < 0) return null
        val start = html.indexOf('>', marker) + 1
        val end = html.indexOf("</script>", start)
        if (start <= 0 || end < 0) return null
        val header = findHeader(JSONObject("{\"d\":${html.substring(start, end)}}").get("d")) ?: return null

        // Absent for most artists: the key is there and null.
        val logo = header.optJSONObject("artistLogo")?.optJSONObject("dictionary")
        val hero = (header.optJSONObject("artwork") ?: header.optJSONObject("colorBackdropArtwork"))
            ?.optJSONObject("dictionary")

        val logoW = logo?.optInt("width") ?: 0
        val logoH = logo?.optInt("height") ?: 0
        val logoUrl = if (logo != null && logoW > 0 && logoH > 0) {
            logo.optString("url").fill(LOGO_WIDTH, (LOGO_WIDTH.toLong() * logoH / logoW).toInt(), "png")
        } else {
            null
        }

        val motion = header.optJSONObject("videoArtwork")?.optJSONObject("dictionary")
        val clip = motion?.let { m ->
            m.optJSONObject("motionArtistSquare1x1")
                ?: m.keys().asSequence().mapNotNull { m.optJSONObject(it) }
                    .firstOrNull { it.optString("video").startsWith("http") }
        }
        val video = clip?.optString("video")?.takeIf { it.startsWith("http") }

        // The clip is a different picture from the still, with its own colours
        val colours = clip?.optJSONObject("previewFrame")?.takeIf { video != null } ?: hero
        val background = colours?.optString("bgColor").orEmpty().toArgb()
            ?: hero?.optString("bgColor").orEmpty().toArgb()
        // No logo and no video: Apple's colour of the photograph is still worth having
        if (logoUrl == null && video == null && background == null) return null
        val accent = colours?.optString("textColor1").orEmpty().toArgb() ?: background
        return Art(
            logoUrl = logoUrl,
            logoAspect = if (logoUrl != null) logoW.toFloat() / logoH else 1f,
            videoUrl = video,
            background = background,
            accent = accent,
        )
    }

    /** The first object anywhere in [node] that has an `artistLogo` key. */
    private fun findHeader(node: Any?): JSONObject? {
        when (node) {
            is JSONObject -> {
                if (node.has("artistLogo")) return node
                val keys = node.keys()
                while (keys.hasNext()) findHeader(node.opt(keys.next()))?.let { return it }
            }
            is JSONArray -> for (i in 0 until node.length()) findHeader(node.opt(i))?.let { return it }
        }
        return null
    }

    // ---------------------------------------------------------------- helpers

    /** Apple's colours are six hex digits with no prefix. */
    private fun String.toArgb(): Int? =
        takeIf { it.length == 6 }?.toIntOrNull(16)?.let { 0xFF000000.toInt() or it }

    private fun String.fill(w: Int, h: Int, format: String): String? {
        if (isBlank() || !contains("{w}")) return null
        return replace("{w}", w.toString())
            .replace("{h}", h.toString())
            .replace("{c}", "bb")
            .replace("{f}", format)
    }

    /** Case, accents and punctuation are not what makes two names different ($ reads as S). */
    private fun matchKey(name: String): String =
        Normalizer.normalize(name.lowercase(Locale.ROOT).replace('$', 's'), Normalizer.Form.NFD)
            .filter { it.isLetterOrDigit() }

    /** A title as both sides write it (no "- Single", no "(feat. ...)"); too short proves nothing. */
    private fun titleKey(title: String): String? =
        matchKey(
            title.substringBefore(" (").substringBefore(" [")
                .removeSuffix(" - Single").removeSuffix(" - EP")
        ).takeIf { it.length >= 4 }

    private fun isUnknown(s: String): Boolean {
        val v = s.trim().lowercase(Locale.ROOT)
        return v == "<unknown>" || v == "unknown" || v == "unknown artist"
    }

    /** Null on any failure or when the answer is larger than [max] bytes. */
    private fun get(url: String, max: Int): String? {
        val request = Request.Builder().url(url).header("User-Agent", UA).build()
        client.newCall(request).execute().use { r ->
            if (!r.isSuccessful) return null
            val body = r.body ?: return null
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > max) return null
                    out.write(buf, 0, n)
                }
            }
            return out.toString("UTF-8")
        }
    }

    // ---------------------------------------------------------------- cache

    private fun readCache(key: String): Hit? {
        synchronized(memory) { memory[key] }?.let { return it }
        val value = prefs.getString("a_$key", null) ?: return null
        return try {
            val o = JSONObject(value)
            val age = System.currentTimeMillis() - o.getLong("t")
            val hit = if (o.optBoolean("none")) {
                if (age > MISSING_TTL_MS) return null
                Hit(null)
            } else {
                if (age > FOUND_TTL_MS) return null
                Hit(
                    Art(
                        logoUrl = o.optString("logo").ifEmpty { null },
                        logoAspect = o.optDouble("aspect", 1.0).toFloat(),
                        videoUrl = o.optString("video").ifEmpty { null },
                        background = if (o.has("bg")) o.getInt("bg") else null,
                        accent = if (o.has("accent")) o.getInt("accent") else null,
                    )
                )
            }
            synchronized(memory) { memory[key] = hit }
            hit
        } catch (e: Exception) {
            null
        }
    }

    private fun writeCache(key: String, art: Art?) {
        synchronized(memory) { memory[key] = Hit(art) }
        val o = JSONObject().put("t", System.currentTimeMillis())
        if (art == null) {
            o.put("none", true)
        } else {
            o.put("logo", art.logoUrl.orEmpty()).put("aspect", art.logoAspect.toDouble())
                .put("video", art.videoUrl.orEmpty())
            art.background?.let { o.put("bg", it) }
            art.accent?.let { o.put("accent", it) }
        }
        prefs.edit().putString("a_$key", o.toString()).apply()
    }

    private fun prune() {
        val now = System.currentTimeMillis()
        val live = ArrayList<Pair<String, Long>>()
        val edit = prefs.edit()
        for ((k, v) in prefs.all) {
            if (!k.startsWith("a_")) continue
            val t = try {
                JSONObject(v as String).getLong("t")
            } catch (e: Exception) {
                null
            }
            if (t == null || now - t > FOUND_TTL_MS) edit.remove(k) else live.add(k to t)
        }
        if (live.size > MAX_ENTRIES) {
            live.sortBy { it.second }
            live.take(live.size - MAX_ENTRIES).forEach { edit.remove(it.first) }
        }
        edit.apply()
    }

    companion object {
        private const val TAG = "AppleArtistArt"
        // _v2: answers saved before colour-only results existed are not reused
        private const val PREFS = "apple_artist_art_cache_v2"
        private const val LOGO_WIDTH = 1000
        private const val MAX_JSON = 4 * 1024 * 1024
        private const val MAX_HTML = 8 * 1024 * 1024
        private const val MAX_ENTRIES = 300
        private const val FOUND_TTL_MS = 7L * 24 * 60 * 60 * 1000
        private const val MISSING_TTL_MS = 3L * 24 * 60 * 60 * 1000
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0 Safari/537.36"

        @Volatile
        private var instance: AppleArtistArtResolver? = null

        fun get(context: Context): AppleArtistArtResolver =
            instance ?: synchronized(this) {
                instance ?: AppleArtistArtResolver(context.applicationContext).also { instance = it }
            }
    }
}
