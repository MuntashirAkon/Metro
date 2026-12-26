/*
 * Finds the Spotify "Canvas" (the short looping vertical video of a track) for a song.
 *
 * Re-implementation of the lookup flow used by Metrolist (MetrolistGroup/Metrolist, GPL-3.0;
 * DirectCanvasProvider and the spotlib client), simplified for Metro: an anonymous Spotify web
 * player token -> track search -> match -> the canvas read from the public canvas indexes.
 * Keep the GPL-3.0 attribution if you publish this.
 *
 * NOTE: this is unofficial. It uses Spotify's web player endpoints with the one-time-password
 * scheme that the web player itself uses, and community canvas indexes that Spotify does not run.
 * Any of it can stop working at any time, and it is not allowed by Spotify's terms.
 */
package code.name.monkey.retromusic.animatedcover

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

class SpotifyCanvasResolver private constructor(context: Context) {

    /** What is already known about a song, without any network. */
    sealed class Peek {
        class Found(val url: String) : Peek()
        object None : Peek()
        object Unknown : Peek()
    }

    private sealed class Lookup {
        class Found(val url: String) : Lookup()
        object Missing : Lookup()
        object Failed : Lookup()
    }

    private class Token(val value: String, val expiresAtMs: Long)

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    // The anonymous session lives only in memory; a new one costs two small requests.
    // Like the web player, the cookies of the token response are kept and sent back to open.spotify.com,
    // and the client token is asked for with the device id the cookie "sp_t" gives.
    private val fallbackDeviceId = UUID.randomUUID().toString()
    private val cookies = LinkedHashMap<String, String>()
    private var accessToken: Token? = null
    private var clientToken: String? = null
    private var clientTokenAtMs = 0L
    private var sessionFailedAtMs = 0L

    // peek() runs for every page on every frame of the player: answers are kept in memory
    private val memo = HashMap<String, Peek>()

    init {
        prune()
    }

    // ---------------------------------------------------------------- public

    /** Cached answer for the song (found / none), or [Peek.Unknown] when it was never looked up. */
    fun peek(title: String, artist: String, album: String): Peek {
        val t = title.trim()
        val a = artist.trim()
        if (t.isEmpty() || a.isEmpty() || isUnknown(a)) return Peek.None
        val alb = album.trim()
        val memoKey = "$t\u0000$a\u0000$alb"
        synchronized(memo) { memo[memoKey] }?.let { return it }
        val answer = readCache(cacheKey(t, a, alb))
        synchronized(memo) {
            if (memo.size > MAX_MEMO) memo.clear()
            memo[memoKey] = answer
        }
        return answer
    }

    /** What the last lookup that did not find a Canvas ran into (shown in the settings), or null. */
    fun lastDiagnostic(): String? = prefs.getString(DIAG_KEY, null)

    private fun diag(message: String) {
        Log.i(TAG, message)
        prefs.edit().putString(DIAG_KEY, message).apply()
    }

    /** Forget a link that no longer plays, so it is looked up again next time. */
    fun forget(title: String, artist: String, album: String) {
        prefs.edit().remove("c_" + cacheKey(title.trim(), artist.trim(), album.trim())).apply()
        synchronized(memo) { memo.clear() }
    }

    /**
     * The Canvas video of the song (an https mp4 on scdn.co), or null when it has none or the
     * lookup failed. Found / none are cached on disk; failures are not, so they are retried.
     */
    suspend fun resolve(title: String, artist: String, album: String, durationMs: Long): String? =
        withContext(Dispatchers.IO) {
            val t = title.trim()
            val a = artist.trim()
            val alb = album.trim()
            if (t.isEmpty() || a.isEmpty() || isUnknown(a)) return@withContext null
            if (t.length > MAX_FIELD || a.length > MAX_FIELD || alb.length > MAX_FIELD) return@withContext null

            val key = cacheKey(t, a, alb)
            when (val cached = readCache(key)) {
                is Peek.Found -> return@withContext cached.url
                Peek.None -> return@withContext null
                Peek.Unknown -> Unit
            }
            try {
                // one lookup at a time: they share the tokens and Spotify rate limits them
                mutex.withLock {
                    when (val cached = readCache(key)) {
                        is Peek.Found -> return@withLock cached.url
                        Peek.None -> return@withLock null
                        Peek.Unknown -> Unit
                    }
                    when (val r = lookup(t, a, alb, durationMs)) {
                        is Lookup.Found -> {
                            writeCache(key, r.url)
                            r.url
                        }
                        Lookup.Missing -> {
                            writeCache(key, null)
                            null
                        }
                        Lookup.Failed -> null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diag("lookup crashed: ${e.javaClass.simpleName} ${e.message.orEmpty().take(80)}")
                null
            }
        }

    // ---------------------------------------------------------------- lookup

    private suspend fun lookup(title: String, artist: String, album: String, durationMs: Long): Lookup {
        val items = search(title, artist) ?: return Lookup.Failed
        val primary = artist.split(ARTIST_SPLIT).firstOrNull { it.isNotBlank() }
        val tried = HashSet<String>()
        var failed = false
        var indexNote = ""
        for (candidateAlbum in listOf(album.ifBlank { null }, null).distinct()) {
            for (i in 0 until minOf(items.length(), 10)) {
                val track = items.optJSONObject(i)?.optJSONObject("item")?.optJSONObject("data") ?: continue
                if (track.optString("__typename") != "Track") continue
                val id = track.optString("id")
                if (!TRACK_ID.matches(id)) continue
                val names = ArrayList<String>()
                val artistItems = track.optJSONObject("artists")?.optJSONArray("items")
                if (artistItems != null) {
                    for (j in 0 until artistItems.length()) {
                        artistItems.optJSONObject(j)?.optJSONObject("profile")?.optString("name")
                            ?.takeIf { it.isNotBlank() }?.let(names::add)
                    }
                }
                val found = matches(
                    title = title,
                    artist = artist,
                    album = candidateAlbum,
                    duration = durationMs,
                    foundTitle = track.optString("name"),
                    foundArtist = names.joinToString(", "),
                    foundAlbum = track.optJSONObject("albumOfTrack")?.optString("name"),
                    foundDuration = track.optJSONObject("duration")?.optString("totalMilliseconds")
                        ?.toLongOrNull(),
                    primaryArtist = primary,
                    foundPrimaryArtist = names.firstOrNull(),
                )
                if (!found || !tried.add(id)) continue
                val r = publicCanvas(id)
                indexNote = lastIndexNote
                when (r) {
                    is Lookup.Found -> {
                        diag("found a Canvas")
                        return r
                    }
                    Lookup.Failed -> failed = true
                    Lookup.Missing -> Unit
                }
            }
        }
        if (tried.isEmpty()) {
            diag("Spotify found ${items.length()} results but none matches \"$title\" by \"$artist\"")
        } else {
            diag("matched ${tried.size} Spotify track(s) but no Canvas in the public indexes ($indexNote)")
        }
        return if (failed) Lookup.Failed else Lookup.Missing
    }

    /** The "items" of Spotify's top search results for the song; null when the search failed. */
    private suspend fun search(title: String, artist: String): JSONArray? {
        val variables = JSONObject()
            .put("query", "$title $artist")
            .put("limit", 10)
            .put("offset", 0)
            .put("numberOfTopResults", 10)
            .put("includeArtistHasConcertsField", false)
            .put("includeAudiobooks", true)
            .put("includeAuthors", false)
            .put("includePreReleases", true)
            .put("includeAlbumPreReleases", false)
            .put("includeEpisodeContentRatingsV2", true)
            .put("sectionFilters", JSONArray().put("GENERIC").put("VIDEO_CONTENT"))
        val body = JSONObject()
            .put("variables", variables)
            .put("operationName", "searchTopResultsList")
            .put(
                "extensions",
                JSONObject().put(
                    "persistedQuery",
                    JSONObject().put("version", 1).put("sha256Hash", SEARCH_HASH),
                ),
            )
            .toString()

        // a rejected token (401) gets one fresh session and one more try
        for (attempt in 0..1) {
            if (!ensureTokens()) return null
            val access = accessToken?.value ?: return null
            val clientTok = clientToken ?: return null
            val request = Request.Builder()
                .url(PATHFINDER_URL)
                .header("Accept", "application/json")
                .header("Origin", OPEN_URL)
                .header("Referer", "$OPEN_URL/")
                .header("User-Agent", UA)
                .header("app-platform", "WebPlayer")
                .header("spotify-app-version", APP_VERSION)
                .header("Authorization", "Bearer $access")
                .header("client-token", clientTok)
                .post(body.toRequestBody("application/json;charset=UTF-8".toMediaType()))
                .build()
            var code = 0
            val text = client.newCall(request).await().use { r ->
                code = r.code
                if (r.code == 401) {
                    resetTokens()
                    return@use null
                }
                if (!r.isSuccessful) return@use null
                r.body?.readTextLimited(MAX_JSON)
            }
            if (text == null) {
                if (code == 401 && attempt == 0) continue
                diag("search: HTTP $code")
                return null
            }
            val json = parseObject(text)
            if (json == null || json.has("errors")) {
                diag("search: Spotify answered with an error (${text.take(120)})")
                return null
            }
            return json.optJSONObject("data")?.optJSONObject("searchV2")
                ?.optJSONObject("topResultsV2")?.optJSONArray("itemsV2") ?: JSONArray()
        }
        return null
    }

    private var lastIndexNote = ""

    /** The canvas of a Spotify track from the public canvas indexes (Spotify gives none to anonymous sessions). */
    private suspend fun publicCanvas(trackId: String): Lookup {
        var failed = false

        val spicy = getText("$SPICY_URL/$trackId", 64 * 1024)
        if (spicy.ok) {
            val url = spicy.body?.let { parseObject(it) }?.optJSONObject("data")?.optJSONObject(trackId)
                ?.optString("url")
            if (trustedMedia(url)) return Lookup.Found(url!!)
        } else if (!spicy.notFound) {
            failed = true
        }

        val aura = getText("$AURA_URL?trackId=$trackId", 256 * 1024)
        if (aura.ok) {
            val url = aura.body?.let { parseObject(it) }?.optString("canvasUrl")
            if (trustedMedia(url)) return Lookup.Found(url!!)
        } else if (!aura.notFound) {
            failed = true
        }
        lastIndexNote = "spicylyrics ${spicy.describe()}, auramusic ${aura.describe()}"
        return if (failed) Lookup.Failed else Lookup.Missing
    }

    private class Text(val ok: Boolean, val notFound: Boolean, val body: String?, val code: Int) {
        fun describe(): String = if (code > 0) (if (ok) "answered with no Canvas" else "HTTP $code") else "no answer"
    }

    private suspend fun getText(url: String, max: Int): Text {
        return try {
            val request = Request.Builder().url(url).header("Accept", "application/json")
                .header("User-Agent", UA).build()
            client.newCall(request).await().use { r ->
                Text(r.isSuccessful, r.code == 404, if (r.isSuccessful) r.body?.readTextLimited(max) else null, r.code)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Text(ok = false, notFound = false, body = null, code = -1)
        }
    }

    private fun parseObject(text: String): JSONObject? = runCatching { JSONObject(text) }.getOrNull()

    // ---------------------------------------------------------------- anonymous session

    private suspend fun ensureTokens(): Boolean {
        val now = System.currentTimeMillis()
        // a session that could not be made is not asked for again at once, for every song
        if (now - sessionFailedAtMs < SESSION_RETRY_MS) return false
        val made = makeSession(now)
        if (!made) sessionFailedAtMs = now
        return made
    }

    private suspend fun makeSession(now: Long): Boolean {
        val token = accessToken
        if (token == null || now >= token.expiresAtMs - 60_000) {
            accessToken = fetchAccessToken() ?: return false
        }
        if (clientToken == null || now - clientTokenAtMs > CLIENT_TOKEN_TTL_MS) {
            clientToken = fetchClientToken() ?: return false
            clientTokenAtMs = now
        }
        return true
    }

    private fun resetTokens() {
        accessToken = null
        clientToken = null
    }

    private suspend fun fetchAccessToken(): Token? {
        return try {
            val code = totp(System.currentTimeMillis())
            val url = "$OPEN_URL/api/token?reason=init&productType=web-player&totp=$code" +
                "&totpServer=$code&totpVer=$TOTP_VERSION"
            val builder = Request.Builder().url(url)
                .header("Accept", "*/*")
                .header("Referer", "$OPEN_URL/")
                .header("User-Agent", UA)
            if (cookies.isNotEmpty()) builder.header("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            client.newCall(builder.build()).await().use<Response, Token?> { r ->
                for (raw in r.headers("Set-Cookie")) {
                    val pair = raw.substringBefore(';')
                    val name = pair.substringBefore('=').trim()
                    if (name.isNotEmpty() && pair.contains('=')) cookies[name] = pair.substringAfter('=').trim()
                }
                if (!r.isSuccessful) {
                    diag("access token: HTTP ${r.code}")
                    return@use null
                }
                val json = r.body?.readTextLimited(MAX_JSON)?.let { parseObject(it) }
                val value = json?.optString("accessToken")?.takeIf { it.isNotBlank() }
                if (json == null || value == null) {
                    diag("access token: the answer has no token")
                    return@use null
                }
                val expires = json.optLong("accessTokenExpirationTimestampMs", 0L)
                    .takeIf { it > 0 } ?: (System.currentTimeMillis() + 30 * 60_000L)
                Token(value, expires)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diag("access token: ${e.javaClass.simpleName}")
            null
        }
    }

    private suspend fun fetchClientToken(): String? {
        // The device id of the web player is its "sp_t" cookie. Should Spotify refuse that one
        // (HTTP 400), the same id without dashes is tried once.
        val cookieId = cookies["sp_t"] ?: fallbackDeviceId
        val ids = listOf(cookieId, cookieId.replace("-", "")).distinct()
        var lastError = ""
        for (deviceId in ids) {
            when (val r = requestClientToken(deviceId)) {
                is ClientTokenResult.Granted -> return r.token
                is ClientTokenResult.Refused -> {
                    lastError = r.reason
                    if (r.code != 400) break
                }
            }
        }
        diag("client token: $lastError")
        return null
    }

    private sealed class ClientTokenResult {
        class Granted(val token: String) : ClientTokenResult()
        class Refused(val code: Int, val reason: String) : ClientTokenResult()
    }

    private suspend fun requestClientToken(deviceId: String): ClientTokenResult {
        return try {
            val payload = JSONObject().put(
                "client_data",
                JSONObject()
                    .put("client_version", APP_VERSION)
                    .put("client_id", WEB_CLIENT_ID)
                    .put(
                        "js_sdk_data",
                        JSONObject()
                            .put("device_brand", "unknown")
                            .put("device_model", "unknown")
                            .put("os", "android")
                            .put("os_version", "unknown")
                            .put("device_id", deviceId)
                            .put("device_type", "computer"),
                    ),
            ).toString()
            // As bytes: OkHttp adds no "; charset=utf-8" to the content type then, so the header is
            // exactly "application/json" like Metrolist's client sends it
            val request = Request.Builder().url(CLIENT_TOKEN_URL)
                .header("Accept", "application/json")
                .header("Origin", OPEN_URL)
                .header("Referer", "$OPEN_URL/")
                .header("User-Agent", UA)
                .post(payload.toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(request).await().use<Response, ClientTokenResult> { r ->
                val text = r.body?.readTextLimited(MAX_JSON)
                if (!r.isSuccessful) {
                    return@use ClientTokenResult.Refused(
                        r.code,
                        "HTTP ${r.code} ${text.orEmpty().replace(Regex("\\s+"), " ").take(100)}".trim(),
                    )
                }
                val json = text?.let { parseObject(it) }
                val token = json?.optJSONObject("granted_token")?.optString("token")?.takeIf { it.isNotBlank() }
                    ?: return@use ClientTokenResult.Refused(
                        r.code,
                        "none granted (${json?.optString("response_type").orEmpty()})",
                    )
                ClientTokenResult.Granted(token)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ClientTokenResult.Refused(-1, e.javaClass.simpleName)
        }
    }

    // ---------------------------------------------------------------- cache

    private fun cacheKey(title: String, artist: String, album: String): String {
        val raw = "$CACHE_VERSION|${normalize(title)}|${normalize(artist)}|${normalize(album)}"
        return MessageDigest.getInstance("SHA-1").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun readCache(key: String): Peek {
        val value = prefs.getString("c_$key", null) ?: return Peek.Unknown
        val sep = value.indexOf('\t')
        if (sep < 0) return Peek.Unknown
        val age = System.currentTimeMillis() - (value.substring(0, sep).toLongOrNull() ?: return Peek.Unknown)
        val url = value.substring(sep + 1)
        return if (url.isEmpty()) {
            if (age > MISSING_TTL_MS) Peek.Unknown else Peek.None
        } else {
            if (age > FOUND_TTL_MS || !trustedMedia(url)) Peek.Unknown else Peek.Found(url)
        }
    }

    private fun writeCache(key: String, url: String?) {
        prefs.edit().putString("c_$key", "${System.currentTimeMillis()}\t${url.orEmpty()}").apply()
        synchronized(memo) { memo.clear() }
    }

    /** Drops expired entries and keeps the cache from growing without a limit. */
    private fun prune() {
        val now = System.currentTimeMillis()
        val all = prefs.all
        val edit = prefs.edit()
        var removed = 0
        val live = ArrayList<Pair<String, Long>>()
        for ((k, v) in all) {
            if (!k.startsWith("c_") || v !is String) continue
            val ts = v.substringBefore('\t').toLongOrNull()
            val found = v.substringAfter('\t', "").isNotEmpty()
            val ttl = if (found) FOUND_TTL_MS else MISSING_TTL_MS
            if (ts == null || now - ts > ttl) {
                edit.remove(k)
                removed++
            } else {
                live.add(k to ts)
            }
        }
        if (live.size > MAX_ENTRIES) {
            live.sortBy { it.second }
            for (i in 0 until live.size - MAX_ENTRIES) {
                edit.remove(live[i].first)
                removed++
            }
        }
        if (removed > 0) edit.apply()
    }

    companion object {
        private const val TAG = "SpotifyCanvas"
        private const val PREFS = "spotify_canvas_cache"
        private const val DIAG_KEY = "last_diagnostic"
        private const val CACHE_VERSION = "s1"
        private const val MAX_FIELD = 4096
        private const val MAX_JSON = 1024 * 1024
        private const val MAX_ENTRIES = 2000
        private const val MAX_MEMO = 256
        private const val SESSION_RETRY_MS = 60_000L
        private const val FOUND_TTL_MS = 14L * 24 * 60 * 60 * 1000
        private const val MISSING_TTL_MS = 3L * 24 * 60 * 60 * 1000
        private const val CLIENT_TOKEN_TTL_MS = 13L * 24 * 60 * 60 * 1000

        private const val OPEN_URL = "https://open.spotify.com"
        private const val CLIENT_TOKEN_URL = "https://clienttoken.spotify.com/v1/clienttoken"
        private const val PATHFINDER_URL = "https://api-partner.spotify.com/pathfinder/v2/query"
        private const val SPICY_URL = "https://regional.canvasstore.slnode.spicylyrics.org/provider/canvaslist"
        private const val AURA_URL = "https://canvas.auramusic.site/api/canvas"
        private const val SEARCH_HASH = "12d940b3f7381506a82ff5382eb59b0ed65118656e6bcdfbe4cebc528f75d29d"
        private const val APP_VERSION = "1.2.96.390.gd46a85db"
        private const val WEB_CLIENT_ID = "d8a5ed958d274c2e8ee717e6a4b0971d"
        private const val UA = "Mozilla/5.0 (X11; Linux x86_64; rv:153.0) Gecko/20100101 Firefox/153.0"

        // The web player's one-time-password scheme for its token request
        private const val TOTP_SECRET = ",7/*F(\"rLJ2oxaKL^f+E1xvP@N"
        private const val TOTP_VERSION = 61
        private const val TOTP_PERIOD_SECONDS = 30L

        private val TRACK_ID = Regex("[A-Za-z0-9]{22}")
        private val ARTIST_SPLIT = Regex("\\s*(?:,|;|&|/|\\bfeat\\.?\\b|\\bft\\.?\\b|\\sx\\s)\\s*", RegexOption.IGNORE_CASE)
        private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
        private val MARKS = Regex("\\p{M}+")
        private val IGNORED_WORDS = setOf("feat", "ft", "featuring", "official", "video", "audio")

        @Volatile
        private var instance: SpotifyCanvasResolver? = null

        fun get(context: Context): SpotifyCanvasResolver =
            instance ?: synchronized(this) {
                instance ?: SpotifyCanvasResolver(context.applicationContext).also { instance = it }
            }

        private fun isUnknown(s: String): Boolean {
            val v = s.trim().lowercase(Locale.ROOT)
            return v == "<unknown>" || v == "unknown" || v == "unknown artist"
        }

        private fun normalize(s: String): String =
            Normalizer.normalize(s, Normalizer.Form.NFKD).replace(MARKS, "")
                .lowercase(Locale.ROOT).replace(NON_WORD, " ").trim()

        /** Only an https video from Spotify's own media hosts is played. */
        internal fun trustedMedia(url: String?): Boolean {
            if (url == null) return false
            val parsed = url.toHttpUrlOrNull() ?: return false
            return parsed.scheme == "https" && parsed.username.isEmpty() && parsed.password.isEmpty() &&
                parsed.port == 443 && (parsed.host == "scdn.co" || parsed.host.endsWith(".scdn.co"))
        }

        private fun words(value: String?): Set<String> =
            normalize(value.orEmpty()).split(' ').filter { it.isNotBlank() && it !in IGNORED_WORDS }.toSet()

        private fun similarity(left: String?, right: String?): Double {
            val a = words(left)
            val b = words(right)
            return if (a.isEmpty() || b.isEmpty()) 0.0 else a.intersect(b).size.toDouble() / maxOf(a.size, b.size)
        }

        internal fun matches(
            title: String,
            artist: String,
            album: String?,
            duration: Long?,
            foundTitle: String?,
            foundArtist: String?,
            foundAlbum: String?,
            foundDuration: Long?,
            primaryArtist: String?,
            foundPrimaryArtist: String?,
        ): Boolean {
            val requestedArtist = words(artist)
            val completeMatch = requestedArtist == words(foundArtist)
            val requestedPrimary = words(primaryArtist)
            val primaryMatch = requestedPrimary.isNotEmpty() && requestedPrimary == words(foundPrimaryArtist)
            if (requestedArtist.isEmpty() || !(completeMatch || primaryMatch)) return false
            return similarity(title, foundTitle) >= 0.75 &&
                (duration == null || duration <= 0 || foundDuration == null || abs(duration - foundDuration) <= 10_000) &&
                (album.isNullOrBlank() || foundAlbum.isNullOrBlank() || similarity(album, foundAlbum) >= 0.5)
        }

        private fun totp(nowMs: Long): String {
            // The secret is scrambled with a running number, written out as decimal text
            val scrambled = TOTP_SECRET.mapIndexed { index, c -> c.code xor (index % 33 + 9) }
            val key = scrambled.joinToString("").toByteArray(Charsets.UTF_8)
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(key, "HmacSHA1"))
            val counter = nowMs / 1000 / TOTP_PERIOD_SECONDS
            val data = ByteArray(8)
            for (i in 0 until 8) data[7 - i] = ((counter shr (8 * i)) and 0xFF).toByte()
            val digest = mac.doFinal(data)
            val offset = digest[digest.size - 1].toInt() and 0x0F
            val binary = ((digest[offset].toInt() and 0x7F) shl 24) or
                ((digest[offset + 1].toInt() and 0xFF) shl 16) or
                ((digest[offset + 2].toInt() and 0xFF) shl 8) or
                (digest[offset + 3].toInt() and 0xFF)
            return (binary % 1_000_000).toString().padStart(6, '0')
        }
    }
}
