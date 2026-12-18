package code.name.monkey.retromusic.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** إعدادات المصادر. اللي فاضي بيتخطّى تلقائي. */
object TagSourcesConfig {
    /** مفتاح AcoustID (مجاني): https://acoustid.org/new-application */
    const val ACOUSTID_API_KEY = ""

    /** توكن Discogs (مجاني): https://www.discogs.com/settings/developers (البحث بيحتاج توكن) */
    const val DISCOGS_TOKEN = "iKzVkmbSxvoEmZKeBRDApUqwAsFEEFWriGzpHRdg"

    /** المفتاح التجريبي المجاني لـ TheAudioDB (30 طلب/دقيقة) */
    const val AUDIODB_KEY = "123"

    /** MusicBrainz بيطلب User-Agent واضح */
    const val USER_AGENT = "MetroMusicPlayer/1.0 (https://github.com/ymh01011-ui/Metro)"

    /** أقصى عدد genres في النتيجة */
    const val MAX_GENRES = Int.MAX_VALUE // من غير حد أقصى

    /** في الضغطة المطوّلة: لو المصادر الأساسية جمعت أقل من كده، بنكمّل من الباقيين ونقف عنده. */
    const val FILL_GENRES_TO = 5

    /**
     * مؤقتًا: true = Apple Music بس (بنفس التوكن والهيدرز بتوع فيديو الألبوم) وباقي المصادر متعطلة.
     * رجّعها false لتشغيل كل المصادر (Apple Music هيفضل أول مصدر في الترتيب).
     */
    val ONLY_APPLE_MUSIC = true
}

/** المدخلات: اللي عارفينه عن الأغنية. */
data class TagQuery(
    val title: String,
    val artist: String,
    val album: String? = null,
    val filePath: String? = null,
    val durationSec: Int = 0
)

/** نتيجة مصدر واحد، أو النتيجة النهائية بعد الدمج. أي حقل null = المصدر ما لقاهوش. */
class TagCandidate(
    val source: String,
    var title: String? = null,
    var album: String? = null,
    var artist: String? = null,
    var albumArtist: String? = null,
    var composer: String? = null,
    var year: String? = null,
    var trackNumber: String? = null,
    var trackTotal: String? = null,
    var discNumber: String? = null,
    var discTotal: String? = null,
    var coverUrl: String? = null,
    var genres: List<String> = emptyList(),
    var mbRecordingId: String? = null,
    var mbReleaseId: String? = null,
    var mbRecordingIds: List<String> = emptyList(),
    var isrc: String? = null,
    var discogsReleaseId: Long = 0L,
    /** المصادر اللي ساهمت فعلاً (للنتيجة النهائية بس) */
    var usedSources: List<String> = emptyList()
)

/**
 * بيجيب التاجات من كذا مصدر مع بعض:
 *  1) iTunes بالاسم والفنان.
 *  2) لو ملقاش: بصمة صوتية -> AcoustID -> MusicBrainz، وبعدين يرجع iTunes بالبيانات اللي لقاها.
 *  3) كل المصادر (iTunes, Deezer, MusicBrainz, Last.fm, Discogs, TheAudioDB) بالتوازي.
 *  4) كل خانة بتتاخد من أول مصدر عنده قيمة بترتيب الأفضل للأسوأ. الـ genres بتتجمع من الكل من غير تكرار.
 */
/** أغنية واحدة من نتايج بحث Apple Music في شاشة اختيار التاجات. */
data class AppleSongOption(
    val id: String,
    val country: String,
    val title: String,
    val artist: String,
    val album: String,
    val year: String,
    val thumbUrl: String
)

/** خيار غلاف واحد في شاشة الاختيار. thumbUrl للعرض، fullUrl اللي بيتحمّل لو اتختار. */
data class CoverOption(
    val thumbUrl: String,
    val fullUrl: String,
    val size: Int,
    val edition: String
)

object TagMetadataFetcher {

    private const val LASTFM_URL = "https://ws.audioscrobbler.com/2.0/"

    suspend fun fetch(
        query: TagQuery,
        fingerprinter: AudioFingerprinter = ChromaprintFingerprinter,
        /** true = كل المصادر (Apple Music أساسي والباقي بيكمّل). الافتراضي: Apple Music بس لو ONLY_APPLE_MUSIC شغّالة. */
        fullMode: Boolean = false
    ): TagCandidate? = coroutineScope {
        if (query.title.isBlank()) return@coroutineScope null

        // الضغطة العادية: Apple Music بس. الضغطة المطوّلة (fullMode): كل المصادر
        if (TagSourcesConfig.ONLY_APPLE_MUSIC && !fullMode) {
            val apple = appleMusic(query) ?: return@coroutineScope null
            return@coroutineScope singleSource(apple)
        }

        // Apple Music الأول: هو المصدر الأساسي، ولو لقى الأغنية بنثبّت بياناتها كأساس لباقي المصادر
        val apple = appleMusic(query)
        var base = if (apple != null) query.copy(
            title = apple.title ?: query.title,
            artist = apple.artist ?: query.artist,
            album = apple.album ?: query.album
        ) else query
        var itunes = itunes(base)
        var fromFingerprint: TagCandidate? = null

        if (itunes == null) {
            if (apple == null) {
                fromFingerprint = identifyByFingerprint(query, fingerprinter)
                if (fromFingerprint != null) {
                    base = query.copy(
                        title = fromFingerprint.title ?: query.title,
                        artist = fromFingerprint.artist ?: query.artist,
                        album = fromFingerprint.album ?: query.album
                    )
                    itunes = itunes(base)
                }
            }
        } else if (apple == null) {
            base = query.copy(
                title = itunes.title ?: query.title,
                artist = itunes.artist ?: query.artist,
                album = itunes.album ?: query.album
            )
        }

        val resolved = base
        val deezer = async { deezer(resolved) }
        val musicBrainz = async { musicBrainz(resolved) }
        val discogs = async { discogs(resolved) }
        val audioDb = async { audioDb(resolved) }

        val deezerC = deezer.await()
        val discogsC = discogs.await()
        val audioDbC = audioDb.await()
        val mb = musicBrainz.await() ?: fromFingerprint
        // الترتيب هنا = الأفضل للأسوأ لكل خانة. Last.fm متشال لأنه مش بيرجّع نتائج.
        val ordered = listOfNotNull(apple, itunes, deezerC, mb, audioDbC, discogsC)
        if (ordered.isEmpty()) return@coroutineScope null

        val merged = TagCandidate(source = "merged")
        fun pick(sel: (TagCandidate) -> String?): String? =
            ordered.firstNotNullOfOrNull { c -> sel(c)?.trim()?.takeIf { it.isNotEmpty() } }

        merged.title = pick { it.title }
        merged.album = pick { it.album }
        merged.artist = pick { it.artist }
        merged.albumArtist = pick { it.albumArtist }
        merged.year = bestDate(ordered.map { it.year })
        merged.trackNumber = pick { it.trackNumber }
        merged.trackTotal = pick { it.trackTotal }
        merged.discNumber = pick { it.discNumber }
        merged.discTotal = pick { it.discTotal }
        merged.coverUrl = pick { it.coverUrl }
        merged.composer = pick { it.composer }
        merged.mbRecordingId = mb?.mbRecordingId
        merged.mbReleaseId = mb?.mbReleaseId

        // الغلاف: لو مفيش من iTunes/Deezer، نجرب Cover Art Archive بتاع MusicBrainz كآخر حل
        if (merged.coverUrl == null && merged.mbReleaseId != null) {
            merged.coverUrl = "https://coverartarchive.org/release/${merged.mbReleaseId}/front-500"
        }
        // الملحن: مفيش مصدر بيرجّعه مباشرة، فبندوّر لو الخانة لسه فاضية:
        // 1) MusicBrainz (علاقات work) على أكتر من تسجيل + تسجيلات الـ ISRC بتاع Deezer
        // 2) Discogs credits (Written-By / Composed By)
        if (merged.composer == null) {
            val ids = LinkedHashSet<String>()
            mb?.mbRecordingIds?.let { ids.addAll(it) }
            mb?.mbRecordingId?.let { ids.add(it) }
            deezerC?.isrc?.let { isrc ->
                mbGet("isrc/$isrc")?.optJSONArray("recordings")?.let { arr ->
                    for (i in 0 until minOf(arr.length(), 3)) {
                        arr.optJSONObject(i)?.optString("id").nullIfBlank()?.let { ids.add(it) }
                    }
                }
            }
            merged.composer = composerOfAny(ids.toList().take(5))
        }
        if (merged.composer == null && discogsC != null && discogsC.discogsReleaseId > 0) {
            merged.composer = discogsComposer(discogsC.discogsReleaseId, merged.title ?: base.title)
        }

        // الـ genres: Apple Music ثم iTunes ثم Deezer ثم Discogs (مفتوحين من غير حد)،
        // ولو جمعوا أقل من 5 بنكمّل من MusicBrainz ثم TheAudioDB ونقف عند 5
        merged.genres = priorityGenres(
            primary = listOf(apple, itunes, deezerC, discogsC).map { it?.genres.orEmpty() },
            fallback = listOf(mb, audioDbC).map { it?.genres.orEmpty() }
        )
        merged.usedSources = ordered.map { it.source }
        // آخر حاجة (بعد كل البحث): (feat. X) / (with X) تتشال من العنوان وتروح للفنان
        splitFeaturing(merged.title, merged.artist).let { (t, a) ->
            merged.title = t
            merged.artist = a
        }
        merged
    }

    // ───────────────────────── تشخيص: نتيجة كل مصدر لوحده ─────────────────────────

    /**
     * بيجرب كل مصدر لوحده (بغض النظر عن ONLY_APPLE_MUSIC) ويرجّع تقرير نصي بالنتيجة الخام.
     * "مفيش نتيجة" معناها إن المصدر ما لقاش الأغنية أو الطلب فشل (النت، التوكن، المفتاح...).
     */
    suspend fun debugReport(query: TagQuery): String {
        val sb = StringBuilder()
        sb.append("بحث: ${query.artist} - ${query.title}")
        query.album?.takeIf { it.isNotBlank() }?.let { sb.append(" [$it]") }
        sb.append("\n")

        suspend fun run(name: String, block: suspend () -> TagCandidate?) {
            val t0 = System.currentTimeMillis()
            var error: String? = null
            val r = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = "${e.javaClass.simpleName}: ${e.message}"
                null
            }
            val ms = System.currentTimeMillis() - t0
            sb.append("\n══ $name (${ms}ms)\n")
            when {
                error != null -> sb.append("إكسبشن: $error\n")
                r == null -> sb.append("مفيش نتيجة\n")
                else -> sb.append(dump(r))
            }
        }

        run("Apple Music") { appleMusic(query) }
        run("iTunes") { itunes(query) }
        run("Deezer") { deezer(query) }
        run("MusicBrainz") { musicBrainz(query) }
        run("Last.fm") { lastFm(query) }
        run("Discogs") { discogs(query) }
        run("TheAudioDB") { audioDb(query) }
        return sb.toString()
    }

    private fun dump(c: TagCandidate): String = buildString {
        fun line(label: String, v: String?) {
            if (!v.isNullOrBlank()) append("$label: $v\n")
        }
        line("title", c.title)
        line("artist", c.artist)
        line("albumArtist", c.albumArtist)
        line("album", c.album)
        line("composer", c.composer)
        line("year", c.year)
        line("track", listOfNotNull(c.trackNumber, c.trackTotal).joinToString("/"))
        line("disc", listOfNotNull(c.discNumber, c.discTotal).joinToString("/"))
        line("genres", c.genres.joinToString(", "))
        line("isrc", c.isrc)
        line("cover", c.coverUrl)
        line("mbRecordingId", c.mbRecordingId)
        line("mbReleaseId", c.mbReleaseId)
        if (c.discogsReleaseId > 0) line("discogsReleaseId", c.discogsReleaseId.toString())
    }

    // ───────────────────────── اختيارات الغلاف من Apple Music ─────────────────────────

    private const val COVER_SIZE = 1200

    private fun artUrl(template: String, size: Int): String = template
        .replace("{w}", size.toString()).replace("{h}", size.toString())
        .replace("{c}", "bb").replace("{f}", "jpg")

    /** ألبومات/إصدارات Apple Music اللي غلافها يناسب الأغنية، الأقرب الأول (أقصى max). */
    suspend fun appleCoverOptions(query: TagQuery, max: Int = 10): List<CoverOption> =
        withContext(Dispatchers.IO) {
            try {
                val token = AppleMusicAuth.token() ?: return@withContext emptyList()
                val wanted = listOfNotNull(query.album, query.title).map { norm(it) }.filter { it.isNotEmpty() }
                val term = enc("${query.artist} ${query.album?.takeIf { it.isNotBlank() } ?: query.title}".trim())
                val storefronts = listOf("us", Locale.getDefault().country.lowercase(Locale.ROOT), "in", "gb")
                    .filter { it.length == 2 }.distinct()
                val seen = HashSet<String>()
                val scored = ArrayList<Pair<Int, CoverOption>>()

                fun add(name: String?, artist: String?, art: JSONObject?) {
                    val artObj = art ?: return
                    val template = artObj.optString("url").nullIfBlank() ?: return
                    if (name.isNullOrBlank() || !seen.add(template)) return
                    val artistScore = artistSimilar(query.artist, artist)
                    if (query.artist.isNotBlank() && artistScore == 0) return
                    val n = norm(name)
                    if (n.isEmpty()) return
                    var nameScore = 0
                    for (w in wanted) {
                        val sc = when {
                            n == w -> 3
                            n.contains(w) || w.contains(n) -> 2
                            else -> 0
                        }
                        if (sc > nameScore) nameScore = sc
                    }
                    if (nameScore == 0) return
                    val original = artObj.optInt("width", COVER_SIZE)
                    val size = minOf(if (original > 0) original else COVER_SIZE, COVER_SIZE)
                    scored += (artistScore * 2 + nameScore) to CoverOption(
                        thumbUrl = artUrl(template, 600),
                        fullUrl = artUrl(template, size),
                        size = size,
                        edition = name
                    )
                }

                for (country in storefronts) {
                    val results = AppleMusicAuth.getJson(
                        "https://amp-api.music.apple.com/v1/catalog/$country/search" +
                                "?term=$term&types=albums,songs&limit=10&l=en-US&platform=web",
                        token
                    )?.optJSONObject("results")
                    if (results == null) continue

                    val albums = results.optJSONObject("albums")?.optJSONArray("data")
                    if (albums != null) {
                        for (i in 0 until albums.length()) {
                            val a = albums.optJSONObject(i)?.optJSONObject("attributes")
                            if (a != null) add(a.optString("name"), a.optString("artistName"), a.optJSONObject("artwork"))
                        }
                    }
                    val songs = results.optJSONObject("songs")?.optJSONArray("data")
                    if (songs != null) {
                        for (i in 0 until songs.length()) {
                            val a = songs.optJSONObject(i)?.optJSONObject("attributes")
                            if (a != null) add(a.optString("albumName"), a.optString("artistName"), a.optJSONObject("artwork"))
                        }
                    }
                    if (scored.size >= max) break
                }
                scored.sortedByDescending { it.first }.map { it.second }.take(max)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
        }

    // ───────────────────────── Apple Music (نفس توكن فيديو الألبوم) ─────────────────────────

    /** نتيجة Apple Music لوحدها (لما باقي المصادر متعطلة) بنفس شكل النتيجة المدموجة. */
    private fun singleSource(c: TagCandidate): TagCandidate {
        val (cleanTitle, cleanArtist) = splitFeaturing(c.title, c.artist)
        return singleSourceOf(c, cleanTitle, cleanArtist)
    }

    private fun singleSourceOf(c: TagCandidate, title: String?, artist: String?): TagCandidate = TagCandidate(
        source = "merged",
        title = title,
        album = c.album,
        artist = artist,
        albumArtist = c.albumArtist,
        composer = c.composer,
        year = normalizeDate(c.year),
        trackNumber = c.trackNumber,
        trackTotal = c.trackTotal,
        discNumber = c.discNumber,
        // Apple Music مبترجّعش عدد الديسكات، فلو ناقص بنساويه برقم الديسك
        discTotal = c.discTotal ?: c.discNumber,
        coverUrl = c.coverUrl,
        genres = mergeGenres(listOf(c.genres)),
        isrc = c.isrc,
        usedSources = listOf(c.source)
    )

    private suspend fun appleMusic(q: TagQuery): TagCandidate? = withContext(Dispatchers.IO) {
        try {
            val token = AppleMusicAuth.token() ?: return@withContext null
            // نفس ترتيب الـ storefronts بتاع الفيديو: us الأول، وبعدين بلد الجهاز، وبعدين in/gb
            val storefronts = listOf("us", Locale.getDefault().country.lowercase(Locale.ROOT), "in", "gb")
                .filter { it.length == 2 }.distinct()
            val term = enc("${q.artist} ${q.title}".trim())

            for (country in storefronts) {
                val songs = AppleMusicAuth.getJson(
                    "https://amp-api.music.apple.com/v1/catalog/$country/search" +
                            "?term=$term&types=songs&limit=10&l=en-US&platform=web",
                    token
                )?.optJSONObject("results")?.optJSONObject("songs")?.optJSONArray("data") ?: continue

                var best: JSONObject? = null
                var bestScore = -1
                for (i in 0 until songs.length()) {
                    val o = songs.optJSONObject(i) ?: continue
                    val a = o.optJSONObject("attributes") ?: continue
                    val s = matchScore(q, a.optString("name"), a.optString("artistName"), a.optString("albumName"))
                    if (s > bestScore) {
                        best = o; bestScore = s
                    }
                }
                val hit = best ?: continue // مش موجودة في البلد دي، جرّب اللي بعدها
                val built = buildAppleCandidate(country, hit, token)
                if (built != null) return@withContext built
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** بيبني نتيجة Apple Music كاملة من أغنية (بيجيب تفاصيل الألبوم من طلب تاني). */
    private fun buildAppleCandidate(country: String, hit: JSONObject, token: String): TagCandidate? {
        val a = hit.optJSONObject("attributes") ?: return null

        // تفاصيل الألبوم (عدد التراكات، فنان الألبوم، الغلاف). لو فشل بنكمل بنتيجة البحث.
        val albumAttrs = try {
            AppleMusicAuth.getJson(
                "https://amp-api.music.apple.com/v1/catalog/$country/songs/${hit.optString("id")}" +
                        "?include=albums&l=en-US&platform=web",
                token
            )?.optJSONArray("data")?.optJSONObject(0)
                ?.optJSONObject("relationships")?.optJSONObject("albums")
                ?.optJSONArray("data")?.optJSONObject(0)?.optJSONObject("attributes")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

        val genres = mutableListOf<String>()
        a.optJSONArray("genreNames")?.let { arr -> for (k in 0 until arr.length()) genres += arr.optString(k) }
        if (genres.isEmpty()) {
            albumAttrs?.optJSONArray("genreNames")
                ?.let { arr -> for (k in 0 until arr.length()) genres += arr.optString(k) }
        }

        val artworkUrl = (a.optJSONObject("artwork") ?: albumAttrs?.optJSONObject("artwork"))
            ?.optString("url").nullIfBlank()
            ?.replace("{w}", "1200")?.replace("{h}", "1200")

        return TagCandidate(
            source = "Apple Music",
            title = a.optString("name").nullIfBlank(),
            album = (a.optString("albumName").nullIfBlank() ?: albumAttrs?.optString("name").nullIfBlank()),
            artist = a.optString("artistName").nullIfBlank(),
            albumArtist = albumAttrs?.optString("artistName").nullIfBlank(),
            composer = a.optString("composerName").nullIfBlank(),
            year = (a.optString("releaseDate").nullIfBlank() ?: albumAttrs?.optString("releaseDate").nullIfBlank())
                ?.take(10),
            trackNumber = a.optInt("trackNumber").positiveOrNull(),
            trackTotal = albumAttrs?.optInt("trackCount")?.positiveOrNull(),
            discNumber = a.optInt("discNumber").positiveOrNull(),
            coverUrl = artworkUrl,
            genres = genres,
            isrc = a.optString("isrc").nullIfBlank()
        )
    }

    // ───────────────────────── نتايج بحث الأغاني (شاشة الاختيار) ─────────────────────────

    /** أغاني Apple Music المطابقة للبحث، الأقرب الأول (أقصى max). */
    suspend fun appleSongOptions(query: TagQuery, max: Int = 10): List<AppleSongOption> =
        withContext(Dispatchers.IO) {
            try {
                val token = AppleMusicAuth.token() ?: return@withContext emptyList()
                val storefronts = listOf("us", Locale.getDefault().country.lowercase(Locale.ROOT), "in", "gb")
                    .filter { it.length == 2 }.distinct()
                val term = enc("${query.artist} ${query.title}".trim())
                val seen = HashSet<String>()
                val scored = ArrayList<Pair<Int, AppleSongOption>>()

                for (country in storefronts) {
                    val songs = AppleMusicAuth.getJson(
                        "https://amp-api.music.apple.com/v1/catalog/$country/search" +
                                "?term=$term&types=songs&limit=15&l=en-US&platform=web",
                        token
                    )?.optJSONObject("results")?.optJSONObject("songs")?.optJSONArray("data")
                    if (songs == null) continue

                    for (i in 0 until songs.length()) {
                        val o = songs.optJSONObject(i) ?: continue
                        val a = o.optJSONObject("attributes") ?: continue
                        val id = o.optString("id")
                        if (id.isEmpty() || !seen.add(id)) continue
                        val name = a.optString("name")
                        val artist = a.optString("artistName")
                        val album = a.optString("albumName")
                        val template = a.optJSONObject("artwork")?.optString("url").orEmpty()
                        scored += matchScore(query, name, artist, album) to AppleSongOption(
                            id = id,
                            country = country,
                            title = name,
                            artist = artist,
                            album = album,
                            year = a.optString("releaseDate").take(10),
                            thumbUrl = if (template.isEmpty()) "" else artUrl(template, 300)
                        )
                    }
                    if (scored.size >= max) break
                }
                scored.sortedByDescending { it.first }.map { it.second }.take(max)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
        }

    /** تاجات أغنية Apple Music اللي اتختارت من الشاشة (بنفس تنضيف feat. والتاريخ والـ genres). */
    suspend fun appleTagsById(id: String, country: String): TagCandidate? = withContext(Dispatchers.IO) {
        try {
            val token = AppleMusicAuth.token() ?: return@withContext null
            val hit = AppleMusicAuth.getJson(
                "https://amp-api.music.apple.com/v1/catalog/$country/songs/$id?l=en-US&platform=web",
                token
            )?.optJSONArray("data")?.optJSONObject(0) ?: return@withContext null
            val c = buildAppleCandidate(country, hit, token) ?: return@withContext null
            singleSource(c)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    // ───────────────────────── iTunes ─────────────────────────

    private suspend fun itunes(q: TagQuery): TagCandidate? {
        val term = enc("${q.artist} ${q.title}".trim())
        val json = get(
            "https://itunes.apple.com/search?term=$term&media=music&entity=song" +
                    "&limit=10&country=US&lang=en_us"
        ) ?: return null
        val results = json.optJSONArray("results") ?: return null
        var best: JSONObject? = null
        var bestScore = -1
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            val s = matchScore(q, o.optString("trackName"), o.optString("artistName"), o.optString("collectionName"))
            if (s > bestScore) {
                best = o; bestScore = s
            }
        }
        val o = best ?: return null
        return TagCandidate(
            source = "iTunes",
            title = o.optString("trackName").nullIfBlank(),
            album = o.optString("collectionName").nullIfBlank(),
            artist = o.optString("artistName").nullIfBlank(),
            albumArtist = o.optString("collectionArtistName").nullIfBlank(),
            year = o.optString("releaseDate").take(10).nullIfBlank(),
            trackNumber = o.optInt("trackNumber").positiveOrNull(),
            trackTotal = o.optInt("trackCount").positiveOrNull(),
            discNumber = o.optInt("discNumber").positiveOrNull(),
            discTotal = o.optInt("discCount").positiveOrNull(),
            coverUrl = o.optString("artworkUrl100").nullIfBlank()
                ?.replace("100x100bb", "1200x1200bb"),
            genres = listOfNotNull(o.optString("primaryGenreName").nullIfBlank())
        )
    }

    // ───────────────────────── Deezer ─────────────────────────

    private suspend fun deezer(q: TagQuery): TagCandidate? {
        val search = buildString {
            if (q.artist.isNotBlank()) append("artist:\"${clean(q.artist)}\" ")
            append("track:\"${clean(q.title)}\"")
        }
        val results = get("https://api.deezer.com/search/track?q=${enc(search)}&limit=8")
            ?.optJSONArray("data") ?: return null
        var best: JSONObject? = null
        var bestScore = -1
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            val s = matchScore(
                q, o.optString("title"),
                o.optJSONObject("artist")?.optString("name"),
                o.optJSONObject("album")?.optString("title")
            )
            if (s > bestScore) {
                best = o; bestScore = s
            }
        }
        val hit = best ?: return null
        val track = get("https://api.deezer.com/track/${hit.optLong("id")}") ?: return null
        val albumId = track.optJSONObject("album")?.optLong("id") ?: 0L
        val album = if (albumId > 0) get("https://api.deezer.com/album/$albumId") else null

        val genres = mutableListOf<String>()
        album?.optJSONObject("genres")?.optJSONArray("data")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.optString("name")?.let { genres += it }
        }
        return TagCandidate(
            source = "Deezer",
            title = track.optString("title").nullIfBlank(),
            album = (album?.optString("title") ?: track.optJSONObject("album")?.optString("title")).nullIfBlank(),
            artist = track.optJSONObject("artist")?.optString("name").nullIfBlank(),
            albumArtist = album?.optJSONObject("artist")?.optString("name").nullIfBlank(),
            year = (album?.optString("release_date") ?: track.optString("release_date")).take(10).nullIfBlank(),
            trackNumber = track.optInt("track_position").positiveOrNull(),
            trackTotal = album?.optInt("nb_tracks")?.positiveOrNull(),
            discNumber = track.optInt("disk_number").positiveOrNull(),
            coverUrl = album?.optString("cover_xl").nullIfBlank(),
            genres = genres,
            isrc = track.optString("isrc").nullIfBlank()
        )
    }

    // ───────────────────────── MusicBrainz ─────────────────────────

    private val mbMutex = Mutex()
    private var mbLastCall = 0L

    /** MusicBrainz: طلب واحد في الثانية كحد أقصى. */
    private suspend fun mbGet(path: String): JSONObject? = mbMutex.withLock {
        val wait = 1100L - (System.currentTimeMillis() - mbLastCall)
        if (wait > 0) delay(wait)
        val sep = if (path.contains('?')) '&' else '?'
        val r = get("https://musicbrainz.org/ws/2/$path${sep}fmt=json", retry503 = true)
        mbLastCall = System.currentTimeMillis()
        r
    }

    private suspend fun musicBrainz(q: TagQuery): TagCandidate? {
        val query = buildString {
            append("recording:\"${clean(q.title)}\"")
            if (q.artist.isNotBlank()) append(" AND artist:\"${clean(q.artist)}\"")
        }
        val recordings = mbGet("recording?query=${enc(query)}&limit=8")
            ?.optJSONArray("recordings") ?: return null
        var best: JSONObject? = null
        var bestScore = -1
        val scored = mutableListOf<Pair<Int, String>>()
        for (i in 0 until recordings.length()) {
            val o = recordings.optJSONObject(i) ?: continue
            val rel = pickRelease(o, q.album)
            val s = matchScore(q, o.optString("title"), creditName(o), rel?.optString("title"))
            if (s >= 0) scored += s to o.optString("id")
            if (s > bestScore) {
                best = o; bestScore = s
            }
        }
        val rec = best ?: return null
        val cand = parseRecording(rec, q.album)
        cand.mbRecordingIds = scored.sortedByDescending { it.first }.take(4).map { it.second }.filter { it.isNotBlank() }

        // genres: التسجيل + الـ release group + الفنان (كل واحد ليه طلب)
        val genres = mutableListOf<String>()
        mbGet("recording/${cand.mbRecordingId}?inc=genres")?.let { genres += mbGenres(it) }
        pickRelease(rec, q.album)?.optJSONObject("release-group")?.optString("id")?.nullIfBlank()?.let {
            mbGet("release-group/$it?inc=genres")?.let { j -> genres += mbGenres(j) }
        }
        rec.optJSONArray("artist-credit")?.optJSONObject(0)?.optJSONObject("artist")
            ?.optString("id")?.nullIfBlank()?.let {
                mbGet("artist/$it?inc=genres")?.let { j -> genres += mbGenres(j) }
            }
        cand.genres = genres
        return cand
    }

    private fun parseRecording(rec: JSONObject, wantedAlbum: String?): TagCandidate {
        val rel = pickRelease(rec, wantedAlbum)
        val media = rel?.optJSONArray("media")?.optJSONObject(0)
        val trackNo = media?.optJSONArray("track")?.optJSONObject(0)?.optString("number")
            ?.takeIf { it.all(Char::isDigit) }
        return TagCandidate(
            source = "MusicBrainz",
            title = rec.optString("title").nullIfBlank(),
            artist = creditName(rec),
            album = rel?.optString("title").nullIfBlank(),
            year = rel?.optString("date")?.take(10).nullIfBlank(),
            trackNumber = trackNo.nullIfBlank(),
            trackTotal = media?.optInt("track-count")?.positiveOrNull(),
            discNumber = media?.optInt("position")?.positiveOrNull(),
            mbRecordingId = rec.optString("id").nullIfBlank(),
            mbReleaseId = rel?.optString("id").nullIfBlank()
        )
    }

    private fun pickRelease(rec: JSONObject, wantedAlbum: String?): JSONObject? {
        val releases = rec.optJSONArray("releases") ?: return null
        if (!wantedAlbum.isNullOrBlank()) {
            for (i in 0 until releases.length()) {
                val r = releases.optJSONObject(i) ?: continue
                if (similar(wantedAlbum, r.optString("title")) > 0) return r
            }
        }
        return releases.optJSONObject(0)
    }

    private fun creditName(rec: JSONObject): String? {
        val credits = rec.optJSONArray("artist-credit") ?: return null
        val sb = StringBuilder()
        for (i in 0 until credits.length()) {
            val c = credits.optJSONObject(i) ?: continue
            sb.append(c.optString("name")).append(c.optString("joinphrase"))
        }
        return sb.toString().nullIfBlank()
    }

    private fun mbGenres(json: JSONObject): List<String> {
        val arr = json.optJSONArray("genres") ?: return emptyList()
        val list = mutableListOf<Pair<String, Int>>()
        for (i in 0 until arr.length()) {
            val g = arr.optJSONObject(i) ?: continue
            list += g.optString("name") to g.optInt("count")
        }
        return list.sortedByDescending { it.second }.take(4).map { it.first }.filter { it.isNotBlank() }
    }

    private suspend fun composerOfAny(recordingIds: List<String>): String? {
        for (id in recordingIds) {
            composerOf(id)?.let { return it }
        }
        return null
    }

    /** الملحن من MusicBrainz: recording -> work -> علاقات composer. */
    private suspend fun composerOf(recordingId: String): String? {
        val rels = mbGet("recording/$recordingId?inc=work-rels")?.optJSONArray("relations") ?: return null
        var workId: String? = null
        for (i in 0 until rels.length()) {
            val r = rels.optJSONObject(i) ?: continue
            if (r.optString("target-type") == "work") {
                workId = r.optJSONObject("work")?.optString("id").nullIfBlank()
                if (workId != null) break
            }
        }
        val work = mbGet("work/${workId ?: return null}?inc=artist-rels") ?: return null
        val relations = work.optJSONArray("relations") ?: return null
        fun names(type: String): List<String> {
            val out = mutableListOf<String>()
            for (i in 0 until relations.length()) {
                val r = relations.optJSONObject(i) ?: continue
                if (r.optString("type") == type) {
                    r.optJSONObject("artist")?.optString("name").nullIfBlank()?.let { out += it }
                }
            }
            return out.distinct()
        }
        return names("composer").ifEmpty { names("writer") }.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    // ───────────────────────── AcoustID (بصمة صوتية) ─────────────────────────

    private suspend fun identifyByFingerprint(q: TagQuery, fingerprinter: AudioFingerprinter): TagCandidate? {
        if (TagSourcesConfig.ACOUSTID_API_KEY.isBlank()) return null
        val path = q.filePath ?: return null
        val fp = try {
            fingerprinter.fingerprint(path, q.durationSec)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return null

        val body = "client=${enc(TagSourcesConfig.ACOUSTID_API_KEY)}&meta=recordingids" +
                "&duration=${fp.durationSec}&fingerprint=${enc(fp.fingerprint)}"
        val results = post("https://api.acoustid.org/v2/lookup", body)?.optJSONArray("results") ?: return null

        var recordingId: String? = null
        var bestScore = 0.8 // أقل من كده نعتبره مش مطابق
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            val score = r.optDouble("score", 0.0)
            val id = r.optJSONArray("recordings")?.optJSONObject(0)?.optString("id").nullIfBlank()
            if (id != null && score >= bestScore) {
                bestScore = score; recordingId = id
            }
        }
        val rec = mbGet("recording/${recordingId ?: return null}?inc=artists+releases+release-groups") ?: return null
        return parseRecording(rec, q.album)
    }

    // ───────────────────────── Last.fm ─────────────────────────

    private suspend fun lastFm(q: TagQuery): TagCandidate? {
        val key = LastFmBiographyFetcher.API_KEY
        if (key.isBlank() || q.artist.isBlank()) return null
        val a = enc(q.artist)
        val t = enc(q.title)
        val common = "&api_key=$key&format=json&autocorrect=1"

        val trackTags = get("${LASTFM_URL}?method=track.gettoptags&artist=$a&track=$t$common")
        val artistTags = get("${LASTFM_URL}?method=artist.gettoptags&artist=$a$common")
        val info = get("${LASTFM_URL}?method=track.getinfo&artist=$a&track=$t$common")

        val artistNorm = norm(q.artist)
        val genres = lastFmTags(trackTags, 40, 3, artistNorm) + lastFmTags(artistTags, 50, 2, artistNorm)
        val album = info?.optJSONObject("track")?.optJSONObject("album")
        val albumTitle = album?.optString("title").nullIfBlank()
        val position = album?.optJSONObject("@attr")?.optString("position").nullIfBlank()
        if (genres.isEmpty() && albumTitle == null) return null
        return TagCandidate(source = "Last.fm", album = albumTitle, trackNumber = position, genres = genres)
    }

    private val lastFmNoise = setOf(
        "seen live", "favorites", "favourites", "favorite", "favourite", "love", "loved", "albums i own",
        "male vocalists", "female vocalists", "good", "awesome", "beautiful", "best", "my music",
        "spotify", "owned", "check out", "under 2000 listeners", "all", "music", "usa", "uk"
    )

    private fun lastFmTags(json: JSONObject?, minCount: Int, max: Int, artistNorm: String): List<String> {
        val arr = json?.optJSONObject("toptags")?.optJSONArray("tag") ?: return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            val n = name.lowercase(Locale.ROOT)
            if (o.optInt("count") < minCount) continue
            if (n in lastFmNoise) continue
            if (Regex("""^(\d{4}s?|\d{2}s)$""").matches(n)) continue
            if (artistNorm.isNotEmpty() && norm(name) == artistNorm) continue
            out += name
            if (out.size >= max) break
        }
        return out
    }

    // ───────────────────────── Discogs ─────────────────────────

    private suspend fun discogs(q: TagQuery): TagCandidate? {
        val token = TagSourcesConfig.DISCOGS_TOKEN
        if (token.isBlank() || q.artist.isBlank()) return null
        val url = "https://api.discogs.com/database/search?type=release&artist=${enc(q.artist)}" +
                "&track=${enc(q.title)}&per_page=5&token=${enc(token)}"
        val results = get(url)?.optJSONArray("results") ?: return null
        val artistNorm = norm(q.artist)
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            // العنوان بيجي "Artist - Album"
            if (artistNorm.isNotEmpty() && !norm(o.optString("title")).contains(artistNorm)) continue
            val genres = mutableListOf<String>()
            o.optJSONArray("style")?.let { a -> for (k in 0 until a.length()) genres += a.optString(k) }
            o.optJSONArray("genre")?.let { a -> for (k in 0 until a.length()) genres += a.optString(k) }
            return TagCandidate(
                source = "Discogs",
                year = o.optString("year").nullIfBlank(),
                coverUrl = null,
                genres = genres,
                discogsReleaseId = o.optLong("id")
            )
        }
        return null
    }

    /** الملحن من credits بتاعة Discogs: على مستوى التراك الأول، وبعدين الإصدار لو صغير (سينجل). */
    private suspend fun discogsComposer(releaseId: Long, title: String?): String? {
        val token = TagSourcesConfig.DISCOGS_TOKEN
        if (token.isBlank()) return null
        val rel = get("https://api.discogs.com/releases/$releaseId?token=${enc(token)}") ?: return null
        val roleRegex = Regex("written|composed|music by|songwriter|words by", RegexOption.IGNORE_CASE)
        fun creditNames(arr: org.json.JSONArray?): List<String> {
            val out = mutableListOf<String>()
            if (arr == null) return out
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                if (roleRegex.containsMatchIn(c.optString("role"))) {
                    c.optString("name").replace(Regex("\\s*\\(\\d+\\)$"), "").trim()
                        .takeIf { it.isNotEmpty() }?.let { out += it }
                }
            }
            return out.distinct()
        }
        val tracks = rel.optJSONArray("tracklist")
        if (tracks != null && !title.isNullOrBlank()) {
            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                if (similar(title, t.optString("title")) > 0) {
                    creditNames(t.optJSONArray("extraartists")).takeIf { it.isNotEmpty() }
                        ?.let { return it.joinToString(", ") }
                }
            }
        }
        if ((tracks?.length() ?: 0) <= 3) {
            creditNames(rel.optJSONArray("extraartists")).takeIf { it.isNotEmpty() }
                ?.let { return it.joinToString(", ") }
        }
        return null
    }

    // ───────────────────────── TheAudioDB ─────────────────────────

    private suspend fun audioDb(q: TagQuery): TagCandidate? {
        if (q.artist.isBlank()) return null
        val url = "https://www.theaudiodb.com/api/v1/json/${TagSourcesConfig.AUDIODB_KEY}/searchtrack.php" +
                "?s=${enc(q.artist)}&t=${enc(q.title)}"
        val tracks = get(url)?.optJSONArray("track") ?: return null
        val o = tracks.optJSONObject(0) ?: return null
        if (matchScore(q, o.optString("strTrack"), o.optString("strArtist"), o.optString("strAlbum")) < 0) return null
        return TagCandidate(
            source = "TheAudioDB",
            title = o.optString("strTrack").nullIfBlank(),
            album = o.optString("strAlbum").nullIfBlank(),
            artist = o.optString("strArtist").nullIfBlank(),
            trackNumber = o.optString("intTrackNumber").nullIfBlank()?.takeIf { it != "0" },
            genres = listOfNotNull(
                o.optString("strGenre").nullIfBlank(),
                o.optString("strStyle").nullIfBlank()
            )
        )
    }

    // ───────────────────────── دمج الـ genres ─────────────────────────

    private val genreAliases = mapOf(
        "hip hop" to "Hip-Hop", "hiphop" to "Hip-Hop", "hip-hop" to "Hip-Hop",
        "rap" to "Rap", "rnb" to "R&B", "r&b" to "R&B", "r and b" to "R&B",
        "rhythm and blues" to "R&B", "kpop" to "K-Pop", "k pop" to "K-Pop", "k-pop" to "K-Pop",
        "electronica" to "Electronic", "edm" to "EDM", "alt rock" to "Alternative Rock",
        "alt-rock" to "Alternative Rock", "indie" to "Indie", "singer songwriter" to "Singer-Songwriter",
        "singer-songwriter" to "Singer-Songwriter", "synthpop" to "Synth-Pop", "synth pop" to "Synth-Pop"
    )
    private val arabicScript = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF\\uFB50-\\uFDFF\\uFE70-\\uFEFF]")
    private val genreBlacklist = setOf("music", "unknown", "other", "various", "genre", "n/a", "none", "audiobooks",
        "world", "country") // World و Country لوحدهم بيتشالوا (لو جاين مع كلمة تانية زي "Country Pop" بيفضلوا)

    private val FILTERED_GENRES = setOf("pop", "rock", "alternative", "rap", "hiphop", "electronic")

    /** "Hip Hop" و"Hip-Hop" و"HipHop" يبقوا نفس المفتاح. */
    private fun genreKey(g: String): String = g.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    /**
     * genres بالأولوية وبدون تكرار:
     *  - المصادر الأساسية (primary: Apple Music ثم iTunes ثم Deezer ثم Discogs) بالترتيب، مفتوحة من غير حد.
     *  - لو الأساسية جمعت أقل من [TagSourcesConfig.FILL_GENRES_TO] (5)، بنكمّل من fallback
     *    (MusicBrainz ثم TheAudioDB) بالترتيب ونقف عند 5.
     *  - لو Apple Music رجّع genres ومفيهاش واحدة من (Pop, Rock, Alternative, Rap, Hip-Hop, Electronic)،
     *    الكلمة دي لوحدها بتتشال من باقي المصادر، حتى لو جاية من نص مقسوم زي "Pop, Rock" (بيفضل Rock بس
     *    لو Rock موجودة في Apple Music). "Pop Rock" و"Alternative Rock" (genre واحدة فيها مسافة) بتفضل.
     */
    fun priorityGenres(primary: List<List<String>>, fallback: List<List<String>>): List<String> {
        val result = LinkedHashMap<String, String>() // lowercase -> للعرض

        val appleGenres = normalizeGenres(primary.firstOrNull().orEmpty())
        val appleKeys = appleGenres.map { genreKey(it) }.toSet()
        val dropKeys: Set<String> =
            if (appleGenres.isEmpty()) emptySet() else FILTERED_GENRES.filter { it !in appleKeys }.toSet()

        fun collect(lists: List<List<String>>, cap: Int) {
            for (rawList in lists) {
                for (g in normalizeGenres(rawList)) {
                    if (genreKey(g) in dropKeys) continue
                    if (result.size >= cap) return
                    result.putIfAbsent(g.lowercase(Locale.ROOT), g)
                }
            }
        }

        collect(primary, TagSourcesConfig.MAX_GENRES)
        if (result.size < TagSourcesConfig.FILL_GENRES_TO) {
            collect(fallback, TagSourcesConfig.FILL_GENRES_TO)
        }
        return result.values.toList()
    }

    // ───────────────────────── التاريخ ─────────────────────────

    private val DATE_REGEX = Regex("""^\d{4}(?:-\d{2}(?:-\d{2})?)?""")

    /** بيرجّع YYYY أو YYYY-MM أو YYYY-MM-DD من أول النص، أو null لو مش تاريخ. */
    private fun normalizeDate(raw: String?): String? = raw?.trim()?.let { DATE_REGEX.find(it)?.value }

    /** أول مصدر فيه سنة صالحة بيحدد السنة، وبعدين ناخد أكمل تاريخ لنفس السنة من أي مصدر. */
    private fun bestDate(raw: List<String?>): String? {
        val dates = raw.mapNotNull { normalizeDate(it) }
        val first = dates.firstOrNull() ?: return null
        val year = first.take(4)
        return dates.filter { it.startsWith(year) }.maxByOrNull { it.length } ?: first
    }

    // ───────────────────────── feat. / with ─────────────────────────

    private val FEAT_REGEX =
        Regex("""\s*[(\[]\s*(?:feat\.?|ft\.?|featuring|with)\s+([^)\]]+?)\s*[)\]]""", RegexOption.IGNORE_CASE)
    private val JOINER_RUN = Regex("""(?:\s*(?:&|,|;|/)\s*){2,}""")
    private val JOINER_TAIL = Regex(
        """(?:\s*(?:&|,|;|/|\band\b|\bx\b|\bfeat\.?|\bft\.?|\bfeaturing\b|\bwith\b))+\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val JOINER_HEAD = Regex("""^\s*(?:(?:&|,|;|/|\band\b|\bx\b)\s*)+""", RegexOption.IGNORE_CASE)

    /**
     * "Stateside (with Zara Larsson)" أو "(feat. Zara Larsson)" ->
     * العنوان "Stateside" والفنان "PinkPantheress feat. Zara Larsson".
     * لو اسم الضيف موجود أصلًا في الفنان (زي "PinkPantheress & Zara Larsson") بيتعاد ترتيبه بنفس الشكل.
     */
    private fun splitFeaturing(title: String?, artist: String?): Pair<String?, String?> {
        if (title.isNullOrBlank()) return title to artist
        val names = FEAT_REGEX.findAll(title).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()
        if (names.isEmpty()) return title to artist

        val cleanTitle = title.replace(FEAT_REGEX, "").trim().ifEmpty { title }
        val featured = names.joinToString(" & ")

        var main = artist.orEmpty().trim()
        for (n in names) main = main.replace(n, "", ignoreCase = true)
        main = main.replace(JOINER_RUN, " & ").replace(JOINER_TAIL, "").replace(JOINER_HEAD, "").trim()

        val newArtist = if (main.isEmpty()) featured else "$main feat. $featured"
        return cleanTitle to newArtist
    }

    /**
     * @param lists نتايج المصادر بترتيب الأفضل للأسوأ.
     *
     * الخوارزمية:
     *  1) المصادر اللي بترجّع genre واحدة: ناخدهم كلهم (من غير تكرار).
     *  2) المصادر اللي بترجّع أكتر من واحدة: ناخد أول genre من كل مصدر، ولو متكررة ناخد اللي بعدها
     *     من نفس المصدر.
     *  3) لو لسه مكملناش [TagSourcesConfig.MAX_GENRES]، نكرر الدور على المصادر المتعددة (التانية، فالتالتة...)
     *     لحد ما نكمل أو المصادر تخلص.
     */
    fun mergeGenres(lists: List<List<String>>): List<String> {
        val max = TagSourcesConfig.MAX_GENRES
        val result = LinkedHashMap<String, String>() // lowercase -> للعرض

        fun add(g: String): Boolean {
            if (result.size >= max) return false
            return result.putIfAbsent(g.lowercase(Locale.ROOT), g) == null
        }

        val singles = lists.filter { it.size == 1 }
        val multis = lists.filter { it.size > 1 }.map { normalizeGenres(it) }.filter { it.isNotEmpty() }

        // 1) المصادر أحادية الـ genre
        for (list in singles) for (g in normalizeGenres(list)) add(g)

        // 2) و 3) أدوار على المصادر المتعددة، كل مصدر عنده مؤشر بيتقدم
        val pointers = IntArray(multis.size)
        while (result.size < max && multis.indices.any { pointers[it] < multis[it].size }) {
            for (i in multis.indices) {
                if (result.size >= max) break
                // خد أول genre مش متكررة من المصدر ده
                while (pointers[i] < multis[i].size) {
                    val g = multis[i][pointers[i]++]
                    if (add(g)) break
                }
            }
        }
        return result.values.toList()
    }

    fun normalizeGenres(raw: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (item in raw) {
            val protectedItem = item.replace("singer/songwriter", "singer-songwriter", ignoreCase = true)
            for (part in protectedItem.split(',', ';', '/')) {
                val cleaned = part.trim().replace(Regex("\\s+"), " ")
                if (cleaned.isEmpty()) continue
                val key = cleaned.lowercase(Locale.ROOT)
                if (key in genreBlacklist) continue
                if (arabicScript.containsMatchIn(cleaned)) continue // بنتجاهل أي genre مكتوبة بالعربي
                out += genreAliases[key] ?: titleCase(cleaned)
            }
        }
        return out.distinctBy { it.lowercase(Locale.ROOT) }
    }

    private fun titleCase(s: String): String {
        val sb = StringBuilder()
        var upperNext = true
        for (ch in s) {
            sb.append(if (upperNext && ch.isLetter()) ch.titlecaseChar() else ch)
            upperNext = ch == ' ' || ch == '-'
        }
        return sb.toString()
    }

    // ───────────────────────── مطابقة الأسماء ─────────────────────────

    private fun norm(s: String): String = s.lowercase(Locale.ROOT)
        .replace(Regex("\\(.*?\\)|\\[.*?]"), " ")
        .replace(Regex("\\s+-\\s+(single|ep|remaster.*|.*version|.*edition)\\s*$"), "")
        .replace(Regex("[^\\p{L}\\p{N}]+"), "")

    /** 2 = متطابق، 1 = واحد جوه التاني بنسبة طول مقبولة، 0 = مش متطابق */
    private fun similar(a: String, b: String): Int {
        val x = norm(a)
        val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return 0
        if (x == y) return 2
        if (x.contains(y) || y.contains(x)) {
            val ratio = minOf(x.length, y.length).toDouble() / maxOf(x.length, y.length)
            if (ratio >= 0.6) return 1
        }
        return 0
    }

    private fun artistSimilar(query: String, candidate: String?): Int {
        if (query.isBlank()) return 1
        val c = norm(candidate.orEmpty())
        if (c.isEmpty()) return 0
        val tokens = query.split(Regex("""[,&;/]|\bfeat\.?\b|\bft\.?\b|\band\b""", RegexOption.IGNORE_CASE))
            .map { norm(it) }.filter { it.isNotEmpty() } + norm(query)
        var best = 0
        for (t in tokens) {
            val s = when {
                t == c -> 2
                c.contains(t) || t.contains(c) -> 1
                else -> 0
            }
            if (s > best) best = s
        }
        return best
    }

    /** -1 = مش مطابق. أعلى = أحسن. */
    private fun matchScore(q: TagQuery, title: String?, artist: String?, album: String?): Int {
        val t = similar(q.title, title.orEmpty())
        if (t == 0) return -1
        val a = artistSimilar(q.artist, artist)
        if (a == 0) return -1
        var score = t * 2 + a * 2
        if (!q.album.isNullOrBlank() && similar(q.album, album.orEmpty()) > 0) score += 2
        return score
    }

    // ───────────────────────── HTTP ─────────────────────────

    private suspend fun get(url: String, retry503: Boolean = false): JSONObject? = withContext(Dispatchers.IO) {
        try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                requestMethod = "GET"
                setRequestProperty("User-Agent", TagSourcesConfig.USER_AGENT)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9") // عشان الـ genres تيجي بالإنجليزي
            }
            try {
                val code = c.responseCode
                when {
                    code in 200..299 -> JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                    code == 503 && retry503 -> {
                        c.disconnect()
                        delay(1500)
                        return@withContext get(url, retry503 = false)
                    }
                    else -> null
                }
            } finally {
                c.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun post(url: String, formBody: String): JSONObject? = withContext(Dispatchers.IO) {
        try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 10000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("User-Agent", TagSourcesConfig.USER_AGENT)
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            try {
                c.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }
                if (c.responseCode !in 200..299) null
                else JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            } finally {
                c.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun clean(s: String): String = s.replace("\"", " ").trim()
    private fun String?.nullIfBlank(): String? = this?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
    private fun Int.positiveOrNull(): String? = takeIf { it > 0 }?.toString()
}

/**
 * توكن Apple Music المجهول + طلبات amp-api، منسوخة بنفس منطق AlbumDetailsFragment
 * (beta.music.apple.com -> ملفات JS -> أول JWT حقيقي) عشان نفس الطريقة تشتغل للتاجات.
 * كل الدوال blocking، فاستدعيها من Dispatchers.IO.
 */
private object AppleMusicAuth {
    private const val BASE = "https://beta.music.apple.com"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15"

    @Volatile private var cachedToken: String? = null
    @Volatile private var cachedExpiry = 0L

    @Synchronized
    fun token(): String? {
        cachedToken?.let { if (System.currentTimeMillis() < cachedExpiry) return it }

        val html = httpGetText(BASE) ?: return null
        val jsPaths = Regex("""/assets/[^"'\s]+\.js""").findAll(html).map { it.value }.distinct().toList()
        if (jsPaths.isEmpty()) return null

        for (path in jsPaths.sortedByDescending { it.contains("legacy", ignoreCase = true) }) {
            val js = httpGetText("$BASE$path") ?: continue
            val t = extractToken(js) ?: continue
            cachedToken = t
            cachedExpiry = decodeJwtExpiry(t) ?: (System.currentTimeMillis() + 15 * 60 * 1000)
            return t
        }
        return null
    }

    /** null = 404، وأي خطأ تاني بيرمي IOException. 401/403 بيمسح التوكن المخزّن. */
    fun getJson(urlStr: String, token: String): JSONObject? {
        val c = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Origin", "https://beta.music.apple.com")
            setRequestProperty("Accept", "*/*")
            setRequestProperty("x-apple-client-version", "2638.7.0-external")
            setRequestProperty(
                "sec-ch-ua",
                "\"Android WebView\";v=\"153\", \"Not_A Brand\";v=\"8\", \"Chromium\";v=\"153\""
            )
            setRequestProperty("sec-ch-ua-mobile", "?1")
            setRequestProperty("sec-ch-ua-platform", "\"Android\"")
            connectTimeout = 8000
            readTimeout = 8000
        }
        try {
            val code = c.responseCode
            if (code == 404) return null
            if (code == 401 || code == 403) {
                cachedToken = null
                throw java.io.IOException("amp-api HTTP $code")
            }
            if (code != 200) throw java.io.IOException("amp-api HTTP $code")
            return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }

    private fun httpGetText(urlStr: String): String? {
        val c = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("User-Agent", BROWSER_UA)
            connectTimeout = 8000
            readTimeout = 8000
        }
        return try {
            if (c.responseCode != 200) null else c.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            null
        } finally {
            c.disconnect()
        }
    }

    private fun extractToken(text: String): String? =
        Regex("""eyJ[A-Za-z0-9_\-]{5,}\.[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}""")
            .findAll(text).map { it.value }.firstOrNull { isLikelyJwt(it) }

    private fun isLikelyJwt(token: String): Boolean = try {
        val header = token.substringBefore(".")
        val decoded = String(
            android.util.Base64.decode(
                header,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
            )
        )
        JSONObject(decoded).has("alg")
    } catch (e: Exception) {
        false
    }

    private fun decodeJwtExpiry(token: String): Long? {
        return try {
            val payload = token.split(".").getOrNull(1) ?: return null
            val decoded = String(
                android.util.Base64.decode(
                    payload,
                    android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
                )
            )
            val exp = JSONObject(decoded).optLong("exp", -1)
            if (exp <= 0) null else exp * 1000L - 60_000L
        } catch (e: Exception) {
            null
        }
    }
}
