/*
 * Liquid player background for View-based apps (Metro / RetroMusicPlayer).
 *
 * Re-implementation of the technique used by Metrolist's CPU renderer
 * (MetrolistGroup/Metrolist, GPL-3.0): three copies of the cover rotate at
 * different speeds on a tiny canvas, get oversaturated and darkened, are blurred,
 * then drawn scaled up. Keep the GPL-3.0 attribution when you publish.
 */
package code.name.monkey.retromusic.views

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.PathInterpolator
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class LiquidBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    /** true = white wash over the background (use for light app themes). */
    var isLightTheme: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                frameDirty = true
                invalidate()
            }
        }

    /** Black layer over the covers, 0f..1f. Lower = brighter background (Metrolist uses 0.5). */
    var scrimAlpha: Float = 0.32f
        set(value) {
            field = value.coerceIn(0f, 1f)
            frameDirty = true
            invalidate()
        }

    private var active: Bitmap? = null
    private var previous: Bitmap? = null
    private var crossfade = 1f
    private var crossfadeAnimator: ValueAnimator? = null

    private var timeMs = 0L
    private var lastTick = 0L
    // off until the owner says the background is on screen and music is playing
    private var playing = false
    private var running = false

    // The CPU draws a new picture only every RENDER_MS. Every screen frame the GPU mixes the two
    // latest pictures (older -> newer), so the colours move continuously instead of in steps.
    // Stepping showed because the picture is small and slow: between two renders a colour changes
    // by less than one level, and 8 bits can only show that as a jump.
    private class Frame(val bitmap: Bitmap) {
        val canvas = Canvas(bitmap)
    }

    private var older: Frame? = null
    private var newer: Frame? = null
    private var spare: Frame? = null
    private var frameW = 0
    private var frameH = 0
    private var renderedAt = 0L // timeMs of the newer picture
    private var shownMix = 1f // how far the older -> newer mix had got (kept while paused)
    private var frameDirty = true
    private var pixels = IntArray(0)
    private var scratch = IntArray(0)

    // The saturation is applied once to the cover (see saturate), not to every drawn layer on
    // every frame: a colour filter makes the CPU rasteriser slow, and the colour matrix is linear,
    // so doing it before the rotate / scale gives the same picture. Anti-aliasing stays on: the
    // layers turn slowly, and without it a pixel on a layer's edge flips on or off as the edge
    // passes, which the blur turns into a small twitch in the colours.
    private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val saturationPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(SATURATION) })
    }
    private val fillPaint = Paint()
    private val outPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val dst = RectF()

    // One draw every second screen frame (30 fps on a 60 Hz screen): the mix of the two pictures
    // is smooth at that rate, and the rest of the screen is not redrawn more often than needed.
    private var tickPending = false
    private val tick = Runnable {
        tickPending = false
        if (running) invalidate()
    }
    private val hop = Runnable { if (running) postOnAnimation(tick) }

    private fun scheduleNext() {
        if (tickPending) return
        tickPending = true
        postOnAnimation(hop)
    }

    /** Call whenever the song changes. Pass the cover bitmap (it is copied). */
    fun setArtwork(bitmap: Bitmap?, animate: Boolean = true) {
        val prepared = bitmap?.let { prepare(it) }
        val animate = animate && solidMix < 1f // hidden behind the flat colour: nothing to fade
        frameDirty = true
        crossfadeAnimator?.cancel()
        val old = active
        active = prepared
        if (prepared != null && old != null && animate) {
            previous = old
            crossfade = 0f
            crossfadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = CROSSFADE_MS
                interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
                addUpdateListener {
                    crossfade = it.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        previous = null
                        crossfade = 1f
                        frameDirty = true // the last picture was drawn with the fade not finished
                        invalidate()
                    }
                })
                start()
            }
        } else {
            previous = null
            crossfade = 1f
        }
        updateTicker()
        invalidate()
    }

    // Solid mode (video covers): instead of the moving liquid, a flat colour taken from the
    // bottom of the video frame, slightly darker towards the screen bottom. The video fades into
    // it. 0 = liquid, 1 = solid; it eases between the two.
    private var solidColor = Color.BLACK
    private var solidMix = 0f
    private var solidAnimator: ValueAnimator? = null
    private val solidPaint = Paint()

    private var solidColorAnimator: ValueAnimator? = null

    /** Flat colour mode on (a colour) or off (null = back to the liquid). */
    fun setSolidColor(color: Int?, animate: Boolean = true) {
        solidAnimator?.cancel()
        solidColorAnimator?.cancel()
        val target = if (color != null) 1f else 0f
        if (color == null && solidMix > 0f) {
            // the liquid was not drawn while hidden: its pictures are old (maybe of the previous
            // song). Draw it fresh before it shows, or the colours flash.
            older = null
            newer = null
            frameDirty = true
        }
        if (color != null) {
            if (solidMix == 0f || !animate) {
                solidColor = color
            } else {
                val from = solidColor
                solidColorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = SOLID_MS
                    addUpdateListener {
                        solidColor = androidx.core.graphics.ColorUtils
                            .blendARGB(from, color, it.animatedValue as Float)
                        invalidate()
                    }
                    start()
                }
            }
        }
        if (!animate || solidMix == target) {
            solidMix = target
            updateTicker()
            invalidate()
            return
        }
        solidAnimator = ValueAnimator.ofFloat(solidMix, target).apply {
            duration = SOLID_MS
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener {
                solidMix = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    updateTicker()
                    invalidate()
                }
            })
            start()
        }
    }

    /** The motion only runs while music is playing. */
    fun setPlaying(value: Boolean) {
        playing = value
        updateTicker()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateTicker()
    }

    override fun onDetachedFromWindow() {
        stopTicks()
        crossfadeAnimator?.cancel()
        solidAnimator?.cancel()
        solidColorAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    private fun stopTicks() {
        running = false
        tickPending = false
        removeCallbacks(hop)
        removeCallbacks(tick)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateTicker()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateTicker()
    }

    private fun updateTicker() {
        // windowVisibility: isShown knows nothing of the app being in the background
        val shouldRun = playing && active != null && solidMix < 1f && isAttachedToWindow && isShown &&
            windowVisibility == View.VISIBLE
        if (shouldRun && !running) {
            running = true
            lastTick = SystemClock.uptimeMillis()
            invalidate()
        } else if (!shouldRun && running) {
            stopTicks()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (solidMix >= 1f) {
            drawSolid(canvas, w, h, 1f)
            return
        }
        if (active == null) {
            canvas.drawColor(if (isLightTheme) Color.WHITE else Color.BLACK)
            drawSolid(canvas, w, h, solidMix)
            return
        }

        val now = SystemClock.uptimeMillis()
        if (running) timeMs += now - lastTick
        lastTick = now

        val aspect = w.toFloat() / h
        val sw: Int
        val sh: Int
        if (aspect >= 1f) {
            sw = RENDER_DIM
            sh = (RENDER_DIM / aspect).roundToInt().coerceAtLeast(1)
        } else {
            sw = (RENDER_DIM * aspect).roundToInt().coerceAtLeast(1)
            sh = RENDER_DIM
        }
        ensureFrames(sw, sh)

        // A new picture: when there is none yet, when something about it changed, during the
        // cover change (every frame, so the fade is smooth), and then every RENDER_MS
        val crossfading = crossfade < 1f
        if (newer == null || frameDirty || crossfading ||
            (running && timeMs - renderedAt >= RENDER_MS)
        ) {
            renderNext(sw, sh)
        }

        // The blurred result is drawn 1.3x larger, centered, to hide blur edges.
        val bw = w * OVERSCAN
        val bh = h * OVERSCAN
        val left = -(bw - w) / 2f
        val top = -(bh - h) / 2f
        dst.set(left, top, left + bw, top + bh)

        val a = older
        val b = newer ?: return
        if (running) {
            shownMix = ((timeMs - renderedAt) / RENDER_MS.toFloat()).coerceIn(0f, 1f)
        }
        val mix = if (a == null || crossfading) 1f else shownMix
        outPaint.alpha = 255
        if (mix < 1f && a != null) {
            canvas.drawBitmap(a.bitmap, null, dst, outPaint)
            outPaint.alpha = (mix * 255f).roundToInt().coerceIn(0, 255)
        }
        canvas.drawBitmap(b.bitmap, null, dst, outPaint)
        outPaint.alpha = 255

        if (isLightTheme) canvas.drawColor(Color.argb(153, 255, 255, 255))
        if (solidMix > 0f) drawSolid(canvas, w, h, solidMix)
        if (running) scheduleNext()
    }

    private fun drawSolid(canvas: Canvas, w: Int, h: Int, alpha: Float) {
        val top = solidColor
        val bottom = darken(top, SOLID_BOTTOM_DARKEN)
        solidPaint.shader = android.graphics.LinearGradient(
            0f, 0f, 0f, h.toFloat(), top, bottom, android.graphics.Shader.TileMode.CLAMP
        )
        solidPaint.alpha = (alpha * 255f).roundToInt().coerceIn(0, 255)
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), solidPaint)
        solidPaint.shader = null
    }

    private fun darken(color: Int, factor: Float): Int =
        Color.rgb(
            (Color.red(color) * factor).roundToInt(),
            (Color.green(color) * factor).roundToInt(),
            (Color.blue(color) * factor).roundToInt(),
        )

    private fun ensureFrames(sw: Int, sh: Int) {
        if (frameW == sw && frameH == sh) return
        older?.bitmap?.recycle()
        newer?.bitmap?.recycle()
        spare?.bitmap?.recycle()
        older = null
        newer = null
        spare = null
        frameW = sw
        frameH = sh
        pixels = IntArray(sw * sh)
        scratch = IntArray(sw * sh)
    }

    /** Draws the picture for the current time into the spare frame; it becomes the newer one. */
    private fun renderNext(sw: Int, sh: Int) {
        val target = spare ?: Frame(Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888))
        renderFrame(target, sw, sh)
        spare = older
        older = newer
        newer = target
        renderedAt = timeMs
        frameDirty = false
        if (older == null) shownMix = 1f else if (!running) shownMix = 1f
    }

    private fun renderFrame(frame: Frame, sw: Int, sh: Int) {
        val bmp = frame.bitmap
        val c = frame.canvas
        c.drawColor(Color.BLACK)

        // Three layers, each turning a full circle at a different speed/direction.
        val rotA = -360f * (timeMs % 130_000L) / 130_000f
        val rotB = 360f * (timeMs % 90_000L) / 90_000f
        val rotC = 360f * (timeMs % 70_000L) / 70_000f

        // Previous cover stays opaque, the new one fades in on top (no dark dip).
        previous?.takeIf { crossfade < 1f }?.let { drawLayers(c, it, 1f, sw, sh, rotA, rotB, rotC) }
        active?.let { drawLayers(c, it, crossfade, sw, sh, rotA, rotB, rotC) }

        // Darken so white text stays readable, plus a faint white lift.
        fillPaint.color = Color.argb((scrimAlpha * 255f).roundToInt(), 0, 0, 0)
        c.drawPaint(fillPaint)
        fillPaint.color = SCRIM_LIGHT
        c.drawPaint(fillPaint)

        bmp.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        // Two box passes per axis == triangular kernel of radius 2 * BLUR_HALF (the same blur, relative to the picture, as 20 at 128 px).
        boxPass(pixels, scratch, sw, sh, BLUR_HALF, true)
        boxPass(scratch, pixels, sw, sh, BLUR_HALF, true)
        boxPass(pixels, scratch, sw, sh, BLUR_HALF, false)
        boxPass(scratch, pixels, sw, sh, BLUR_HALF, false)
        bmp.setPixels(pixels, 0, sw, 0, 0, sw, sh)
    }

    private fun drawLayers(
        c: Canvas,
        src: Bitmap,
        alpha: Float,
        sw: Int,
        sh: Int,
        rotA: Float,
        rotB: Float,
        rotC: Float,
    ) {
        if (alpha <= 0f || src.isRecycled || src.height <= 0) return
        val w = sw.toFloat()
        val h = sh.toFloat()
        val maxDim = (max(w, h) * OVERSCAN).roundToInt().toFloat()
        val pivot = maxDim / 2f
        val offX = -(maxDim - w) / 2f
        val offY = -(maxDim - h) / 2f
        val scale = maxDim / src.height

        layerPaint.alpha = (alpha * 255f).roundToInt().coerceIn(0, 255)

        matrix.setScale(scale, scale)
        matrix.postRotate(rotA, pivot, pivot)
        matrix.postTranslate(offX, offY)
        c.drawBitmap(src, matrix, layerPaint)

        matrix.setScale(scale, scale)
        matrix.postRotate(rotB, pivot, pivot)
        matrix.postTranslate(offX - 0.95f * w, offY - 0.7f * h)
        c.drawBitmap(src, matrix, layerPaint)

        matrix.setScale(scale, scale)
        matrix.postRotate(rotC, pivot, pivot)
        matrix.postTranslate(offX - 0.5f * w, offY + 0.7f * h)
        matrix.postRotate(rotC, w / 2f, h / 2f)
        c.drawBitmap(src, matrix, layerPaint)
    }

    /** Always copies, so a recycled/pooled Glide bitmap can never crash us. */
    private fun prepare(src: Bitmap): Bitmap? {
        if (src.isRecycled) return null
        val copy = src.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        val sized = if (copy.height <= MAX_ART_HEIGHT) {
            copy
        } else {
            val newW = (copy.width * MAX_ART_HEIGHT.toFloat() / copy.height).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(copy, newW, MAX_ART_HEIGHT, true).also { copy.recycle() }
        }
        return saturate(sized).also { sized.recycle() }
    }

    /** The oversaturation of the look, done once per cover instead of once per layer per frame. */
    private fun saturate(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(src, 0f, 0f, saturationPaint)
        return out
    }

    private companion object {
        // The picture is drawn small and blurred by the CPU every frame, then scaled up to the
        // screen. It is blurred so much that 64 px look the same as 128 px did, for a quarter of
        // the pixels. BLUR_HALF is scaled with it (10 of 128 == 5 of 64): same blur on screen.
        const val SOLID_MS = 500L
        const val SOLID_BOTTOM_DARKEN = 1f
        const val RENDER_DIM = 64
        const val OVERSCAN = 1.3f
        const val SATURATION = 2.5f
        const val BLUR_HALF = 5
        const val RENDER_MS = 100L // a new picture this often; the screen mixes them in between
        const val CROSSFADE_MS = 1000L
        const val MAX_ART_HEIGHT = 256
        const val SCRIM_LIGHT = 0x0DFFFFFF

        fun boxPass(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Int, horizontal: Boolean) {
            val lines = if (horizontal) h else w
            val len = if (horizontal) w else h
            val step = if (horizontal) 1 else w
            val lineStep = if (horizontal) w else 1
            val div = radius * 2 + 1
            for (line in 0 until lines) {
                val base = line * lineStep
                var rs = 0
                var gs = 0
                var bs = 0
                for (i in -radius..radius) {
                    val p = src[base + i.coerceIn(0, len - 1) * step]
                    rs += (p shr 16) and 0xFF
                    gs += (p shr 8) and 0xFF
                    bs += p and 0xFF
                }
                for (i in 0 until len) {
                    // rounded, not cut off: four passes that each lose up to one level also drift
                    // darker and flicker by one level as the picture changes slowly
                    val half = div / 2
                    dst[base + i * step] = (0xFF shl 24) or
                        (((rs + half) / div) shl 16) or (((gs + half) / div) shl 8) or
                        ((bs + half) / div)
                    val add = src[base + min(i + radius + 1, len - 1) * step]
                    val rem = src[base + max(i - radius, 0) * step]
                    rs += ((add shr 16) and 0xFF) - ((rem shr 16) and 0xFF)
                    gs += ((add shr 8) and 0xFF) - ((rem shr 8) and 0xFF)
                    bs += (add and 0xFF) - (rem and 0xFF)
                }
            }
        }
    }
}
