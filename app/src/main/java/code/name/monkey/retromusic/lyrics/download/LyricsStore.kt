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

import android.util.Log
import code.name.monkey.retromusic.App
import code.name.monkey.retromusic.lyrics.word.WordLyricsLoader
import code.name.monkey.retromusic.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Lyrics the user downloaded or edited, kept inside the app's own storage: writing there never
 * needs a permission (the RetroMusic/lyrics folder and the song's folder do not work on
 * Android 11+). `WordLyricsLoader` reads this file before any other source.
 */
object LyricsStore {

    private const val TAG = "LyricsStore"
    private const val MAX_BYTES = 2L * 1024 * 1024

    private fun folder() = File(App.getContext().filesDir, "lyrics")

    fun file(song: Song) = File(folder(), "${song.id}.lrc")

    fun read(song: Song): String? = try {
        file(song).takeIf { it.isFile && it.length() <= MAX_BYTES }?.readText()
    } catch (e: Exception) {
        Log.w(TAG, "Cannot read lyrics of ${song.id}", e)
        null
    }

    fun write(song: Song, text: String): Boolean = try {
        folder().mkdirs()
        file(song).writeText(text)
        LyricsRevision.bump()
        true
    } catch (e: Exception) {
        Log.w(TAG, "Cannot save lyrics of ${song.id}", e)
        false
    }

    fun delete(song: Song) {
        if (file(song).delete()) LyricsRevision.bump()
    }

    /**
     * What the editor shows: the saved text, or else whatever lyrics the song already has
     * (a .ttml, a .lrc, the tag) written as LRC.
     */
    suspend fun loadEditable(song: Song): String = withContext(Dispatchers.IO) {
        read(song)
            ?: WordLyricsLoader.load(song)?.let { LrcWriter.write(it) }
            ?: ""
    }
}
