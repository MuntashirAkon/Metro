package code.name.monkey.retromusic.util

import android.graphics.Bitmap
import android.graphics.Color

/**
 * The page colour taken from a picture, the way the album details page does it (moved here so the
 * artist details page uses exactly the same):
 * 1) the most common colour on the four edges of the picture (an edge is 12% wide).
 * 2) when that one is black or white (also the near ones) and its share of all the edges is under
 *    50%: only the bottom edge is used.
 * 3) when the most common colour of the bottom edge is black or white too, with a share under
 *    50%: the second most common colour.
 */
object EdgePageColor {

    fun extract(bitmap: Bitmap): Int {
        val source = if (bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return AlbumPaletteEngine.findMostFrequentColor(bitmap)
        } else bitmap
        val w = 64
        val h = (source.height * w / source.width.toFloat()).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(source, w, h, true)
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (small !== source) small.recycle()
        if (source !== bitmap) source.recycle()

        val edgeX = maxOf(2, (w * 0.12f).toInt())
        val edgeY = maxOf(2, (h * 0.12f).toInt())
        val allEdges = ColorRegion()
        val bottomEdge = ColorRegion()
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = pixels[y * w + x]
                if ((p ushr 24) < 200) continue // transparent pixels do not count
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (x < edgeX || x >= w - edgeX || y < edgeY || y >= h - edgeY) allEdges.add(r, g, b)
                if (y >= h - edgeY) bottomEdge.add(r, g, b)
            }
        }
        if (allEdges.total == 0) return AlbumPaletteEngine.findMostFrequentColor(bitmap)

        val topAll = allEdges.avg(allEdges.ranked()[0])
        val topIsBw = isNearBlack(topAll) || isNearWhite(topAll)
        if (!topIsBw || allEdges.shareOfClass(topAll) >= 0.5f) return topAll

        // The bottom edge only
        if (bottomEdge.total == 0) return topAll
        val rankedBottom = bottomEdge.ranked()
        val topBottom = bottomEdge.avg(rankedBottom[0])
        val bottomIsBw = isNearBlack(topBottom) || isNearWhite(topBottom)
        if (!bottomIsBw || bottomEdge.shareOfClass(topBottom) >= 0.5f) return topBottom

        // The second most common colour of the bottom edge (other shades of the same black / white skipped)
        for (key in rankedBottom) {
            val c = bottomEdge.avg(key)
            val sameClass = if (isNearBlack(topBottom)) isNearBlack(c) else isNearWhite(c)
            if (!sameClass) return c
        }
        return topBottom
    }

    // A region of the picture whose colours are counted (4 bits per channel) with its black and white share
    private class ColorRegion {
        val counts = HashMap<Int, Int>()
        val sums = HashMap<Int, LongArray>()
        var total = 0
        var black = 0
        var white = 0

        fun add(r: Int, g: Int, b: Int) {
            total++
            val c = Color.rgb(r, g, b)
            if (isNearBlack(c)) black++
            if (isNearWhite(c)) white++
            val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
            counts[key] = (counts[key] ?: 0) + 1
            val s = sums.getOrPut(key) { LongArray(3) }
            s[0] += r.toLong(); s[1] += g.toLong(); s[2] += b.toLong()
        }

        fun avg(key: Int): Int {
            val n = counts.getValue(key).toLong()
            val s = sums.getValue(key)
            return Color.rgb((s[0] / n).toInt(), (s[1] / n).toInt(), (s[2] / n).toInt())
        }

        fun ranked(): List<Int> = counts.entries.sortedByDescending { it.value }.map { it.key }

        // The share of black (or of white) in the region, by the kind of the colour given
        fun shareOfClass(c: Int): Float =
            if (total == 0) 0f else (if (isNearBlack(c)) black else white) / total.toFloat()
    }

    // "Black / white" is not only the pure ones: any very dark shade is near black, any very light one near white
    private fun lightnessOf(c: Int): Float = (maxOf(Color.red(c), Color.green(c), Color.blue(c)) +
        minOf(Color.red(c), Color.green(c), Color.blue(c))) / 510f

    private fun isNearBlack(c: Int): Boolean = lightnessOf(c) < 0.14f

    private fun isNearWhite(c: Int): Boolean = lightnessOf(c) > 0.86f
}
