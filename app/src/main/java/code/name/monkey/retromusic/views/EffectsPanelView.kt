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
package code.name.monkey.retromusic.views

import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.util.PreferenceUtil
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/**
 * The effects panel of the Blur player (the middle button of the bottom row): two big squares
 * (empty for now), a choice between Original / Slowed + Reverb / Speed Up, and the sliders for
 * speed, pitch, reverb, echo and 8D.
 *
 * Speed and pitch go to the player's playback settings the moment they change. Reverb, echo and 8D
 * are kept (so they come back as they were left) and change the sound as they move.
 */
class EffectsPanelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    /** What a choice of the capsule sets: speed, pitch (in semitones), reverb and 8D (percent). */
    private class Preset(
        val view: TextView,
        val speed: Float,
        val semitones: Float,
        val reverb: Float,
        val eightD: Float,
        val echo: Float = 0f
    )

    private class Row(
        val slider: EffectSliderView,
        val value: TextView,
        val default: Float,
        val format: (Float) -> String,
        val write: (Float) -> Unit
    ) {
        var lastWrite = 0L
    }

    private val speed: Row
    private val pitch: Row
    private val reverb: Row
    private val eightD: Row
    private val echo: Row
    private val presets: List<Preset>

    init {
        orientation = VERTICAL
        LayoutInflater.from(context).inflate(R.layout.view_effects_panel, this, true)
        val rows = findViewById<LinearLayout>(R.id.effectsRows)

        speed = addRow(rows, R.string.effects_speed, 0.5f, 1.5f, 0.01f, 1f,
            { String.format(Locale.US, "%.2f\u00D7", it) }
        ) { PreferenceUtil.playbackSpeed = it }
        pitch = addRow(rows, R.string.effects_pitch, -12f, 12f, 0.1f, 0f,
            { String.format(Locale.US, "%+.1f st", it) }
        ) { PreferenceUtil.playbackPitch = 2f.pow(it / 12f) }
        reverb = addRow(rows, R.string.effects_reverb, 0f, 100f, 1f, 0f, ::percent) {
            PreferenceUtil.effectReverb = it.toInt()
        }
        echo = addRow(rows, R.string.effects_echo, 0f, 100f, 1f, 0f, ::percent) {
            PreferenceUtil.effectEcho = it.toInt()
        }
        eightD = addRow(rows, R.string.effects_8d, 0f, 100f, 1f, 0f, ::percent) {
            PreferenceUtil.effectEightD = it.toInt()
        }

        // Pitch follows speed (a record played slower or faster), the way these edits are made
        presets = listOf(
            Preset(findViewById(R.id.effectsPresetOriginal), 1f, 0f, 0f, 0f),
            Preset(findViewById(R.id.effectsPresetSlowed), 0.85f, -2.8f, 40f, 0f),
            Preset(findViewById(R.id.effectsPresetSpeedUp), 1.25f, 3.9f, 0f, 0f)
        )
        presets.forEach { preset -> preset.view.setOnClickListener { choose(preset) } }
        refresh()
    }

    private fun percent(v: Float): String =
        if (v <= 0f) context.getString(R.string.effects_off) else "${v.toInt()}%"

    private fun addRow(
        parent: LinearLayout,
        @StringRes label: Int,
        min: Float,
        max: Float,
        step: Float,
        default: Float,
        format: (Float) -> String,
        write: (Float) -> Unit
    ): Row {
        val view = LayoutInflater.from(context).inflate(R.layout.item_effect_row, parent, false)
        parent.addView(view)
        view.findViewById<TextView>(R.id.effectLabel).setText(label)
        val slider = view.findViewById<EffectSliderView>(R.id.effectSlider).also {
            it.min = min
            it.max = max
            it.step = step
            it.contentDescription = context.getString(label)
        }
        val row = Row(slider, view.findViewById(R.id.effectValue), default, format, write)
        slider.onChange = { value, final -> apply(row, value, final) }
        view.findViewById<View>(R.id.effectReset).setOnClickListener {
            row.slider.value = row.default
            apply(row, row.default, true)
        }
        return row
    }

    /** The new value of a row: shown at once, written to the settings (not on every pixel). */
    private fun apply(row: Row, value: Float, final: Boolean) {
        row.value.text = row.format(value)
        val now = SystemClock.uptimeMillis()
        if (final || now - row.lastWrite >= WRITE_EVERY_MS) {
            row.lastWrite = now
            row.write(value)
        }
        markPreset()
    }

    private fun choose(preset: Preset) {
        listOf(
            speed to preset.speed, pitch to preset.semitones,
            reverb to preset.reverb, echo to preset.echo, eightD to preset.eightD
        ).forEach { (row, value) ->
            row.slider.value = value
            apply(row, row.slider.value, true)
        }
    }

    /** Shows the sliders as the settings are now (called when the panel opens). */
    fun refresh() {
        val semitones = 12f * ln(PreferenceUtil.playbackPitch.coerceAtLeast(0.01f)) / LN_2
        speed.slider.value = PreferenceUtil.playbackSpeed
        pitch.slider.value = semitones
        reverb.slider.value = PreferenceUtil.effectReverb.toFloat()
        echo.slider.value = PreferenceUtil.effectEcho.toFloat()
        eightD.slider.value = PreferenceUtil.effectEightD.toFloat()
        listOf(speed, pitch, reverb, echo, eightD).forEach { it.value.text = it.format(it.slider.value) }
        markPreset()
    }

    /** The capsule marks the choice that matches the sliders, none when they are set by hand. */
    private fun markPreset() {
        presets.forEach { p ->
            val on = abs(speed.slider.value - p.speed) < 0.011f &&
                abs(pitch.slider.value - p.semitones) < 0.11f &&
                abs(reverb.slider.value - p.reverb) < 0.5f &&
                abs(echo.slider.value - p.echo) < 0.5f &&
                abs(eightD.slider.value - p.eightD) < 0.5f
            p.view.setBackgroundResource(if (on) R.drawable.bg_effects_pill_selected else 0)
        }
    }

    private companion object {
        const val WRITE_EVERY_MS = 40L
        val LN_2 = ln(2f)
    }
}
