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
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.extensions.GlassAlertDialogBuilder
import code.name.monkey.retromusic.util.PreferenceUtil
import com.google.android.material.color.MaterialColors

/**
 * The list of AI keys (Gemini, Groq, OpenRouter): every saved key with a remove button, and a
 * field with a "+" button to add another one. Every change is saved at once. The translator
 * tries the keys in the order of this list.
 */
object TranslationKeysDialog {

    fun show(context: Context, onChanged: () -> Unit) {
        val builder = GlassAlertDialogBuilder(context)
        val ctx = builder.context
        val density = ctx.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val textColor = MaterialColors.getColor(ctx, android.R.attr.textColorPrimary, Color.GRAY)
        val secondaryColor = MaterialColors.getColor(ctx, android.R.attr.textColorSecondary, Color.GRAY)
        val ripple = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
        val rippleRes = ripple.getResourceId(0, 0)
        ripple.recycle()

        val keys = PreferenceUtil.lyricsTranslationApiKeys.toMutableList()
        fun save() {
            PreferenceUtil.lyricsTranslationApiKeys = keys
        }

        fun iconButton(icon: Int, description: Int): ImageButton = ImageButton(ctx).apply {
            setImageResource(icon)
            setColorFilter(textColor)
            setBackgroundResource(rippleRes)
            contentDescription = ctx.getString(description)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }

        val note = TextView(ctx).apply {
            setText(R.string.lyrics_keys_note)
            setTextColor(secondaryColor)
            textSize = 13f
            setPadding(0, 0, 0, dp(12))
        }
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val input = EditText(ctx).apply {
            setHint(R.string.lyrics_keys_hint)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val add = iconButton(R.drawable.ic_add, R.string.lyrics_keys_add)
        val addRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
            addView(input)
            addView(add)
        }

        fun refresh() {
            list.removeAllViews()
            keys.forEachIndexed { index, key ->
                val label = TextView(ctx).apply {
                    text = "${index + 1}.  ${LyricsTranslator.providerName(key)}   ${mask(key)}"
                    setTextColor(textColor)
                    textSize = 15f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val remove = iconButton(R.drawable.ic_close, R.string.lyrics_keys_remove).apply {
                    setOnClickListener {
                        keys.remove(key)
                        save()
                        refresh()
                    }
                }
                list.addView(
                    LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(label)
                        addView(remove)
                    }
                )
            }
        }

        fun addFromInput() {
            // Several keys pasted together (spaces, commas or lines between) are split
            val pasted = input.text.toString().split(Regex("[\\s,;]+")).filter { it.isNotEmpty() }
            if (pasted.isEmpty()) return
            var added = 0
            for (key in pasted) {
                if (key !in keys) {
                    keys.add(key)
                    added++
                }
            }
            if (added == 0) {
                input.error = ctx.getString(R.string.lyrics_keys_exists)
                return
            }
            save()
            input.setText("")
            refresh()
        }
        add.setOnClickListener { addFromInput() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                addFromInput()
                true
            } else {
                false
            }
        }

        refresh()
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(note)
            addView(ScrollView(ctx).apply { addView(list) })
            addView(addRow)
        }
        builder.setTitle(R.string.pref_title_lyrics_translation_key)
            .setView(content)
            .setPositiveButton(R.string.done, null)
            .setOnDismissListener { onChanged() }
            .show()
    }

    /** A key shown only in part, so it cannot be read over a shoulder. */
    private fun mask(key: String): String =
        if (key.length <= 8) "••••" else key.take(4) + "…" + key.takeLast(4)
}
