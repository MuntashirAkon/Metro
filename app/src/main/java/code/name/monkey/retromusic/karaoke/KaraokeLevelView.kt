package code.name.monkey.retromusic.karaoke

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.appcompat.content.res.AppCompatResources

/**
 * A thin upright level, like the one of Apple Music Sing: a rounded bar filled
 * white from the bottom, with its icon at the foot. Touch or drag to set it.
 */
class KaraokeLevelView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {

    /** 0..1, as dragged by the finger. */
    var onChanged: ((Float) -> Unit)? = null
    var onTouching: ((Boolean) -> Unit)? = null

    var level = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private var icon: Drawable? = null
    private val bounds = RectF()
    private val shape = Path()
    private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 255, 255, 255) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    fun setIcon(res: Int) {
        icon = AppCompatResources.getDrawable(context, res)?.mutate()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        bounds.set(0f, 0f, w.toFloat(), h.toFloat())
        shape.reset()
        shape.addRoundRect(bounds, w * 0.36f, w * 0.36f, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        val top = height * (1f - level)
        canvas.save()
        canvas.clipPath(shape)
        canvas.drawRect(bounds, back)
        canvas.drawRect(0f, top, width.toFloat(), height.toFloat(), fill)
        val drawable = icon
        if (drawable != null) {
            val size = (width * 0.55f).toInt()
            val left = (width - size) / 2
            val bottom = height - (width * 0.28f).toInt()
            drawable.setBounds(left, bottom - size, left + size, bottom)
            // White above the fill, dark on it.
            canvas.save()
            canvas.clipRect(0f, 0f, width.toFloat(), top)
            drawable.setTint(Color.WHITE)
            drawable.draw(canvas)
            canvas.restore()
            canvas.save()
            canvas.clipRect(0f, top, width.toFloat(), height.toFloat())
            drawable.setTint(Color.argb(170, 0, 0, 0))
            drawable.draw(canvas)
            canvas.restore()
        }
        canvas.restore()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // The drag is ours, not the player sheet's.
                parent?.requestDisallowInterceptTouchEvent(true)
                onTouching?.invoke(true)
                follow(event.y)
            }

            MotionEvent.ACTION_MOVE -> follow(event.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onTouching?.invoke(false)
        }
        return true
    }

    private fun follow(y: Float) {
        level = 1f - y / height
        onChanged?.invoke(level)
    }
}
