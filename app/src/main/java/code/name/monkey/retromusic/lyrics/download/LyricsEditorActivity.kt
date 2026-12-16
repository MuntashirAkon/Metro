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

import android.app.Activity
import android.os.Bundle
import android.provider.MediaStore
import android.view.ViewGroup
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import code.name.monkey.appthemehelper.util.ToolbarContentTintHelper
import code.name.monkey.appthemehelper.util.VersionUtils
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.activities.base.AbsBaseActivity
import code.name.monkey.retromusic.activities.tageditor.AbsTagEditorActivity
import code.name.monkey.retromusic.activities.tageditor.TagWriter
import code.name.monkey.retromusic.databinding.ActivityLyricsEditorBinding
import code.name.monkey.retromusic.extensions.accentColor
import code.name.monkey.retromusic.extensions.setTaskDescriptionColorAuto
import code.name.monkey.retromusic.glide.RetroGlideExtension
import code.name.monkey.retromusic.glide.RetroGlideExtension.songCoverOptions
import code.name.monkey.retromusic.model.AudioTagInfo
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.repository.SongRepository
import code.name.monkey.retromusic.util.MusicUtil
import com.bumptech.glide.Glide
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jaudiotagger.tag.FieldKey
import org.koin.android.ext.android.inject
import java.io.File
import java.util.Locale

/**
 * The lyrics editor, opened by a long press on the player's lyrics button. It is its own screen,
 * opened and closed exactly like the tag editor, so there is no mini player under it.
 *
 * Shows the song's lyrics as LRC, shifts all their time stamps, and downloads them from the lyrics
 * databases. Nothing is kept until the Save button at the top is pressed: Save writes the lyrics
 * into the song file's lyrics tag, so they stay with the song for good.
 */
class LyricsEditorActivity : AbsBaseActivity() {

    private lateinit var binding: ActivityLyricsEditorBinding
    private val songRepository by inject<SongRepository>()

    private lateinit var song: Song
    private var savedText = ""
    private var shiftTotalMs = 0L
    private var settingText = false
    private var loaded = false
    private var saving = false
    private var downloadJob: Job? = null
    private var cacheFiles = listOf<File>()
    private var pendingText = ""

    /** Every source's answer for [song], kept so the list can be reopened without asking again. */
    private var sourceOutcomes: List<SourceOutcome>? = null

    private lateinit var writeLauncher: ActivityResultLauncher<IntentSenderRequest>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLyricsEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setTaskDescriptionColorAuto()

        val id = intent.getLongExtra(AbsTagEditorActivity.EXTRA_ID, -1L)
        song = songRepository.song(id)
        if (song.id == -1L) {
            finish()
            return
        }

        writeLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
            if (it.resultCode == Activity.RESULT_OK) copyCacheToSong() else finishSaving(false)
        }

        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        ToolbarContentTintHelper.colorBackButton(binding.toolbar)

        val accent = accentColor()
        binding.saveButton.accentColor()
        binding.downloadButton.accentColor()
        binding.progress.setIndicatorColor(accent)
        binding.badge.setCardBackgroundColor(ColorUtils.setAlphaComponent(accent, 0x33))
        binding.badgeText.setTextColor(accent)

        binding.saveButton.setOnClickListener { save() }
        binding.minus05.setOnClickListener { shiftBy(-500L) }
        binding.minus01.setOnClickListener { shiftBy(-100L) }
        binding.plus01.setOnClickListener { shiftBy(100L) }
        binding.plus05.setOnClickListener { shiftBy(500L) }
        binding.downloadButton.setOnClickListener { startDownload() }
        binding.sourcesButton.setOnClickListener { openSources() }
        binding.lyricsEditor.doAfterTextChanged { if (!settingText) refreshMeta() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (hasUnsavedChanges()) {
                    MaterialAlertDialogBuilder(this@LyricsEditorActivity)
                        .setTitle(R.string.lyrics_discard_title)
                        .setMessage(R.string.lyrics_discard_message)
                        .setPositiveButton(R.string.lyrics_discard) { _, _ -> finish() }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else {
                    finish()
                }
            }
        })

        showSong()
    }

    // ---- Song ---------------------------------------------------------------------------------

    private fun showSong() {
        binding.songTitle.text = song.title
        binding.songArtist.text = song.artistName
        Glide.with(this)
            .load(RetroGlideExtension.getSongModel(song))
            .songCoverOptions(song)
            .dontAnimate()
            .into(binding.cover)
        binding.statusText.text = ""
        val requested = song
        lifecycleScope.launch {
            val text = LyricsStore.loadEditable(requested)
            setEditorText(text)
            savedText = text.trim()
            loaded = true
        }
    }

    // ---- Editor ---------------------------------------------------------------------------------

    private fun editorText(): String = binding.lyricsEditor.text?.toString().orEmpty()

    private fun hasUnsavedChanges() = loaded && editorText().trim() != savedText

    private fun setEditorText(text: String) {
        settingText = true
        binding.lyricsEditor.setText(text)
        settingText = false
        refreshMeta()
    }

    private fun refreshMeta() {
        val text = editorText()
        binding.badgeText.setText(
            when {
                text.isBlank() -> R.string.lyrics_badge_empty
                LrcOffset.hasTimeTags(text) -> R.string.lyrics_badge_synced
                else -> R.string.lyrics_badge_plain
            }
        )
        val count = text.lineSequence().count { it.isNotBlank() }
        binding.lineCount.text = getString(R.string.lyrics_line_count, count)
    }

    private fun shiftBy(deltaMs: Long) {
        val text = editorText()
        if (!LrcOffset.hasTimeTags(text)) {
            Toast.makeText(this, R.string.lyrics_nothing_to_shift, Toast.LENGTH_SHORT).show()
            return
        }
        val scrollY = binding.editorScroll.scrollY
        setEditorText(LrcOffset.shift(text, deltaMs))
        binding.editorScroll.post { binding.editorScroll.scrollTo(0, scrollY) }
        shiftTotalMs += deltaMs
        binding.statusText.text = getString(
            R.string.lyrics_offset_status,
            String.format(Locale.US, "%+.1f", shiftTotalMs / 1000.0)
        )
    }

    // ---- Save (into the song file) --------------------------------------------------------------

    /** Writes the editor's text into the lyrics tag of the song file, the same way the tag editor does. */
    private fun save() {
        if (saving || !loaded) return
        val text = editorText().trim()
        if (text == savedText) {
            Toast.makeText(this, R.string.lyrics_saved_to_song, Toast.LENGTH_SHORT).show()
            return
        }
        if (text.isBlank()) {
            // Nothing to put in the tag: just drop the app's own copy
            LyricsStore.delete(song)
            savedText = ""
            Toast.makeText(this, R.string.lyrics_saved_to_song, Toast.LENGTH_SHORT).show()
            return
        }
        saving = true
        setBusy(true)
        pendingText = text
        val info = AudioTagInfo(listOf(song.data), mapOf(FieldKey.LYRICS to text), null)
        lifecycleScope.launch {
            if (VersionUtils.hasR()) {
                cacheFiles = TagWriter.writeTagsToFilesR(this@LyricsEditorActivity, info)
                if (cacheFiles.isNotEmpty()) {
                    val request = MediaStore.createWriteRequest(
                        contentResolver, listOf(MusicUtil.getSongFileUri(song.id))
                    )
                    writeLauncher.launch(IntentSenderRequest.Builder(request).build())
                } else {
                    finishSaving(false)
                }
            } else {
                TagWriter.writeTagsToFiles(this@LyricsEditorActivity, info)
                finishSaving(true)
            }
        }
    }

    private fun copyCacheToSong() {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    val uri = MusicUtil.getSongFileUri(song.id)
                    contentResolver.openOutputStream(uri)?.use { output ->
                        cacheFiles.first().inputStream().use { it.copyTo(output) }
                    } != null
                } catch (e: Exception) {
                    false
                }
            }
            if (ok) TagWriter.scan(this@LyricsEditorActivity, listOf(song.data))
            finishSaving(ok)
        }
    }

    private fun finishSaving(success: Boolean) {
        saving = false
        setBusy(false)
        if (success) {
            // The app's own copy makes the player show the new lyrics at once
            LyricsStore.write(song, pendingText)
            savedText = pendingText
            Toast.makeText(this, R.string.lyrics_saved_to_song, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, R.string.lyrics_save_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- Download -----------------------------------------------------------------------------

    private fun setBusy(busy: Boolean) {
        binding.downloadButton.isEnabled = !busy
        binding.sourcesButton.isEnabled = !busy
        binding.saveButton.isEnabled = !busy
        binding.progress.isVisible = busy
    }

    private fun startDownload() {
        if (downloadJob?.isActive == true || saving) return
        setBusy(true)
        val query = lyricsQuery(song)
        binding.statusText.text = getString(R.string.lyrics_trying, LyricsDownloader.sourceNames.first())
        downloadJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                LyricsDownloader.download(
                    query,
                    onStatus = { source ->
                        binding.statusText.post {
                            binding.statusText.text = getString(R.string.lyrics_trying, source)
                        }
                    },
                    cancelled = { !isActive }
                )
            }
            setBusy(false)
            if (result == null) {
                binding.statusText.setText(R.string.lyrics_not_found)
                return@launch
            }
            applyResult(result)
        }
    }

    private fun applyResult(result: LyricsResult) {
        setEditorText(result.lrc)
        binding.editorScroll.scrollTo(0, 0)
        shiftTotalMs = 0L
        binding.statusText.text = getString(
            if (result.wordSynced) R.string.lyrics_downloaded_words else R.string.lyrics_downloaded_lines,
            result.source
        )
    }

    private fun lyricsQuery(song: Song) = LyricsQuery(
        title = song.title,
        artist = song.artistName,
        album = song.albumName,
        durationMs = song.duration
    )

    // ---- Sources ------------------------------------------------------------------------------

    /** Asks every source (once per song), then lets the user pick one. */
    private fun openSources() {
        if (downloadJob?.isActive == true || saving) return
        sourceOutcomes?.let {
            showSources(it)
            return
        }
        setBusy(true)
        val query = lyricsQuery(song)
        binding.statusText.setText(R.string.lyrics_checking_sources)
        downloadJob = lifecycleScope.launch {
            val outcomes = withContext(Dispatchers.IO) {
                LyricsDownloader.downloadAll(
                    query,
                    onProgress = { done, total ->
                        binding.statusText.post {
                            binding.statusText.text =
                                getString(R.string.lyrics_checking_sources_progress, done, total)
                        }
                    },
                    cancelled = { !isActive }
                )
            }
            setBusy(false)
            binding.statusText.text = ""
            sourceOutcomes = outcomes
            showSources(outcomes)
        }
    }

    private fun showSources(outcomes: List<SourceOutcome>) {
        if (outcomes.none { it.result != null }) {
            binding.statusText.setText(R.string.lyrics_not_found)
            return
        }
        val labels = ArrayList<String>(outcomes.size)
        val results = ArrayList<LyricsResult?>(outcomes.size)
        for (outcome in outcomes) {
            val result = outcome.result
            labels.add(
                when {
                    result == null -> getString(R.string.lyrics_source_none, outcome.source)
                    result.wordSynced -> getString(R.string.lyrics_source_words, outcome.source)
                    else -> getString(R.string.lyrics_source_lines, outcome.source)
                }
            )
            results.add(result)
        }
        // A source with nothing for this song stays in the list, greyed out and not clickable
        val adapter = object : ArrayAdapter<String>(
            this, android.R.layout.simple_list_item_1, labels
        ) {
            override fun isEnabled(position: Int) = results[position] != null

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                super.getView(position, convertView, parent).also {
                    it.alpha = if (results[position] != null) 1f else 0.4f
                }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.lyrics_choose_source)
            .setAdapter(adapter) { _, which -> results[which]?.let { applyResult(it) } }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---- Lifecycle ----------------------------------------------------------------------------

    override fun onDestroy() {
        downloadJob?.cancel()
        cacheFiles.forEach { it.delete() }
        super.onDestroy()
    }
}
