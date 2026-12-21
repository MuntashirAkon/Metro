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

import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.graphics.ColorUtils
import androidx.core.view.updateLayoutParams
import androidx.transition.ChangeBounds
import androidx.transition.TransitionManager
import code.name.monkey.appthemehelper.util.ColorUtil
import code.name.monkey.appthemehelper.util.MaterialValueHelper
import code.name.monkey.appthemehelper.util.TintHelper
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.databinding.FragmentBlurPlayerPlaybackControlsBinding
import code.name.monkey.retromusic.extensions.applyColor
import code.name.monkey.retromusic.fragments.base.AbsPlayerControlsFragment
import code.name.monkey.retromusic.fragments.base.goToAlbum
import code.name.monkey.retromusic.fragments.base.goToArtist
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.util.color.MediaNotificationProcessor
import com.google.android.material.shape.RelativeCornerSize
import com.google.android.material.shape.ShapeAppearanceModel
import com.google.android.material.slider.Slider

class BlurPlaybackControlsFragment :
    AbsPlayerControlsFragment(R.layout.fragment_blur_player_playback_controls) {
    private var _binding: FragmentBlurPlayerPlaybackControlsBinding? = null
    private val binding get() = _binding!!

    override val progressSlider: Slider
        get() = binding.progressSlider

    override val shuffleButton: ImageButton
        get() = binding.shuffleButton

    override val repeatButton: ImageButton
        get() = binding.repeatButton

    override val nextButton: ImageButton
        get() = binding.nextButton

    override val previousButton: ImageButton
        get() = binding.previousButton

    override val songTotalTime: TextView
        get() = binding.songTotalTime

    override val songCurrentProgress: TextView
        get() = binding.songCurrentProgress

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentBlurPlayerPlaybackControlsBinding.bind(view)
        setUpPlayPauseFab()
        binding.title.isSelected = true
        binding.text.isSelected = true
        binding.title.setOnClickListener {
            goToAlbum(requireActivity())
        }
        binding.text.setOnClickListener {
            goToArtist(requireActivity())
        }
    }

    private fun updateSong() {
        val song = MusicPlayerRemote.currentSong
        binding.title.text = song.title
        binding.text.text = song.artistName
    }

    override fun onServiceConnected() {
        updatePlayPauseDrawableState()
        updateRepeatState()
        updateShuffleState()
        updateSong()
    }

    override fun onPlayingMetaChanged() {
        super.onPlayingMetaChanged()
        updateSong()
    }

    override fun onPlayStateChanged() {
        updatePlayPauseDrawableState()
    }

    override fun onRepeatModeChanged() {
        updateRepeatState()
    }

    override fun onShuffleModeChanged() {
        updateShuffleState()
    }

    override fun setColor(color: MediaNotificationProcessor) {
        lastPlaybackControlsColor = Color.WHITE
        // Disabled repeat/shuffle = 40% white (same as Oto Music), visible on light covers too
        lastDisabledPlaybackControlsColor = ColorUtils.setAlphaComponent(Color.WHITE, 102)

        // Title is full white; artist and times are softer white (70%)
        val softWhite = ColorUtils.setAlphaComponent(Color.WHITE, 179)
        binding.title.setTextColor(Color.WHITE)
        binding.text.setTextColor(softWhite)
        binding.songCurrentProgress.setTextColor(softWhite)
        binding.songTotalTime.setTextColor(softWhite)

        updateRepeatState()
        updateShuffleState()
        updatePrevNextColor()

        binding.progressSlider.applyColor(Color.WHITE)
        // Apple Music look: translucent white progress (44%) on a fainter track (19%),
        // no visible thumb and no halo
        binding.progressSlider.trackActiveTintList =
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(Color.WHITE, 112))
        binding.progressSlider.trackInactiveTintList =
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(Color.WHITE, 48))
        binding.progressSlider.thumbTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        binding.progressSlider.haloTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        volumeFragment?.setTintableColor(lastPlaybackControlsColor)
    }

    private fun setUpPlayPauseFab() {
        binding.playPauseButton.setOnClickListener {
            if (MusicPlayerRemote.isPlaying) {
                MusicPlayerRemote.pauseSong()
            } else {
                MusicPlayerRemote.resumePlaying()
            }
            it.showBounceAnimation()
        }
    }

    private fun updatePlayPauseDrawableState() {
        binding.playPauseButton.setImageResource(
            if (MusicPlayerRemote.isPlaying) R.drawable.ic_blur_pause else R.drawable.ic_blur_play
        )
    }

    public override fun show() {
        binding.playPauseButton.animate()
            .scaleX(1f)
            .scaleY(1f)
            .rotation(360f)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    public override fun hide() {
        binding.playPauseButton.apply {
            scaleX = 0f
            scaleY = 0f
            rotation = 0f
        }
    }

    /**
     * Queue mode (the queue list is shown above): the title/artist make room for the small cover
     * on their left and the transport row moves closer to the progress bar. Animated.
     */
    fun setQueueMode(enabled: Boolean, animate: Boolean = true) {
        val b = _binding ?: return
        if (animate) {
            TransitionManager.beginDelayedTransition(
                b.root as ViewGroup,
                ChangeBounds().apply {
                    duration = 350
                    interpolator = DecelerateInterpolator(1.6f)
                }
            )
        }
        val d = resources.displayMetrics.density
        val textStart = ((if (enabled) 88 else 32) * d).toInt()
        b.title.updateLayoutParams<ConstraintLayout.LayoutParams> { marginStart = textStart }
        b.text.updateLayoutParams<ConstraintLayout.LayoutParams> { marginStart = textStart }
        b.playPauseButton.updateLayoutParams<ConstraintLayout.LayoutParams> {
            topMargin = ((if (enabled) 16 else 36) * d).toInt()
        }
    }

    /** What stays on screen when the Spotify Canvas is tapped: title, artist and progress bar. */
    fun canvasUpperViews(): List<View> {
        val b = _binding ?: return emptyList()
        return listOf(b.title, b.text, b.progressSlider)
    }

    /** What only fades away when the Spotify Canvas is tapped: the two time labels. */
    fun canvasFadeViews(): List<View> {
        val b = _binding ?: return emptyList()
        return listOf(b.songCurrentProgress, b.songTotalTime)
    }

    /** What slides down and disappears when the Spotify Canvas is tapped: the transport row. */
    fun canvasLowerViews(): List<View> {
        val b = _binding ?: return emptyList()
        return listOf(
            b.repeatButton, b.previousButton, b.playPauseButton, b.nextButton, b.shuffleButton
        )
    }

    /** Vertical centre of the progress bar, in screen pixels (null before layout). */
    fun progressCenterOnScreen(): Int? {
        val v = _binding?.progressSlider ?: return null
        if (v.height == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return loc[1] + v.height / 2 - v.translationY.toInt()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
