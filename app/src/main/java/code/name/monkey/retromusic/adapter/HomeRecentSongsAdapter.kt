package code.name.monkey.retromusic.adapter

import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.recyclerview.widget.RecyclerView
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.adapter.song.SongAdapter
import code.name.monkey.retromusic.model.Song

/**
 * "Recently added" on the home screen: the same row as the Songs page (menu, long-press
 * selection...), sized for the horizontal 3-row grid.
 */
class HomeRecentSongsAdapter(
    activity: AppCompatActivity
) : SongAdapter(activity, mutableListOf(), R.layout.item_list) {

    fun swapData(data: List<Song>) {
        if (data == dataSet) return
        swapDataSet(data)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val holder = super.onCreateViewHolder(parent, viewType)
        val view = holder.itemView
        val width = if (parent.width > 0) parent.width else parent.resources.displayMetrics.widthPixels
        view.layoutParams = RecyclerView.LayoutParams(
            (width * 0.67f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        // same row height as before (no vertical margin, or the 3 rows get clipped)
        (view as ConstraintLayout).minHeight =
            view.resources.getDimensionPixelSize(R.dimen.home_recent_row_height)
        // the cover starts on the same line as the section title
        view.findViewById<View>(R.id.imageTextContainer)?.let {
            (it.layoutParams as ViewGroup.MarginLayoutParams).marginStart = 0
        }
        // the text runs up to the menu button instead of stopping 16dp before it
        val endGap = (2 * view.resources.displayMetrics.density).toInt()
        for (text in listOf(holder.title, holder.text)) {
            text?.setPaddingRelative(text.paddingStart, text.paddingTop, endGap, text.paddingBottom)
        }
        holder.title?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        holder.text?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        return holder
    }
}
