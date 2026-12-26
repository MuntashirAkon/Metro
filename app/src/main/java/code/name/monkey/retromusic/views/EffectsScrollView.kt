package code.name.monkey.retromusic.views

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.ScrollView

/**
 * The list of sliders. It keeps a drag for itself while it can still scroll that way, so the
 * player's sheet does not take it; a drag down at the very top (nothing left to scroll) goes to
 * the sheet, which closes the player.
 */
class EffectsScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : ScrollView(context, attrs) {

    private var lastY = 0f

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastY = ev.y
                parent?.requestDisallowInterceptTouchEvent(canScrollVertically(1) || canScrollVertically(-1))
            }
            MotionEvent.ACTION_MOVE -> {
                val down = ev.y > lastY
                lastY = ev.y
                val canScroll = if (down) canScrollVertically(-1) else canScrollVertically(1)
                parent?.requestDisallowInterceptTouchEvent(canScroll)
            }
        }
        return super.dispatchTouchEvent(ev)
    }
}
