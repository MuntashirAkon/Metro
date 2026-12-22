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
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lyric translation and Romanize done the way Better Lyrics does them (GPL-3.0,
 * github.com/better-lyrics/better-lyrics, src/modules/lyrics/translation.ts):
 *
 * - All the lines of a song go to Unison in ONE request (POST /translate with the lines and the
 *   target language). The answer has, for every line, its translation, its Latin spelling and
 *   whether it needed translating at all, so a single request serves both Translate and Romanize
 *   (the answer is kept in memory for a moment so the second one does not ask again).
 * - A line Unison could not translate (or spell) is asked from Google Translate, but only when the
 *   "Google Translate fallback" setting is on. See [GoogleLyricsEngine].
 *
 * Unison belongs to the Better Lyrics project and can change or be limited without notice.
 */
object UnisonLyricsEngine {

    private const val TAG = "UnisonLyricsEngine"
    private const val ENDPOINT = "https://unison.betterlyrics.org/translate"

    /** Bump when the way answers are made changes, so older saved ones are not shown again. */
    const val CACHE_TAG = "u1"

    /** The last reason a request failed, for the message shown to the person. */
    @Volatile
    var lastError: String = ""

    /**
     * True when the last answer has lines left out because the Google fallback failed. What
     * there is still shows, but it is not saved, so the next try asks again for the rest.
     */
    @Volatile
    var lastWasPartial: Boolean = false

    /** What Unison said about one line sent. */
    private class Row(val translation: String?, val romanization: String?, val needsTranslation: Boolean)

    private class Reply(val rows: List<Row>, val language: String)

    // The few last answers, so Translate and Romanize of the same song share one request
    private val replies = object : LinkedHashMap<String, Reply>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Reply>?): Boolean = size > 6
    }
    private val lock = Mutex()

    // ---- Translate ---------------------------------------------------------------------------

    /**
     * One translation per line (null where the line has none), background vocals on a second
     * line in ( ). Null when the translation could not be got.
     */
    suspend fun translate(lyrics: WordLyrics, target: String, googleFallback: Boolean): List<String?>? {
        lastError = ""
        lastWasPartial = false
        val language = target.trim()
        if (language.isBlank()) return null
        val slots = GoogleLyricsEngine.slotsOf(lyrics)
        if (slots.isEmpty()) return List(lyrics.lines.size) { null }

        val reply = ask(slots, language)
        val main = arrayOfNulls<String>(lyrics.lines.size)
        val background = arrayOfNulls<String>(lyrics.lines.size)
        // Lines (by index) that Unison could not give
        val missing = sortedSetOf<Int>()
        if (reply == null) {
            slots.forEach { missing += it.line }
        } else {
            slots.forEachIndexed { i, slot ->
                val row = reply.rows[i]
                val text = row.translation?.trim().orEmpty()
                when {
                    text.isBlank() -> if (row.needsTranslation) missing += slot.line
                    // The same text back (or a line already in this language): nothing to show
                    !row.needsTranslation ||
                        GoogleLyricsEngine.comparable(text) == GoogleLyricsEngine.comparable(slot.text) -> Unit
                    slot.background -> background[slot.line] = "(${GoogleLyricsEngine.bracketless(text)})"
                    else -> main[slot.line] = text
                }
            }
        }

        val fallback = HashMap<Int, String?>()
        if (missing.isNotEmpty()) {
            if (!googleFallback) {
                // Nothing came from Unison at all: that is a failure. Otherwise the lines it left
                // out stay as they are.
                if (reply == null) return null
            } else {
                val indexes = missing.toList()
                val answer = GoogleLyricsEngine.translate(WordLyrics(indexes.map { lyrics.lines[it] }), language)
                if (answer == null) {
                    // Nothing from Unison either: fail. Otherwise show what Unison gave, unsaved.
                    if (reply == null) {
                        lastError = withGoogleError()
                        return null
                    }
                    lastWasPartial = true
                } else {
                    indexes.forEachIndexed { k, line -> fallback[line] = answer.getOrNull(k) }
                }
            }
        }
        lastError = ""
        return List(lyrics.lines.size) { index ->
            if (fallback.containsKey(index)) {
                fallback[index]
            } else {
                listOfNotNull(main[index], background[index]).joinToString("\n").ifBlank { null }
            }
        }
    }

    // ---- Romanize ----------------------------------------------------------------------------

    /** The saved Romanize of [lyrics] in [context], or null when there is none yet. */
    fun cachedSpelling(context: Context, song: Song, lyrics: WordLyrics): GoogleLyricsEngine.Spelling? =
        GoogleLyricsEngine.cachedSpelling(context, song, lyrics, CACHE_TAG)

    /** The Latin spelling of every line (saved one first). Null when it could not be got. */
    suspend fun romanize(
        context: Context,
        song: Song,
        lyrics: WordLyrics,
        target: String,
        googleFallback: Boolean
    ): GoogleLyricsEngine.Spelling? = withContext(Dispatchers.IO) {
        cachedSpelling(context, song, lyrics)?.let { return@withContext it }
        lastError = ""
        lastWasPartial = false
        val slots = GoogleLyricsEngine.slotsOf(lyrics)
        if (slots.none { GoogleLyricsEngine.hasNonLatinLetters(it.text) }) return@withContext null

        // The same request as the translation's, so it is usually answered from memory
        val reply = ask(slots, target.trim().ifBlank { "en" })
        val main = arrayOfNulls<String>(lyrics.lines.size)
        val background = arrayOfNulls<String>(lyrics.lines.size)
        val missing = sortedSetOf<Int>()
        slots.forEachIndexed { i, slot ->
            if (!GoogleLyricsEngine.hasNonLatinLetters(slot.text)) return@forEachIndexed
            val spelt = reply?.rows?.get(i)?.romanization?.trim().orEmpty()
            when {
                spelt.isBlank() -> missing += slot.line
                GoogleLyricsEngine.comparable(spelt) == GoogleLyricsEngine.comparable(slot.text) -> Unit
                slot.background -> background[slot.line] = spelt
                else -> main[slot.line] = spelt
            }
        }

        if (missing.isNotEmpty()) {
            if (!googleFallback) {
                if (reply == null) return@withContext null
            } else {
                val indexes = missing.toList()
                val answer = GoogleLyricsEngine.romanizeUncached(WordLyrics(indexes.map { lyrics.lines[it] }))
                if (answer == null) {
                    if (reply == null) {
                        lastError = withGoogleError()
                        return@withContext null
                    }
                    lastWasPartial = true
                } else {
                    indexes.forEachIndexed { k, line ->
                        main[line] = answer.main.getOrNull(k)
                        background[line] = answer.background.getOrNull(k)
                    }
                }
            }
        }
        if (main.all { it == null } && background.all { it == null }) {
            if (lastError.isBlank()) lastError = "Unison could not spell these lyrics in Latin letters"
            return@withContext null
        }
        lastError = ""
        val spelling = GoogleLyricsEngine.Spelling(main.toList(), background.toList())
        if (!lastWasPartial) GoogleLyricsEngine.saveSpelling(context, song, lyrics, spelling, CACHE_TAG)
        spelling
    }

    // ---- Request -----------------------------------------------------------------------------

    /** Unison's answer for [slots] in [target], from memory when it was just asked. Null on failure. */
    private suspend fun ask(slots: List<GoogleLyricsEngine.Slot>, target: String): Reply? {
        val body = JSONObject()
            .put("lines", JSONArray(slots.map { it.text }))
            .put("to", target)
            .toString()
        return lock.withLock {
            synchronized(replies) { replies[body] }?.let { return@withLock it }
            val reply = withContext(Dispatchers.IO) { post(body, slots.size) }
            if (reply != null) synchronized(replies) { replies[body] = reply }
            reply
        }
    }

    private fun post(body: String, expected: Int): Reply? {
        val connection = URL(ENDPOINT).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 8000
            connection.readTimeout = 20000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "Metro/1.0")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code != 200) {
                lastError += "\nUnison $code"
                return null
            }
            val root = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val array = root.optJSONArray("lines")
            if (array == null || array.length() != expected) {
                lastError += "\nUnison answered with the wrong number of lines"
                return null
            }
            val rows = List(expected) { i ->
                val line = array.optJSONObject(i)
                Row(
                    translation = line?.stringOrNull("translation"),
                    romanization = line?.stringOrNull("romanization"),
                    needsTranslation = line?.optBoolean("needsTranslation", false) ?: false
                )
            }
            Reply(rows, root.optString("detectedLang"))
        } catch (e: Exception) {
            Log.w(TAG, "Unison request failed", e)
            lastError += "\nUnison: ${e.javaClass.simpleName}"
            null
        } finally {
            connection.disconnect()
        }
    }

    /** Why Unison failed, then why Google (the fallback) failed too. */
    private fun withGoogleError(): String {
        val google = GoogleLyricsEngine.lastError.trim()
        return listOf(lastError.trim(), if (google.isBlank()) "" else "Google: $google")
            .filter { it.isNotBlank() }
            .joinToString("\n")
    }

    private fun JSONObject.stringOrNull(name: String): String? =
        if (isNull(name)) null else optString(name, "").takeIf { it.isNotBlank() }
}
