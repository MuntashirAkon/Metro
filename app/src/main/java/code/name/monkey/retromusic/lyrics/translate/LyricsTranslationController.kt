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

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.lyrics.word.AppleLyricsView
import code.name.monkey.retromusic.lyrics.word.WordLyrics
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.util.PreferenceUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The lyrics button, as in Apple Music. Every song starts with translation and pronunciation
 * off (the button is faded).
 *
 * - When the lyrics are all in Latin letters there is nothing to spell out: one tap turns the
 *   translation on (each line gets its translation under it), another turns it off.
 * - Otherwise a tap opens a small menu with Show Pronunciation and Show Translation. With the
 *   pronunciation on, each line has its Latin spelling under it; with both on, the spelling takes
 *   the place of the original line and has the translation under it.
 *
 * While the translation is being fetched the button pulses.
 */
class LyricsTranslationController(
    private val context: Context,
    private val lyricsView: AppleLyricsView,
    private val button: View,
    private val scope: CoroutineScope
) {

    private var song: Song? = null
    private var base: WordLyrics? = null
    private var job: Job? = null
    private var shownLanguage = ""

    /** Whether the translation is on for the current song. Never kept for the next song. */
    private var enabled = false

    /** Whether the pronunciation is on for the current song. Never kept for the next song. */
    private var pronounced = false

    /** The translation of the lines that is on screen now (null when none). */
    private var shownTranslation: List<String?>? = null

    /** Google's spelling of the current song (BitChord's way), once fetched; null until then. */
    private var spelling: GoogleLyricsEngine.Spelling? = null
    private var spellJob: Job? = null

    /** Whether the lyrics have something to spell out (a script other than Latin). */
    private var canPronounce = false
    private var menu: PopupWindow? = null
    private var stateSongId = -1L

    /** True while the translation is being fetched: the button pulses. */
    private var loading = false
    private var pulse: ObjectAnimator? = null

    /** Whether the lyrics are on screen; the button is only there then. */
    var panelVisible = true
        set(value) {
            field = value
            updateButton()
            if (value) refresh()
        }

    init {
        button.setOnClickListener { onButton() }
        // A pulse must not keep running on a button that left the screen
        button.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) = stopLoading()
        })
        updateButton()
    }

    /** The lyrics of [song] were loaded ([lyrics] is null when it has none). */
    fun onLyrics(song: Song, lyrics: WordLyrics?) {
        cancelJob()
        cancelSpelling()
        // A new song always starts with the translation off
        if (song.id != stateSongId) {
            stateSongId = song.id
            enabled = false
            pronounced = false
        }
        this.song = song
        base = lyrics
        spelling = null
        shownLanguage = ""
        shownTranslation = null
        canPronounce = lyrics != null && LyricsRomanizer.wanted(lyrics)
        if (!canPronounce) pronounced = false
        updateButton()
        // The lines appear at once; translations join them when ready
        if (lyrics != null) show(compose(lyrics, null))
        render()
    }

    /** The song changed: forget its lyrics. */
    fun clear() {
        cancelJob()
        cancelSpelling()
        spelling = null
        base = null
        song = null
        canPronounce = false
        menu?.dismiss()
        updateButton()
    }

    /** Re-reads the language setting (it may have changed while the lyrics were on screen). */
    fun refresh() {
        if (base != null && enabled && shownLanguage != LyricsTranslator.targetLanguage()) render()
    }

    private fun updateButton() {
        button.visibility = if (panelVisible && base != null) View.VISIBLE else View.GONE
        // Faded while the translation is off, normal while it is on (the pulse owns the alpha
        // while loading)
        if (!loading) button.alpha = if (enabled || pronounced) 1f else 0.5f
    }

    /** Stops the running fetch, if any, and the pulse with it. */
    private fun cancelJob() {
        job?.cancel()
        job = null
        stopLoading()
    }

    /** Stops the running Romanize fetch, if any. */
    private fun cancelSpelling() {
        spellJob?.cancel()
        spellJob = null
        if (job?.isActive != true) stopLoading()
    }

    private fun startLoading() {
        loading = true
        if (pulse?.isRunning == true) return
        pulse = ObjectAnimator.ofPropertyValuesHolder(
            button,
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.35f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.88f, 1.1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.88f, 1.1f)
        ).apply {
            duration = 650
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopLoading() {
        loading = false
        pulse?.cancel()
        pulse = null
        button.scaleX = 1f
        button.scaleY = 1f
        updateButton()
    }

    /** One tap: the menu when there is something to spell out, the translation switch if not. */
    private fun onButton() {
        if (canPronounce) showMenu() else toggleTranslation()
    }

    private fun toggleTranslation() {
        enabled = !enabled
        updateButton()
        render()
    }

    private fun togglePronunciation() {
        pronounced = !pronounced
        updateButton()
        // Same translation, other text: nothing to fetch again
        val lyrics = base ?: return
        if (!pronounced) cancelSpelling()
        if (pronounced && PreferenceUtil.lyricsRemoteMode && spelling == null) {
            fetchSpelling(lyrics)
        } else {
            show(compose(lyrics, if (enabled) shownTranslation else null))
        }
    }

    /**
     * The internet way of Romanize, by Unison ([UnisonLyricsEngine]) or by Google
     * ([GoogleLyricsEngine]): the saved spelling at once, or a fetch during which the button
     * pulses and the lines show as they are.
     */
    private fun fetchSpelling(lyrics: WordLyrics) {
        val song = song ?: return
        val unison = PreferenceUtil.lyricsUnisonMode
        val saved = if (unison) {
            UnisonLyricsEngine.cachedSpelling(context, song, lyrics)
        } else {
            GoogleLyricsEngine.cachedSpelling(context, song, lyrics)
        }
        saved?.let { hit ->
            spelling = hit
            show(compose(lyrics, if (enabled) shownTranslation else null))
            return
        }
        show(compose(lyrics, if (enabled) shownTranslation else null))
        spellJob?.cancel()
        startLoading()
        spellJob = scope.launch {
            val result = if (unison) {
                UnisonLyricsEngine.romanize(
                    context, song, lyrics, LyricsTranslator.targetLanguage(),
                    PreferenceUtil.lyricsUnisonGoogleFallback
                )
            } else {
                GoogleLyricsEngine.romanize(context, song, lyrics)
            }
            if (job?.isActive != true) stopLoading()
            if (result == null) {
                // Off again, so one tap tries once more
                pronounced = false
                updateButton()
                val reason = (if (unison) UnisonLyricsEngine.lastError else GoogleLyricsEngine.lastError).trim()
                if (reason.isNotBlank()) {
                    Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(context, R.string.lyrics_pronunciation_failed, Toast.LENGTH_SHORT).show()
                }
                show(compose(lyrics, if (enabled) shownTranslation else null))
                return@launch
            }
            spelling = result
            show(compose(lyrics, if (enabled) shownTranslation else null))
        }
    }

    /** The Apple Music menu above the button. */
    private fun showMenu() {
        menu?.dismiss()
        val content = LayoutInflater.from(context).inflate(R.layout.popup_lyrics_options, null)
        val pronunciationRow = content.findViewById<TextView>(R.id.pronunciationRow)
        val translationRow = content.findViewById<TextView>(R.id.translationRow)
        pronunciationRow.setText(
            if (pronounced) R.string.lyrics_hide_pronunciation else R.string.lyrics_show_pronunciation
        )
        translationRow.setText(
            if (enabled) R.string.lyrics_hide_translation else R.string.lyrics_show_translation
        )
        val popup = PopupWindow(
            content, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true
        ).apply {
            setBackgroundDrawable(ColorDrawable(0))
            isOutsideTouchable = true
            elevation = 16f * context.resources.displayMetrics.density
        }
        pronunciationRow.setOnClickListener { popup.dismiss(); togglePronunciation() }
        translationRow.setOnClickListener { popup.dismiss(); toggleTranslation() }
        content.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        // Above the button, its edge lined up with the button's
        popup.showAsDropDown(button, 0, -(button.height + content.measuredHeight))
        menu = popup
    }

    /**
     * What goes on screen. Pronunciation alone: the original lines with their Latin spelling
     * under them. Pronunciation and translation together: the spelling in place of the original,
     * with [translations] under it. The translation is always made from the original lines,
     * never from the spelling.
     */
    private fun compose(lyrics: WordLyrics, translations: List<String?>?): WordLyrics {
        val lines = when {
            !pronounced -> lyrics
            PreferenceUtil.lyricsRemoteMode ->
                spelling?.let { LyricsRomanizer.applyGoogle(lyrics, it, replace = enabled) } ?: lyrics
            else -> LyricsRomanizer.apply(lyrics, replace = enabled)
        }
        return LyricsTranslator.apply(lines, translations)
    }

    private fun render() {
        val lyrics = base ?: return
        val song = song ?: return
        cancelJob()
        if (!enabled) {
            shownLanguage = ""
            shownTranslation = null
            show(compose(lyrics, null))
            return
        }
        val saved = LyricsTranslator.cached(context, song, lyrics)
        if (saved != null) {
            shownLanguage = LyricsTranslator.targetLanguage()
            shownTranslation = saved
            show(compose(lyrics, saved))
            return
        }
        // Not translated yet: the lines show without a translation until it arrives
        shownTranslation = null
        show(compose(lyrics, null))
        startLoading()
        job = scope.launch {
            val translated = LyricsTranslator.translate(context, song, lyrics)
            if (translated == null) {
                // Off again, so one tap tries once more
                enabled = false
                stopLoading()
                val reason = LyricsTranslator.lastError
                if (reason.isNotBlank()) {
                    Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(context, R.string.lyrics_translation_failed, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            stopLoading()
            shownLanguage = LyricsTranslator.targetLanguage()
            shownTranslation = translated
            show(compose(lyrics, translated))
        }
    }

    private fun show(lyrics: WordLyrics) {
        lyricsView.setLyrics(lyrics)
        lyricsView.prebuild()
    }
}
