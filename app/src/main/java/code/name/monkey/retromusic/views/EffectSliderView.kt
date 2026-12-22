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

import kotlin.math.abs
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.roundToInt

/**
 * The slider of the Blur player's effects panel: a thin translucent track and a white pill that
 * slides along it. It keeps the finger's touches (the player sheet must not move with it).
 *
 * [onChange] gets the new value while the finger moves (final = false) and once more when it
 * lifts (final = true).
 */
class EffectSliderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var min = 0f
    var max = 1f
    var step = 0.01f

    /** Changing it from code does not call [onChange]. */
    var value = 0f
        set(v) {
            field = snap(v)
            invalidate()
        }

    var onChange: ((value: Float, final: Boolean) -> Unit)? = null

    private val d = resources.displayMetrics.density
    private val trackHeight = 6 * d
    private val thumbWidth = 30 * d
    private val thumbHeight = 18 * d
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FFFFFF }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rect = RectF()

    private fun snap(v: Float): Float {
        if (max <= min) return min
        val steps = ((v - min) / step).roundToInt()
        return (min + steps * step).coerceIn(min, max)
    }

    private fun fraction(): Float = if (max > min) (value - min) / (max - min) else 0f

    override fun onDraw(canvas: Canvas) {
        val cy = height / 2f
        rect.set(0f, cy - trackHeight / 2, width.toFloat(), cy + trackHeight / 2)
        canvas.drawRoundRect(rect, trackHeight / 2, trackHeight / 2, trackPaint)
        val grow = if (touching) 2 * d else 0f
        val cx = thumbWidth / 2 + fraction() * (width - thumbWidth).coerceAtLeast(0f)
        rect.set(
            cx - thumbWidth / 2 - grow, cy - thumbHeight / 2 - grow / 2,
            cx + thumbWidth / 2 + grow, cy + thumbHeight / 2 + grow / 2
        )
        canvas.drawRoundRect(rect, rect.height() / 2, rect.height() / 2, thumbPaint)
    }

    private fun update(x: Float, final: Boolean) {
        val travel = (width - thumbWidth).coerceAtLeast(1f)
        val fraction = ((x - thumbWidth / 2) / travel).coerceIn(0f, 1f)
        val v = snap(min + fraction * (max - min))
        if (v != value || final) {
            value = v
            onChange?.invoke(v, final)
        }
    }

    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    /** Own finger on this slider. The view's pressed state is not used: a parent hands it down on any touch. */
    private var touching = false
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Not yet known whether this is a slide of the slider or a scroll of the list
                downX = event.x
                downY = event.y
                dragging = false
                touching = true
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    if (dx > slop && dx >= dy) {
                        dragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                if (dragging) update(event.x, false)
            }
            MotionEvent.ACTION_UP -> {
                update(event.x, true)
                touching = false
                invalidate()
                dragging = false
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                touching = false
                invalidate()
                if (dragging) onChange?.invoke(value, true)
                dragging = false
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    // TalkBack: swipe up / down to move by a twentieth of the range
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val jump = ((max - min) / 20f).coerceAtLeast(step)
        return when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> nudge(jump)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> nudge(-jump)
            else -> super.performAccessibilityAction(action, arguments)
        }
    }

    private fun nudge(by: Float): Boolean {
        value += by
        onChange?.invoke(value, true)
        return true
    }
}
