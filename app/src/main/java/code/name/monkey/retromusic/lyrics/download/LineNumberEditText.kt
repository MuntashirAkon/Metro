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

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatEditText

/**
 * An EditText with the number of every line in a gutter on the left. A line that wraps keeps
 * one number; the number sits next to its first row.
 */
class LineNumberEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.editTextStyle
) : AppCompatEditText(context, attrs, defStyleAttr) {

    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gap = 10f * resources.displayMetrics.density
    private val gutterStart: Int
    private val numbersWidth: Float

    init {
        numberPaint.textSize = textSize * 0.8f
        numberPaint.typeface = typeface
        numberPaint.color = currentHintTextColor
        numberPaint.textAlign = Paint.Align.RIGHT
        numbersWidth = numberPaint.measureText("000")
        gutterStart = paddingLeft
        setPadding(
            (paddingLeft + numbersWidth + gap).toInt(), paddingTop, paddingRight, paddingBottom
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val textLayout = layout ?: return
        val content = text ?: return
        val clip = canvas.clipBounds
        val x = scrollX + gutterStart + numbersWidth
        var number = 0
        for (row in 0 until textLayout.lineCount) {
            val start = textLayout.getLineStart(row)
            if (row != 0 && content[start - 1] != '\n') continue
            number++
            val baseline = extendedPaddingTop + textLayout.getLineBaseline(row)
            if (baseline < clip.top - numberPaint.textSize || baseline > clip.bottom + numberPaint.textSize) continue
            canvas.drawText(number.toString(), x, baseline.toFloat(), numberPaint)
        }
    }
}
