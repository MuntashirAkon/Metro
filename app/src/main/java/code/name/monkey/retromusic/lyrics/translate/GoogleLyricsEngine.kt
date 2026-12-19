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
package code.name.monkey.retromusic.lyrics.translate

import android.content.Context
import android.util.Log
import code.name.monkey.retromusic.lyrics.word.WordLyrics
import code.name.monkey.retromusic.model.Song
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lyric translation and Romanize done the way BitChord does them (GPL-3.0,
 * github.com/kushagrasinghx/BitChord, LyricsTranslation.kt): no keys and no model on the device.
 *
 * - All the lines of a song are joined into a few batches (about 3500 characters each), with a
 *   private-use marker between the lines, and sent to Google Translate's web endpoint with
 *   sl=auto. The answer is cut back at the markers into one string per line; a batch that does not
 *   come back with the same number of lines is refused, so the timing never drifts.
 * - Translating uses dt=t, Romanize uses dt=rm (the source's Latin spelling).
 * - When a Latin-script song (Hindi, Urdu, Arabic... typed in English letters) comes back mostly
 *   unchanged, Google Input Tools turns it into the language's own script first and that is
 *   translated instead, if it really changes more of the song.
 * - Two requests run at a time.
 *
 * The endpoint is Google's unofficial web one, so it can change or be limited without notice.
 */
object GoogleLyricsEngine {

    private const val TAG = "GoogleLyricsEngine"
    private const val ENDPOINT = "https://translate.googleapis.com/translate_a/single"
    private const val INPUT_TOOLS_ENDPOINT = "https://inputtools.google.com/request"
    private const val MAX_BATCH_CHARS = 3_500
    private const val MAX_PARALLEL_REQUESTS = 2

    /** Extra requests one song may spend on cutting damaged batches in two. */
    private const val MAX_SPLIT_REQUESTS = 24

    /** How long to leave Google alone after it said 429 twice, unless it says how long. */
    private const val COOLDOWN_MS = 60_000L

    /** Bump when the way answers are made changes, so older saved ones are not shown again. */
    const val CACHE_TAG = "g1"

    // Either private-use character closes a marker: a Chinese answer comes back with the closing
    // one turned into a second opening one.
    private val markerRegex = Regex("\\uE000[^\\uE000\\uE001]*[\\uE000\\uE001]")

    /** The last reason a request failed, for the message shown to the person. */
    @Volatile
    var lastError: String = ""

    /**
     * Which way of keeping the lines apart worked last for a target language: true for plain line
     * breaks (counted on the way back), false for BitChord's private-use markers. The first guess
     * is plain breaks for the languages written right to left, where Google tends to damage the
     * markers, and markers for the rest.
     */
    private val plainWorks = ConcurrentHashMap<String, Boolean>()
    private val rightToLeft = setOf("ar", "he", "fa", "ur", "ps", "yi", "ckb", "ug", "dv", "sd")

    /** What Google sent back the last time its lines were lost, shown if nothing else works. */
    @Volatile
    private var lastShapeSample = ""

    /** Until when (uptime, ms) no request is made, after Google limited them. */
    @Volatile
    private var blockedUntil = 0L

    /** The Latin spelling of every line: [main] for the line, [background] for its backing vocals. */
    class Spelling(val main: List<String?>, val background: List<String?>)

    private class Slot(val line: Int, val background: Boolean, val text: String)

    private class Batch(val slots: List<Slot>, val payload: String)

    private class Answer(val parts: List<String>, val sourceLanguage: String, val weight: Int)

    // ---- Translate ---------------------------------------------------------------------------

    /**
     * One translation per line (null where the line has none), background vocals on a second
     * line in ( ). Null when the translation could not be got.
     */
    suspend fun translate(lyrics: WordLyrics, target: String): List<String?>? {
        lastError = ""
        val language = target.trim()
        val slots = slotsOf(lyrics)
        if (language.isBlank()) return null
        if (slots.isEmpty()) return List(lyrics.lines.size) { null }
        val batches = batchesOf(slots)
        val budget = AtomicInteger(MAX_SPLIT_REQUESTS)
        val answers = runBatches(batches) { requestSplitting(it, language, "auto", "t", budget) }
        if (answers == null) {
            if (lastError.isBlank()) lastError = "Google did not answer"
            return null
        }
        val source = detectedSource(answers)
        if (source.isBlank()) {
            lastError = "Google did not say which language the lyrics are in"
            return null
        }
        var translated = answers.flatMap { it.parts }
        if (translated.size != slots.size) return null

        // A Latin-script song that came back mostly unchanged: restore the native script with
        // Input Tools and translate that. Keep the first answer unless the retry changes more.
        if (
            !sameLanguage(source, language) &&
            predominantlyLatin(slots) &&
            unchangedWeight(slots, translated) * 3 >= slots.sumOf { it.text.length }
        ) {
            val retried = retryNativeScript(batches, source, language)
            if (
                retried != null &&
                retried.size == slots.size &&
                unchangedWeight(slots, retried) < unchangedWeight(slots, translated)
            ) {
                translated = retried
            }
        }
        // The song is already in this language: nothing to show
        if (sameLanguage(source, language)) return List(lyrics.lines.size) { null }
        lastError = ""

        val main = arrayOfNulls<String>(lyrics.lines.size)
        val background = arrayOfNulls<String>(lyrics.lines.size)
        slots.zip(translated).forEach { (slot, text) ->
            // The same text back means the line is already in this language
            if (text.isBlank() || comparable(text) == comparable(slot.text)) return@forEach
            if (slot.background) background[slot.line] = "(${bracketless(text)})" else main[slot.line] = text
        }
        return List(lyrics.lines.size) { index ->
            listOfNotNull(main[index], background[index]).joinToString("\n").ifBlank { null }
        }
    }

    // ---- Romanize ----------------------------------------------------------------------------

    /** The saved Romanize of [lyrics] in [context], or null when there is none yet. */
    fun cachedSpelling(context: Context, song: Song, lyrics: WordLyrics): Spelling? = try {
        val file = spellingFile(context, song)
        if (!file.isFile) {
            null
        } else {
            val json = JSONObject(file.readText())
            if (json.optString("hash") != hashOf(lyrics)) {
                null
            } else {
                val main = json.getJSONArray("main")
                val background = json.getJSONArray("background")
                if (main.length() != lyrics.lines.size || background.length() != lyrics.lines.size) {
                    null
                } else {
                    Spelling(
                        List(main.length()) { main.optString(it, "").ifBlank { null } },
                        List(background.length()) { background.optString(it, "").ifBlank { null } }
                    )
                }
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "Cannot read the saved Romanize", e)
        null
    }

    /** Google's Latin spelling of every line (saved one first). Null when it could not be got. */
    suspend fun romanize(context: Context, song: Song, lyrics: WordLyrics): Spelling? =
        withContext(Dispatchers.IO) {
            cachedSpelling(context, song, lyrics)?.let { return@withContext it }
            lastError = ""
            val slots = slotsOf(lyrics)
            if (slots.isEmpty() || !hasNonLatinLetters(slots)) return@withContext null
            val budget = AtomicInteger(MAX_SPLIT_REQUESTS)
            val answers = runBatches(batchesOf(slots)) { requestSplitting(it, "en", "auto", "rm", budget) }
            if (answers == null) {
                if (lastError.isBlank()) lastError = "Google did not answer"
                return@withContext null
            }
            val romanized = answers.flatMap { it.parts }
            if (romanized.size != slots.size) return@withContext null
            if (unchangedWeight(slots, romanized) == slots.sumOf { it.text.length }) {
                // Non-Latin input reached this point, so an unchanged answer is a failed
                // romanization
                lastError = "Google could not spell these lyrics in Latin letters"
                return@withContext null
            }
            val main = arrayOfNulls<String>(lyrics.lines.size)
            val background = arrayOfNulls<String>(lyrics.lines.size)
            slots.zip(romanized).forEach { (slot, text) ->
                if (text.isBlank() || comparable(text) == comparable(slot.text)) return@forEach
                if (slot.background) background[slot.line] = text else main[slot.line] = text
            }
            val spelling = Spelling(main.toList(), background.toList())
            saveSpelling(context, song, lyrics, spelling)
            spelling
        }

    // ---- Requests ----------------------------------------------------------------------------

    /** Every batch's answer, two requests at a time; null when any batch failed. */
    private suspend fun runBatches(
        batches: List<Batch>,
        request: (Batch) -> Answer?
    ): List<Answer>? = coroutineScope {
        val answers = batches.chunked(MAX_PARALLEL_REQUESTS).flatMap { group ->
            group.map { batch -> async(Dispatchers.IO) { request(batch) } }.awaitAll()
        }
        if (answers.any { it == null }) null else answers.filterNotNull()
    }

    /** An answer, or why there is none: [badShape] means Google answered, but the lines are lost. */
    private class Reply(val answer: Answer?, val badShape: Boolean = false)

    /**
     * One batch, asked in the way that worked for this language (see [plainWorks]); when Google
     * answers but the lines are lost, the other way; and when that fails too, the batch is cut in
     * two and each half asked again, down to one line, which needs no separator at all. A network
     * failure is not retried this way.
     */
    private fun requestSplitting(
        batch: Batch,
        target: String,
        source: String,
        mode: String,
        budget: AtomicInteger
    ): Answer? {
        val key = canonicalLanguage(target)
        val plainFirst = plainWorks[key] ?: (key in rightToLeft)
        val first = requestBatch(batch, target, source, mode, plainFirst)
        if (first.answer != null) return first.answer
        if (!first.badShape) return null
        if (batch.slots.size < 2) {
            lastError += "\nGoogle answered with an empty line\n$lastShapeSample"
            return null
        }
        // Each further request counts: a song that keeps breaking would get Google to refuse us
        if (budget.decrementAndGet() >= 0) {
            val other = requestBatch(batch, target, source, mode, !plainFirst)
            if (other.answer != null) {
                plainWorks[key] = !plainFirst
                return other.answer
            }
            if (!other.badShape) return null
        }
        if (budget.addAndGet(-2) < 0) {
            lastError += "\nGoogle kept answering with lost lines\n$lastShapeSample"
            return null
        }
        val middle = batch.slots.size / 2
        val halves = listOf(batch.slots.subList(0, middle), batch.slots.subList(middle, batch.slots.size))
        val answers = halves.map { half ->
            requestSplitting(Batch(half, payloadOf(half)), target, source, mode, budget) ?: return null
        }
        return Answer(
            answers.flatMap { it.parts },
            answers.map { it.sourceLanguage }.firstOrNull { it.isNotBlank() }.orEmpty(),
            answers.sumOf { it.weight }
        )
    }

    /** [mode] is Google's dt: "t" for the translation, "rm" for the source's Latin spelling. */
    private fun requestBatch(
        batch: Batch,
        target: String,
        source: String,
        mode: String,
        plain: Boolean = false
    ): Reply {
        // The line breaks way: the lines side by side, no markers; the answer's lines are counted
        val payload = if (plain) batch.slots.joinToString("\n") { it.text } else batch.payload
        val response = postForm(
            ENDPOINT,
            listOf(
                "client" to "dict-chrome-ex",
                "sl" to source,
                "tl" to target,
                "dt" to mode,
                "q" to payload
            )
        ) ?: return Reply(null)
        return try {
            val root = JSONArray(response)
            val segments = root.getJSONArray(0)
            val field = if (mode == "rm") 3 else 0
            val body = StringBuilder()
            for (i in 0 until segments.length()) {
                val segment = segments.optJSONArray(i) ?: continue
                if (!segment.isNull(field)) body.append(segment.getString(field))
            }
            val detected = if (root.isNull(2)) "" else root.getString(2)
            val parts = when {
                !plain -> splitMarked(body.toString())
                // One line: the whole answer is that line
                batch.slots.size == 1 -> listOf(body.toString().trim())
                // Google adds blank lines between sentences; a Romanize leaves a Latin line empty
                // (and a blank line is then a line), so only a translation drops them
                mode == "rm" -> body.toString().split('\n').map { it.trim() }
                else -> body.toString().split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            }
            if (mode == "rm" && detected.isBlank()) return Reply(null)
            // A lone line has no marker to lose, and may come back empty (a Latin line, for Romanize)
            val lost = parts.size != batch.slots.size ||
                (batch.slots.size > 1 && parts.any { it.isBlank() })
            if (lost) {
                lastShapeSample = sampleOf(plain, batch.slots.size, parts.size, body.toString())
                Reply(null, badShape = true)
            } else {
                Reply(Answer(parts, detected, payload.length))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unreadable answer", e)
            lastError += "\nUnreadable answer from Google"
            Reply(null)
        }
    }

    private suspend fun retryNativeScript(
        batches: List<Batch>,
        sourceLanguage: String,
        target: String
    ): List<String>? {
        val source = canonicalLanguage(sourceLanguage)
        if (source.isBlank() || source == "en") return null
        val answers = runBatches(batches) { batch ->
            val native = requestNativeScript(batch.payload, source) ?: return@runBatches null
            requestBatch(Batch(batch.slots, native), target, source, "t", plain = false).answer
        }
        return answers?.flatMap { it.parts }
    }

    private fun requestNativeScript(text: String, sourceLanguage: String): String? {
        val response = postForm(
            INPUT_TOOLS_ENDPOINT,
            listOf(
                "text" to text,
                "itc" to "$sourceLanguage-t-i0-und",
                "num" to "1",
                "cp" to "0",
                "cs" to "1",
                "ie" to "utf-8",
                "oe" to "utf-8"
            )
        ) ?: return null
        return try {
            val root = JSONArray(response)
            if (root.getString(0) != "SUCCESS") return null
            root.getJSONArray(1).getJSONArray(0).getJSONArray(1).getString(0).takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }

    /** What came back, short and readable (the private-use markers shown as codes). */
    private fun sampleOf(plain: Boolean, sent: Int, got: Int, body: String): String {
        val shown = body.take(160)
            .replace("\uE000", "<E000>")
            .replace("\uE001", "<E001>")
            .replace("\n", "\u23CE")
        return "${if (plain) "lines" else "markers"}: sent $sent, got $got: $shown"
    }

    private fun postForm(url: String, fields: List<Pair<String, String>>): String? {
        val wait = blockedUntil - android.os.SystemClock.elapsedRealtime()
        if (wait > 0) {
            lastError += "\nGoogle is limiting requests, try again in ${(wait + 999) / 1000} s"
            return null
        }
        // One polite second try when Google says 429, then leave it alone for a while
        val first = postOnce(url, fields)
        if (first.code != 429) return first.body
        Thread.sleep(first.retryAfterMs.coerceIn(1_500L, 6_000L))
        val second = postOnce(url, fields)
        if (second.code != 429) return second.body
        blockedUntil = android.os.SystemClock.elapsedRealtime() +
            maxOf(COOLDOWN_MS, second.retryAfterMs)
        lastError += "\nGoogle is limiting requests (429), try again in a minute"
        return null
    }

    private class Posted(val body: String?, val code: Int, val retryAfterMs: Long = 0)

    private fun postOnce(url: String, fields: List<Pair<String, String>>): Posted {
        val body = fields.joinToString("&") { (name, value) ->
            URLEncoder.encode(name, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
        }
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 5000
            connection.readTimeout = 12000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
            connection.setRequestProperty("User-Agent", "Metro/1.0")
            connection.setRequestProperty("Accept", "application/json")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code == 429) {
                val seconds = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull() ?: 0L
                Posted(null, 429, seconds * 1000)
            } else if (code != 200) {
                lastError += "\nGoogle $code"
                Posted(null, code)
            } else {
                Posted(connection.inputStream.bufferedReader().use { it.readText() }, 200)
            }
        } catch (e: IOException) {
            lastError += "\n${e.javaClass.simpleName}"
            Posted(null, -1)
        } finally {
            connection.disconnect()
        }
    }

    // ---- Batches -----------------------------------------------------------------------------

    private fun slotsOf(lyrics: WordLyrics): List<Slot> = buildList {
        lyrics.lines.forEachIndexed { index, line ->
            val text = line.text.replace('\n', ' ').trim()
            if (text.any { it.isLetter() }) add(Slot(index, false, text))
            val background = line.background?.text?.let { bracketless(it) }.orEmpty()
            if (background.any { it.isLetter() }) add(Slot(index, true, background))
        }
    }

    private fun batchesOf(slots: List<Slot>): List<Batch> {
        val result = mutableListOf<Batch>()
        var current = mutableListOf<Slot>()
        var length = 0

        fun flush() {
            if (current.isEmpty()) return
            result += Batch(current.toList(), payloadOf(current))
            current = mutableListOf()
            length = 0
        }

        slots.forEach { slot ->
            val added = slot.text.length + if (current.isEmpty()) 0 else 8
            if (current.isNotEmpty() && length + added > MAX_BATCH_CHARS) flush()
            current += slot
            length += added
        }
        flush()
        return result
    }

    private fun payloadOf(slots: List<Slot>): String = buildString {
        slots.forEachIndexed { index, slot ->
            if (index > 0) append('\n').append(marker(index)).append('\n')
            append(slot.text)
        }
    }

    private fun marker(index: Int): String = "\uE000${index.toString().padStart(4, '0')}\uE001"

    /** A batch's answer, cut back into one string per line it was sent. */
    internal fun splitMarked(body: String): List<String> = body.split(markerRegex).map(String::trim)

    private fun bracketless(text: String): String {
        var out = text.replace('\n', ' ').trim()
        while (out.length >= 2 &&
            ((out.first() == '(' && out.last() == ')') || (out.first() == '[' && out.last() == ']'))
        ) {
            out = out.substring(1, out.length - 1).trim()
        }
        return out
    }

    // ---- Language and script helpers ---------------------------------------------------------

    /** The language that most of the sent text (by weight) was detected as. */
    private fun detectedSource(answers: List<Answer>): String = answers
        .groupBy { canonicalLanguage(it.sourceLanguage) }
        .maxByOrNull { (_, values) -> values.sumOf { it.weight } }
        ?.key
        .orEmpty()

    private fun canonicalLanguage(tag: String): String {
        val language = Locale.forLanguageTag(tag.replace('_', '-')).language.lowercase(Locale.ROOT)
        return when (language) {
            "iw" -> "he"
            "in" -> "id"
            "ji" -> "yi"
            else -> language
        }
    }

    private fun sameLanguage(first: String, second: String): Boolean =
        canonicalLanguage(first) == canonicalLanguage(second)

    /**
     * Latin letters by code point range. (Character.UnicodeScript needs Android 7, and Metro
     * still supports Android 5.)
     */
    private fun isLatinLetter(cp: Int): Boolean =
        (cp in 0x41..0x5A) || (cp in 0x61..0x7A) || cp == 0xAA || cp == 0xBA ||
            (cp in 0xC0..0x24F && cp != 0xD7 && cp != 0xF7) ||
            (cp in 0x1E00..0x1EFF) || (cp in 0x2C60..0x2C7F) || (cp in 0xA720..0xA7FF) ||
            (cp in 0xFF21..0xFF3A) || (cp in 0xFF41..0xFF5A)

    private inline fun forEachLetter(text: String, action: (Int) -> Unit) {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (Character.isLetter(cp)) action(cp)
            i += Character.charCount(cp)
        }
    }

    private fun predominantlyLatin(slots: List<Slot>): Boolean {
        var latin = 0
        var other = 0
        slots.forEach { slot ->
            forEachLetter(slot.text) { cp -> if (isLatinLetter(cp)) latin++ else other++ }
        }
        return latin > 0 && latin >= other * 4
    }

    private fun hasNonLatinLetters(slots: List<Slot>): Boolean {
        var found = false
        slots.forEach { slot -> forEachLetter(slot.text) { cp -> if (!isLatinLetter(cp)) found = true } }
        return found
    }

    private fun unchangedWeight(slots: List<Slot>, transformed: List<String>): Int =
        slots.zip(transformed).sumOf { (slot, text) ->
            if (comparable(slot.text) == comparable(text)) slot.text.length else 0
        }

    private fun comparable(text: String): String = text
        .trim()
        .lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), " ")

    // ---- Saved Romanize ----------------------------------------------------------------------

    private fun hashOf(lyrics: WordLyrics): String =
        lyrics.lines.joinToString("\n") { it.text }.hashCode().toString()

    private fun spellingFile(context: Context, song: Song): File {
        val key = "${song.title}|${song.artistName}".hashCode()
        return File(File(context.filesDir, "lyrics_translations"), "${key}_romanize_$CACHE_TAG.json")
    }

    private fun saveSpelling(context: Context, song: Song, lyrics: WordLyrics, spelling: Spelling) {
        try {
            val file = spellingFile(context, song)
            file.parentFile?.mkdirs()
            val main = JSONArray()
            val background = JSONArray()
            spelling.main.forEach { main.put(it ?: "") }
            spelling.background.forEach { background.put(it ?: "") }
            file.writeText(
                JSONObject().put("hash", hashOf(lyrics)).put("main", main).put("background", background)
                    .toString()
            )
        } catch (e: Exception) {
            Log.w(TAG, "Cannot save the Romanize", e)
        }
    }
}
