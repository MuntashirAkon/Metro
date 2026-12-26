package code.name.monkey.retromusic.animatedcover

import android.graphics.drawable.TransitionDrawable
import android.graphics.drawable.Drawable
import androidx.appcompat.widget.AppCompatImageView
import android.view.ViewGroup
import android.graphics.Paint
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.graphics.Outline
import android.graphics.Rect
import android.os.SystemClock
import android.util.LruCache
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import androidx.preference.PreferenceManager
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.fragments.albums.AlbumDetailsFragment
import code.name.monkey.retromusic.fragments.player.PlayerAlbumCoverFragment
import code.name.monkey.retromusic.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

/**
 * The ONLY place that decides what the player cover looks like: the square covers inside the
 * pager, or the full-screen looping video. Nothing else writes the alpha of either of them.
 *
 * The "video" is two layers in the same container: its saved first frame (the poster) on top of
 * the player. The poster appears as soon as the song is chosen; the player starts underneath it,
 * paused on that same frame, and the poster then dissolves into it before playback begins.
 *
 * The whole look comes from one number, the video's "presence" m (0..1):
 *
 *      m = videoLevel (animated)  x  how much of the screen shows pages that use this video (swipe)
 *
 *      m   0 ........... 0.5 ........... 1
 *      covers  visible -> gone
 *      video                  gone -> visible
 *
 * So a cover and the video can never be on screen at the same time, whatever happens: swipe,
 * next button, queue open/close, a lookup that ends late, or all of them interrupting each other.
 * Every change continues from the current value; nothing is ever restarted or jumps.
 *
 * What each song shows:
 *  - no video / still searching  -> its square cover (an old video leaves right away);
 *  - video with a saved frame    -> that frame right away, then it starts moving;
 *  - video known, no frame yet   -> an empty stage for a moment, then the video; if it is slower
 *                                   than [GRACE_MS] the cover shows until the video is ready.
 *                                   Its first frame is saved for next time;
 *  - same video as the last song -> it just keeps playing, nothing moves;
 *  - queue open                  -> the (small) cover.
 *
 * Videos and posters are shared with the album page: same per-album cache entry, same files,
 * same on-disk ExoPlayer cache and same background download.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class FullCoverController(
    private val fragment: Fragment,
    private val container: View,
    private val videoView: PlayerView,
    private val covers: PlayerAlbumCoverFragment,
    /**
     * Where the background colours of [songId] come from: the video's first frame, or the cover
     * art when [videoFrame] is null. Not called while a video's frame is still on its way, so
     * the previous colours stay instead of flashing the cover's.
     */
    private val onColorSource: (songId: Long, videoFrame: Bitmap?, isCanvas: Boolean) -> Unit,
) {
    /**
     * The container now holds a Spotify Canvas (its height / width) or not (null): the player
     * lays the cover out for it.
     */
    var onCanvasLayout: ((Float?) -> Unit)? = null

    private var canvasLayout = false
    private var canvasRatio: Float? = null

    /**
     * [albumId] is the key of the video: the album id for Apple's album video, or a negative
     * [canvasKey] for the Spotify Canvas of one song ([song] is set then).
     */
    private class Video(val albumId: Long, val url: String, val song: Song? = null)

    /** What is inside the video container right now. */
    private class Content(val video: Video) {
        var player: ExoPlayer? = null
        var frame: Bitmap? = null // the saved first frame, once it is on the poster layer
        val hasPoster get() = frame != null
        var hasFrame = false // the player has drawn its first frame
        var captured = false // playback may start: the first frame is saved (or not needed)
        var broken = false // the player failed
        var dead = false // ... and nothing of this video may stay on screen

        /** There is something to look at. */
        val presentable get() = !dead && (hasPoster || (hasFrame && !broken))
    }

    // Above the player, so the video can start unseen underneath it
    private val posterView: ImageView = container.findViewById(R.id.fullCoverImage)

    private val context = container.context.applicationContext
    private val resolver = AnimatedCoverResolver.get(context)
    private val canvasResolver = SpotifyCanvasResolver.get(context)
    private var enabled = readEnabled()
    private var canvasEnabled = readCanvasEnabled()

    // ---- what we want / what we have
    private var song: Song? = null
    private var wanted: Video? = null // the current song's video (null = show the cover)
    private var content: Content? = null
    private val posters = LruCache<Long, Bitmap>(5) // album id -> first frame
    private val postersLoading = HashSet<Long>()
    private val postersMissing = HashSet<Long>() // no file: do not look again every frame
    private var graceUntil = 0L // until then a known video may keep the stage empty
    private var lookupJob: Job? = null
    private val failedAlbums = HashSet<Long>()

    private var resumed = false
    private var queueOpen = false
    private var released = false

    // ---- animated values
    private var videoLevel = 0f
    private var onVideoPages = 1f // share of the screen showing pages that use the loaded video
    private var presence = 0f // m
    private val coverLevels = HashMap<Long, Float>() // song id -> level of its page's cover

    // ------------------------------------------------------------------ public

    /** True while the full-screen video is (about to be) the cover of the current song. */
    val isFull: Boolean
        get() = !queueOpen && (isReady() || isWaiting())

    /** Call when the current song changes (and once when the service connects). */
    fun onSongChanged(song: Song) {
        if (song.id == this.song?.id) return
        this.song = song
        if (awake()) {
            select(song)
        } else {
            // app out of sight, or the player closed for a while: no lookup, no download; it is
            // done when the player is opened again
            lookupJob?.cancel()
            lookupJob = null
            wanted = null
            graceUntil = 0L
            selectPending = true
        }
        publishColorSource()
        invalidate()
    }

    /** The user turned the setting on/off. */
    fun refresh(song: Song) {
        enabled = readEnabled()
        canvasEnabled = readCanvasEnabled()
        failedAlbums.clear()
        postersMissing.clear()
        this.song = null
        onSongChanged(song)
    }

    /**
     * Queue / lyrics panel open: the small cover replaces the video.
     *
     * [target] is where the small cover lands, in the container's parent's coordinates (it is
     * remembered for closing). With a target and a video on screen, the video itself shrinks
     * into that spot (same way it shrinks into the mini player) and only then hands over to the
     * square cover; closing plays it backwards. Without one the video simply fades out.
     */
    fun setQueueOpen(open: Boolean, animate: Boolean = true, target: Rect? = null) {
        if (queueOpen == open) return
        queueOpen = open
        if (target != null) queueTarget = target
        val canMorph = animate && !released && queueTarget != null && container.width > 0
        if (queueMorphMode && queueTarget != null) {
            // reversed in the middle of the way: keep the video where it is
            val e = morphPosition(!open, queueMorph).toDouble().coerceIn(0.0, 1.0)
            queueMorph =
                if (open) (1.0 - Math.pow(1.0 - e, 1.0 / 3.2)).toFloat()
                else Math.pow(e, 1.0 / 3.2).toFloat()
        }
        if (canMorph && !queueMorphMode) {
            val start = if (open) container.alpha > 0.5f && isReady() else isReady()
            if (start) {
                queueMorphMode = true
                queueMorph = if (open) 0f else 1f
                videoLevel = 1f
            }
        }
        if (!animate) {
            queueMorphMode = false
            videoLevel = videoTarget()
            coverLevels.clear()
        }
        updatePlayback()
        applySheetMorph()
        invalidate()
    }

    fun onResume() {
        if (resumed) return
        resumed = true
        val current = song
        container.removeCallbacks(idleRelease)
        if (sheetProgress <= 0f) container.postDelayed(idleRelease, IDLE_RELEASE_MS)
        if (current != null) {
            if (selectPending && awake()) {
                selectPending = false
                select(current)
            }
            val retry = failedAlbums.isNotEmpty() // the network may be back
            failedAlbums.clear()
            postersMissing.clear()
            content?.broken = false
            if (retry && wanted == null && awake()) select(current)
            if (wanted != null && !isReady()) {
                graceUntil = SystemClock.uptimeMillis() + GRACE_MS
                coverLevels.remove(current.id) // start empty, without a visible fade
            }
        }
        invalidate()
    }

    fun onPause() {
        resumed = false
        container.removeCallbacks(idleRelease)
        val shown = content
        if (shown != null && shown.hasPoster) {
            releasePlayer() // frees the decoder; the poster stays for when we come back
            posterView.alpha = 1f
        } else {
            releaseContent()
            videoLevel = 0f
        }
        render(0f)
    }

    fun release() {
        released = true
        covers.onCoverPagesChanged = null
        container.removeCallbacks(frame)
        container.removeCallbacks(idleRelease)
        container.removeOnAttachStateChangeListener(attachListener)
        container.viewTreeObserver.removeOnPreDrawListener(preDraw)
        lookupJob?.cancel()
        lookupJob = null
        miniCard = null
        hideGhost()
        (ghost?.parent as? android.view.ViewGroup)?.removeView(ghost)
        ghost = null
        ghostPanel = null
        releaseContent()
    }

    // ------------------------------------------------------------------ choosing the video

    private fun select(song: Song) {
        lookupJob?.cancel()
        lookupJob = null
        wanted = null
        graceUntil = 0L

        if (!enabled) return

        // The Spotify Canvas of the song comes first, Apple's album video is the fallback
        if (canvasEnabled) {
            when (val canvas = peekCanvas(song)) {
                is SpotifyCanvasResolver.Peek.Found -> if (canvasKey(song) !in failedAlbums) {
                    wantCanvas(song, canvas.url)
                    return
                }
                SpotifyCanvasResolver.Peek.Unknown -> {
                    lookupCanvas(song) // the cover stays on screen while searching
                    return
                }
                SpotifyCanvasResolver.Peek.None -> Unit
            }
        }
        selectApple(song)
    }

    private fun selectApple(song: Song) {
        if (song.albumId < 0 || song.albumId in failedAlbums) return

        val url = AlbumDetailsFragment.sharedEntry(context, song.albumId)?.url
        if (url != null) {
            AlbumDetailsFragment.sharedEnsureDownloaded(context, song.albumId)
            wanted = Video(song.albumId, url)
            graceUntil = SystemClock.uptimeMillis() + GRACE_MS
            loadPoster(song.albumId)
        } else if (!AlbumDetailsFragment.sharedKnownNoVideo(context, song.albumId)) {
            lookup(song) // the cover stays on screen while searching
        }
    }

    private fun wantCanvas(song: Song, url: String) {
        wanted = Video(canvasKey(song), url, song)
        graceUntil = SystemClock.uptimeMillis() + GRACE_MS
        loadPoster(canvasKey(song))
    }

    private fun lookupCanvas(song: Song) {
        lookupJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val url = canvasResolver.resolve(song.title, song.artistName, song.albumName, song.duration)
            if (this@FullCoverController.song?.id != song.id) return@launch
            if (url != null) wantCanvas(song, url) else selectApple(song)
            invalidate()
        }
    }

    private fun peekCanvas(song: Song): SpotifyCanvasResolver.Peek =
        if (canvasEnabled) {
            canvasResolver.peek(song.title, song.artistName, song.albumName)
        } else {
            SpotifyCanvasResolver.Peek.None
        }

    /** The key under which the video of [song] is kept: its Canvas when it has one, else its album. */
    private fun videoKeyOf(song: Song): Long =
        if (peekCanvas(song) is SpotifyCanvasResolver.Peek.Found && canvasKey(song) !in failedAlbums) {
            canvasKey(song)
        } else {
            song.albumId
        }

    private fun lookup(song: Song) {
        lookupJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val cover = resolver.resolve(song.title, song.artistName, song.albumName)
                ?: return@launch
            val master = cover.tallUrl ?: cover.squareUrl
            val width = context.resources.displayMetrics.widthPixels
            val variant = withContext(Dispatchers.IO) {
                AlbumDetailsFragment.sharedResolveVariant(master, width)
            }
            if (this@FullCoverController.song?.id != song.id) return@launch
            // Stores it in the album cache (the album page will see it) and starts the download.
            val url = AlbumDetailsFragment.sharedStoreFound(context, song.albumId, variant)
            wanted = Video(song.albumId, url)
            loadPoster(song.albumId)
            invalidate()
        }
    }

    private fun Video.sameAs(other: Video) = albumId == other.albumId || url == other.url

    private fun isReady(): Boolean {
        val want = wanted ?: return false
        val have = content ?: return false
        return have.presentable && have.video.sameAs(want)
    }

    private fun isWaiting() =
        wanted != null && !isReady() && SystemClock.uptimeMillis() < graceUntil

    /** A video is known for this song, so its page must not flash the cover. */
    private fun expectsVideo(song: Song): Boolean {
        if (!enabled) return false
        when (peekCanvas(song)) {
            is SpotifyCanvasResolver.Peek.Found -> if (canvasKey(song) !in failedAlbums) return true
            // its Canvas is looked up first: the cover stays until it is known
            SpotifyCanvasResolver.Peek.Unknown -> return false
            SpotifyCanvasResolver.Peek.None -> Unit
        }
        if (song.albumId < 0 || song.albumId in failedAlbums) return false
        return AlbumDetailsFragment.sharedEntry(context, song.albumId)?.url != null
    }

    private fun usesShownVideo(song: Song): Boolean {
        val video = content?.video ?: return false
        // a Canvas belongs to its song only; a song with a Canvas of its own does not use the album video
        if (isCanvasKey(video.albumId)) return video.albumId == canvasKey(song)
        if (videoKeyOf(song) != song.albumId) return false
        return song.albumId == video.albumId ||
            AlbumDetailsFragment.sharedEntry(context, song.albumId)?.url == video.url
    }

    // ------------------------------------------------------------------ frames

    private var frameScheduled = false
    private var lastFrameTime = 0L

    private val frame = Runnable {
        frameScheduled = false
        if (released) return@Runnable
        val now = SystemClock.uptimeMillis()
        // capped: a slow frame (decoder start-up) must not make the fade jump
        val dt = (now - lastFrameTime).coerceIn(0L, MAX_FRAME_MS).toFloat()
        lastFrameTime = now
        syncContent()
        if (render(dt)) scheduleFrame()
        publishColorSource()
    }

    // Runs right before every drawn frame, so a page that was just created or moved by the
    // finger already has the right alpha the first time it is seen.
    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        if (!released && render(0f)) invalidate()
        true
    }

    // The listener lives exactly as long as the view is in a window (a fragment's view is
    // detached before onDestroyView, too late to unregister from release() alone)
    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            v.viewTreeObserver.addOnPreDrawListener(preDraw)
        }

        override fun onViewDetachedFromWindow(v: View) {
            v.viewTreeObserver.removeOnPreDrawListener(preDraw)
        }
    }

    private fun invalidate() {
        if (released || frameScheduled) return
        lastFrameTime = SystemClock.uptimeMillis()
        scheduleFrame()
    }

    private fun scheduleFrame() {
        if (frameScheduled) return
        frameScheduled = true
        container.postOnAnimation(frame)
    }

    private fun videoTarget() =
        if ((!queueOpen || queueMorphMode) && isReady()) 1f else 0f

    private fun approach(value: Float, target: Float, dt: Float, duration: Float): Float =
        if (value < target) (value + dt / duration).coerceAtMost(target)
        else (value - dt / duration).coerceAtLeast(target)

    /** 0 up to the middle, then a smooth ramp to 1. */
    private fun upperHalf(x: Float): Float {
        val t = ((x - 0.5f) * 2f).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Advances every value by [dt] ms and draws it. Returns true while something is moving. */
    private fun render(dt: Float): Boolean {
        // 1) where the swipe is
        var pages = 0
        var share = 0f
        var coverOnScreen = false
        covers.forEachCoverPage { pageSong, _, offset ->
            pages++
            val visible = (1f - abs(offset)).coerceAtLeast(0f)
            if (usesShownVideo(pageSong)) share += visible
            if (visible > 0f && (coverLevels[pageSong.id] ?: 0f) > 0f) coverOnScreen = true
        }
        if (pages > 0) onVideoPages = share.coerceAtMost(1f)

        // 2) the video's level
        val target = videoTarget()
        // The first half of the way up shows nothing but the covers leaving: skip it when there
        // is no cover to leave, so the video does not arrive late.
        if (target == 1f && videoLevel < 0.5f && pages > 0 && !coverOnScreen) videoLevel = 0.5f
        // Swiped completely away: it is invisible already, so the next video need not wait.
        if (target == 0f && pages > 0 && onVideoPages <= 0f) videoLevel = 0f
        videoLevel = approach(
            videoLevel, target, dt, if (target > videoLevel) VIDEO_IN_MS else VIDEO_OUT_MS
        )

        presence = videoLevel * onVideoPages
        var videoAlpha = upperHalf(presence)
        var coverGate = upperHalf(1f - presence)
        if (queueMorphMode) {
            // the video flies to (or from) the small cover; the square cover takes over at the
            // very end, when both are in the same place
            if (!isReady()) {
                endQueueMorph(cancelled = true)
            } else {
                val goal = if (queueOpen) 1f else 0f
                queueMorph = approach(queueMorph, goal, dt, QUEUE_MORPH_MS)
                val fade = smooth((queueMorph - 0.8f) / 0.2f)
                videoAlpha = 1f - fade
                coverGate = fade
                if (queueMorph == goal && dt > 0f) endQueueMorph(cancelled = false)
            }
        }
        if (container.alpha != videoAlpha) container.alpha = videoAlpha

        // the poster dissolves into the player once the player has drawn the same frame
        var posterMoving = false
        content?.let {
            val posterTarget = if (it.hasPoster && !(it.hasFrame && !it.broken)) 1f else 0f
            val alpha = when {
                !it.hasPoster -> 0f
                videoAlpha == 0f -> posterTarget // nobody can see it change
                else -> approach(posterView.alpha, posterTarget, dt, POSTER_FADE_MS)
            }
            if (posterView.alpha != alpha) posterView.alpha = alpha
            posterMoving = alpha != posterTarget
        }

        // 3) the covers
        var coversMoving = false
        val currentId = song?.id
        val ready = isReady()
        val waiting = isWaiting()
        covers.forEachCoverPage { pageSong, cover, offset ->
            // have a neighbour's poster in memory before the finger gets there
            if (offset != 0f && abs(offset) < 1.5f && expectsVideo(pageSong)) {
                loadPoster(videoKeyOf(pageSong))
            }
            val old = coverLevels[pageSong.id]
            val wantedLevel: Float = when {
                queueOpen -> 1f
                pageSong.id != currentId -> if (expectsVideo(pageSong)) 0f else 1f
                // the gate hides it first; only then is its level dropped
                ready -> if (coverGate == 0f) 0f else old ?: 0f
                waiting -> 0f
                else -> 1f
            }
            val level = when {
                // new page, or nobody can see the change: no animation needed
                old == null || coverGate == 0f || abs(offset) >= 1f -> wantedLevel
                else -> approach(old, wantedLevel, dt, COVER_FADE_MS)
            }
            coverLevels[pageSong.id] = level
            if (level != wantedLevel) coversMoving = true
            val alpha = level * coverGate
            if (cover.alpha != alpha) cover.alpha = alpha
        }

        val active = isFull || videoAlpha > 0f
        if (active != morphActive) applySheetMorph()

        updatePlayback()
        updateCanvasLayout()

        if (queueMorphMode) applyQueueMorph()
        return videoLevel != target || coversMoving || posterMoving || waiting || needsSync() ||
            queueMorphMode
    }

    // ------------------------------------------------------------------ Spotify Canvas framing
    //
    // A Canvas is shown in its own shape: the player makes the container as tall as the video at
    // full width. Only a screen shorter than that crops it, and then mostly from the bottom
    // (CANVAS_TOP_CROP). Apple's video is not touched.

    private fun updateCanvasLayout() {
        val now = content?.video?.albumId?.let { isCanvasKey(it) } == true
        val ratio = if (now) shownRatio() else null
        if (now == canvasLayout && ratio == canvasRatio) return
        canvasLayout = now
        canvasRatio = ratio
        onCanvasLayout?.invoke(ratio)
        applyCanvasFraming()
    }

    /** Height / width of the Canvas on screen: from the player, else its saved frame, else 9:16. */
    private fun shownRatio(): Float {
        val size = content?.player?.videoSize
        if (size != null && size.width > 0 && size.height > 0) {
            return size.height / (size.width * size.pixelWidthHeightRatio)
        }
        val frame = content?.frame
        return if (frame != null) frame.height / frame.width.toFloat() else 16f / 9f
    }

    private fun cropMatrix(bw: Int, bh: Int, vw: Int, vh: Int): Matrix {
        val m = Matrix()
        if (bw <= 0 || bh <= 0 || vw <= 0 || vh <= 0) return m
        val s = max(vw / bw.toFloat(), vh / bh.toFloat())
        m.setScale(s, s)
        m.postTranslate((vw - bw * s) / 2f, -(bh * s - vh).coerceAtLeast(0f) * CANVAS_TOP_CROP)
        return m
    }

    private fun frameImage(view: ImageView, bitmap: Bitmap?, w: Int, h: Int) {
        if (canvasLayout && bitmap != null && w > 0 && h > 0) {
            view.scaleType = ImageView.ScaleType.MATRIX
            view.imageMatrix = cropMatrix(bitmap.width, bitmap.height, w, h)
        } else if (view.scaleType != ImageView.ScaleType.CENTER_CROP) {
            view.scaleType = ImageView.ScaleType.CENTER_CROP
        }
    }

    /** Poster, video and the transition overlay show the same part of the picture. */
    private fun applyCanvasFraming() {
        val w = container.width
        val h = container.height
        frameImage(posterView, (posterView.drawable as? BitmapDrawable)?.bitmap, w, h)
        ghost?.let { frameImage(it, ghostBitmap, w, h) }
        val frame = videoView.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)
        var shift = 0f
        val size = content?.player?.videoSize
        if (canvasLayout && size != null && size.width > 0 && size.height > 0 && w > 0 && h > 0) {
            val ratio = size.height / (size.width * size.pixelWidthHeightRatio)
            val excess = (w * ratio - h).coerceAtLeast(0f) // what "zoom" cuts off vertically
            shift = excess * (0.5f - CANVAS_TOP_CROP)
        }
        frame?.translationY = shift
    }

    // ------------------------------------------------------------------ background colours

    private var publishedColors: String? = null

    private fun publishColorSource() {
        val current = song ?: return
        val want = wanted
        val shown = content?.takeIf { want != null && it.video.sameAs(want) }
        val frame = want?.let { shown?.frame ?: posters.get(it.albumId) }
        if (want != null && frame == null) {
            // the frame is being read from disk or awaited from the player
            val onItsWay = isWaiting() || want.albumId in postersLoading ||
                (shown != null && shown.hasFrame && !shown.captured)
            if (onItsWay) return
        }
        val source = if (want != null && frame != null) "video ${want.albumId}" else "cover ${current.id}"
        if (source == publishedColors) return
        publishedColors = source
        onColorSource(current.id, frame, want?.albumId?.let { isCanvasKey(it) } == true)
    }

    // ------------------------------------------------------------------ poster

    private fun loadPoster(albumId: Long) {
        if (posters.get(albumId) != null) return
        if (albumId in postersMissing || !postersLoading.add(albumId)) return
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                AlbumDetailsFragment.sharedPosterFile(context, albumId)
                    ?.let { BitmapFactory.decodeFile(it.path) }
            }
            postersLoading.remove(albumId)
            if (bitmap == null) {
                postersMissing.add(albumId)
            } else {
                posters.put(albumId, bitmap)
                content?.let { if (it.video.albumId == albumId) showPoster(it) }
                invalidate()
            }
        }
    }

    private fun showPoster(target: Content) {
        // too late once the video itself is on screen
        if (target.hasPoster || target.hasFrame) return
        val bitmap = posters.get(target.video.albumId) ?: return
        posterView.setImageBitmap(bitmap)
        applyCanvasFraming()
        posterView.alpha = 1f
        target.frame = bitmap
    }

    /** No saved frame for this video yet: take it from the player while it is still paused. */
    private fun capturePoster(target: Content, attempt: Int) {
        videoView.postDelayed({
            if (released || content !== target) return@postDelayed
            val texture = videoView.videoSurfaceView as? TextureView
            val size = target.player?.videoSize
            if (texture != null && size != null && size.width > 0 && size.height > 0 &&
                texture.width > 0 && texture.height > 0
            ) {
                val videoRatio = size.height / (size.width * size.pixelWidthHeightRatio)
                val viewRatio = texture.height / texture.width.toFloat()
                // the view takes the video's shape one layout pass after the size is known
                if (abs(viewRatio - videoRatio) <= videoRatio * 0.02f) {
                    savePoster(target, texture, viewRatio)
                    finishCapture(target)
                    return@postDelayed
                }
            }
            if (attempt < CAPTURE_ATTEMPTS) capturePoster(target, attempt + 1)
            else finishCapture(target)
        }, CAPTURE_DELAY_MS)
    }

    private fun savePoster(target: Content, texture: TextureView, ratio: Float) {
        val width = texture.width.coerceAtMost(MAX_POSTER_WIDTH)
        val bitmap = runCatching { texture.getBitmap(width, (width * ratio).toInt()) }
            .getOrNull() ?: return
        if (isMostlyBlack(bitmap)) return
        val albumId = target.video.albumId
        posters.put(albumId, bitmap)
        postersMissing.remove(albumId)
        if (!target.hasPoster) {
            posterView.alpha = 0f // the video is already showing this frame
            posterView.setImageBitmap(bitmap)
            applyCanvasFraming()
            target.frame = bitmap
        }
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                AlbumDetailsFragment.sharedStorePoster(context, albumId, bitmap, ratio)
            }
        }
    }

    private fun finishCapture(target: Content) {
        target.captured = true
        invalidate()
    }

    private fun isMostlyBlack(bitmap: Bitmap): Boolean {
        val stepX = (bitmap.width / 12).coerceAtLeast(1)
        val stepY = (bitmap.height / 12).coerceAtLeast(1)
        var sum = 0L
        var count = 0
        for (y in 0 until bitmap.height step stepY) {
            for (x in 0 until bitmap.width step stepX) {
                val c = bitmap.getPixel(x, y)
                sum += (Color.red(c) + Color.green(c) + Color.blue(c)) / 3
                count++
            }
        }
        return count == 0 || sum / count < 8
    }

    // ------------------------------------------------------------------ player

    private fun needsSync(): Boolean {
        val want = wanted
        val have = content
        if (have != null && want != null && have.video.sameAs(want)) {
            // same video, but its player was freed (we were paused)
            return awake() && have.player == null && !have.broken
        }
        // the content is only changed while it is completely invisible
        if (videoLevel > 0f) return false
        if (have != null && want == null) return true
        return awake() && want != null
    }

    private fun syncContent() {
        if (!needsSync()) return
        val want = wanted
        var have = content
        if (have == null || want == null || !have.video.sameAs(want)) {
            releaseContent()
            if (want == null || !awake()) return
            have = Content(want)
            content = have
            showPoster(have)
            loadPoster(want.albumId)
        }
        startPlayer(have)
    }

    private fun updatePlayback() {
        val have = content ?: return
        val player = have.player ?: return
        // held on the first frame until it is saved and the poster has fully dissolved into it
        // never while the player is closed: the video is hidden then, decoding it is wasted
        val play = awake() && sheetProgress > 0f && (!queueOpen || videoLevel > 0f) &&
            have.captured && posterView.alpha == 0f
        if (player.playWhenReady != play) player.playWhenReady = play
    }

    private fun startPlayer(target: Content) {
        // Small buffers: the clip is short, muted and looped.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2_000, 10_000, 500, 1_000)
            .build()
        // A fresh player for every video: a late event from the previous one can never be
        // mistaken for the new video's first frame.
        val exo = ExoPlayer.Builder(context).setLoadControl(loadControl).build()
        exo.volume = 0f
        exo.repeatMode = Player.REPEAT_MODE_ONE
        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .setMaxVideoSize(1080, 1920)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        exo.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (content !== target || target.player !== exo || target.hasFrame) return
                target.hasFrame = true
                if (target.hasPoster) finishCapture(target) else capturePoster(target, 1)
                invalidate()
            }

            override fun onVideoSizeChanged(size: androidx.media3.common.VideoSize) {
                if (content === target && target.player === exo) {
                    applyCanvasFraming()
                    invalidate() // the container may need another height
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (content === target && target.player === exo) onVideoFailed(target, error)
            }
        })
        target.player = exo
        target.hasFrame = false
        target.captured = false
        exo.playWhenReady = false
        videoView.player = exo
        val dataSource = AlbumDetailsFragment.sharedCacheFactory(context)
        val item = MediaItem.fromUri(target.video.url)
        // Apple's album video is HLS; a Canvas is a plain mp4
        val source = if (isCanvasKey(target.video.albumId)) {
            ProgressiveMediaSource.Factory(dataSource).createMediaSource(item)
        } else {
            HlsMediaSource.Factory(dataSource).createMediaSource(item)
        }
        exo.setMediaSource(source)
        exo.prepare()
    }

    private fun onVideoFailed(target: Content, error: PlaybackException) {
        target.broken = true
        val albumId = target.video.albumId
        val canvas = isCanvasKey(albumId)
        val deadLink = error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        // A dead link (404/403) is forgotten so it gets fetched again next time.
        // Network errors keep the entry: the video may still be playable later/offline.
        if (deadLink) {
            val owner = target.video.song
            if (canvas && owner != null) {
                canvasResolver.forget(owner.title, owner.artistName, owner.albumName)
            } else if (!canvas) {
                AlbumDetailsFragment.sharedForget(context, albumId)
            }
            posters.remove(albumId)
        }
        // With a saved frame and only a network problem, the poster fades back in and stays as
        // the cover. Otherwise everything fades out (if visible) and is then freed.
        if (!target.hasPoster || deadLink) {
            target.dead = true
            failedAlbums.add(albumId)
            song?.let { current ->
                if (canvas) {
                    // the song falls back to its album video, when it has one
                    if (wanted?.sameAs(target.video) == true) {
                        wanted = null
                        select(current)
                    }
                } else if (current.albumId == albumId || wanted?.sameAs(target.video) == true) {
                    failedAlbums.add(current.albumId)
                    wanted = null // the cover comes back
                }
            }
        }
        invalidate()
    }

    private fun releasePlayer() {
        val have = content ?: return
        val player = have.player ?: return
        have.player = null
        have.hasFrame = false
        have.captured = false
        videoView.player = null
        player.release()
    }

    private fun releaseContent() {
        releasePlayer()
        content = null
        posterView.alpha = 0f
        posterView.setImageDrawable(null)
    }

    private fun readEnabled(): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean(PREF_KEY, true)

    private fun readCanvasEnabled(): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean(CANVAS_PREF_KEY, false)

    // ------------------------------------------------------------------ mini player <-> full

    // While the sheet opens, the WHOLE cover (video + fade) is scaled down uniformly to the mini
    // player's artwork and grows with the drag until it is 1:1 (Apple Music style). A centered
    // window (the outline) keeps it a rounded square at rest and opens it to the full cover.
    private val reveal = Rect()
    private val miniRect = Rect() // mini artwork, relative to the container's layout origin
    private var hasMiniRect = false
    private var revealRadius = 0f
    private val loc = IntArray(2)
    private val loc2 = IntArray(2)
    private var sheetProgress = 1f
    private var miniCard: View? = null
    private var morphActive = false

    /**
     * [p]: 0 = mini player, 1 = fully open. [miniCard]: the mini player's artwork card, used to
     * start the video exactly where that card is (may be null).
     */
    fun applySheetProgress(p: Float, miniCard: View?) {
        sheetProgress = p
        this.miniCard = miniCard
        val collapsed = p <= 0f
        if (collapsed != wasCollapsed) {
            wasCollapsed = collapsed
            container.removeCallbacks(idleRelease)
            if (collapsed) container.postDelayed(idleRelease, IDLE_RELEASE_MS) else wake()
        }
        applySheetMorph()
    }

    // ------------------------------------------------------------------ idle
    //
    // Out of the app, or with the player closed (mini player only), the video is not shown, so
    // nothing may run for it: it is paused at once, and after IDLE_RELEASE_MS the decoder and the
    // network are freed (the poster stays). A song change meanwhile does no lookup or download.
    // Opening the player wakes everything up again.

    private var idleCollapsed = false
    private var wasCollapsed = false
    private var selectPending = false

    private fun awake() = resumed && !idleCollapsed

    private val idleRelease = Runnable {
        if (released || !resumed || sheetProgress > 0f) return@Runnable
        idleCollapsed = true
        if (lookupJob?.isActive == true) selectPending = true
        lookupJob?.cancel()
        lookupJob = null
        val have = content
        if (have != null) {
            if (have.hasPoster) {
                releasePlayer()
                posterView.alpha = 1f
            } else {
                releaseContent()
                videoLevel = 0f
            }
        }
        invalidate()
    }

    private fun wake() {
        idleCollapsed = false
        if (selectPending && resumed) {
            selectPending = false
            song?.let { select(it) }
        }
        updatePlayback()
        invalidate()
    }

    private fun applySheetMorph() {
        if (queueMorphMode) {
            morphActive = true
            hideGhost()
            applyQueueMorph()
            return
        }
        val p = sheetProgress
        val card = miniCard
        val w = container.width
        val h = container.height
        val density = container.resources.displayMetrics.density
        morphActive = isFull || container.alpha > 0f

        // Remember where the mini card is, relative to the container's LAYOUT origin (its parent's
        // screen position + left/top, so our own scale/translation never feed back into it).
        // Only while the card is shown: afterwards the remembered rect is used.
        val parent = container.parent as? View
        if (card != null && card.width > 0 && card.isShown && parent != null && w > 0) {
            parent.getLocationOnScreen(loc)
            card.getLocationOnScreen(loc2)
            val l = loc2[0] - loc[0] - container.left
            val t = loc2[1] - loc[1] - container.top
            miniRect.set(l, t, l + card.width, t + card.height)
            hasMiniRect = true
        }

        if (!morphActive || p >= 1f || w == 0 || h == 0) {
            hideGhost()
            if (container.scaleX != 1f || container.translationX != 0f || container.translationY != 0f) {
                container.scaleX = 1f
                container.scaleY = 1f
                container.translationX = 0f
                container.translationY = 0f
            }
            if (!reveal.isEmpty) {
                reveal.setEmpty()
                container.invalidateOutline()
            }
            return
        }
        if (!hasMiniRect) {
            val s = (36f * density).toInt()
            val m = (10f * density).toInt()
            miniRect.set(m, m, m + s, m + s)
            hasMiniRect = true
        }
        // same easing family as the choreographer's artwork: steady, lands with the sheet
        val t = p.coerceIn(0f, 1f)
        val e = 1f - Math.pow((1f - t).toDouble(), 1.25).toFloat()
        fun lerp(a: Float, b: Float) = a + (b - a) * e

        val cardW = miniRect.width().toFloat()
        val cardH = miniRect.height().toFloat()
        val s0 = cardW / w // the whole cover fits the card's width
        val s = lerp(s0, 1f)

        // Visible window in the container's own (unscaled) coordinates: a centered slice that is
        // exactly the card's shape at rest, opening up to the whole cover.
        val winH0 = cardH / s0
        val top0 = (h - winH0) / 2f
        val winTop = lerp(top0, 0f)
        val winBottom = lerp(top0 + winH0, h.toFloat())
        reveal.set(0, winTop.toInt(), w, winBottom.toInt())
        revealRadius = lerp(9f * density, 0f) / s // outline is scaled with the view

        container.scaleX = s
        container.scaleY = s
        // the window's top-left lands on the card's top-left at rest, on (0, 0) when open
        container.translationX = lerp(miniRect.left.toFloat(), 0f)
        container.translationY = lerp(miniRect.top.toFloat(), 0f) - winTop * s
        container.invalidateOutline()
        morphEase = e
        updateGhost(t)
    }

    // ------------------------------------------------------------------ transition overlay
    //
    // The video lives inside the player fragment, whose alpha only reaches 1 a little way into
    // the drag, and the mini player (card, glass) is drawn above it. So at the start of the drag
    // the video was barely visible while the mini card faded away: it looked like the picture
    // faded in one place and the video appeared in another.
    //
    // Fix: during the drag the video's first frame is drawn by an overlay in the sliding panel
    // (above the mini player), with EXACTLY the container's transform, window and corner. It
    // takes over from the mini card in the first few percent, then dissolves into the real video
    // (same geometry underneath) once the player is fully opaque.

    private var ghost: ImageView? = null
    private var ghostPanel: FrameLayout? = null
    private var ghostBitmap: Bitmap? = null
    // the mini player's artwork, drawn inside the overlay so both move as one picture
    private var ghostCover: Drawable? = null
    private var ghostCoverAlpha = 0f
    private var morphEase = 0f
    private val ghostParentLoc = IntArray(2)
    private val ghostPanelLoc = IntArray(2)

    private fun findPanel(): FrameLayout? {
        var v: View? = container
        while (v != null) {
            if (v.id == R.id.slidingPanel) return v as? FrameLayout
            v = v.parent as? View
        }
        return null
    }

    private fun smooth(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun createGhost(panel: FrameLayout): ImageView {
        val view = object : AppCompatImageView(panel.context) {
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                drawGhostCover(canvas)
            }
        }.apply {
            scaleType = ImageView.ScaleType.CENTER_CROP // same as the poster / video (zoom)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            pivotX = 0f
            pivotY = 0f
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) {
                    if (reveal.isEmpty) o.setRect(0, 0, v.width, v.height)
                    else o.setRoundRect(reveal, revealRadius)
                    o.alpha = 0.55f * morphEase // strength of the shadow
                }
            }
        }
        panel.addView(view, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.START))
        ghost = view
        ghostPanel = panel
        return view
    }

    /** Center-crops the mini artwork into the visible window of the overlay. */
    private fun drawGhostCover(canvas: Canvas) {
        val cover = ghostCover ?: return
        if (ghostCoverAlpha <= 0f || reveal.isEmpty) return
        val iw = cover.intrinsicWidth.takeIf { it > 0 } ?: reveal.width()
        val ih = cover.intrinsicHeight.takeIf { it > 0 } ?: reveal.height()
        val scale = max(reveal.width() / iw.toFloat(), reveal.height() / ih.toFloat())
        val w = (iw * scale).toInt()
        val h = (ih * scale).toInt()
        val left = reveal.centerX() - w / 2
        val top = reveal.centerY() - h / 2
        cover.setBounds(left, top, left + w, top + h)
        cover.alpha = (ghostCoverAlpha * 255f).toInt()
        canvas.save()
        canvas.clipRect(reveal)
        cover.draw(canvas)
        canvas.restore()
    }

    private fun updateGhost(p: Float) {
        val bitmap = content?.frame
        val parent = container.parent as? View
        val panel = ghostPanel ?: findPanel()
        if (bitmap == null || parent == null || panel == null || !isFull ||
            p <= 0f || p >= 1f || container.width == 0 || container.height == 0
        ) {
            hideGhost()
            return
        }
        val view = ghost ?: createGhost(panel)
        val w = container.width
        val h = container.height
        if (view.width != w || view.height != h) {
            val lp = view.layoutParams as FrameLayout.LayoutParams
            lp.width = w
            lp.height = h
            view.layoutParams = lp
            view.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
            )
            view.layout(0, 0, w, h)
        }
        if (ghostBitmap !== bitmap) {
            view.setImageBitmap(bitmap)
            ghostBitmap = bitmap
        }
        frameImage(view, bitmap, w, h)

        // the container's own transform, expressed in the panel's coordinates
        parent.getLocationOnScreen(ghostParentLoc)
        panel.getLocationOnScreen(ghostPanelLoc)
        view.translationX =
            (ghostParentLoc[0] - ghostPanelLoc[0] + container.left) + container.translationX
        view.translationY =
            (ghostParentLoc[1] - ghostPanelLoc[1] + container.top) + container.translationY
        view.scaleX = container.scaleX
        view.scaleY = container.scaleY
        view.invalidateOutline()

        val arrive = smooth(p / GHOST_IN_END)
        val leave = 1f - smooth((p - GHOST_OUT_START) / (GHOST_OUT_END - GHOST_OUT_START))
        val card = miniCard
        if (ghostCover == null && card != null && card.width > 0 && card.height > 0) {
            val image = (card as? ViewGroup)?.getChildAt(0) as? ImageView
            var source = image?.drawable
            // a cover that has just crossfaded in is wrapped: the last layer is the new picture
            if (source is TransitionDrawable) source = source.getDrawable(source.numberOfLayers - 1)
            // a copy, so its bounds and alpha don't touch the mini player's own picture
            ghostCover = source?.constantState?.newDrawable(card.resources)?.mutate()
        }
        // starts as the mini artwork and turns into the video frame while already moving
        ghostCoverAlpha = if (ghostCover != null) 1f - arrive else 0f
        view.alpha = if (ghostCover != null) leave else arrive * leave
        view.invalidate()
        view.visibility = View.VISIBLE
        // above the mini player (GlassHelper gives it 9dp) like the square artwork's ghost
        view.elevation = GHOST_Z_DP * density(view) + 8f * density(view) * morphEase
        view.bringToFront()

        // the card stays still, so it must not show next to the moving overlay
        if (card != null && (ghostCover != null || arrive >= 1f)) {
            if (card.alpha != 0f) card.alpha = 0f
            ghostCard = card
        } else {
            restoreGhostCard()
        }
    }

    private var ghostCard: View? = null

    private fun restoreGhostCard() {
        ghostCard?.alpha = 1f
        ghostCard = null
    }

    private fun hideGhost() {
        ghost?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
        restoreGhostCard()
        ghostCover = null
    }

    private fun density(v: View) = v.resources.displayMetrics.density

    // ------------------------------------------------------------------ video <-> small cover

    private var queueTarget: Rect? = null // small cover's rect (container's parent coordinates)
    private var queueMorphMode = false
    private var queueMorph = 0f // time 0 = full cover .. 1 = small cover

    private fun endQueueMorph(cancelled: Boolean) {
        queueMorphMode = false
        // open: the video is hidden behind the small cover; closed: it is the cover again
        videoLevel = if (queueOpen || cancelled) 0f else 1f
        if (cancelled && !queueOpen) coverLevels.clear()
        applySheetMorph()
        invalidate()
    }

    /**
     * Where the video is between the full cover (0) and the small cover (1), for the time [t]
     * (0 = full cover .. 1 = small cover). The cover pager moves with DecelerateInterpolator(1.6)
     * in BOTH directions (fast first, gentle landing), so the video has to do the same when it
     * flies back: running the opening curve backwards would be slow first and fast at the end,
     * the video would lag behind the cover and the picture would seem to grow twice.
     */
    private fun morphPosition(opening: Boolean, t: Float): Float {
        val x = t.coerceIn(0f, 1f).toDouble()
        return if (opening) 1f - Math.pow(1.0 - x, 3.2).toFloat() // decelerates towards 1
        else Math.pow(x, 3.2).toFloat() // decelerates towards 0
    }

    /** Same geometry as the mini player morph, but the end is the small cover's rect. */
    private fun applyQueueMorph() {
        val target = queueTarget ?: return
        val w = container.width
        val h = container.height
        if (w == 0 || h == 0 || target.width() <= 0) return
        val density = container.resources.displayMetrics.density
        val e = morphPosition(queueOpen, queueMorph)
        fun lerp(a: Float, b: Float) = a + (b - a) * e

        val s1 = target.width().toFloat() / w
        val s = lerp(1f, s1)
        val winH1 = target.height() / s1 // the slice of the video that fits the small cover
        val top1 = (h - winH1) / 2f
        val winTop = lerp(0f, top1)
        val winBottom = lerp(h.toFloat(), top1 + winH1)
        reveal.set(0, winTop.toInt(), w, winBottom.toInt())
        revealRadius = lerp(0f, QUEUE_CORNER_DP * density) / s // the outline is scaled with the view

        container.scaleX = s
        container.scaleY = s
        container.translationX = lerp(0f, (target.left - container.left).toFloat())
        container.translationY = lerp(0f, (target.top - container.top).toFloat()) - winTop * s
        container.invalidateOutline()
    }

    // Last: everything it touches must already be initialised
    init {
        // No black shutter before a video's first frame
        videoView.setShutterBackgroundColor(Color.TRANSPARENT)
        posterView.alpha = 0f
        posterView.bringToFront()
        container.alpha = 0f
        container.pivotX = 0f
        container.pivotY = 0f
        container.clipToOutline = true
        container.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) {
                if (reveal.isEmpty) o.setRect(0, 0, v.width, v.height)
                else o.setRoundRect(reveal, revealRadius)
            }
        }
        container.addOnAttachStateChangeListener(attachListener)
        // a Canvas is framed for the container's size: do it again when that changes
        container.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) applyCanvasFraming()
        }
        if (container.isAttachedToWindow) attachListener.onViewAttachedToWindow(container)
        covers.onCoverPagesChanged = { invalidate() }
    }

    companion object {
        /** SharedPreferences key (boolean, default true) for the settings switch. */
        const val PREF_KEY = "animated_cover_enabled"
        /** Share of the cropped part of a Canvas that is cut from the top (0.5 = centred, 0 = nothing). */
        const val CANVAS_TOP_CROP = 0.2f

        const val CANVAS_PREF_KEY = "spotify_canvas_enabled"

        // The key of a song's Canvas video: negative, so it never meets an album id (>= 0) or -1
        private const val CANVAS_KEY_OFFSET = 10L
        private fun canvasKey(song: Song): Long = -song.id - CANVAS_KEY_OFFSET
        private fun isCanvasKey(key: Long): Boolean = key <= -CANVAS_KEY_OFFSET

        // videoLevel 0 -> 1: first half the cover leaves, second half the video arrives
        private const val VIDEO_IN_MS = 520f
        private const val VIDEO_OUT_MS = 380f

        // a cover appearing (or leaving) on its own, with no video involved
        private const val COVER_FADE_MS = 240f

        // how long a known video may keep the stage empty before the cover is shown instead
        private const val GRACE_MS = 1_000L

        private const val MAX_FRAME_MS = 32L

        private const val POSTER_FADE_MS = 200f
        private const val CAPTURE_DELAY_MS = 48L
        private const val CAPTURE_ATTEMPTS = 5
        private const val MAX_POSTER_WIDTH = 1080

        // the player closed for this long: the decoder and the network are freed
        private const val IDLE_RELEASE_MS = 15_000L

        // video <-> small cover (queue / lyrics): as long as the pager's own 350ms shrink
        private const val QUEUE_MORPH_MS = 350f
        private const val QUEUE_CORNER_DP = 8f

        // overlay: arrives over the mini card within the first 5% of the sheet's travel, stays
        // until the player is fully opaque, then dissolves into the real video by 60%
        private const val GHOST_IN_END = 0.05f
        private const val GHOST_OUT_START = 0.25f
        private const val GHOST_OUT_END = 0.60f
        private const val GHOST_Z_DP = 14f // must stay above the 9dp of the mini player
    }
}
