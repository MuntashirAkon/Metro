/*
 * Copyright (c) 2020 Hemanth Savarla.
 *
 * Licensed under the GNU General Public License v3
 *
 * This is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 */
package code.name.monkey.retromusic.fragments.settings

import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import androidx.preference.Preference
import androidx.preference.TwoStatePreference
import code.name.monkey.retromusic.*
import code.name.monkey.retromusic.animatedcover.FullCoverController
import code.name.monkey.retromusic.animatedcover.SpotifyCanvasResolver
import code.name.monkey.retromusic.lyrics.translate.LyricsTranslator
import code.name.monkey.retromusic.lyrics.translate.TranslationKeysDialog
import code.name.monkey.retromusic.util.PreferenceUtil

/**
 * @author Hemanth S (h4h13).
 */

class NowPlayingSettingsFragment : AbsSettingsFragment(),
    SharedPreferences.OnSharedPreferenceChangeListener {

    override fun invalidateSettings() {
        updateNowPlayingScreenSummary()
        updateAlbumCoverStyleSummary()

        val carouselEffect: TwoStatePreference? = findPreference(CAROUSEL_EFFECT)
        carouselEffect?.setOnPreferenceChangeListener { _, _ ->
            return@setOnPreferenceChangeListener true
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.pref_now_playing_screen)
    }

    /** The "AI translation keys" row opens the key list; its summary tells how many are saved. */
    private fun setupTranslationKeys() {
        val preference: Preference? = findPreference(LYRICS_TRANSLATION_API_KEY)
        preference?.setOnPreferenceClickListener {
            TranslationKeysDialog.show(requireContext()) { updateTranslationKeysSummary() }
            true
        }
        updateTranslationKeysSummary()
    }

    private fun updateTranslationKeysSummary() {
        val preference: Preference? = findPreference(LYRICS_TRANSLATION_API_KEY)
        val keys = PreferenceUtil.lyricsTranslationApiKeys
        preference?.summary = if (keys.isEmpty()) {
            getString(R.string.pref_summary_lyrics_translation_key)
        } else {
            keys.groupingBy { LyricsTranslator.providerName(it) }.eachCount()
                .entries.joinToString(" · ") { "${it.key} ×${it.value}" }
        }
    }

    /** Under the Canvas switch: what the last lookup that found nothing ran into, to see why. */
    private fun updateSpotifyCanvasSummary() {
        val preference: Preference? = findPreference(FullCoverController.CANVAS_PREF_KEY)
        val last = SpotifyCanvasResolver.get(requireContext()).lastDiagnostic()
        val base = getString(R.string.pref_summary_spotify_canvas)
        preference?.summary = if (last.isNullOrBlank()) {
            base
        } else {
            base + "\n" + getString(R.string.pref_spotify_canvas_last_lookup, last)
        }
    }

    override fun onResume() {
        super.onResume()
        updateSpotifyCanvasSummary()
    }

    private fun updateAlbumCoverStyleSummary() {
        val preference: Preference? = findPreference(ALBUM_COVER_STYLE)
        preference?.setSummary(PreferenceUtil.albumCoverStyle.titleRes)
    }

    private fun updateNowPlayingScreenSummary() {
        val preference: Preference? = findPreference(NOW_PLAYING_SCREEN_ID)
        preference?.setSummary(PreferenceUtil.nowPlayingScreen.titleRes)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        PreferenceUtil.registerOnSharedPreferenceChangedListener(this)
        setupTranslationKeys()
        updateSpotifyCanvasSummary()
        val preference: Preference? = findPreference(ALBUM_COVER_TRANSFORM)
        preference?.setOnPreferenceChangeListener { albumPrefs, newValue ->
            setSummary(albumPrefs, newValue)
            true
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        PreferenceUtil.unregisterOnSharedPreferenceChangedListener(this)
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String) {
        when (key) {
            NOW_PLAYING_SCREEN_ID -> updateNowPlayingScreenSummary()
            ALBUM_COVER_STYLE -> updateAlbumCoverStyleSummary()
            LYRICS_TRANSLATION_API_KEY -> updateTranslationKeysSummary()
            CIRCULAR_ALBUM_ART, CAROUSEL_EFFECT -> invalidateSettings()
        }
    }
}
