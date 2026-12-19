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

import android.os.Build
import androidx.annotation.RequiresApi
import code.name.monkey.retromusic.lyrics.word.LyricLine
import code.name.monkey.retromusic.lyrics.word.LyricWord
import code.name.monkey.retromusic.lyrics.word.WordLyrics
import code.name.monkey.retromusic.util.PreferenceUtil

/**
 * "Show Pronunciation": the lines of a song in Latin letters (pinyin, romanised Korean, kana
 * spelt out, Cyrillic, Greek, Arabic...), done on the phone with the platform's ICU, so it needs
 * no network. The idea comes from Square (Lelonio/Square, Romanize.kt, GPL-3.0).
 *
 * Two ways to show it, both as in Apple Music:
 * - [apply] with replace = false puts the spelling under each original line;
 * - with replace = true the spelling takes the place of the original line (used when the
 *   translation is on too, so a line reads spelling, then translation). The word timing is kept:
 *   every timed word is spelt on its own and the offsets are rebuilt, so the karaoke highlight
 *   still follows the singer.
 */
object LyricsRomanizer {

    /** ICU's transliterator needs Android 10 or newer; below that the option is not offered. */
    val available: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** True when some line is in a script other than Latin, so there is something to spell out. */
    fun wanted(lyrics: WordLyrics): Boolean =
        (available || PreferenceUtil.lyricsGoogleMode) && lyrics.lines.any { line ->
            line.text.any(::foreign) || (line.background?.text?.any(::foreign) == true)
        }

    /** [lyrics] with the Latin spelling of every non-Latin line, under it or in its place. */
    fun apply(lyrics: WordLyrics, replace: Boolean): WordLyrics {
        if (!available) return lyrics
        return try {
            applyIcu(lyrics, replace)
        } catch (e: Exception) {
            lyrics
        }
    }

    /**
     * [lyrics] with Google's spelling (BitChord's way, see [GoogleLyricsEngine]), under each line
     * or in its place. Google spells a whole line at once, so a timed line keeps its first and last
     * time as one word that sweeps over the whole spelling.
     */
    fun applyGoogle(
        lyrics: WordLyrics,
        spelling: GoogleLyricsEngine.Spelling,
        replace: Boolean
    ): WordLyrics = WordLyrics(
        lyrics.lines.mapIndexed { index, line ->
            val main = spelling.main.getOrNull(index)
            val backing = spelling.background.getOrNull(index)
            val background = if (replace && backing != null) {
                line.background?.let { respell(it, wrapLike(it.text, backing)) }
            } else {
                line.background
            }
            when {
                main == null -> line.copy(background = background)
                replace -> respell(line, main).copy(background = background)
                else -> line.copy(background = background, pronunciation = respell(line, main).let {
                    LyricLine(line.startMs, line.endMs, it.text, it.words)
                })
            }
        }
    )

    /** [line] with [text] in its place, the word timing squeezed into one word over all of it. */
    private fun respell(line: LyricLine, text: String): LyricLine = line.copy(
        text = text,
        words = if (line.words.isEmpty() || text.isEmpty()) {
            emptyList()
        } else {
            listOf(LyricWord(0, text.length, line.words.first().startMs, line.words.last().endMs))
        }
    )

    /** [spelt] in the same brackets as [original] (backing vocals are often wrapped in them). */
    private fun wrapLike(original: String, spelt: String): String {
        val trimmed = original.trim()
        return if (trimmed.startsWith("(") && trimmed.endsWith(")")) "($spelt)" else spelt
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun applyIcu(lyrics: WordLyrics, replace: Boolean): WordLyrics {
        val transliterator = android.icu.text.Transliterator.getInstance(schemeFor(lyrics))
        return WordLyrics(lyrics.lines.map { spellLine(it, transliterator, replace) })
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun spellLine(
        line: LyricLine,
        t: android.icu.text.Transliterator,
        replace: Boolean
    ): LyricLine {
        // Background vocals are only spelt when the spelling replaces the text
        val background = if (replace) line.background?.let { spellLine(it, t, true) } else line.background
        if (line.text.none(::foreign)) return line.copy(background = background)
        val (text, words) = spellText(line, t)
        return if (replace) {
            line.copy(text = text, words = words, background = background)
        } else {
            val spelling = if (text.isNotBlank() && text != line.text) {
                LyricLine(line.startMs, line.endMs, text, words)
            } else null
            line.copy(pronunciation = spelling)
        }
    }

    /** The spelling of a line, and where each timed word sits in it. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun spellText(
        line: LyricLine,
        t: android.icu.text.Transliterator
    ): Pair<String, List<LyricWord>> {
        if (line.words.isEmpty() || !wordsFit(line)) {
            // Line-level timing only (or offsets that do not add up): spell the whole line
            return spell(line.text, t) to emptyList()
        }
        val text = StringBuilder()
        val words = ArrayList<LyricWord>(line.words.size)
        var cursor = 0
        var previous = ""
        for (word in line.words) {
            val gap = line.text.substring(cursor, word.start)
            val piece = line.text.substring(word.start, word.end)
            val spelt = if (piece.none(::foreign)) piece else spell(piece, t)
            text.append(gap)
            // Chinese and Japanese have no spaces between words: put one between the spellings
            if (gap.isEmpty() && text.isNotEmpty() && !text.endsWith(" ") &&
                (noSpaceScript(previous.lastOrNull()) || noSpaceScript(piece.firstOrNull()))
            ) {
                text.append(' ')
            }
            val start = text.length
            text.append(spelt)
            words.add(LyricWord(start, text.length, word.startMs, word.endMs))
            cursor = word.end
            previous = piece
        }
        text.append(line.text.substring(cursor))
        return text.toString() to words
    }

    /** The timed words must be in order and inside the text, or they cannot be rebuilt. */
    private fun wordsFit(line: LyricLine): Boolean {
        var cursor = 0
        for (word in line.words) {
            if (word.start < cursor || word.end < word.start || word.end > line.text.length) return false
            cursor = word.end
        }
        return true
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun spell(text: String, t: android.icu.text.Transliterator): String =
        t.transliterate(text).trim().ifBlank { text }

    /**
     * One transliteration for the whole song. A song with kana is Japanese and its kanji are
     * left alone (ICU would read every Han character as Mandarin). Everything else goes through
     * ICU's general rule: pinyin for Han, Revised Romanisation for Hangul, the usual
     * transcription for the rest.
     */
    private fun schemeFor(lyrics: WordLyrics): String =
        if (lyrics.lines.any { line -> line.text.any(::kana) }) JAPANESE else ANY

    private fun kana(c: Char): Boolean = c in '぀'..'ヿ' || c in 'ㇰ'..'ㇿ'

    private fun noSpaceScript(c: Char?): Boolean =
        c != null && (kana(c) || Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN)

    /** A letter, and not a Latin one; digits, spaces and punctuation do not count. */
    private fun foreign(c: Char): Boolean =
        Character.isLetter(c) && Character.UnicodeScript.of(c.code) != Character.UnicodeScript.LATIN

    private const val JAPANESE = "Hiragana-Latin; Katakana-Latin; Hangul-Latin"
    private const val ANY = "Any-Latin"
}
