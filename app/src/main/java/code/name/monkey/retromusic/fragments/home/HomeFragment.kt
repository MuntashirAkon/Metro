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
package code.name.monkey.retromusic.fragments.home

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.*
import android.view.animation.Animation
import android.view.animation.AnimationUtils
import android.widget.TextView
import code.name.monkey.retromusic.views.GlassHelper
import code.name.monkey.retromusic.views.SearchBarIcon
import code.name.monkey.retromusic.views.GlassLayer
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import com.google.android.material.color.MaterialColors
import androidx.navigation.NavOptions
import androidx.navigation.fragment.FragmentNavigatorExtras
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import code.name.monkey.appthemehelper.util.ColorUtil
import code.name.monkey.retromusic.*
import code.name.monkey.retromusic.adapter.HomeAdapter
import code.name.monkey.retromusic.databinding.FragmentHomeBinding
import code.name.monkey.retromusic.extensions.GlassAlertDialogBuilder
import code.name.monkey.retromusic.extensions.accentColor
import code.name.monkey.retromusic.extensions.dip
import code.name.monkey.retromusic.extensions.elevatedAccentColor
import code.name.monkey.retromusic.fragments.ReloadType
import code.name.monkey.retromusic.fragments.base.AbsMainActivityFragment
import code.name.monkey.retromusic.glide.RetroGlideExtension
import code.name.monkey.retromusic.glide.RetroGlideExtension.profileBannerOptions
import code.name.monkey.retromusic.glide.RetroGlideExtension.songCoverOptions
import code.name.monkey.retromusic.glide.RetroGlideExtension.userProfileOptions
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.interfaces.IScrollHelper
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.EXTRA_ARTIST_NAME
import code.name.monkey.retromusic.util.PreferenceUtil
import code.name.monkey.retromusic.util.PreferenceUtil.userName
import com.bumptech.glide.Glide
import com.google.android.material.transition.MaterialFadeThrough
import com.google.android.material.transition.MaterialSharedAxis
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import androidx.recyclerview.widget.GridLayoutManager
import code.name.monkey.retromusic.adapter.HomePinnedAdapter
import code.name.monkey.retromusic.adapter.HomeRecentSongsAdapter
import code.name.monkey.retromusic.databinding.ItemHomeTileBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Tile corner radius as a share of the tile width (matches the mock-up). */
private const val TILE_CORNER_RATIO = 0.17f

class HomeFragment :
    AbsMainActivityFragment(R.layout.fragment_home), IScrollHelper {

    private var _binding: HomeBinding? = null
    private val binding get() = _binding!!

    private var homeAdapter: HomeAdapter? = null
    private var recentAdapter: HomeRecentSongsAdapter? = null
    private var pinnedAdapter: HomePinnedAdapter? = null
    private var lastPinnedKeys: List<String>? = null

    // The page is built ONCE and its view is kept while another page is open on top of it. When
    // we come back the very same view is handed back (scroll position, inner lists, images ...),
    // so nothing is inflated or reloaded and the return is instant.
    private var cachedRoot: View? = null
    private var pageBuilt = false
    // true when onCreateView handed back the kept view
    private var viewReused = false
    // search already has its own return animation: don't stack our fade on top of it
    private var openedSearch = false

    // what the history / favourites looked like the last time the sections were loaded
    private var lastHistoryKey: List<Long>? = null
    private var lastFavoritesKey: List<Long>? = null

    // these live on the fragment, which stays on the back stack while another screen is open
    private var openedFromHome = false
    private var lastHomeReload = 0L

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        viewReused = cachedRoot != null
        cachedRoot?.let { cached ->
            // still attached if we were re-opened while the old exit animation runs
            (cached.parent as? ViewGroup)?.removeView(cached)
            // a view that was shown before can be left half faded / moved by a transition that
            // did not finish: start again from a clean state
            for (v in listOfNotNull(cached, cached.findViewById<View>(R.id.contentContainer))) {
                v.alpha = 1f
                v.visibility = View.VISIBLE
                v.translationX = 0f
                v.translationY = 0f
                v.scaleX = 1f
                v.scaleY = 1f
            }
            return cached
        }
        return super.onCreateView(inflater, container, savedInstanceState)?.also { cachedRoot = it }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val homeBinding = FragmentHomeBinding.bind(view)
        _binding = HomeBinding(homeBinding)

        if (pageBuilt) {
            // The view is being shown again. A Fade Through on a kept view can leave it faded out
            // (an empty page after coming back from another tab), so no transitions of our own;
            // the slide animation (onCreateAnimation) and the other page's transition do the work.
            enterTransition = null
            reenterTransition = null
            exitTransition = null
        } else {
            enterTransition = MaterialFadeThrough().addTarget(binding.contentContainer)
            reenterTransition = MaterialFadeThrough().addTarget(binding.contentContainer)
            // coming back from a page opened with slideTo(): the slide-in animation
            // (onCreateAnimation) must not be replaced by the Fade Through transition
            if (openedFromHome) {
                reenterTransition = null
            }
        }

        checkForMargins()
        libraryViewModel.getFabMargin().observe(viewLifecycleOwner) {
            view.removeCallbacks(marginsRunnable)
            view.postDelayed(marginsRunnable, 120)
        }

        if (!pageBuilt) {
            // first time only: everything below survives while other pages are open
            pageBuilt = true
            // no system scrollbar (the thin translucent line on the right edge) while scrolling
            binding.container.isVerticalScrollBarEnabled = false
            binding.recyclerView.isVerticalScrollBarEnabled = false

            setupTiles()
            setupRecentlyAdded()
            setupPinned()

            val sections = HomeAdapter(mainActivity)
            homeAdapter = sections
            binding.recyclerView.apply {
                layoutManager = LinearLayoutManager(mainActivity)
                adapter = sections
            }
            setupSearchBar()
        }
        // observers belong to the view's lifecycle, so they are registered every time. The
        // adapters ignore data identical to what they already show, so nothing is redrawn.
        observeData()

        // the kept view gets no fragment transition, so fade it in ourselves. A plain view
        // animation on the content can't leave it stuck half faded.
        if (viewReused && !openedFromHome && !openedSearch) {
            binding.contentContainer.startAnimation(
                AnimationUtils.loadAnimation(requireContext(), R.anim.home_reenter)
            )
        }

        openedSearch = false

        postponeEnterTransition()
        view.doOnPreDraw { startPostponedEnterTransition() }
    }

    private fun observeData() {
        libraryViewModel.getHome().observe(viewLifecycleOwner) { homeAdapter?.swapData(it) }
        libraryViewModel.getRecentlyAdded().observe(viewLifecycleOwner) { songs ->
            binding.recentSection.isVisible = songs.isNotEmpty()
            recentAdapter?.swapData(songs)
        }
        // re-draw Pinned once the albums / artists are loaded (and whenever they reload)
        libraryViewModel.getAlbums().observe(viewLifecycleOwner) { renderPinned() }
        libraryViewModel.getArtists().observe(viewLifecycleOwner) { renderPinned() }
        libraryViewModel.getPlaylists().observe(viewLifecycleOwner) { renderPinned() }
        observeChanges()
    }

    /** Reloads the sections when the history or the favourites really change in the database. */
    private fun observeChanges() {
        libraryViewModel.historyChanges().observe(viewLifecycleOwner) { songs ->
            val key = songs.map { it.id }
            val changed = lastHistoryKey != null && lastHistoryKey != key
            lastHistoryKey = key
            if (changed) libraryViewModel.forceReload(ReloadType.HomeSections)
        }
        libraryViewModel.favorites().observe(viewLifecycleOwner) { songs ->
            val key = songs.map { it.id }
            val changed = lastFavoritesKey != null && lastFavoritesKey != key
            lastFavoritesKey = key
            if (changed) libraryViewModel.forceReload(ReloadType.HomeSections)
        }
    }

    // ---------------------------------------------------------------- tiles

    /**
     * Opens [destination] with the same slide animation as Artists -> Artist details:
     * view animations from NavOptions, and no Transition-framework transition on this page
     * (a transition on either side makes the framework skip the view animation).
     */
    fun slideTo(destination: Int, args: Bundle? = null) {
        exitTransition = null
        reenterTransition = null
        openedFromHome = true
        suppressNextReload = true
        findNavController().navigate(destination, args, slideNavOptions)
    }

    override fun onCreateAnimation(transit: Int, enter: Boolean, nextAnim: Int): Animation? {
        if (openedFromHome) {
            return if (enter) {
                // back from the opened page
                openedFromHome = false
                AnimationUtils.loadAnimation(requireContext(), R.anim.nav_slide_in_left)
            } else {
                // opening a page: this one slides out to the left
                AnimationUtils.loadAnimation(requireContext(), R.anim.nav_slide_out_left)
            }
        }
        return super.onCreateAnimation(transit, enter, nextAnim)
    }

    private fun setupTiles() {
        bindTile(binding.tileHistory, HomeTileStyles.HISTORY) { openDetail(HISTORY_PLAYLIST) }
        bindTile(binding.tileMostPlayed, HomeTileStyles.MOST_PLAYED) { openDetail(TOP_PLAYED_PLAYLIST) }
        bindTile(binding.tileFavorite, HomeTileStyles.FAVORITE) { openDetail(FAVOURITES) }
        bindTile(binding.tileForYouNow, HomeTileStyles.FOR_YOU_NOW) { openDetail(FOR_YOU_NOW_PLAYLIST) }
        bindTile(binding.tileRediscover, HomeTileStyles.REDISCOVER) { openDetail(REDISCOVER_PLAYLIST) }
        bindTile(binding.tileStats, HomeTileStyles.STATS) {
            slideTo(R.id.listeningStatsFragment)
        }
    }

    /** Paints one square tile: gradient, rounded clip, thin outline, soft glow, icon and title. */
    private fun bindTile(tile: ItemHomeTileBinding, style: HomeTileStyle, onClick: () -> Unit) {
        val density = resources.displayMetrics.density
        val dark = HomeTileStyles.isDark(tile.root)
        val ink = style.inkFor(dark)

        val fill = GradientDrawable(GradientDrawable.Orientation.TL_BR, style.gradientFor(dark))
        val strokeShape = GradientDrawable()
        strokeShape.setShape(GradientDrawable.RECTANGLE)
        strokeShape.setColor(Color.TRANSPARENT)
        strokeShape.setStroke(
            (1.2f * density).toInt().coerceAtLeast(1),
            ColorUtils.setAlphaComponent(ink, if (dark) 75 else 110)
        )
        tile.root.background = fill
        tile.tileStroke.background = strokeShape

        // soft, light glow behind the icon (kept subtle on purpose)
        val glow = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                ColorUtils.setAlphaComponent(ink, if (dark) 38 else 105),
                ColorUtils.setAlphaComponent(ink, 0)
            )
        )
        glow.setGradientType(GradientDrawable.RADIAL_GRADIENT)
        glow.setGradientRadius(62f * density)
        glow.setGradientCenter(0.5f, 0.5f)
        tile.tileGlow.background = glow

        // corner radius is a fixed share of the tile width, so it matches the mock on any screen
        tile.root.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, view.width * TILE_CORNER_RATIO)
            }
        }
        tile.root.clipToOutline = true
        tile.root.addOnLayoutChangeListener { v, left, _, right, _, _, _, _, _ ->
            val radius = (right - left) * TILE_CORNER_RATIO
            fill.setCornerRadius(radius)
            strokeShape.setCornerRadius(radius)
            v.invalidateOutline()
        }

        tile.tileIcon.setImageResource(style.icon)
        tile.tileIcon.imageTintList = ColorStateList.valueOf(ink)
        tile.tileTitle.setText(style.title)
        tile.tileTitle.setTextColor(if (dark) ink else Color.WHITE)
        tile.root.contentDescription = getString(style.title)
        tile.root.setOnClickListener { onClick() }
    }

    private fun openDetail(type: Int) {
        slideTo(R.id.detailListFragment, bundleOf(EXTRA_PLAYLIST_TYPE to type, EXTRA_SLIDE_NAV to true))
    }

    // ------------------------------------------------------- recently added

    private fun setupRecentlyAdded() {
        val adapter = HomeRecentSongsAdapter(mainActivity)
        recentAdapter = adapter
        binding.recentRecyclerView.apply {
            layoutManager =
                GridLayoutManager(requireContext(), 3, GridLayoutManager.HORIZONTAL, false)
            this.adapter = adapter
        }
        binding.recentHeader.setOnClickListener { openDetail(LAST_ADDED_PLAYLIST) }
    }

    // --------------------------------------------------------------- pinned

    private fun setupPinned() {
        val screenBg =
            MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurface)
        val addTileColor =
            ColorUtils.compositeColors(ColorUtil.withAlpha(accentColor(), 0.12f), screenBg)

        val adapter = HomePinnedAdapter(
            addTileColor = addTileColor,
            addIconColor = accentColor(),
            onClick = { openPinned(it) },
            onLongClick = { confirmUnpin(it) }
        )
        pinnedAdapter = adapter
        binding.pinnedRecyclerView.apply {
            layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
            this.adapter = adapter
        }
        renderPinned()
    }

    private fun renderPinned() {
        val ctx = context ?: return
        val albums = libraryViewModel.getAlbums().value.orEmpty().associateBy { it.id }
        val artists = libraryViewModel.getArtists().value.orEmpty().associateBy { it.id }
        val playlists = libraryViewModel.getPlaylists().value.orEmpty().associateBy { it.playlistEntity.playListId }
        val items = PinnedStore.get(ctx).mapNotNull { pin ->
            when (pin.type) {
                PinnedStore.Type.ALBUM -> albums[pin.id]?.let { HomePinnedAdapter.Item.AlbumItem(it) }
                PinnedStore.Type.ARTIST -> artists[pin.id]?.let { HomePinnedAdapter.Item.ArtistItem(it) }
                PinnedStore.Type.PLAYLIST -> playlists[pin.id]?.let { HomePinnedAdapter.Item.PlaylistItem(it) }
            }
        }
        // same pins as already shown: nothing to redraw
        val keys = items.map {
            when (it) {
                is HomePinnedAdapter.Item.AlbumItem -> "a" + it.album.id
                is HomePinnedAdapter.Item.ArtistItem -> "r" + it.artist.id
                is HomePinnedAdapter.Item.PlaylistItem -> "p" + it.playlist.playlistEntity.playListId
                HomePinnedAdapter.Item.Add -> "+"
            }
        }
        if (keys == lastPinnedKeys) return
        lastPinnedKeys = keys
        pinnedAdapter?.swapData(items)
    }

    private fun openPinned(item: HomePinnedAdapter.Item) {
        when (item) {
            is HomePinnedAdapter.Item.AlbumItem ->
                slideTo(R.id.albumDetailsFragment, bundleOf(EXTRA_ALBUM_ID to item.album.id))
            is HomePinnedAdapter.Item.ArtistItem ->
                // multi-artists mode: artists are resolved by (split) name, like "Go to artist"
                if (PreferenceUtil.multiArtistsEnabled) {
                    slideTo(R.id.multiArtistDetailsFragment, bundleOf(EXTRA_ARTIST_NAME to item.artist.name))
                } else {
                    slideTo(R.id.artistDetailsFragment, bundleOf(EXTRA_ARTIST_ID to item.artist.id))
                }
            is HomePinnedAdapter.Item.PlaylistItem -> slideTo(
                R.id.playlistDetailsFragment,
                bundleOf(EXTRA_PLAYLIST_ID to item.playlist.playlistEntity.playListId)
            )
            HomePinnedAdapter.Item.Add -> showAddPinDialog()
        }
    }

    private fun confirmUnpin(item: HomePinnedAdapter.Item) {
        val ctx = requireContext()
        val (type, id) = when (item) {
            is HomePinnedAdapter.Item.AlbumItem -> PinnedStore.Type.ALBUM to item.album.id
            is HomePinnedAdapter.Item.ArtistItem -> PinnedStore.Type.ARTIST to item.artist.id
            is HomePinnedAdapter.Item.PlaylistItem ->
                PinnedStore.Type.PLAYLIST to item.playlist.playlistEntity.playListId
            HomePinnedAdapter.Item.Add -> return
        }
        GlassAlertDialogBuilder(ctx)
            .setMessage(R.string.home_unpin_message)
            .setPositiveButton(R.string.home_unpin) { _, _ ->
                PinnedStore.remove(ctx, type, id)
                renderPinned()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAddPinDialog() {
        GlassAlertDialogBuilder(requireContext())
            .setTitle(R.string.home_pin_add)
            .setItems(
                arrayOf(
                    getString(R.string.home_pin_albums),
                    getString(R.string.home_pin_artists),
                    getString(R.string.home_pin_playlists)
                )
            ) { _, which ->
                when (which) {
                    0 -> pickAlbumToPin()
                    1 -> pickArtistToPin()
                    else -> pickPlaylistToPin()
                }
            }
            .show()
    }

    private fun pickAlbumToPin() {
        val ctx = requireContext()
        val albums = libraryViewModel.getAlbums().value.orEmpty()
            .filterNot { PinnedStore.contains(ctx, PinnedStore.Type.ALBUM, it.id) }
            .sortedBy { it.title.lowercase() }
        if (albums.isEmpty()) return
        GlassAlertDialogBuilder(ctx)
            .setTitle(R.string.home_pin_albums)
            .setItems(albums.map { it.title }.toTypedArray()) { _, i ->
                PinnedStore.add(ctx, PinnedStore.Type.ALBUM, albums[i].id)
                renderPinned()
            }
            .show()
    }

    private fun pickPlaylistToPin() {
        val ctx = requireContext()
        val playlists = libraryViewModel.getPlaylists().value.orEmpty()
            .filterNot { PinnedStore.contains(ctx, PinnedStore.Type.PLAYLIST, it.playlistEntity.playListId) }
            .sortedBy { it.playlistEntity.playlistName.lowercase() }
        if (playlists.isEmpty()) return
        val playlistNames: Array<CharSequence> = playlists
            .map { it.playlistEntity.playlistName }
            .toTypedArray()
        GlassAlertDialogBuilder(ctx)
            .setTitle(R.string.home_pin_playlists)
            .setItems(playlistNames) { _: android.content.DialogInterface, i: Int ->
                PinnedStore.add(ctx, PinnedStore.Type.PLAYLIST, playlists[i].playlistEntity.playListId)
                renderPinned()
            }
            .show()
    }

    private fun pickArtistToPin() {
        val ctx = requireContext()
        val artists = libraryViewModel.getArtists().value.orEmpty()
            .filterNot { PinnedStore.contains(ctx, PinnedStore.Type.ARTIST, it.id) }
            .sortedBy { it.name.lowercase() }
        if (artists.isEmpty()) return
        GlassAlertDialogBuilder(ctx)
            .setTitle(R.string.home_pin_artists)
            .setItems(artists.map { it.name }.toTypedArray()) { _, i ->
                PinnedStore.add(ctx, PinnedStore.Type.ARTIST, artists[i].id)
                renderPinned()
            }
            .show()
    }

    // ------------------------------------------------- search bar (unchanged)
    private fun setupSearchBar() {
        val bar = binding.searchBar
        val scroll = binding.container
        val density = resources.displayMetrics.density
        val barMargin = (8 * density).toInt()
        val barHeight = (48 * density).toInt()
        var statusBarTop = 0

        // The pill floats over the content: put the status bar height on the pill's top margin
        // and push the content down by the same amount (plus the pill itself).
        ViewCompat.setOnApplyWindowInsetsListener(requireView()) { _, insets ->
            statusBarTop = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            bar.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = statusBarTop + barMargin
            }
            scroll.updatePadding(top = statusBarTop + barMargin * 2 + barHeight)
            insets
        }
        ViewCompat.requestApplyInsets(requireView())

        // Hide on scroll up, show again as soon as you scroll down (from anywhere).
        fun hideRange() = (statusBarTop + barMargin + barHeight).toFloat()
        val snap = Runnable {
            val target = if (bar.translationY < -hideRange() / 2f) -hideRange() else 0f
            // the (empty) update listener keeps this on the UI thread, so the glass sees the bar's real position
            bar.animate().translationY(target).setDuration(150).setUpdateListener { }.start()
        }
        scroll.setOnScrollChangeListener(
            NestedScrollView.OnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
                bar.animate().cancel()
                bar.translationY = if (scrollY <= 0) 0f
                else (bar.translationY - (scrollY - oldScrollY)).coerceIn(-hideRange(), 0f)
                bar.removeCallbacks(snap)
                bar.postDelayed(snap, 120)
            }
        )

        // Same tint family as the History / Last added buttons. Made opaque so the content
        // scrolling underneath the pill doesn't show through it.
        val screenBg = MaterialColors.getColor(bar, com.google.android.material.R.attr.colorSurface)
        searchPillColor =
            ColorUtils.compositeColors(ColorUtil.withAlpha(accentColor(), 0.12f), screenBg)
        SearchBarIcon.attach(bar, binding.menuButton, bar.findViewById(R.id.searchText))
        applySearchGlass()

        // Tap anywhere on the pill -> search (same destination the old search icon used)
        binding.searchBar.setOnClickListener {
            openedSearch = true
            findNavController().navigate(R.id.action_search, null, navOptions)
        }

        // Hamburger opens the side drawer
        binding.menuButton.setOnClickListener {
            mainActivity.openDrawer()
        }
    }

    private var searchPillColor = Color.TRANSPARENT

    /**
     * The search bar is a glass pill (same as the bottom bar and the mini player) that blurs the
     * page scrolling under it; with the glass setting off it keeps its plain coloured pill.
     */
    private fun applySearchGlass() {
        val b = _binding ?: return
        val layer = GlassHelper.syncFill(b.searchBar, b.container, PreferenceUtil.glassEnabled)
        // paint the blur over the colour the page really has, so the bar is not tinted
        layer?.baseColor = pageColor(b.searchBar)
        // blur only what is under the bar (nothing from the cards just above it leaks in)
        layer?.contained = true
        b.searchBar.setCardBackgroundColor(if (layer != null) Color.TRANSPARENT else searchPillColor)
        layer?.onToneExtra = { tone -> applySearchInk(tone) }
        applySearchInk(if (layer != null && layer.sampled) layer.lightness else null)
    }

    /** The first opaque background colour above [from] (the page as the user actually sees it). */
    private fun pageColor(from: View): Int {
        var v: View? = from.parent as? View
        while (v != null) {
            val bg = v.background
            if (bg is ColorDrawable && Color.alpha(bg.color) == 255) return bg.color
            v = v.parent as? View
        }
        return MaterialColors.getColor(from, android.R.attr.colorBackground, Color.BLACK)
    }

    /** Text and icon follow the brightness of the page behind the glass (null = theme colours). */
    private fun applySearchInk(tone: Float?) {
        val b = _binding ?: return
        if (!isAdded) return
        val ink = tone?.let { ColorUtils.blendARGB(Color.WHITE, GlassLayer.DARK_INK, it) }
        b.searchBar.findViewById<TextView>(R.id.searchText)?.setTextColor(
            if (ink != null) ColorUtils.setAlphaComponent(ink, 200)
            else MaterialColors.getColor(
                b.searchBar, android.R.attr.textColorSecondary, Color.GRAY
            )
        )
        b.menuButton.imageTintList = ink?.let { ColorStateList.valueOf(it) }
        // the magnifier follows the same ink; without glass it uses the secondary text colour
        SearchBarIcon.tint(
            b.searchBar,
            ink ?: MaterialColors.getColor(b.searchBar, android.R.attr.textColorSecondary, Color.GRAY)
        )
    }

    private fun checkForMargins() {
        if (mainActivity.isBottomNavVisible) {
            binding.recyclerView.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = if (PreferenceUtil.glassEnabled) {
                    // Glass bar: the page goes on under the floating bar and mini player, so the
                    // last section needs room to scroll up clear of both.
                    val inset = ViewCompat.getRootWindowInsets(binding.recyclerView)
                        ?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
                    dip(R.dimen.bottom_nav_mini_player_height) + inset
                } else {
                    dip(R.dimen.bottom_nav_height)
                }
            }
        }
    }

    private val marginsRunnable = Runnable { if (_binding != null) checkForMargins() }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            checkForMargins()
            binding.recyclerView.post { if (_binding != null) checkForMargins() }
        }
    }

    // The home screen no longer has a toolbar menu: search lives in the search bar
    // and settings will live in the side drawer.
    override fun onCreateMenu(menu: Menu, inflater: MenuInflater) {
    }

    override fun onMenuItemSelected(item: MenuItem): Boolean {
        return false
    }

    override fun scrollToTop() {
        binding.container.scrollTo(0, 0)
        binding.searchBar.animate().translationY(0f).setDuration(150).setUpdateListener { }.start()
    }

    fun setSharedAxisXTransitions() {
        exitTransition =
            MaterialSharedAxis(MaterialSharedAxis.X, true).addTarget(CoordinatorLayout::class.java)
        reenterTransition = MaterialSharedAxis(MaterialSharedAxis.X, false)
    }

    private fun setSharedAxisYTransitions() {
        exitTransition =
            MaterialSharedAxis(MaterialSharedAxis.Y, true).addTarget(CoordinatorLayout::class.java)
        reenterTransition = MaterialSharedAxis(MaterialSharedAxis.Y, false)
    }

    companion object {

        const val TAG: String = "BannerHomeFragment"

        /** Minimum time between two library reloads triggered by coming back to the page. */
        private const val HOME_RELOAD_INTERVAL = 30_000L

        // true from the moment we open a page until we are back; lives in the companion so it
        // survives if the fragment instance is rebuilt while the other page is open
        private var suppressNextReload = false

        private val slideNavOptions: NavOptions
            get() = NavOptions.Builder()
                .setEnterAnim(R.anim.nav_slide_in_right)
                .setExitAnim(R.anim.nav_slide_out_left)
                .setPopEnterAnim(R.anim.nav_slide_in_left)
                .setPopExitAnim(R.anim.nav_slide_out_right)
                .build()

        @JvmStatic
        fun newInstance(): HomeFragment {
            return HomeFragment()
        }
    }

    override fun onResume() {
        super.onResume()
        checkForMargins()
        applySearchGlass()
        // the sections only change when something is played or added, so don't query the library
        // again every time the page comes back from another screen (that made returning slow)
        if (suppressNextReload) {
            // back from a page we opened ourselves: nothing changed, and reloading right now
            // would compete with the return animation
            suppressNextReload = false
        } else {
            val now = SystemClock.elapsedRealtime()
            if (now - lastHomeReload > HOME_RELOAD_INTERVAL) {
                lastHomeReload = now
                libraryViewModel.forceReload(ReloadType.HomeSections)
            }
        }
        renderPinned()
        exitTransition = null
    }

    override fun onDestroyView() {
        super.onDestroyView()
        // the views and adapters stay alive (see onCreateView); only the binding is dropped
        _binding = null
    }

    override fun onDestroy() {
        super.onDestroy()
        cachedRoot = null
        pageBuilt = false
        homeAdapter = null
        recentAdapter = null
        pinnedAdapter = null
        lastPinnedKeys = null
    }
}
