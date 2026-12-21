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
package code.name.monkey.retromusic.fragments.player.blur

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.GestureDetector
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.widget.ActionMenuView
import code.name.monkey.retromusic.views.GlassHelper
import code.name.monkey.retromusic.views.GlassLayer
import code.name.monkey.retromusic.views.GlassPopupMenu
import androidx.appcompat.widget.Toolbar
import androidx.core.view.children
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import code.name.monkey.appthemehelper.util.ToolbarContentTintHelper
import code.name.monkey.retromusic.animatedcover.FullCoverController
import code.name.monkey.retromusic.NEW_BLUR_AMOUNT
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.adapter.song.PlayingQueueAdapter
import code.name.monkey.retromusic.databinding.FragmentBlurBinding
import code.name.monkey.retromusic.extensions.drawAboveSystemBars
import code.name.monkey.retromusic.extensions.whichFragment
import code.name.monkey.retromusic.fragments.base.AbsPlayerFragment
import code.name.monkey.retromusic.fragments.player.PlayerAlbumCoverFragment
import code.name.monkey.retromusic.glide.BlurTransformation
import code.name.monkey.retromusic.glide.RetroGlideExtension
import code.name.monkey.retromusic.glide.RetroGlideExtension.simpleSongCoverOptions
import code.name.monkey.retromusic.glide.crossfadeListener
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.karaoke.KaraokePanel
import code.name.monkey.retromusic.lyrics.download.LyricsRevision
import code.name.monkey.retromusic.lyrics.translate.LyricsTranslationController
import code.name.monkey.retromusic.lyrics.word.AppleLyricsView
import code.name.monkey.retromusic.lyrics.word.WordLyricsLoader
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.util.PreferenceUtil
import code.name.monkey.retromusic.util.PreferenceUtil.blurAmount
import code.name.monkey.retromusic.util.color.MediaNotificationProcessor
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestBuilder
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import com.h6ah4i.android.widget.advrecyclerview.animator.DraggableItemAnimator
import com.h6ah4i.android.widget.advrecyclerview.draggable.RecyclerViewDragDropManager
import com.h6ah4i.android.widget.advrecyclerview.swipeable.RecyclerViewSwipeManager
import com.h6ah4i.android.widget.advrecyclerview.touchguard.RecyclerViewTouchActionGuardManager
import com.h6ah4i.android.widget.advrecyclerview.utils.WrapperAdapterUtils
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max


class BlurPlayerFragment : AbsPlayerFragment(R.layout.fragment_blur),
    SharedPreferences.OnSharedPreferenceChangeListener {

    private companion object {
        // Queue rows are shifted left by this much so the small covers line up with the progress
        // bar's left edge (32dp). Row metrics below were measured from item_queue.
        const val ROW_SHIFT_DP = 9f

        // Center of the drag handle inside a row (before the shift) ...
        const val ROW_HANDLE_CENTER_DP = 21f

        // ... and where it should end up: distance of its center from the screen's right edge
        // (right edge of the handle lines up with the progress bar's right edge)
        const val ROW_HANDLE_RIGHT_DP = 40f

        // The handle takes the place of the row's three dots, which are hidden
        const val HIDE_ROW_MENU = true

        // Corner radius of the small cover
        const val COVER_CORNER_DP = 8f

        // Where the video cover ends (fraction of the height, see fragment_blur.xml); a Spotify
        // Canvas moves it to the bottom of the screen
        const val FULL_COVER_BOTTOM = 0.575f

        // Gap between the end of the list (where its fade reaches zero) and the small cover
        const val LIST_BOTTOM_GAP_DP = 6f
    }

    private var lastRequest: RequestBuilder<Drawable>? = null

    // Liquid background (rotating, saturated, blurred cover). The view only exists in layouts
    // that include it; where it is missing (e.g. landscape) the old blur background is used.
    private var liquidTarget: CustomTarget<Bitmap>? = null
    private var liquidSongId: Long = -1L

    // Its colours come from the video's first frame while a video is the cover, otherwise from
    // the cover art (FullCoverController says which, see onColorSource)
    private var coverArt: Bitmap? = null
    private var coverArtSongId = -1L
    private var coverColorsSongId = -1L // the song whose cover art should color the background
    private var videoColors = false

    // Square cover <-> full-screen Apple Music video. Only exists in the portrait layout.
    private var fullCover: FullCoverController? = null

    override fun isFullCoverActive() = fullCover?.isFull == true

    // Queue open: no artwork for the choreographer, so the cover never flies to the mini player
    override fun bigCoverImage(): View? = if (queueMode) null else super.bigCoverImage()

    override fun onSheetProgress(progress: Float, miniCard: View?) {
        fullCover?.applySheetProgress(progress, miniCard)
        if (progress < 1f) resetChrome(animate = false) // closed: the controls are back next time
        val open = progress >= 1f
        if (open != sheetOpen) {
            sheetOpen = open
            updateLiquidMotion()
        }
    }

    // The liquid background is redrawn by the CPU on every tick. It used to run the whole time a
    // song played, even with the player closed (hidden by alpha, but still "shown"), and while the
    // sheet was dragged: after a few minutes the phone was busy / hot and the drag stuttered.
    // Now it only moves while the player is fully open, on screen and playing.
    private var sheetOpen = false
    private var viewResumed = false

    private fun updateLiquidMotion() {
        _binding?.liquidBackground?.setPlaying(
            viewResumed && sheetOpen && MusicPlayerRemote.isPlaying
        )
    }

    override fun playerToolbar(): Toolbar {
        return binding.playerToolbar
    }

    private lateinit var playbackControlsFragment: BlurPlaybackControlsFragment

    private var lastColor: Int = 0

    // ~45% white for the bottom icon row (matches Apple Music)
    private val iconColor = Color.argb(115, 255, 255, 255)

    // Slow drifting motion of the blurred cover (rotate / slide / breathe). Different durations
    // per property so the pattern never visibly repeats. Runs only while music is playing.
    private var bgAnimators: List<ObjectAnimator> = emptyList()

    private var _binding: FragmentBlurBinding? = null
    private val binding get() = _binding!!


    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentBlurBinding.bind(view)
        // The translate button of the lyrics (portrait only, like the inline lyrics)
        val translateLyricsView = _binding?.lyricsView
        val translateButton = _binding?.translateButton
        if (translateLyricsView != null && translateButton != null) {
            translation = LyricsTranslationController(
                requireContext(), translateLyricsView, translateButton, viewLifecycleOwner.lifecycleScope
            )
            translation?.panelVisible = false
        }
        setUpKaraoke()
        setUpSubFragments()
        setUpPlayerToolbar()
        setUpCircleButtons()
        binding.playerToolbar.drawAboveSystemBars()
        setUpFullCover()
    }

    // The karaoke button of the lyrics (portrait only, like the translate button)
    private fun setUpKaraoke() {
        val b = _binding ?: return
        karaoke = KaraokePanel(
            b.karaokeButton ?: return,
            b.karaokeIcon ?: return,
            b.karaokePercent ?: return,
            b.karaokeLevels ?: return,
            b.karaokeVocals ?: return,
            b.karaokeMusic ?: return,
        )
    }

    private fun setUpFullCover() {
        val container = binding.fullCoverContainer ?: return
        val video = binding.fullCoverVideo ?: return
        // FullCoverController alone decides what is visible: square covers or the video
        fullCover = FullCoverController(
            fragment = this,
            container = container,
            videoView = video,
            covers = whichFragment(R.id.playerAlbumCoverFragment),
            onColorSource = ::onColorSource,
        )
        setUpCanvas()
    }

    private fun onColorSource(songId: Long, videoFrame: Bitmap?, isCanvas: Boolean) {
        videoColors = videoFrame != null
        videoIsCanvas = videoFrame != null && isCanvas
        coverColorsSongId = songId
        videoFrameColor = videoFrame?.let { bottomColorOf(it) }
        if (videoFrame != null) {
            _binding?.liquidBackground?.setArtwork(videoFrame)
        } else {
            showCoverColors()
        }
        updateSolidBackground()
    }

    // Video cover: the background is one flat colour taken from the bottom of the video (the
    // video fades into it). Everything else (square cover, queue, lyrics) keeps the liquid.
    private var videoFrameColor: Int? = null

    private fun updateSolidBackground() {
        // A Spotify Canvas has no colour of its own: the glass layer (updateCanvasGlass) takes
        // the place of the flat colour, so nothing but black is behind the video.
        val color = when {
            !videoColors || queueMode -> null
            videoIsCanvas -> Color.BLACK
            else -> videoFrameColor
        }
        _binding?.liquidBackground?.setSolidColor(color)
    }

    // ------------------------------------------------------------------ Spotify Canvas
    //
    // Apple's video fills the upper part of the screen. A Spotify Canvas fills the whole screen
    // (like Spotify, a little of it is cropped) with a square-cornered glass layer behind the
    // controls, flush with the sides and the bottom. A tap on the video slides the transport row
    // and the bottom icons away, fades the rest, and lets only the title, artist and the progress
    // bar sink to the bottom.

    private var videoIsCanvas = false
    private var canvasLayout = false // the container holds a Canvas (shown whole)
    private var canvasShown = false // the Canvas of the song is the cover right now
    private var canvasLevel = 0f // how visible it is
    private var canvasGlass: GlassLayer? = null

    private var chromeHidden = false
    private var chromeProgress = 0f // 0 = controls shown, 1 = hidden
    private var chromeShift = 0f // how far the upper group sinks (px)
    private var chromeAnimator: ValueAnimator? = null

    private fun px(dp: Float) = dp * resources.displayMetrics.density

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setUpCanvas() {
        val b = _binding ?: return
        val controller = fullCover ?: return
        controller.onCanvasLayout = { on ->
            canvasLayout = on
            _binding?.let { bb ->
                bb.fullCoverContainer?.fadeEnabled = !on
                bb.fullCoverBottomGuideline?.setGuidelinePercent(if (on) 1f else FULL_COVER_BOTTOM)
            }
            updateCanvasGlass()
        }
        controller.onCanvasShown = { on ->
            canvasShown = on
            if (!on) resetChrome(animate = false)
            updateCanvasGlass()
        }
        controller.onCanvasLevel = { level ->
            canvasLevel = level
            updateCanvasGlass()
        }
        // One tap on the video (not on a button) hides / shows the controls. The detector only
        // watches: the pager still gets its swipes, the buttons their clicks.
        val detector = GestureDetector(
            requireContext(),
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    if (canvasShown && !queueMode) setChromeHidden(!chromeHidden, animate = true)
                    return false
                }
            }
        )
        val watch = View.OnTouchListener { _, event ->
            detector.onTouchEvent(event)
            false
        }
        b.root.setOnTouchListener(watch)
        val covers: PlayerAlbumCoverFragment = whichFragment(R.id.playerAlbumCoverFragment)
        covers.view?.findViewById<View>(R.id.viewPager)?.setOnTouchListener(watch)
    }

    /** Glass over the controls while the Canvas is shown; the flat dark fade once they are hidden. */
    private fun updateCanvasGlass() {
        val b = _binding ?: return
        val host = b.canvasGlassHost ?: return
        val scrim = b.canvasScrim ?: return
        val level = if (canvasLayout && canvasShown && !queueMode) canvasLevel else 0f
        val glassAlpha = level * (1f - chromeProgress)
        val scrimAlpha = level * chromeProgress
        if (glassAlpha > 0f && canvasGlass == null) {
            val backdrop = b.fullCoverContainer ?: return
            canvasGlass = GlassHelper.syncRounded(
                host, backdrop, true, 0, raiseContent = false // square: it runs edge to edge
            )?.apply {
                pageColor = Color.BLACK // the video is dark behind it: light ink and rim
                baseColor = Color.BLACK
            }
        }
        host.alpha = glassAlpha
        host.visibility = if (glassAlpha > 0f) View.VISIBLE else View.GONE
        scrim.alpha = scrimAlpha
        scrim.visibility = if (scrimAlpha > 0f) View.VISIBLE else View.GONE
    }

    // Fade away when the controls are hidden (they do not move)
    private fun canvasFadeViews(): List<View> {
        val b = _binding ?: return emptyList()
        return playbackControlsFragment.canvasFadeViews() +
            listOfNotNull(b.favoriteCircleButton, b.moreCircleButton)
    }

    private fun setChromeHidden(hidden: Boolean, animate: Boolean) {
        val b = _binding ?: return
        if (chromeHidden == hidden && chromeAnimator == null) return
        chromeHidden = hidden
        chromeAnimator?.cancel()
        chromeAnimator = null
        if (hidden && chromeProgress == 0f) {
            // title, artist and bar sink until the bar sits just above the bottom edge (Spotify)
            val barCenter = playbackControlsFragment.progressCenterOnScreen()
            val loc = IntArray(2)
            b.playerToolbar.getLocationOnScreen(loc)
            val toolbarBottom = loc[1] + b.playerToolbar.height
            chromeShift = if (barCenter == null) px(200f)
            else (toolbarBottom - px(20f) - barCenter).coerceAtLeast(0f)
        }
        val target = if (hidden) 1f else 0f
        if (!animate) {
            applyChrome(target)
            return
        }
        chromeAnimator = ValueAnimator.ofFloat(chromeProgress, target).apply {
            duration = 320L
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { applyChrome(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (chromeAnimator === animation) chromeAnimator = null
                }
            })
            start()
        }
    }

    private fun resetChrome(animate: Boolean) {
        if (!chromeHidden && chromeProgress == 0f) return
        setChromeHidden(false, animate)
    }

    private fun applyChrome(p: Float) {
        val b = _binding ?: return
        chromeProgress = p
        playbackControlsFragment.canvasUpperViews().forEach { it.translationY = chromeShift * p }
        val gone = p >= 1f
        canvasFadeViews().forEach {
            it.alpha = 1f - p
            it.visibility = if (gone) View.INVISIBLE else View.VISIBLE
        }
        val lowerShift = px(72f) * p
        playbackControlsFragment.canvasLowerViews().forEach {
            it.alpha = 1f - p
            it.translationY = lowerShift
            it.visibility = if (gone) View.INVISIBLE else View.VISIBLE
        }
        // The icon row only slides (its alpha belongs to the sheet animation)
        b.playerToolbar.translationY = (b.playerToolbar.height + px(56f)) * p
        b.playerToolbar.visibility = if (gone) View.INVISIBLE else View.VISIBLE
        updateCanvasGlass()
    }

    /**
     * Average colour of the bottom strip of what the video shows. The video is centre-cropped
     * into the cover container (full width, 57.5% of the screen height), so only that part of the
     * frame counts. Slightly darkened so the white controls stay readable.
     */
    private fun bottomColorOf(frame: Bitmap): Int? {
        val bg = _binding?.liquidBackground ?: return null
        val w = bg.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val h = bg.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val fw = frame.width
        val fh = frame.height
        if (fw <= 0 || fh <= 0) return null
        val containerH = h * 0.575f
        val scale = max(w.toFloat() / fw, containerH / fh)
        val visibleH = (containerH / scale).coerceAtMost(fh.toFloat())
        val visibleTop = (fh - visibleH) / 2f
        val y0 = (visibleTop + visibleH * 0.90f).toInt().coerceIn(0, fh - 1)
        val y1 = (visibleTop + visibleH).toInt().coerceIn(y0 + 1, fh)
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0
        val stepX = max(1, fw / 40)
        val stepY = max(1, (y1 - y0) / 6)
        var y = y0
        while (y < y1) {
            var x = 0
            while (x < fw) {
                val px = frame.getPixel(x, y)
                r += Color.red(px)
                g += Color.green(px)
                b += Color.blue(px)
                n++
                x += stepX
            }
            y += stepY
        }
        if (n == 0) return null
        val k = 0.87f
        return Color.rgb((r / n * k).toInt(), (g / n * k).toInt(), (b / n * k).toInt())
    }

    private fun showCoverColors() {
        // Without a video controller (landscape) the cover art always colors the background
        if (fullCover != null && (videoColors || coverColorsSongId != coverArtSongId)) return
        _binding?.liquidBackground?.setArtwork(coverArt)
    }

    private fun setUpSubFragments() {
        playbackControlsFragment = whichFragment(R.id.playbackControlsFragment)
        val playerAlbumCoverFragment: PlayerAlbumCoverFragment =
            whichFragment(R.id.playerAlbumCoverFragment)
        playerAlbumCoverFragment.setCallbacks(this)
    }

    private fun setUpPlayerToolbar() {
        binding.playerToolbar.apply {
            inflateMenu(R.menu.menu_player_blur)
            // (no back arrow in portrait; kept for the landscape layout which still has one)
            setNavigationOnClickListener { requireActivity().onBackPressedDispatcher.onBackPressed() }
            ToolbarContentTintHelper.colorizeToolbar(this, iconColor, activity)
        }.setOnMenuItemClickListener(this)
        spaceToolbarIcons()
    }

    // Favorite + "more" circles next to the title. "More" opens the overflow items in a popup.
    private fun setUpCircleButtons() {
        binding.favoriteCircleButton?.setOnClickListener {
            toggleFavorite(MusicPlayerRemote.currentSong)
        }
        binding.moreCircleButton?.setOnClickListener { anchor ->
            GlassPopupMenu(requireContext(), anchor).apply {
                menuInflater.inflate(R.menu.menu_player_blur_overflow, menu)
                setOnMenuItemClickListener { onMenuItemClick(it) }
                show()
            }
        }
    }

    override fun onFavoriteStateUpdated(isFavorite: Boolean) {
        _binding?.favoriteCircleButton?.setImageResource(
            if (isFavorite) R.drawable.ic_favorite else R.drawable.ic_favorite_border
        )
    }

    // Spreads the bottom icons so their centers are exactly 103dp apart (Apple Music spacing),
    // centered on the screen, with no press ripple.
    private fun spaceToolbarIcons() {
        val toolbar = binding.playerToolbar
        toolbar.clipChildren = false
        toolbar.post {
            // the fragment can be detached / its view destroyed before this runs
            if (!isAdded || _binding == null) return@post
            val menuView = toolbar.children.firstOrNull { it is ActionMenuView } as? ActionMenuView
                ?: return@post
            menuView.clipChildren = false
            // Full-width menu view so the spread-out icons stay inside its bounds (touch area)
            menuView.layoutParams = menuView.layoutParams.apply { width = ViewGroup.LayoutParams.MATCH_PARENT }
            val stepPx = 103f * resources.displayMetrics.density
            val apply = {
                val items = menuView.children.filter { it.visibility == View.VISIBLE }.toList()
                if (items.size > 1) {
                    val centers = items.map { it.left + it.width / 2f }
                    val mid = menuView.width / 2f
                    items.forEachIndexed { i, v ->
                        v.background = null // no white press halo
                        v.translationX = mid + (i - (items.size - 1) / 2f) * stepPx - centers[i]
                    }
                }
            }
            menuView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> apply() }
            apply()
        }
    }

    // ---------------------------------------------------------------------------------------
    // Inline queue (instead of opening the queue page): the cover shrinks next to the title, the
    // title block + controls slide down and get closer, and the queue list appears above them.
    // ---------------------------------------------------------------------------------------
    private var queueMode = false
    private var queueSettled = false
    private var queueAdapter: PlayingQueueAdapter? = null
    private var queueWrappedAdapter: RecyclerView.Adapter<*>? = null
    private var queueDragDropManager: RecyclerViewDragDropManager? = null
    private var queueSwipeManager: RecyclerViewSwipeManager? = null
    private var queueTouchGuardManager: RecyclerViewTouchActionGuardManager? = null

    // scale, translationX, translationY of the cover, the downward shift of the controls, then the
    // cover image rect inside the cover view (x, y, width, height) used for the rounded clip
    private var queueGeometry: FloatArray? = null

    // What fills the space above the title block while the panel is open. The panel itself
    // (small cover, controls moved down, pinning) is the one `queueMode` describes.
    private enum class Panel { QUEUE, LYRICS, EFFECTS }

    private var panel = Panel.QUEUE

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.now_playing -> {
                // Landscape layout has no inline queue: keep the old behaviour there
                if (_binding?.queueRecyclerView == null) return super.onMenuItemClick(item)
                when {
                    !queueMode -> setQueueMode(true, which = Panel.QUEUE)
                    panel == Panel.QUEUE -> setQueueMode(false)
                    else -> switchPanel(Panel.QUEUE)
                }
                return true
            }
            R.id.action_toggle_lyrics -> {
                // Lyrics take the queue's place; layouts without the inline panel keep the old behaviour
                if (_binding?.queueRecyclerView == null || _binding?.lyricsView == null) {
                    return super.onMenuItemClick(item)
                }
                when {
                    !queueMode -> setQueueMode(true, which = Panel.LYRICS)
                    panel == Panel.LYRICS -> setQueueMode(false)
                    else -> switchPanel(Panel.LYRICS)
                }
                return true
            }
            R.id.action_equalizer -> {
                // The effects panel takes the queue's place, like the lyrics; layouts without the
                // inline panel (landscape) keep opening the system equalizer
                if (_binding?.queueRecyclerView == null || _binding?.effectsPanel == null) {
                    return super.onMenuItemClick(item)
                }
                when {
                    !queueMode -> setQueueMode(true, which = Panel.EFFECTS)
                    panel == Panel.EFFECTS -> setQueueMode(false)
                    else -> switchPanel(Panel.EFFECTS)
                }
                return true
            }
            R.id.action_system_equalizer -> {
                code.name.monkey.retromusic.util.NavigationUtil.openEqualizer(requireActivity())
                return true
            }
        }
        return super.onMenuItemClick(item)
    }

    private fun setPanelChecked(which: Panel?) {
        val menu = _binding?.playerToolbar?.menu
        menu?.findItem(R.id.action_toggle_lyrics)?.isChecked = which == Panel.LYRICS
        menu?.findItem(R.id.action_equalizer)?.isChecked = which == Panel.EFFECTS
        markToolbarButton(R.id.action_toggle_lyrics, which == Panel.LYRICS)
        markToolbarButton(R.id.action_equalizer, which == Panel.EFFECTS)
        markToolbarButton(R.id.now_playing, which == Panel.QUEUE)
    }

    /** A picture the toolbar tinting leaves alone (it would paint plate and icon one colour). */
    private class FixedIcon(res: android.content.res.Resources, bitmap: android.graphics.Bitmap) :
        android.graphics.drawable.BitmapDrawable(res, bitmap) {
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
        override fun setTintList(tint: android.content.res.ColorStateList?) {}
        override fun setTint(tintColor: Int) {}
    }

    private val toolbarIcons = HashMap<Int, android.graphics.drawable.Drawable?>()

    /** The open panel's button: a translucent rounded square behind a fully white icon. */
    private fun markToolbarButton(id: Int, on: Boolean) {
        val item = _binding?.playerToolbar?.menu?.findItem(id) ?: return
        // The tinting helper may swap the icons for fresh ones: the newest plain icon is the original
        val current = item.icon
        if (current != null && current !is FixedIcon) toolbarIcons[id] = current
        val original = toolbarIcons[id]
        item.icon = if (on && original != null) plateIcon(original) else original
    }

    private fun plateIcon(icon: android.graphics.drawable.Drawable): android.graphics.drawable.Drawable {
        val d = resources.displayMetrics.density
        // The toolbar scales an icon down to 32dp, which would also shrink the glyph; so the
        // picture is exactly that size and the glyph keeps its own
        val plate = (32 * d).toInt()
        val glyphW = icon.intrinsicWidth.takeIf { it > 0 } ?: (24 * d).toInt()
        val glyphH = icon.intrinsicHeight.takeIf { it > 0 } ?: (24 * d).toInt()
        val glyph = android.graphics.Bitmap.createBitmap(
            glyphW, glyphH, android.graphics.Bitmap.Config.ARGB_8888
        )
        icon.constantState?.newDrawable()?.mutate()?.apply {
            setBounds(0, 0, glyphW, glyphH)
            clearColorFilter()
            draw(android.graphics.Canvas(glyph))
        }
        val out = android.graphics.Bitmap.createBitmap(
            plate, plate, android.graphics.Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(out)
        val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(40, 255, 255, 255)
        }
        val radius = 9 * d
        canvas.drawRoundRect(0f, 0f, plate.toFloat(), plate.toFloat(), radius, radius, fill)
        val white = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            // Pure white, and the soft edges of thin lines are made solid too
            colorFilter = android.graphics.ColorMatrixColorFilter(
                android.graphics.ColorMatrix(
                    floatArrayOf(
                        0f, 0f, 0f, 0f, 255f,
                        0f, 0f, 0f, 0f, 255f,
                        0f, 0f, 0f, 0f, 255f,
                        0f, 0f, 0f, 1.8f, 0f
                    )
                )
            )
        }
        // A little smaller than the plain icon, so it sits comfortably on the plate
        val k = 0.88f
        canvas.save()
        canvas.scale(k, k, plate / 2f, plate / 2f)
        canvas.drawBitmap(glyph, (plate - glyphW) / 2f, (plate - glyphH) / 2f, white)
        canvas.restore()
        return FixedIcon(resources, out)
    }

    // Queue <-> lyrics while the panel stays open: only the content cross-fades
    private fun switchPanel(which: Panel) {
        if (!queueMode || panel == which || _binding == null) return
        setPanelChecked(which)
        showPanelContent(which, true)
    }

    private fun showPanelContent(which: Panel, animate: Boolean) {
        val list = _binding?.queueRecyclerView ?: return
        val lyrics = _binding?.lyricsView ?: return
        val effects = _binding?.effectsPanel ?: return
        val d = resources.displayMetrics.density
        val duration = if (animate) 350L else 0L
        panel = which
        translation?.panelVisible = which == Panel.LYRICS
        karaoke?.panelVisible = which == Panel.LYRICS
        val shown: View = when (which) {
            Panel.QUEUE -> list
            Panel.LYRICS -> lyrics
            Panel.EFFECTS -> effects
        }
        val hidden = listOf<View>(list, lyrics, effects).filter { it !== shown }

        shown.animate().cancel()
        hidden.forEach { it.animate().cancel() }
        shown.visibility = View.VISIBLE
        when (which) {
            Panel.QUEUE -> {
                ensureQueueList(list)
                // Rows are shifted left so the small covers line up with the progress bar's left edge
                list.translationX = -ROW_SHIFT_DP * d
                (list.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(MusicPlayerRemote.position + 1, 0)
            }
            Panel.LYRICS -> {
                prepareLyricsView(lyrics)
                loadLyrics()
            }
            Panel.EFFECTS -> effects.refresh()
        }
        shown.animate().setStartDelay(duration / 4).alpha(1f).setDuration(duration).start()
        hidden.forEach { view ->
            view.animate().setStartDelay(0).alpha(0f).setDuration(duration * 2 / 3)
                .withEndAction { if (!queueMode || panel == which) view.visibility = View.GONE }
                .start()
        }
    }

    private fun hidePanelContent(duration: Long) {
        translation?.panelVisible = false
        karaoke?.panelVisible = false
        listOfNotNull<View>(
            _binding?.queueRecyclerView, _binding?.lyricsView, _binding?.effectsPanel
        ).forEach { v ->
            v.animate().cancel()
            v.animate().setStartDelay(0).alpha(0f).setDuration(duration * 2 / 3)
                .withEndAction { if (!queueMode) v.visibility = View.GONE }
                .start()
        }
    }

    // ---- Lyrics ---------------------------------------------------------------------------
    private var lyricsConfigured = false
    private var translation: LyricsTranslationController? = null
    private var karaoke: KaraokePanel? = null
    private var lyricsLoadJob: Job? = null
    private var lyricsLoadedSongId = -1L // song whose lyrics are on the view
    private var lyricsRevisionSeen = LyricsRevision.value
    private var lyricsLoadingSongId = -1L // song whose lyrics are being read

    private fun prepareLyricsView(v: AppleLyricsView) {
        if (lyricsConfigured) return
        lyricsConfigured = true
        v.apply {
            textColor = Color.WHITE
            textSizeSp = 30f // dp; the sung line is drawn at 31dp
            horizontalPaddingDp = 32f // same left edge as the progress bar and the small cover
            anchorFraction = 0.27f // lower than before, closer to Apple Music
            positionProvider = { MusicPlayerRemote.songProgressMillis.toLong() }
            isPlayingProvider = { MusicPlayerRemote.isPlaying }
            onSeek = { MusicPlayerRemote.seekTo(it.toInt()) }
        }
    }

    /**
     * Loads the current song's lyrics in the background as soon as the song starts, and keeps
     * them (parsed, laid out) until the song changes. Opening the lyrics panel only shows what
     * is already there, so nothing is read or built while the cover is shrinking.
     */
    private fun loadLyrics() {
        val v = _binding?.lyricsView ?: return
        val song = MusicPlayerRemote.currentSong
        if (song.id == lyricsLoadedSongId || song.id == lyricsLoadingSongId) return
        lyricsLoadJob?.cancel()
        prepareLyricsView(v)
        // The previous song's lines must not stay on screen while the new file is read
        v.emptyLabel = ""
        v.setLyrics(null)
        translation?.clear()
        lyricsLoadingSongId = song.id
        lyricsLoadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val synced = WordLyricsLoader.load(song)
                _binding?.lyricsView?.let {
                    val controller = translation
                    if (synced != null && controller != null) controller.onLyrics(song, synced)
                    else it.setLyrics(synced)
                    it.emptyLabel = if (synced == null) getString(R.string.no_lyrics_found) else ""
                    it.prebuild() // lay the lines out now, not during the panel's animation
                }
                lyricsLoadedSongId = song.id
            } finally {
                if (lyricsLoadingSongId == song.id) lyricsLoadingSongId = -1L
            }
        }
    }

    private fun setQueueMode(show: Boolean, animate: Boolean = true, which: Panel = Panel.QUEUE) {
        if (queueMode == show || _binding == null) return
        val list = binding.queueRecyclerView ?: return
        val target = binding.queueCoverTarget ?: return
        val guide = binding.queueListBottomGuideline ?: return
        val rootView = requireView()
        val coverView = rootView.findViewById<View>(R.id.playerAlbumCoverFragment) ?: return
        val controlsView = rootView.findViewById<View>(R.id.playbackControlsFragment) ?: return
        val cover: PlayerAlbumCoverFragment = whichFragment(R.id.playerAlbumCoverFragment)
        val d = resources.displayMetrics.density
        val duration = if (animate) 350L else 0L
        val interpolator = DecelerateInterpolator(1.6f)
        val movers = listOfNotNull<View>(
            controlsView, binding.favoriteCircleButton, binding.moreCircleButton, target
        )

        if (show) {
            // The queue needs at least one song
            if (MusicPlayerRemote.playingQueue.isEmpty()) return
            resetChrome(animate = false)
            queueMode = true
            updateSolidBackground()
            queueSettled = false
            if (PreferenceUtil.showLyrics) {
                PreferenceUtil.showLyrics = false
                binding.playerToolbar.menu.findItem(R.id.action_toggle_lyrics)?.isChecked = false
            }
            setPanelChecked(which)

            // Geometry is measured while the cover is untouched; reused if we re-enter mid-animation
            var geo = queueGeometry
            if (geo == null || (coverView.scaleX == 1f && coverView.translationX == 0f)) {
                val playBtn = controlsView.findViewById<View>(R.id.playPauseButton)
                val dy = if (playBtn != null) {
                    // free space under the transport row once it has moved 20dp up (see
                    // BlurPlaybackControlsFragment.setQueueMode), keeping a 12dp gap above the toolbar
                    val slack = controlsView.height - (playBtn.bottom - 20 * d)
                    (slack - 12 * d).coerceIn(0f, 48 * d)
                } else {
                    32 * d
                }
                var scale = 0.18f
                var tx = 0f
                var ty = 0f
                var ix = 0f
                var iy = 0f
                var iw = coverView.width.toFloat()
                var ih = coverView.height.toFloat()
                val img = cover.currentCoverImage()
                if (img != null && img.width > 0 && target.width > 0) {
                    val a = IntArray(2)
                    val c = IntArray(2)
                    img.getLocationInWindow(a)
                    coverView.getLocationInWindow(c)
                    ix = (a[0] - c[0]).toFloat()
                    iy = (a[1] - c[1]).toFloat()
                    iw = img.width.toFloat()
                    ih = img.height.toFloat()
                    scale = target.width.toFloat() / img.width
                    tx = target.left - coverView.left - ix * scale
                    ty = target.top + dy - coverView.top - iy * scale
                }
                geo = floatArrayOf(scale, tx, ty, dy, ix, iy, iw, ih)
                queueGeometry = geo
            }
            val g = geo ?: return
            val scale = g[0]
            val tx = g[1]
            val ty = g[2]
            val dy = g[3]

            // The small cover is drawn by the (scaled) cover pager. A video shrinks into the same
            // spot first (the same way it shrinks into the mini player), then the cover takes over
            fullCover?.setQueueOpen(
                true, animate,
                if (target.width > 0) android.graphics.Rect(
                    target.left, (target.top + dy).toInt(),
                    target.left + target.width, (target.top + dy).toInt() + target.width
                ) else null
            )

            // The list ends right above the small cover; the fade reaches zero exactly at that edge
            guide.setGuidelineBegin((target.top + dy - LIST_BOTTOM_GAP_DP * d).toInt())

            coverView.pivotX = 0f
            coverView.pivotY = 0f
            coverView.animate().setStartDelay(0).scaleX(scale).scaleY(scale)
                .translationX(tx).translationY(ty)
                .setDuration(duration).setInterpolator(interpolator).start()
            movers.forEach {
                it.animate().setStartDelay(0).translationY(dy)
                    .setDuration(duration).setInterpolator(interpolator).start()
            }
            playbackControlsFragment.setQueueMode(true, animate)

            // Rounded corners on the small cover: clip the cover image area with a rounded rect.
            // The radius is given in the cover's own (unscaled) coordinates.
            coverClipRect.set(
                g[4].toInt(), g[5].toInt(), (g[4] + g[6]).toInt(), (g[5] + g[7]).toInt()
            )
            startCoverClip(coverView, COVER_CORNER_DP * d / scale, duration, interpolator, false)

            // Swallow touches on the small cover so it cannot be swiped by accident
            target.visibility = View.VISIBLE
            target.isClickable = true

            // Queue list or lyrics, in the same place
            showPanelContent(which, animate)

            // After the opening animation, keep the queue layout pinned against anything that
            // moves these views (sheet drag, etc.)
            rootView.removeCallbacks(queueSettleRunnable)
            rootView.postDelayed(queueSettleRunnable, duration + 60)
            startPinning()
        } else {
            queueMode = false
            updateSolidBackground()
            queueSettled = false
            rootView.removeCallbacks(queueSettleRunnable)
            stopPinning()
            // The cover flies back; if the current song has a video the cover fades out first
            coverView.animate().setStartDelay(0).scaleX(1f).scaleY(1f)
                .translationX(0f).translationY(0f)
                .setDuration(duration).setInterpolator(interpolator).start()
            movers.forEach {
                it.animate().setStartDelay(0).translationY(0f)
                    .setDuration(duration).setInterpolator(interpolator).start()
            }
            playbackControlsFragment.setQueueMode(false, animate)
            startCoverClip(coverView, 0f, duration, interpolator, true)

            target.visibility = View.INVISIBLE
            target.isClickable = false

            hidePanelContent(duration)
            setPanelChecked(null)

            fullCover?.setQueueOpen(false, animate)
        }
    }

    // ---- Queue layout pinning -------------------------------------------------------------
    // While the queue is open, the sheet drag (or anything else) must not reset the transforms
    // of the cover / controls / circle buttons. Re-applied right before every frame is drawn.
    private val queueSettleRunnable = Runnable { if (queueMode) queueSettled = true }

    private val pinListener = ViewTreeObserver.OnPreDrawListener {
        if (queueMode) {
            enforceQueueRows()
            if (queueSettled) pinQueueLayout()
        }
        true
    }

    // Row views are re-bound / recycled all the time, so the row tweaks (menu hidden, handle on
    // the right) are re-asserted before every frame instead of only when a row is attached.
    private val queueIdNames = HashMap<Int, String>()

    private fun queueViewName(v: View): String {
        if (v.id == View.NO_ID) return ""
        return queueIdNames.getOrPut(v.id) {
            try {
                resources.getResourceEntryName(v.id)
            } catch (e: Exception) {
                ""
            }
        }
    }

    private fun enforceQueueRows() {
        val list = _binding?.queueRecyclerView ?: return
        val shift = handleShiftPx()
        fun walk(v: View) {
            val name = queueViewName(v)
            if (HIDE_ROW_MENU && name.contains("menu", ignoreCase = true)) {
                if (v.visibility != View.INVISIBLE) v.visibility = View.INVISIBLE
                if (v.isClickable) v.isClickable = false
                return
            }
            if (name.startsWith("drag") && abs(v.translationX - shift) > 0.5f) {
                v.translationX = shift
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        for (i in 0 until list.childCount) walk(list.getChildAt(i))
    }

    private fun startPinning() {
        stopPinning()
        val vto = view?.viewTreeObserver ?: return
        if (vto.isAlive) vto.addOnPreDrawListener(pinListener)
    }

    private fun stopPinning() {
        val vto = view?.viewTreeObserver ?: return
        if (vto.isAlive) vto.removeOnPreDrawListener(pinListener)
    }

    private fun differs(a: Float, b: Float, eps: Float) = abs(a - b) > eps

    private fun pinQueueLayout() {
        val g = queueGeometry ?: return
        val root = view ?: return
        root.findViewById<View>(R.id.playerAlbumCoverFragment)?.let { c ->
            if (c.pivotX != 0f) c.pivotX = 0f
            if (c.pivotY != 0f) c.pivotY = 0f
            if (differs(c.scaleX, g[0], 0.001f)) c.scaleX = g[0]
            if (differs(c.scaleY, g[0], 0.001f)) c.scaleY = g[0]
            if (differs(c.translationX, g[1], 0.5f)) c.translationX = g[1]
            if (differs(c.translationY, g[2], 0.5f)) c.translationY = g[2]
        }
        val b = _binding ?: return
        listOfNotNull<View>(
            root.findViewById(R.id.playbackControlsFragment),
            b.favoriteCircleButton, b.moreCircleButton, b.queueCoverTarget
        ).forEach {
            if (differs(it.translationY, g[3], 0.5f)) it.translationY = g[3]
        }
    }

    // ---- Rounded corners of the small cover --------------------------------------------------
    private val coverClipRect = Rect()
    private var coverClipRadiusLocal = 0f
    private var coverClipAnimator: ValueAnimator? = null

    private val coverClipProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(coverClipRect, coverClipRadiusLocal)
        }
    }

    private fun startCoverClip(
        coverView: View,
        toRadius: Float,
        duration: Long,
        interpolator: TimeInterpolator,
        disableAtEnd: Boolean
    ) {
        coverClipAnimator?.cancel()
        coverClipAnimator = null
        coverView.outlineProvider = coverClipProvider
        coverView.clipToOutline = true
        if (duration <= 0L) {
            coverClipRadiusLocal = toRadius
            coverView.invalidateOutline()
            if (disableAtEnd) disableCoverClip(coverView)
            return
        }
        coverClipAnimator = ValueAnimator.ofFloat(coverClipRadiusLocal, toRadius).apply {
            this.duration = duration
            this.interpolator = interpolator
            addUpdateListener {
                coverClipRadiusLocal = it.animatedValue as Float
                coverView.invalidateOutline()
            }
            if (disableAtEnd) {
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (!cancelled) disableCoverClip(coverView)
                    }
                })
            }
            start()
        }
    }

    private fun disableCoverClip(coverView: View) {
        coverClipRadiusLocal = 0f
        coverView.clipToOutline = false
        coverView.outlineProvider = ViewOutlineProvider.BACKGROUND
    }

    private fun ensureQueueList(list: RecyclerView) {
        val existing = queueAdapter
        if (existing != null) {
            existing.swapDataSet(MusicPlayerRemote.playingQueue, MusicPlayerRemote.position)
            return
        }
        val guard = RecyclerViewTouchActionGuardManager()
        val dragDrop = RecyclerViewDragDropManager()
        val swipe = RecyclerViewSwipeManager()
        val songAdapter = PlayingQueueAdapter(
            requireActivity(),
            MusicPlayerRemote.playingQueue.toMutableList(),
            MusicPlayerRemote.position,
            R.layout.item_queue
        )
        var wrapped: RecyclerView.Adapter<*>? = dragDrop.createWrappedAdapter(songAdapter)
        wrapped = wrapped?.let { swipe.createWrappedAdapter(it) }

        queueAdapter = songAdapter
        queueWrappedAdapter = wrapped
        queueTouchGuardManager = guard
        queueDragDropManager = dragDrop
        queueSwipeManager = swipe

        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = wrapped
        list.itemAnimator = DraggableItemAnimator()
        guard.attachRecyclerView(list)
        dragDrop.attachRecyclerView(list)
        swipe.attachRecyclerView(list)
        // The queue row layout follows the app theme; the player is always white-on-cover
        list.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                view.background = null
                styleQueueRow(view)
            }

            override fun onChildViewDetachedFromWindow(view: View) {}
        })
    }

    private fun styleQueueRow(v: View) {
        val name = if (v.id != View.NO_ID) {
            try {
                resources.getResourceEntryName(v.id)
            } catch (e: Exception) {
                ""
            }
        } else ""
        val soft = Color.argb(153, 255, 255, 255)
        if (name.contains("dummy", ignoreCase = true)) v.background = null
        when {
            v is TextView -> v.setTextColor(if (name == "title") Color.WHITE else soft)
            v is ImageView && (name == "menu" || name.startsWith("drag")) ->
                v.imageTintList = ColorStateList.valueOf(soft)
        }
        // Drag handle moves to the right, where the three dots were; the dots are hidden
        if (v is ImageView && name.startsWith("drag")) v.translationX = handleShiftPx()
        if (HIDE_ROW_MENU && name.contains("menu", ignoreCase = true)) v.visibility = View.INVISIBLE
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) styleQueueRow(v.getChildAt(i))
        }
    }

    private fun handleShiftPx(): Float {
        val d = resources.displayMetrics.density
        val w = _binding?.queueRecyclerView?.width?.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels
        // handle center (list coords) = screen x + ROW_SHIFT; screen x = width - ROW_HANDLE_RIGHT
        return w - (ROW_HANDLE_RIGHT_DP - ROW_SHIFT_DP) * d - ROW_HANDLE_CENTER_DP * d
    }

    private fun releaseQueueList() {
        stopPinning()
        coverClipAnimator?.cancel()
        coverClipAnimator = null
        queueDragDropManager?.cancelDrag()
        queueDragDropManager?.release()
        queueDragDropManager = null
        queueSwipeManager?.release()
        queueSwipeManager = null
        queueTouchGuardManager = null
        queueWrappedAdapter?.let { WrapperAdapterUtils.releaseAll(it) }
        queueWrappedAdapter = null
        queueAdapter = null
        queueGeometry = null
        queueMode = false
    }

    override fun onQueueChanged() {
        super.onQueueChanged()
        if (queueMode && MusicPlayerRemote.playingQueue.isEmpty()) {
            setQueueMode(false)
            return
        }
        queueAdapter?.swapDataSet(MusicPlayerRemote.playingQueue, MusicPlayerRemote.position)
    }

    override fun onFavoriteToggled() {
        toggleFavorite(MusicPlayerRemote.currentSong)
    }

    // The user swiped to another cover: start its video (or drop the current one) now, instead of
    // waiting for the service's song-changed callback, so the square cover is not left on screen
    override fun onPageChosen(position: Int) {
        MusicPlayerRemote.playingQueue.getOrNull(position)?.let { fullCover?.onSongChanged(it) }
    }

    override fun onColorChanged(color: MediaNotificationProcessor) {
        playbackControlsFragment.setColor(color)
        lastColor = color.backgroundColor
        libraryViewModel.updateColor(color.backgroundColor)
        ToolbarContentTintHelper.colorizeToolbar(binding.playerToolbar, iconColor, activity)
        refreshPanelMarks()
    }

    /** Puts the plate back on the open panel's button (tinting and re-creation reset the icons). */
    private fun refreshPanelMarks() {
        if (_binding == null) return
        setPanelChecked(if (queueMode) panel else null)
    }

    override fun toggleFavorite(song: Song) {
        super.toggleFavorite(song)
        if (song.id == MusicPlayerRemote.currentSong.id) {
            updateIsFavorite()
        }
    }

    override fun onShow() {
    }

    override fun onHide() {
    }

    override fun toolbarIconColor(): Int {
        return iconColor
    }

    // Closed-caption icon for the lyrics button, as in the design
    override fun lyricsIconRes(isShowing: Boolean): Int = R.drawable.ic_lyrics_blur

    override val paletteColor: Int
        get() = lastColor

    private fun updateLiquid() {
        val song = MusicPlayerRemote.currentSong
        if (song.id == liquidSongId) return
        forgetCoverArt() // the old bitmap goes back to Glide's pool
        liquidTarget?.let { Glide.with(this).clear(it) }
        val target = object : CustomTarget<Bitmap>(256, 256) {
            override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
                liquidSongId = song.id
                coverArt = resource
                coverArtSongId = song.id
                showCoverColors()
            }

            override fun onLoadFailed(errorDrawable: Drawable?) {
                liquidSongId = -1L
                coverArt = null
                coverArtSongId = song.id
                showCoverColors()
            }

            override fun onLoadCleared(placeholder: Drawable?) {
                forgetCoverArt()
            }
        }
        liquidTarget = target
        Glide.with(this)
            .asBitmap()
            .load(RetroGlideExtension.getSongModel(song))
            .into(target)
    }

    private fun forgetCoverArt() {
        coverArt = null
        coverArtSongId = -1L
    }

    private fun updateBlur() {
        if (binding.liquidBackground != null) {
            updateLiquid()
            return
        }
        // https://github.com/bumptech/glide/issues/527#issuecomment-148840717
        Glide.with(this)
            .load(RetroGlideExtension.getSongModel(MusicPlayerRemote.currentSong))
            .simpleSongCoverOptions(MusicPlayerRemote.currentSong)
            .override(64, 64)
            .transform(
                BlurTransformation.Builder(requireContext()).blurRadius(25f)
                    .build()
            ).thumbnail(lastRequest)
            .error(Glide.with(this).load(ColorDrawable(Color.DKGRAY)).fitCenter())
            .also {
                lastRequest = it.clone()
                it.crossfadeListener()
                    .into(binding.colorBackground)
            }
    }

    override fun onServiceConnected() {
        updateIsFavorite()
        // first the video: it decides what colors the background
        fullCover?.onSongChanged(MusicPlayerRemote.currentSong)
        updateBlur()
        loadLyrics()
    }

    override fun onPlayingMetaChanged() {
        updateIsFavorite()
        fullCover?.onSongChanged(MusicPlayerRemote.currentSong)
        updateBlur()
        queueAdapter?.setCurrent(MusicPlayerRemote.position)
        if (queueMode && panel == Panel.QUEUE) {
            (_binding?.queueRecyclerView?.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(MusicPlayerRemote.position + 1, 0)
        }
        loadLyrics() // preload: ready before the lyrics button is pressed
        karaoke?.onSongChanged()
    }

    private fun startBackgroundMotion() {
        stopBackgroundMotion()
        if (binding.liquidBackground != null) return // Liquid view animates itself
        val bg = binding.colorBackground
        bg.post {
            if (_binding == null || bg.width == 0 || bg.height == 0) return@post
            val w = bg.width.toFloat()
            val h = bg.height.toFloat()
            val minScale = 1.35f // just enough to hide edges while moving, so the cover keeps all its colors

            fun motion(prop: String, from: Float, to: Float, ms: Long) =
                ObjectAnimator.ofFloat(bg, prop, from, to).apply {
                    duration = ms
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.REVERSE
                    interpolator = AccelerateDecelerateInterpolator()
                }

            bg.scaleX = minScale
            bg.scaleY = minScale
            bgAnimators = listOf(
                motion("rotation", -5f, 5f, 17_000),
                motion("translationX", -w * 0.04f, w * 0.04f, 23_000),
                motion("translationY", -h * 0.025f, h * 0.025f, 29_000),
                motion("scaleX", minScale, minScale + 0.15f, 19_000),
                motion("scaleY", minScale, minScale + 0.15f, 19_000)
            )
            bgAnimators.forEach { it.start() }
            updateMotionState()
        }
    }

    private fun stopBackgroundMotion() {
        bgAnimators.forEach { it.cancel() }
        bgAnimators = emptyList()
    }

    // Move while playing, freeze in place when paused
    private fun updateMotionState() {
        bgAnimators.forEach {
            if (MusicPlayerRemote.isPlaying) {
                if (it.isPaused) it.resume()
            } else if (it.isRunning) {
                it.pause()
            }
        }
    }

    override fun onPlayStateChanged() {
        super.onPlayStateChanged()
        updateMotionState()
        updateLiquidMotion()
    }

    override fun onPause() {
        super.onPause()
        queueDragDropManager?.cancelDrag()
        lastRequest = null
        stopBackgroundMotion()
        viewResumed = false
        updateLiquidMotion()
        fullCover?.onPause()
    }

    override fun onResume() {
        super.onResume()
        PreferenceManager.getDefaultSharedPreferences(requireContext())
            .registerOnSharedPreferenceChangeListener(this)
        startBackgroundMotion()
        viewResumed = true
        updateLiquidMotion()
        fullCover?.onResume()
        refreshPanelMarks()
        _binding?.playerToolbar?.post { refreshPanelMarks() }
        if (LyricsRevision.value != lyricsRevisionSeen) {
            // Lyrics were downloaded or edited meanwhile
            lyricsRevisionSeen = LyricsRevision.value
            lyricsLoadedSongId = -1L
            loadLyrics()
        }
    }

    override fun onDestroyView() {
        translation?.clear()
        translation = null
        karaoke?.release()
        karaoke = null
        lyricsLoadJob?.cancel()
        lyricsLoadJob = null
        lyricsConfigured = false
        lyricsLoadedSongId = -1L
        lyricsLoadingSongId = -1L
        releaseQueueList()
        stopBackgroundMotion()
        liquidTarget?.let { Glide.with(this).clear(it) }
        liquidTarget = null
        liquidSongId = -1L
        forgetCoverArt()
        coverColorsSongId = -1L
        videoColors = false
        chromeAnimator?.cancel()
        chromeAnimator = null
        chromeHidden = false
        chromeProgress = 0f
        canvasGlass = null
        canvasLayout = false
        canvasShown = false
        canvasLevel = 0f
        videoIsCanvas = false
        fullCover?.release()
        fullCover = null
        super.onDestroyView()
        PreferenceManager.getDefaultSharedPreferences(requireContext())
            .unregisterOnSharedPreferenceChangeListener(this)
        _binding = null
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (key == NEW_BLUR_AMOUNT) {
            updateBlur()
        }
        if (key == FullCoverController.PREF_KEY || key == FullCoverController.CANVAS_PREF_KEY) {
            fullCover?.refresh(MusicPlayerRemote.currentSong)
        }
    }
}
