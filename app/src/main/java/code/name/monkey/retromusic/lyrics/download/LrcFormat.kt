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

import code.name.monkey.retromusic.lyrics.word.WordLyrics
import java.util.Locale

/**
 * Writes parsed lyrics (from TTML or anything else the parser reads) as Enhanced LRC:
 *
 *     [00:08.330]V1:<00:08.330>We<00:08.612> <00:08.612>are<00:08.898>
 *
 * Every word is `<start>text<end>`, a space between two words is a real space, and the pieces of
 * one word (syllables) follow each other with nothing in between. `WordLyricsParser` reads this
 * back to the same lines, so the file can be edited and shifted as plain text.
 */
object LrcWriter {

    /** A gap between a line's end and the next line's start that is worth marking as a pause. */
    private const val PAUSE_MS = 1500L

    fun write(lyrics: WordLyrics): String {
        val out = StringBuilder()
        val lines = lyrics.lines
        for ((index, line) in lines.withIndex()) {
            val agent = if (line.isOpposite) "V2:" else "V1:"
            out.append('[').append(stamp(line.startMs)).append(']')
            if (line.words.isNotEmpty()) {
                out.append(agent)
                appendWords(out, line.text, line.words)
                out.append('\n')
                val translation = line.translation
                if (!translation.isNullOrBlank()) {
                    out.append('[').append(stamp(line.startMs)).append(']')
                        .append(translation.trim()).append('\n')
                }
                val background = line.background
                if (background != null && background.words.isNotEmpty()) {
                    out.append("[bg:")
                    appendWords(out, background.text, background.words)
                    out.append("]\n")
                }
            } else {
                if (line.isOpposite) out.append(agent)
                out.append(line.text).append('\n')
                // A line without word timing only stops where the next one starts, unless told
                val next = lines.getOrNull(index + 1)
                val gapEnd = next?.startMs ?: Long.MAX_VALUE
                if (line.endMs > line.startMs &&
                    (next == null || gapEnd - line.endMs >= PAUSE_MS)
                ) {
                    out.append('[').append(stamp(line.endMs)).append("]\n")
                }
            }
        }
        return out.toString().trimEnd()
    }

    private fun appendWords(
        out: StringBuilder,
        text: String,
        words: List<code.name.monkey.retromusic.lyrics.word.LyricWord>
    ) {
        for ((i, w) in words.withIndex()) {
            if (i > 0 && w.start > words[i - 1].end) out.append(' ')
            out.append('<').append(stamp(w.startMs)).append('>')
            out.append(text.substring(w.start.coerceIn(0, text.length), w.end.coerceIn(0, text.length)))
            out.append('<').append(stamp(w.endMs)).append('>')
        }
    }

    fun stamp(ms: Long): String {
        val v = ms.coerceAtLeast(0L)
        return String.format(Locale.US, "%02d:%02d.%03d", v / 60_000, (v / 1000) % 60, v % 1000)
    }
}

/** Moves every time stamp of an LRC text, line stamps `[..]` and word stamps `<..>` alike. */
object LrcOffset {

    private val TAG = Regex("""([\[<])(\d{1,3}):(\d{1,2})(?:([.:])(\d{1,3}))?([\]>])""")

    /** True when [text] holds at least one line stamp. */
    fun hasTimeTags(text: String): Boolean = TAG.find(text)?.let { true } ?: false

    /**
     * Adds [deltaMs] (may be negative) to every stamp. A stamp never goes below 00:00. Stamps
     * written with two decimals keep two decimals as long as the new value fits them.
     */
    fun shift(text: String, deltaMs: Long): String = TAG.replace(text) { m ->
        val open = m.groupValues[1]
        val close = m.groupValues[6]
        if ((open == "[" && close != "]") || (open == "<" && close != ">")) {
            return@replace m.value
        }
        val fraction = m.groupValues[5]
        val ms = m.groupValues[2].toLong() * 60_000L +
                m.groupValues[3].toLong() * 1000L +
                (if (fraction.isEmpty()) 0L else fraction.take(3).padEnd(3, '0').toLong())
        val moved = (ms + deltaMs).coerceAtLeast(0L)
        val separator = m.groupValues[4].ifEmpty { "." }
        val twoDecimals = fraction.length <= 2 && moved % 10 == 0L
        val decimals = if (twoDecimals) {
            String.format(Locale.US, "%02d", (moved % 1000) / 10)
        } else {
            String.format(Locale.US, "%03d", moved % 1000)
        }
        String.format(Locale.US, "%s%02d:%02d%s%s%s", open, moved / 60_000, (moved / 1000) % 60,
            separator, decimals, close)
    }
}

/** Bumped every time lyrics are saved, so screens that cached the lyrics know to reload them. */
object LyricsRevision {
    @Volatile
    var value: Long = 0L
        private set

    fun bump() {
        value++
    }
}
