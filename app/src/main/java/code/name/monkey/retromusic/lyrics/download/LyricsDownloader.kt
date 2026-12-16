/*
 * Copyright (c) 2026 Metro contributors.
 *
 * Licensed under the GNU General Public License v3
 *
 * This is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 */
package code.name.monkey.retromusic.lyrics.download

import code.name.monkey.retromusic.lyrics.word.LyricLine
import code.name.monkey.retromusic.lyrics.word.LyricWord
import code.name.monkey.retromusic.lyrics.word.WordLyrics
import code.name.monkey.retromusic.lyrics.word.WordLyricsParser
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class LyricsQuery(
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationMs: Long = 0L,
    val isrc: String? = null
) {
    val seconds: Long get() = durationMs / 1000
}

/** [lrc] is always LRC text: word-timed (Enhanced LRC) when the source had word timing. */
data class LyricsResult(val source: String, val lrc: String, val wordSynced: Boolean)

/** What one source gave back: [result] is null when it had nothing usable for the song. */
data class SourceOutcome(val source: String, val result: LyricsResult?)

internal interface LyricsSource {
    val name: String

    /** Blocking. Returns TTML or LRC text, or null when this source has nothing for the song. */
    fun fetch(q: LyricsQuery): String?
}

/**
 * Asks the lyrics databases one after the other, in the order of [sources], and returns the
 * first synced lyrics found.
 *
 * Not included: Lyprio (its address and signing key are build secrets of Metrolist, not public)
 * and SimpMusic (it is looked up by YouTube video id, which a local file does not have).
 */
object LyricsDownloader {

    private val sources: List<LyricsSource> = listOf(
        BetterLyricsSource,
        PaxsenixSource,
        UnisonSource,
        LrcRedSource,
        LosslessSource,
        BiniSource,
        LyricsPlusSource,
        LrcLibSource,
        KuGouSource
    )

    val sourceNames: List<String> get() = sources.map { it.name }

    private fun normalized(query: LyricsQuery): LyricsQuery = query.copy(
        title = query.title.forLyricsSearch(),
        artist = query.artist.artistForLyricsSearch(),
        album = query.album?.takeIf { it.isNotBlank() && it != "<unknown>" }
    )

    /** Blocking: call it off the main thread. [onStatus] gets the name of the source being asked. */
    fun download(
        query: LyricsQuery,
        onStatus: (String) -> Unit = {},
        cancelled: () -> Boolean = { false }
    ): LyricsResult? {
        val q = normalized(query)
        for (source in sources) {
            if (cancelled()) return null
            onStatus(source.name)
            val raw = try {
                source.fetch(q)
            } catch (e: Exception) {
                null
            } ?: continue
            accept(source.name, raw)?.let { return it }
        }
        return null
    }

    /**
     * Asks every source at the same time and returns one outcome per source, in the order of
     * [sources]. Blocking: call it off the main thread. [onProgress] gets (answered, total).
     */
    fun downloadAll(
        query: LyricsQuery,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false }
    ): List<SourceOutcome> {
        val q = normalized(query)
        val pool = Executors.newFixedThreadPool(sources.size)
        try {
            val futures = sources.map { source ->
                pool.submit(Callable<LyricsResult?> {
                    try {
                        source.fetch(q)?.let { accept(source.name, it) }
                    } catch (e: Exception) {
                        null
                    }
                })
            }
            val outcomes = ArrayList<SourceOutcome>(sources.size)
            for ((index, future) in futures.withIndex()) {
                if (cancelled()) break
                val result = try {
                    future.get(30, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    future.cancel(true)
                    null
                }
                outcomes.add(SourceOutcome(sources[index].name, result))
                onProgress(index + 1, sources.size)
            }
            return outcomes
        } finally {
            pool.shutdownNow()
        }
    }

    internal fun accept(name: String, raw: String): LyricsResult? {
        val parsed = WordLyricsParser.parse(raw) ?: return null
        val lines = parsed.lines
        // Timed for real: at least two lines, and the stamps move forward
        if (lines.size < 2 || lines.last().startMs <= lines.first().startMs) return null
        val clean = raw.removePrefix("\uFEFF")
        // TTML is converted; LRC is kept as it came, including its pauses and headers
        val lrc = if (WordLyricsParser.isTtml(clean)) LrcWriter.write(parsed) else clean.trim()
        return LyricsResult(name, lrc, parsed.hasWordTiming)
    }
}

// ------------------------------------------------------------------------------------------
// Sources
// ------------------------------------------------------------------------------------------

private object UnisonSource : LyricsSource {
    override val name = "Unison"

    override fun fetch(q: LyricsQuery): String? {
        val url = Http.url(
            "https://unison.boidu.dev/lyrics",
            "song" to q.title, "artist" to q.artist, "album" to q.album,
            "duration" to q.seconds.takeIf { it > 0 }?.toString()
        )
        val root = JSONObject(Http.body(url) ?: return null)
        if (!root.optBoolean("success")) return null
        val data = root.optJSONObject("data") ?: return null
        if (data.str("syncType").equals("plain", ignoreCase = true)) return null
        return data.str("lyrics")
    }
}

private object LrcRedSource : LyricsSource {
    override val name = "lrc.red"
    private val ISRC = Regex("""[A-Z]{2}[A-Z0-9]{3}\d{7}""")

    override fun fetch(q: LyricsQuery): String? {
        q.isrc?.trim()?.uppercase(Locale.ROOT)?.takeIf { ISRC.matches(it) }?.let {
            Http.body("https://lrc.red/s/$it.ttml")?.let { document -> return document }
        }
        val body = Http.body("https://lrc.red/search.json?q=" + Http.encode("${q.title} ${q.artist}".trim()))
            ?: return null
        val hits = JSONObject(body).optJSONArray("hits") ?: return null
        var best: String? = null
        var bestDrift = Double.MAX_VALUE
        for (i in 0 until hits.length()) {
            val hit = hits.optJSONObject(i) ?: continue
            val isrc = hit.str("isrc")?.trim()?.uppercase(Locale.ROOT) ?: continue
            if (!ISRC.matches(isrc)) continue
            val title = hit.str("title") ?: continue
            if (!TrackMatch.matches(q.title, q.artist, title, hit.str("artist").orEmpty())) continue
            val duration = if (hit.isNull("duration")) null else hit.optDouble("duration")
            if (!TrackMatch.durationOk(q.durationMs, duration, 3.5)) continue
            val drift = TrackMatch.drift(q.durationMs, duration)
            if (drift < bestDrift) {
                bestDrift = drift
                best = isrc
            }
        }
        return best?.let { Http.body("https://lrc.red/s/$it.ttml") }
    }
}

/** lossless.wtf and BiniLyrics are two doors to the same catalogue (lyrics-api.binimum.org). */
private fun binimum(q: LyricsQuery, headers: Map<String, String>, withAlbum: Boolean): String? {
    val url = Http.url(
        "https://lyrics-api.binimum.org/",
        "track" to q.title, "artist" to q.artist,
        "album" to q.album.takeIf { withAlbum },
        "duration" to q.seconds.takeIf { it > 0 }?.toString()
    )
    val results = JSONObject(Http.body(url, headers) ?: return null).optJSONArray("results") ?: return null
    var best: JSONObject? = null
    var bestScore = Double.MAX_VALUE
    for (i in 0 until results.length()) {
        val hit = results.optJSONObject(i) ?: continue
        val link = hit.str("lyricsUrl") ?: continue
        if (!link.startsWith("http")) continue
        if (!TrackMatch.matches(q.title, q.artist, hit.str("track_name") ?: continue, hit.str("artist_name").orEmpty())) continue
        val duration = if (hit.isNull("duration")) null else hit.optDouble("duration")
        if (!TrackMatch.durationOk(q.durationMs, duration, 4.0)) continue
        // Word timing first, then the closest length
        val score = (if (hit.str("timing_type") == "word") 0.0 else 1_000_000.0) +
                TrackMatch.drift(q.durationMs, duration)
        if (score < bestScore) {
            bestScore = score
            best = hit
        }
    }
    return best?.str("lyricsUrl")?.let { Http.body(it, headers) }
}

private object LosslessSource : LyricsSource {
    override val name = "lossless.wtf"
    private val headers = mapOf(
        "Accept" to "application/ttml+xml, application/xml, application/json",
        "Referer" to "https://lossless.wtf/",
        "Origin" to "https://lossless.wtf"
    )

    override fun fetch(q: LyricsQuery): String? = binimum(q, headers, withAlbum = false)
}

private object BiniSource : LyricsSource {
    override val name = "BiniLyrics"
    override fun fetch(q: LyricsQuery): String? = binimum(q, emptyMap(), withAlbum = true)
}

private object BetterLyricsSource : LyricsSource {
    override val name = "BetterLyrics"

    override fun fetch(q: LyricsQuery): String? {
        for (album in listOf(q.album, null).distinct()) {
            val url = Http.url(
                "https://lyrics-api.boidu.dev/getLyrics",
                "s" to q.title, "a" to q.artist, "al" to album,
                "d" to q.seconds.takeIf { it > 0 }?.toString()
            )
            val body = Http.body(url, mapOf("Accept" to "application/json")) ?: continue
            JSONObject(body).str("ttml")?.let { return it }
        }
        return null
    }
}

/** Apple Music's catalogue through paxsenix: an Apple web token, a search, then the lyrics. */
private object PaxsenixSource : LyricsSource {
    override val name = "Paxsenix"
    private const val API = "https://amp-api.music.apple.com/v1/catalog"
    private const val APPLE_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:95.0) Gecko/20100101 Firefox/95.0"

    @Volatile
    private var token: String? = null

    private class Track(val id: String, val name: String, val artist: String, val durationMs: Long)

    override fun fetch(q: LyricsQuery): String? {
        val id = findTrack(q) ?: return null
        val body = Http.body(
            "https://lyrics.paxsenix.org/apple-music/lyrics?id=" + Http.encode(id),
            mapOf("User-Agent" to "Metro")
        ) ?: return null
        val json = JSONObject(body)
        for (key in listOf("ttmlContent", "elrcMultiPerson", "elrc")) {
            json.str(key)?.let { return it }
        }
        return null
    }

    private fun findTrack(q: LyricsQuery): String? {
        for (query in listOf("${q.title} ${q.artist}".trim(), q.title).distinct()) {
            val tracks = search(query) ?: continue
            val best = tracks
                .filter {
                    TrackMatch.matches(q.title, q.artist, it.name, it.artist) &&
                            TrackMatch.durationOk(q.durationMs, it.durationMs / 1000.0, 4.0)
                }
                .minByOrNull { TrackMatch.drift(q.durationMs, it.durationMs / 1000.0) }
            if (best != null) return best.id
        }
        return null
    }

    private fun search(query: String): List<Track>? {
        repeat(2) {
            val bearer = token ?: fetchToken() ?: return null
            val url = Http.url(
                "$API/us/search",
                "term" to query, "types" to "songs", "limit" to "25", "l" to "en-US",
                "platform" to "web", "format[resources]" to "map",
                "include[songs]" to "artists", "extend" to "artistUrl"
            )
            val response = Http.get(
                url,
                mapOf(
                    "Authorization" to "Bearer $bearer",
                    "Origin" to "https://music.apple.com",
                    "Referer" to "https://music.apple.com/",
                    "User-Agent" to APPLE_UA,
                    "Accept" to "application/json",
                    "x-apple-renewal" to "true"
                )
            )
            if (response.code == 401) {
                token = null
                return@repeat
            }
            return parse(response.body ?: return null)
        }
        return null
    }

    private fun parse(body: String): List<Track> {
        val root = JSONObject(body)
        val data = root.optJSONObject("results")?.optJSONObject("songs")?.optJSONArray("data")
            ?: return emptyList()
        val resources = root.optJSONObject("resources")?.optJSONObject("songs") ?: return emptyList()
        val tracks = ArrayList<Track>()
        for (i in 0 until data.length()) {
            val id = data.optJSONObject(i)?.str("id") ?: continue
            val attributes = resources.optJSONObject(id)?.optJSONObject("attributes") ?: continue
            tracks.add(
                Track(
                    id,
                    attributes.str("name").orEmpty(),
                    attributes.str("artistName").orEmpty(),
                    attributes.optLong("durationInMillis")
                )
            )
        }
        return tracks
    }

    private fun fetchToken(): String? {
        val page = Http.body("https://beta.music.apple.com") ?: return null
        val script = Regex("""/assets/index~[^/]+\.js""").find(page)?.value ?: return null
        val js = Http.body("https://beta.music.apple.com$script", maxBytes = 8 * 1024 * 1024)
            ?: return null
        val found = Regex("""eyJ[A-Za-z0-9\-_=]+\.[A-Za-z0-9\-_=]+\.[A-Za-z0-9\-_=]+""").find(js)?.value
        token = found
        return found
    }
}

/** Syllable-timed lyrics from community mirrors, asked all at once: the first answer wins. */
private object LyricsPlusSource : LyricsSource {
    override val name = "LyricsPlus"

    private val MIRRORS = listOf(
        "https://lyricsplus.prjktla.my.id",
        "https://lyricsplus.atomix.one",
        "https://lyricsplus.binimum.org",
        "https://lyricsplus.prjktla.workers.dev",
        "https://lyricsplus-seven.vercel.app",
        "https://lyrics-plus-backend.vercel.app"
    )

    @Volatile
    private var lastGood: String? = null

    override fun fetch(q: LyricsQuery): String? {
        val first = lastGood
        val hosts = if (first != null) listOf(first) + MIRRORS.filter { it != first } else MIRRORS
        val pool = Executors.newFixedThreadPool(hosts.size)
        return try {
            val tasks = hosts.map { host ->
                Callable<Pair<String, String>> {
                    host to (fromHost(host, q) ?: throw IllegalStateException("no lyrics"))
                }
            }
            val (host, lrc) = pool.invokeAny(tasks, 25, TimeUnit.SECONDS)
            lastGood = host
            lrc
        } catch (e: Exception) {
            null
        } finally {
            pool.shutdownNow()
        }
    }

    private fun fromHost(host: String, q: LyricsQuery): String? {
        val url = Http.url(
            "$host/v2/lyrics/get",
            "title" to q.title, "artist" to q.artist, "album" to q.album,
            "duration" to q.seconds.takeIf { it > 0 }?.toString(), "isrc" to q.isrc
        )
        val body = Http.body(url, mapOf("Accept" to "application/json")) ?: return null
        return toLrc(JSONObject(body))
    }

    internal fun toLrc(root: JSONObject): String? {
        val array = root.optJSONArray("lyrics") ?: return null
        val lines = ArrayList<LyricLine>()
        var mainSinger: String? = null
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val time = item.optLong("time", -1L)
            if (time < 0) continue
            val element = item.opt("element")
            var opposite = false
            if (element is JSONObject) {
                val singer = element.str("singer")
                if (singer != null) {
                    if (mainSinger == null) mainSinger = singer
                    opposite = singer != mainSinger
                }
            } else if (element is JSONArray) {
                for (k in 0 until element.length()) {
                    val tag = element.optString(k)
                    if (tag == "opposite" || tag == "right") opposite = true
                }
            }
            val syllables = item.optJSONArray("syllabus")
            val text = StringBuilder()
            val words = ArrayList<LyricWord>()
            var space = false
            if (syllables != null) {
                for (k in 0 until syllables.length()) {
                    val s = syllables.optJSONObject(k) ?: continue
                    val raw = s.str("text") ?: s.optString("text", "")
                    if (raw.isEmpty() || s.isNull("time")) continue
                    if (raw.first().isWhitespace()) space = true
                    val piece = raw.trim()
                    if (piece.isEmpty()) {
                        space = true
                        continue
                    }
                    if (space && text.isNotEmpty()) text.append(' ')
                    val start = text.length
                    text.append(piece)
                    val from = s.optLong("time")
                    words.add(LyricWord(start, text.length, from, from + s.optLong("duration", 0L)))
                    space = raw.last().isWhitespace()
                }
            }
            if (words.isNotEmpty()) {
                lines.add(
                    LyricLine(
                        startMs = minOf(time, words.first().startMs),
                        endMs = words.maxOf { it.endMs },
                        text = text.toString(),
                        words = words,
                        isOpposite = opposite
                    )
                )
            } else {
                val plain = item.str("text")?.trim() ?: continue
                lines.add(
                    LyricLine(
                        startMs = time,
                        endMs = time + item.optLong("duration", 0L),
                        text = plain,
                        isOpposite = opposite
                    )
                )
            }
        }
        if (lines.isEmpty()) return null
        return LrcWriter.write(WordLyrics(lines.sortedBy { it.startMs }))
    }
}

private object LrcLibSource : LyricsSource {
    override val name = "LRCLIB"
    private val headers = mapOf("User-Agent" to "Metro (https://github.com/ymh01011-ui/Metro)")

    override fun fetch(q: LyricsQuery): String? {
        val exact = Http.body(
            Http.url(
                "https://lrclib.net/api/get",
                "track_name" to q.title, "artist_name" to q.artist, "album_name" to q.album,
                "duration" to q.seconds.takeIf { it > 0 }?.toString()
            ),
            headers
        )
        exact?.let { JSONObject(it).str("syncedLyrics") }?.let { return it }

        val found = Http.body(
            Http.url("https://lrclib.net/api/search", "track_name" to q.title, "artist_name" to q.artist),
            headers
        ) ?: return null
        val array = JSONArray(found)
        var best: String? = null
        var bestDrift = Double.MAX_VALUE
        for (i in 0 until array.length()) {
            val hit = array.optJSONObject(i) ?: continue
            val synced = hit.str("syncedLyrics") ?: continue
            val duration = if (hit.isNull("duration")) null else hit.optDouble("duration")
            if (!TrackMatch.durationOk(q.durationMs, duration, 8.0)) continue
            val drift = TrackMatch.drift(q.durationMs, duration)
            if (drift < bestDrift) {
                bestDrift = drift
                best = synced
            }
        }
        return best
    }
}

private object KuGouSource : LyricsSource {
    override val name = "KuGou"
    private val STAMPED = Regex("""\[\d{2}:\d{2}\.\d{2,3}].*""")
    private val STAMP = Regex("""\[\d{2}:\d{2}\.\d{2,3}]""")
    private val CREDIT = Regex(""".+][^\[]+[:：].+""")
    private val INSTRUMENTAL = Regex("""纯音乐.*欣赏""")
    private val PARENTHETICAL = Regex("""[(（].*?[)）]""")

    private class Candidate(val id: String, val accessKey: String)

    override fun fetch(q: LyricsQuery): String? {
        val keyword = buildString {
            append(q.title.stripParenthetical())
            append(" - ")
            append(q.artist.stripParenthetical())
            if (!q.album.isNullOrBlank()) append(' ').append(q.album)
        }
        val seconds = q.seconds.toInt()
        var candidate: Candidate? = null
        for (hash in searchSongs(keyword, seconds)) {
            candidate = searchLyrics(hash = hash, keyword = null, seconds = seconds)?.firstOrNull()
            if (candidate != null) break
        }
        if (candidate == null) {
            candidate = searchLyrics(hash = null, keyword = keyword, seconds = seconds)?.firstOrNull()
        }
        candidate ?: return null
        val lrc = download(candidate) ?: return null
        return lrc.takeIf { it.isNotBlank() }
    }

    private fun String.stripParenthetical(): String = replace(PARENTHETICAL, "").trim().ifBlank { this }

    private fun searchSongs(keyword: String, seconds: Int): List<String> {
        val url = Http.url(
            "https://mobileservice.kugou.com/api/v3/search/song",
            "version" to "9108", "plat" to "0", "pagesize" to "8", "showtype" to "0",
            "keyword" to keyword
        )
        val info = JSONObject(Http.body(url) ?: return emptyList())
            .optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        val hits = ArrayList<Pair<String, Int>>()
        for (i in 0 until info.length()) {
            val item = info.optJSONObject(i) ?: continue
            val hash = item.str("hash") ?: continue
            val duration = item.optInt("duration", -1)
            if (seconds > 0 && Math.abs(duration - seconds) > 8) continue
            hits.add(hash to Math.abs(duration - seconds))
        }
        return hits.sortedBy { it.second }.map { it.first }
    }

    private fun searchLyrics(hash: String?, keyword: String?, seconds: Int): List<Candidate>? {
        val url = Http.url(
            "https://lyrics.kugou.com/search",
            "ver" to "1", "man" to "yes", "client" to "pc",
            "hash" to hash,
            "keyword" to keyword,
            "duration" to if (hash == null && seconds > 0) (seconds * 1000).toString() else null
        )
        val array = JSONObject(Http.body(url) ?: return null).optJSONArray("candidates") ?: return null
        val out = ArrayList<Candidate>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            out.add(Candidate(item.str("id") ?: continue, item.str("accesskey") ?: continue))
        }
        return out
    }

    private fun download(candidate: Candidate): String? {
        val url = Http.url(
            "https://lyrics.kugou.com/download",
            "fmt" to "lrc", "charset" to "utf8", "client" to "pc", "ver" to "1",
            "id" to candidate.id, "accesskey" to candidate.accessKey
        )
        val content = JSONObject(Http.body(url) ?: return null).str("content") ?: return null
        val decoded = Base64Lite.decode(content)?.toString(Charsets.UTF_8) ?: return null
        val stripped = stripCredits(decoded)
        if (stripped.isBlank()) return null
        val sung = stripped.lineSequence().map { STAMP.replace(it, "").trim() }.filter { it.isNotEmpty() }.toList()
        if (sung.isNotEmpty() && sung.all { INSTRUMENTAL.containsMatchIn(it) }) return null
        return stripped
    }

    /** KuGou wraps the song in credit lines (lyricist, composer...) at both ends. */
    internal fun stripCredits(lrc: String): String {
        val lines = lrc.lineSequence().filter { STAMPED.matches(it) }.toList()
        if (lines.isEmpty()) return ""
        val headLimit = minOf(30, lines.lastIndex)
        val headCut = (headLimit downTo 0).firstOrNull { CREDIT.matches(lines[it]) }?.let { it + 1 } ?: 0
        val body = lines.drop(headCut)
        val tailLimit = minOf(30, body.lastIndex)
        val tailCut = (0..tailLimit).firstOrNull { CREDIT.matches(body[body.lastIndex - it]) }?.let { it + 1 } ?: 0
        return body.dropLast(tailCut).joinToString("\n")
    }
}

// ------------------------------------------------------------------------------------------
// Plumbing
// ------------------------------------------------------------------------------------------

internal object Http {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/139.0.0.0 Mobile Safari/537.36"

    class Response(val code: Int, val body: String?)

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 4 * 1024 * 1024,
        timeoutMs: Int = 10_000
    ): Response {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("User-Agent", UA)
            connection.setRequestProperty("Accept", "*/*")
            headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            val code = connection.responseCode
            if (code !in 200..299) {
                Response(code, null)
            } else {
                val bytes = connection.inputStream.use { readLimited(it, maxBytes) }
                Response(code, bytes?.toString(Charsets.UTF_8))
            }
        } catch (e: Exception) {
            Response(-1, null)
        } finally {
            connection?.disconnect()
        }
    }

    fun body(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 4 * 1024 * 1024
    ): String? = get(url, headers, maxBytes).body?.takeIf { it.isNotBlank() }

    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /** Parameters whose value is null or blank are left out. */
    fun url(base: String, vararg params: Pair<String, String?>): String {
        val query = params.mapNotNull { (key, value) ->
            if (value.isNullOrBlank()) null else "${encode(key)}=${encode(value)}"
        }.joinToString("&")
        return if (query.isEmpty()) base else "$base?$query"
    }

    /** Null when the body is longer than [limit]: a truncated document is worse than none. */
    private fun readLimited(input: InputStream, limit: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > limit) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}

/** `null` for a key that is missing, JSON null or blank (org.json's optString would say "null"). */
internal fun JSONObject.str(key: String): String? =
    if (isNull(key)) null else optString(key, "").takeIf { it.isNotBlank() }

/** java.util.Base64 needs Android 8; this app still supports 5. */
internal object Base64Lite {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun decode(input: String): ByteArray? {
        val clean = input.filter { !it.isWhitespace() && it != '=' }
            .replace('-', '+').replace('_', '/')
        val out = java.io.ByteArrayOutputStream(clean.length * 3 / 4)
        var buffer = 0
        var bits = 0
        for (c in clean) {
            val value = ALPHABET.indexOf(c)
            if (value < 0) return null
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}

/**
 * Wrong words in time with the right song are worse than no words, so a hit must be the same
 * title (version words like "live" or "remix" included), share an artist, and be about as long.
 */
internal object TrackMatch {
    private val BRACKETED = Regex("""[(\[][^)\]]*[)\]]""")
    private val COMBINING = Regex("""\p{Mn}+""")
    private val WHITESPACE = Regex("""\s+""")
    private val ARTIST_SEPARATORS = Regex(
        """\s*(?:,|&|;|/|\s+and\s+|\s+x\s+|\s+with\s+|\s+feat\.?\s+|\s+ft\.?\s+)\s*""",
        RegexOption.IGNORE_CASE
    )
    private val VERSION_WORDS = setOf(
        "live", "remix", "remixed", "mix", "acoustic", "unplugged", "instrumental",
        "karaoke", "cappella", "acapella", "demo", "edit", "version", "cover",
        "sped", "slowed", "reverb", "nightcore", "lofi", "orchestral", "extended"
    )

    fun matches(title: String, artist: String, hitTitle: String, hitArtist: String): Boolean {
        if (coreOf(title) != coreOf(hitTitle)) return false
        if (versionOf(title) != versionOf(hitTitle)) return false
        val wanted = artistsOf(artist)
        return wanted.isEmpty() || artistsOf(hitArtist).any { it in wanted }
    }

    fun durationOk(wantMs: Long, hitSeconds: Double?, toleranceSeconds: Double): Boolean =
        wantMs <= 0 || hitSeconds == null || Math.abs(hitSeconds - wantMs / 1000.0) <= toleranceSeconds

    fun drift(wantMs: Long, hitSeconds: Double?): Double =
        if (wantMs <= 0 || hitSeconds == null) 0.0 else Math.abs(hitSeconds - wantMs / 1000.0)

    private fun coreOf(title: String): String =
        normalized(title.replace(BRACKETED, " ").substringBefore(" - ")).ifEmpty { normalized(title) }

    private fun versionOf(title: String): Set<String> {
        val extras = BRACKETED.findAll(title).joinToString(" ") { it.value } +
                " " + title.substringAfter(" - ", "")
        return normalized(extras).split(' ').filter { it in VERSION_WORDS }.toSet()
    }

    private fun artistsOf(artist: String): Set<String> =
        artist.split(ARTIST_SEPARATORS).map(::normalized).filter { it.isNotEmpty() }.toSet()

    private fun normalized(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(COMBINING, "")
            .lowercase(Locale.ROOT)
            .map { if (it.isLetterOrDigit()) it else ' ' }
            .joinToString("")
            .replace(WHITESPACE, " ")
            .trim()
}

private val CREDITS = listOf(
    Regex("""\s*[(\[]\s*(feat|ft|featuring|with)\b[^)\]]*[)\]]""", RegexOption.IGNORE_CASE),
    Regex("""\s+(feat|ft|featuring)\.?\s+.*$""", RegexOption.IGNORE_CASE),
    Regex(
        """\s*[(\[]\s*(official\s*)?(music\s*)?""" +
                """(video|audio|visuali[sz]er|lyrics?\s*video|lyrics?|m/?v|hd|hq|4k|full\s*song)\s*[)\]]""",
        RegexOption.IGNORE_CASE
    ),
    Regex("""\s*[(\[]\s*official\s*[)\]]""", RegexOption.IGNORE_CASE)
)

/** "Dracula (feat. JENNIE)" is filed as "Dracula" everywhere; remixes and live cuts stay as they are. */
internal fun String.forLyricsSearch(): String {
    var name = this
    CREDITS.forEach { name = it.replace(name, " ") }
    return name.replace(Regex("""\s+"""), " ").trim().trimEnd(',', '-', '–', '—').trim()
        .ifBlank { trim() }
}

internal fun String.artistForLyricsSearch(): String = removeSuffix(" - Topic").trim().ifBlank { trim() }
