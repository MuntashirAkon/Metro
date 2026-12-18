package code.name.monkey.retromusic.fragments.artists

import code.name.monkey.retromusic.views.GlassHelper
import code.name.monkey.retromusic.views.GlassLayer
import code.name.monkey.retromusic.views.GlassPopupMenu
import android.widget.FrameLayout
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.LruCache
import android.util.TypedValue
import android.view.Menu
import android.view.MenuItem
import android.view.animation.Animation
import android.view.animation.AnimationUtils
import android.view.animation.PathInterpolator
import android.view.View
import android.widget.ImageView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavOptions
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import code.name.monkey.retromusic.EXTRA_ALBUM_ID
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.util.EdgePageColor
import code.name.monkey.retromusic.util.PageTone
import code.name.monkey.retromusic.util.ensureSharedPageGround
import code.name.monkey.retromusic.adapter.album.HorizontalAlbumAdapter
import code.name.monkey.retromusic.adapter.song.SimpleSongAdapter
import code.name.monkey.retromusic.databinding.FragmentArtistDetailsBinding
import code.name.monkey.retromusic.dialogs.AddToPlaylistDialog
import code.name.monkey.retromusic.extensions.*
import code.name.monkey.retromusic.fragments.base.AbsMainActivityFragment
import code.name.monkey.retromusic.glide.RetroGlideExtension
import code.name.monkey.retromusic.glide.RetroGlideExtension.artistImageOptions
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.helper.SortOrder
import code.name.monkey.retromusic.interfaces.IAlbumClickListener
import code.name.monkey.retromusic.model.Album
import code.name.monkey.retromusic.model.Artist
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.repository.RealRepository
import code.name.monkey.retromusic.util.*
import code.name.monkey.retromusic.views.TintableToolbar
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import code.name.monkey.retromusic.animatedcover.AppleArtistArtResolver
import code.name.monkey.retromusic.animatedcover.ArtistVideoStore
import code.name.monkey.retromusic.fragments.albums.AlbumDetailsFragment
import android.view.TextureView
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.HlsMediaSource
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import kotlinx.coroutines.Job
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import com.google.android.material.shape.MaterialShapeDrawable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.get
import java.util.*

private const val FADE_START_FRACTION = 0.42f
private const val SEE_ALL_ALPHA = 0x99 // ~60%
private const val TOOLBAR_ICON_ALPHA = 0xCC // ~80% - شفافية أقل من قبل للسهم ونقط المنيو
private const val BIOGRAPHY_GLASS_CORNER_DP = 20 // كانت 12، وبعدها 28 (كتير)
private const val SONGS_PREVIEW_COUNT = 6
// أول كام أغنية بتتبند فورًا مع بداية الدخول، والباقي بعد ما الأنيميشن يخلص (زي VISIBLE_SONGS_IMMEDIATE في صفحة الألبوم)
private const val SONGS_IMMEDIATE = 5
private const val ENTER_SETTLE_FALLBACK_MS = 700L

// أقصى مدة نستنى فيها الصورة + اللون + المحتوى قبل ما الأنيميشن يبدأ.
// الصفحة بتتبني كلها وهي متأجلة (مش ظاهرة)، وبعدين الحركة تبدأ على صفحة كاملة،
// فمفيش عنصر بيظهر متأخر. لو اتأخر حاجة عن المهلة دي الحركة بتبدأ برضه
// (الصورة بتظهر بـ fade).
private const val RELEASE_DEADLINE_MS = 350L

// مدة ظهور الصورة المتأخرة / تحول اللون.
private const val HEADER_FADE_MS = 160L
private const val POSTER_CAPTURE_ATTEMPTS = 4

// أقصى ضلع للصورة بالبكسل (كان 2048). الصورة بتتعرض بعرض الشاشة بس، فأكتر من
// كده فك وذاكرة وtexture زيادة من غير فرق في الشكل، وبيقلل استخراج الألوان.
private const val MAX_IMAGE_SIDE_PX = 1200

// FastOutSlowIn - نفس الـ easing الافتراضي بتاع tween() في Compose.
private val ENTER_EASING = PathInterpolator(0.4f, 0f, 0.2f, 1f)

abstract class AbsArtistDetailsFragment : AbsMainActivityFragment(R.layout.fragment_artist_details),
    IAlbumClickListener {
    private var _binding: FragmentArtistDetailsBinding? = null
    private val binding get() = _binding!!

    abstract val detailsViewModel: ArtistDetailsViewModel
    abstract val artistId: Long?
    abstract val artistName: String?
    private lateinit var artist: Artist
    private lateinit var songAdapter: SimpleSongAdapter
    private lateinit var albumAdapter: HorizontalAlbumAdapter
    private lateinit var singlesAdapter: HorizontalAlbumAdapter
    private lateinit var appearsOnAdapter: HorizontalAlbumAdapter
    private var forceDownload: Boolean = false

    // النقطة التلاتة الحقيقية (overflow icon) بتاعة الـ Toolbar بنخفيها ونحط
    // ImageView إحنا عليها بدالها، عشان نتحكم في لونها بنفس الطريقة بالظبط
    // اللي شغالة تمام مع سهم الرجوع (DrawableCompat.setTint على Drawable
    // إحنا عاملينه mutate)، بدل الاعتماد على toolbar.setOverflowIconTint()
    // اللي بيترجع للون الافتراضي في ظروف معينة مش واضحة (شوف setUpCustomOverflowIcon).
    private var customOverflowIcon: ImageView? = null

    // آخر لون اتحسب لأيقونات التولبار. بنحفظه عشان أيقونة النقط بتتبني متأخر (view.post)،
    // فلو اللون اتطبق قبل ما تتبني (زي لما نرجع للصفحة والألوان جاهزة من الكاش) نطبقه عليها أول ما تتبني.
    private var currentToolbarIconColor: Int? = null

    // الصفحة دي بتدير التولبار والمنيو بتاعتها بنفسها بالكامل (توولبار محلي
    // مش الـ Action Bar المشترك)، فمفيش داعي تتسجل كـ MenuProvider على
    // الـ MenuHost بتاع الـ Activity زي باقي فراجمنتات AbsMainActivityFragment
    // (شوف الشرح في AbsMainActivityFragment.registersMenuProvider).
    override val registersMenuProvider: Boolean = false

    // بتتحط true لحظة ما زرار الرجوع في التولبار يتدوس. مبقاش فيه listener بيقرأها (الستاتس بار
    // بقى بيتدار بـ registerStatusBar/releaseStatusBar زي صفحة الألبوم)، وسايبينها للتتبع بس.
    private var isExitingViaBack: Boolean = false
    
    private var dominantBackgroundColor: Int = Color.BLACK
    // حالة الستاتس بار (نفس منطق صفحة تفاصيل الألبوم): الصفحة بتسجّل نفسها لما الـ view يتبني،
    // ومبتلوّنش الستاتس بار إلا وهي مسجّلة، وبترجّع اللون الأصلي فورًا أول ما الخروج يبدأ.
    private var statusBarRegistered = false
    private var navEntry: NavBackStackEntry? = null
    private var cachedBitmap: Bitmap? = null
    private var cachedGradientStops: IntArray? = null
    private var hasExtractedColors: Boolean = false
    private var glassPageColor: Int? = null
    // بنفصّل بداية الأنيميشن عن الـ layout pass الكامل بتاع الصفحة، عشان
    // قايمة الأغاني (RecyclerView جوه NestedScrollView بارتفاع wrap_content)
    // بتاخد وقت measure أطول كل ما الأغاني زادت، وكانت هي اللي فعليًا بتأخر
    // startPostponedEnterTransition() مش استخراج اللون. بنبدأ الأنيميشن أول
    // ما الهيدر (الصورة واللون) يبقوا جاهزين بس.
    private var transitionStarted: Boolean = false

    // الأنيميشن بيبدأ لما الاتنين يجهزوا: الهيدر (الصورة + اللون) والمحتوى (الأغاني
    // وقوائم الألبومات). كل ده بيتبني والصفحة لسه متأجلة، يعني قبل أول فريم من الحركة.
    private var headerReady: Boolean = false
    private var contentReady: Boolean = false

    // true لما أنيميشن الدخول يخلص. الشغل التقيل (باقي صفوف الأغاني) بيتأجل لحد كده - نفس باترن صفحة الألبوم.
    private var enterSettled: Boolean = false
    private val settledCallbacks = mutableListOf<() -> Unit>()

    // بيزيد مع كل applySongsPreview، فالتحميل المتأخر لباقي الصفوف مبيكتبش فوق قايمة أحدث (ترتيب اتغير مثلًا).
    private var songsPreviewVersion: Int = 0

    // آخر بيانات اتحسبت للصفحة دي، محفوظة على الـ Fragment instance نفسه (مش الـ view). لما الـ view بتتبني
    // من جديد وإحنا راجعين من ألبوم/صفحة تانية، بنعرض البيانات دي فورًا كاملة من غير تحميل مقسّم -
    // من غير الكاش ده كان بيظهر أول كام أغنية وبعدين الباقي (نفس مشكلة صفحة الألبوم عند الرجوع).
    private var instanceDisplayData: ArtistDisplayData? = null
    private var instanceDataKey: String? = null
    private var instanceDataSignature: Int = 0
    private var backgroundAnimator: ValueAnimator? = null

    // Apple Music extras for the header: the artist's logo, a looping video, and the colour of
    // the video's first picture (which then replaces the colour taken from the photo)
    private var appleArtJob: Job? = null
    private var artistPlayer: ExoPlayer? = null
    // key of this artist in ArtistVideoStore (offline video + first-frame poster)
    private var videoKey: String? = null
    private var appleVideoColor: Int? = null
    // موضع أسفل اسم الفنان بالنسبة لأعلى الـ NestedScrollView كله (مش بالنسبة
    // لأبوه المباشر بس)، محسوب مرة واحدة ومتخزن هنا. ده اللي كان ناقص: كنا
    // بنستخدم artistTitle.bottom اللي بيرجع قيمة بالنسبة لأبوه المباشر (اللي هو
    // LinearLayout صغير لف حوالين النص بس)، مش بالنسبة للسكرول كله، فكانت
    // القيمة صغيرة جدًا وبالتالي البار كان بيظهر بمجرد أول سحب بسيط
    private var artistTitleBottomInScrollContent: Int = -1

    private data class ArtistDisplayData(
        val songs: List<Song>,
        val albums: List<Album>,
        val singles: List<Album>,
        val appearsOn: List<Album>
    )

    companion object {
        // كاش لآخر فنان اتفتحت صفحته - سلوت واحد بس، وبيتبدل تلقائيًا لما فنان
        // تاني يتفتح. لو رجعت لنفس الفنان قبل ما تفتح فنان غيره، الصفحة بتظهر
        // فورًا من غير أي تحميل صورة/حساب ألوان/بايندنج قوائم تاني.
        //
        // المفتاح هو detailsViewModel.cacheKey (نوع الصفحة + id/اسم) مش
        // artist.id لوحده، لأن صفحات الـ Album Artist والـ Multi Artist ممكن
        // ids بتاعتها تتكرر أو تتعارض مع بعض.
        //
        // الصورة/الألوان (lastVisitedKey) وبيانات القوائم (lastVisitedDataKey)
        // ليهم مفتاحين منفصلين لأنهم بيتحدثوا في أوقات مختلفة (استخراج الألوان
        // async) - لو اتشاركوا في مفتاح واحد ممكن نعرض قوائم فنان تاني.
        private var lastVisitedKey: String? = null
        private var lastVisitedDataKey: String? = null
        private var lastVisitedDataSignature: Int = 0
        private var lastVisitedBitmap: Bitmap? = null
        private var lastVisitedGradientStops: IntArray? = null
        private var lastVisitedDominantColor: Int = Color.BLACK
        private var lastVisitedDisplayData: ArtistDisplayData? = null

        // لون كل فنان اتفتح قبل كده (مش بس آخر واحد) - زي AlbumDetailsCache في
        // صفحة الألبوم. بيخلي الصفحة تفتح بلونها الصح من أول فريم حتى لو الصورة
        // لسه بتتحمل، فمفيش قفزة لون ولا انتظار.
        private val colorCache = LruCache<String, Int>(32)

        // حالة الستاتس بار الأصلية (قبل ما أي صفحة تفاصيل تلوّنه)، مشتركة بين كل نسخ الصفحة دي.
        // بتتحفظ مرة واحدة ومبتترجّعش غير لما آخر صفحة تفاصيل تتقفل ونخرج لشاشة عادية (زي قايمة الفنانين).
        // baseStatusBarAssumed = true لو القيمة دي مفترضة (جايين من صفحة تفاصيل تانية) مش مقروءة فعلًا.
        private var baseStatusBarLight: Boolean? = null
        private var baseStatusBarAssumed = false
        private var detailPagesAlive = 0
    }

    private val savedSongSortOrder: String
        get() = PreferenceUtil.artistDetailSongSortOrder

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // الأنيميشن بقى متحكم فيه من الـ NavOptions بتاعة الـ navigate() اللي
        // بيفتح الصفحة دي (نفس anim resources بتاعة ArtistAllSongsFragment:
        // nav_slide_in_right/out_left/in_left/out_right) - مش من Fragment
        // Transition framework. فمفيش داعي لـ MaterialContainerTransform هنا.
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // لازم تتحط هنا (onViewCreated) مش onCreate: onCreate بيتنده مرة واحدة
        // بس طول عمر الـ Fragment instance، لكن onViewCreated بيتنده تاني كل
        // مرة الـ view بتتبني من جديد - وده اللي بيحصل بالظبط لما نرجع من
        // AlbumDetailsFragment (الـ view بتاعت الصفحة دي بتتدمر لما تتغطى
        // وبتتبني تاني لما تظهر). زي ArtistAllSongsFragment بالظبط، محتاجينها
        // عشان الصفحة دي تقيلة (تحميل صورة + استخراج لون + بناء 4 قوائم)
        // والـ Main Thread بيكون مشغول وقت ما الـ View Animation المفروض تشتغل،
        // فالحركة كانت بتتقطع أو تختفي خالص.
        postponeEnterTransition()
        headerReady = false
        contentReady = false
        enterSettled = false
        settledCallbacks.clear()

        _binding = FragmentArtistDetailsBinding.bind(view)
        registerStatusBar()
        navEntry = runCatching { findNavController().currentBackStackEntry }.getOrNull()
        // أرضية Square المشتركة ورا كل الصفحات (شوف PageGround.kt)
        ensureSharedPageGround()

        // لو راجعين لنفس آخر فنان اتفتحت صفحته، لونه جاهز في الكاش - بنطبقه
        // قبل أول رسم عشان الخلفية ماتبانش رمادي/محايدة لحظة وبعدين تتغير.
        if (!hasExtractedColors &&
            lastVisitedKey == detailsViewModel.cacheKey &&
            lastVisitedGradientStops != null
        ) {
            dominantBackgroundColor = lastVisitedDominantColor
            hasExtractedColors = true
        }
        // فنان اتفتح قبل كده (غير آخر واحد): لونه معروف حتى لو صورته مش في الكاش.
        val knownColor: Int? = if (!hasExtractedColors) colorCache.get(detailsViewModel.cacheKey) else null
        if (knownColor != null) dominantBackgroundColor = knownColor
        val initialColor =
            if (hasExtractedColors || knownColor != null) dominantBackgroundColor else neutralFallbackColor()
        binding.rootLayout.setBackgroundColor(initialColor)

        mainActivity.addMusicServiceEventListener(detailsViewModel)

        val toolbar = binding.toolbar as TintableToolbar
        toolbar.title = null
        // بيبعد اسم الفنان شمال شوية عشان يبقى في نفس موضعه بالظبط زي توولبار
        // صفحة all songs. contentInsetStartWithNavigation لوحدها معملتش فرق،
        // فالمسافة غالبًا جايه من titleMarginStart نفسه.
        toolbar.contentInsetStartWithNavigation = 0
        toolbar.setTitleMarginStart(0)
        // نفس الحكاية بالظبط على الجنب التاني، عشان أيقونة النقط بتاعتنا تلزق
        // على يمين الشاشة بنفس المسافة اللي السهم لازق بيها على الشمال -
        // من غيرها التولبار بيسيب مسافة افتراضية (contentInsetEnd) فبتبان
        // النقط مزحلقة لجنب شوية بدل ما تكون عند الحافة.
        toolbar.contentInsetEndWithActions = 0
        toolbar.setPadding(toolbar.paddingLeft, toolbar.paddingTop, 0, toolbar.paddingBottom)
        toolbar.setNavigationOnClickListener {
            // لازم نصفّر الـ Transition Framework هنا برضه قبل الـ navigateUp():
            // لو المستخدم كان دخل لصفحة ألبوم من هنا قبل كده (onAlbumClick)،
            // بيكون اتحط Hold() على exitTransition/reenterTransition بتوع
            // الـ Fragment ده، ولو رجع تاني هنا من غير ما نصفرهم، الـ Hold()
            // هيفضل عالق على الـ instance ويتعارض مع الـ View Animation
            // (nav_slide_out_right) اللي مفروض تشتغل وقت الرجوع لـ ArtistsFragment
            // - وده اللي بيمنع الأنيميشن من الظهور خالص.
            exitTransition = null
            reenterTransition = null
            isExitingViaBack = true
            findNavController().navigateUp()
        }

        // تضخيم الـ menu (inflateMenu) عملية بطيئة نسبيًا (تحميل XML + أيقونات)،
        // ولو حصلت في نفس فريم فتح الصفحة ممكن تاكل وقت الأنيميشن (Animation
        // legacy بتاخد وقتها من لحظة تنفيذ الـ transaction، مش من أول رسم فعلي)
        // فتبان الصفحة بتفتح على طول من غير حركة. بنأجلها لفريم تاني عشان
        // الأنيميشن ياخد وقته كامل من غير مزاحمة.
        view.post {
            if (_binding == null) return@post
            toolbar.inflateMenu(R.menu.menu_artist_detail)
            setUpSortOrderMenu(toolbar.menu)
            toolbar.setOnMenuItemClickListener { item ->
                handleSortOrderMenuItem(item)
            }
            setUpCustomOverflowIcon(toolbar)
        }

        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(requireActivity().window, false)

        binding.appBarLayout?.let { appBar ->
            ViewCompat.setOnApplyWindowInsetsListener(appBar) { v, insets ->
                val statusBarInsets = insets.getInsets(WindowInsetsCompat.Type.statusBars())
                v.updatePadding(top = statusBarInsets.top)
                // الوضع العرضي: الصورة والمحتوى لازم ينزلوا تحت الستاتس بار والتولبار
                if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
                    val gap = (8 * resources.displayMetrics.density).toInt()
                    binding.artistCoverPane?.updatePadding(top = statusBarInsets.top + actionBarSizePx() + gap)
                    binding.content.updatePadding(top = statusBarInsets.top + actionBarSizePx())
                }
                insets
            }
        }

        // مساحة فاضية تحت المحتوى كله بارتفاع ربع الشاشة تقريبًا
        binding.fragmentArtistContent.bottomSpacer.layoutParams.height =
            resources.displayMetrics.heightPixels / 4
        binding.fragmentArtistContent.bottomSpacer.requestLayout()

        binding.appBarLayout?.alpha = 1f
        binding.toolbar.isClickable = true
        // كان فيه خط أبيض رفيع ظاهر على يمين الصفحة - ده الـ scrollbar الافتراضي
        // بتاع الـ NestedScrollView (طول العصاية بيعكس نسبة المحتوى الظاهر لارتفاع
        // الصفحة كله). مش لازم يبان في التصميم ده.
        binding.content.isVerticalScrollBarEnabled = false

        binding.content.setOnScrollChangeListener(androidx.core.widget.NestedScrollView.OnScrollChangeListener { _, _, scrollY, _, _ ->
            // artistTitle.bottom بيرجع الموضع بالنسبة لأبوه المباشر بس (اللي هو
            // LinearLayout صغير لف حوالين النص)، مش بالنسبة لبداية محتوى السكرول
            // كله - فكانت القيمة دايمًا صغيرة وبيبان البار بمجرد أول سحب. بنحسبها
            // هنا صح مرة واحدة بس (أول سكرول) ونخزنها، لأن الـ layout مش هيتغير.
            if (artistTitleBottomInScrollContent <= 0) {
                val titleLocation = IntArray(2)
                binding.artistTitle.getLocationOnScreen(titleLocation)
                val contentLocation = IntArray(2)
                binding.content.getLocationOnScreen(contentLocation)
                val titleBottomOnScreen = titleLocation[1] + binding.artistTitle.height
                artistTitleBottomInScrollContent = (titleBottomOnScreen - contentLocation[1]) + scrollY
            }

            // ارتفاع الـ appBar نفسه (padding الـ status bar + التولبار) - ده
            // المكان اللي اسم الفنان بيختفي وراه فعليًا وهو بيسكرول لفوق، مش
            // لما يوصل لأعلى الشاشة تمامًا (0). من غير طرح الارتفاع ده كان فيه
            // تأخير: البار كان بيستنى لحد ما الاسم يبقى مختفي بمسافة كمان
            // (بارتفاع الـ appBar) قبل ما يبدأ يظهر.
            val appBarHeight = binding.appBarLayout?.height ?: 0
            val titleBottom = artistTitleBottomInScrollContent - appBarHeight
            if (titleBottom > 0) {
                // نطاق ظهور صغير (32dp محولة صح بالـ density، مش بكسلات خام زي الأول)
                // عشان البار يفضل مخفي تمامًا لحد ما اسم الفنان يوشك يختفي وراه بالظبط،
                // وبعدين يظهر بسرعة بدل ما يتلون بالتدريج طول السحب.
                val fadeWindowPx = (32 * resources.displayMetrics.density).toInt()
                val startFade = titleBottom - fadeWindowPx / 2
                val endFade = titleBottom + fadeWindowPx / 2

                val alphaProgress = when {
                    scrollY <= startFade -> 0f
                    scrollY >= endFade -> 1f
                    else -> (scrollY - startFade).toFloat() / (endFade - startFade)
                }

                val dynamicColor = ColorUtils.setAlphaComponent(dominantBackgroundColor, (alphaProgress * 255).toInt())
                binding.appBarLayout?.setBackgroundColor(dynamicColor)

                // اسم الفنان بيظهر جوه الـ toolbar بس لما البار يكون قرب يبان بالكامل
                if (alphaProgress >= 0.9f) {
                    if (toolbar.title.isNullOrEmpty()) {
                        toolbar.title = binding.artistTitle.text
                    }
                } else {
                    toolbar.title = null
                }
            }
        })


        setupRecyclerView()

        // الـ adapters جاهزة دلوقتي: نطبق اللون المعروف (ألوان النص + الجراديانت)
        // قبل ما الصورة توصل، عشان الصفحة تتحرك بلونها الصح.
        if (knownColor != null) {
            setColors(
                knownColor,
                ArtistPaletteEngine.buildSeamlessGradient(
                    blendColor = knownColor,
                    fadeStart = FADE_START_FRACTION
                )
            )
        }

        detailsViewModel.getArtist().observe(viewLifecycleOwner) {
            showArtist(it)
        }

        detailsViewModel.getBiography().observe(viewLifecycleOwner) { bio ->
            if (bio.isNullOrBlank()) {
                binding.fragmentArtistContent.biographyTitle.visibility = View.GONE
                binding.fragmentArtistContent.biographyCardWrapper.visibility = View.GONE
            } else {
                binding.fragmentArtistContent.biographyTitle.visibility = View.VISIBLE
                binding.fragmentArtistContent.biographyCardWrapper.visibility = View.VISIBLE
                binding.fragmentArtistContent.biographyText.text = bio
                // نرجّعها تتقفل (3 أسطر) كل ما فنان جديد يتحمل
                binding.fragmentArtistContent.biographyText.maxLines = 3
                binding.fragmentArtistContent.biographyMore.text = "More"
            }
        }

        binding.fragmentArtistContent.biographyMore.setOnClickListener {
            val bioText = binding.fragmentArtistContent.biographyText
            val isExpanded = bioText.maxLines > 3
            if (isExpanded) {
                bioText.maxLines = 3
                binding.fragmentArtistContent.biographyMore.text = "More"
            } else {
                bioText.maxLines = Int.MAX_VALUE
                binding.fragmentArtistContent.biographyMore.text = "Less"
            }
        }

        binding.fragmentArtistContent.playAction.setOnClickListener {
            if (::artist.isInitialized) {
                MusicPlayerRemote.openQueue(artist.sortedSongs, 0, true)
            }
        }
        binding.fragmentArtistContent.shuffleAction.setOnClickListener {
            if (::artist.isInitialized) {
                MusicPlayerRemote.openAndShuffleQueue(artist.songs, true)
            }
        }

        binding.fragmentArtistContent.infoAction.setOnClickListener {
            if (::artist.isInitialized) {
                addArtistSongsToPlaylist()
            }
        }

        binding.fragmentArtistContent.seeAllSongs.setOnClickListener {
            if (::artist.isInitialized) {
                // انتقال iOS-style: بنشيل الـ Transition Framework خالص هنا ونستخدم
                // Animation resources كلاسيكية تحاكي push/pop بتاعة UINavigationController:
                // الشاشة الجايه بتغطي الشاشة كلها من اليمين، والشاشة الحالية بتعمل
                // parallax بسيط لليسار وتضلم شوية، والعكس بالظبط وأنت راجع.
                exitTransition = null
                reenterTransition = null

                // "See all" = تفاصيل فوق تفاصيل (زي Square): الصفحتين بيتحركوا 25% (nav_detail_*)
                val navOptions = NavOptions.Builder()
                    .setEnterAnim(R.anim.nav_detail_in_right)
                    .setExitAnim(R.anim.nav_detail_out_left)
                    .setPopEnterAnim(R.anim.nav_detail_in_left)
                    .setPopExitAnim(R.anim.nav_detail_out_right)
                    .build()

                findNavController().navigate(
                    R.id.artistAllSongsFragment,
                    ArtistAllSongsFragment.createBundle(
                        artist, 
                        artist.sortedSongs, 
                        (artistId ?: artistName).toString(),
                        dominantBackgroundColor
                    ),
                    navOptions
                )
            }
        }

        binding.appBarLayout?.statusBarForeground =
            MaterialShapeDrawable.createWithElevationOverlay(requireContext())

        // مش بننتظر الـ layout pass الكامل بتاع الصفحة (اللي بتكلفه قايمة
        // الأغاني الطويلة تقيلة) - releaseEnterTransition() بتترنّده فعليًا
        // أول ما الهيدر (الصورة + اللون) يبقوا جاهزين (شوف extractColorsAndApplyGradient
        // والمسار المخزن في الكاش تحت). السطر ده مجرد شبكة أمان لو لأي سبب
        // الصورة معملتش load خالص.
        view.postDelayed({ releaseEnterTransition() }, RELEASE_DEADLINE_MS)
    }

    // بتترنّد مرة واحدة بس (أول ما تتنادي بتسجل نفسها وتمنع أي نداء تاني).
    private fun releaseEnterTransition() {
        if (transitionStarted) return
        transitionStarted = true
        startPostponedEnterTransition()
        // بعد ما الانتقال يبدأ، ساعات الـ Activity بيرجّع لون الستاتس بار بتاعه،
        // فنثبّت لون الصفحة (زي صفحة الألبوم).
        view?.post {
            if (_binding != null && hasExtractedColors) {
                applyStatusBarAppearance(ColorUtils.calculateLuminance(dominantBackgroundColor) > 0.45f)
            }
        }
        // شبكة أمان: لو أنيميشن الدخول مبلّغش إنه خلص، نعتبر الصفحة استقرت.
        view?.postDelayed({ markEnterSettled() }, ENTER_SETTLE_FALLBACK_MS)
    }

    // ينفّذ الشغل التقيل بعد ما أنيميشن الدخول يخلص (أو فورًا لو خلص بالفعل).
    private fun runWhenEnterSettled(block: () -> Unit) {
        if (_binding == null) return
        if (enterSettled) block() else settledCallbacks.add(block)
    }

    // بينفّذ الشغل المؤجل، كل حاجة على فريم لوحدها عشان مفيش فريم واحد تقيل يوقف الحركة.
    private fun markEnterSettled() {
        if (enterSettled || _binding == null) return
        enterSettled = true
        val pending = settledCallbacks.toList()
        settledCallbacks.clear()
        fun runNext(index: Int) {
            val root = view ?: return
            if (_binding == null || index >= pending.size) return
            pending[index]()
            root.postOnAnimation { runNext(index + 1) }
        }
        view?.postOnAnimation { runNext(0) }
    }

    // بنمسك لحظة انتهاء أنيميشن الدخول (اللي جاي من NavOptions) من غير ما نغيّره - نفس اللي
    // الـ framework كان هيعمله بالظبط، بس بنربط عليه listener.

    // أول دخول للصفحة دي (push) من غير أنيميشن من الـ NavOptions: بنفرض أنيميشن الدخول
    // بنفسنا عشان يشتغل من أي مكان اتفتحت منه. الرجوع للصفحة بعد قفل صفحة فوقها مش بيتأثر.
    private var enterAnimHandled = false

    private fun forcedEnterAnim(): Animation? {
        if (enterAnimHandled) return null
        enterAnimHandled = true
        val prev = runCatching { findNavController().previousBackStackEntry?.destination?.id }.getOrNull()
        val fromDetail = prev == R.id.albumDetailsFragment ||
            prev == R.id.playlistDetailsFragment ||
            prev == R.id.artistDetailsFragment ||
            prev == R.id.albumArtistDetailsFragment ||
            prev == R.id.artistAllSongsFragment ||
            prev == R.id.multiArtistDetailsFragment
        val res = if (fromDetail) R.anim.nav_detail_in_right else R.anim.nav_slide_in_right
        return runCatching { AnimationUtils.loadAnimation(requireContext(), res) }.getOrNull()
    }

    override fun onCreateAnimation(transit: Int, enter: Boolean, nextAnim: Int): Animation? {
        // الصفحة بتتقفل (رجوع): الستاتس بار يرجع لوضعه الأصلي فورًا مع بداية أنيميشن الخروج،
        // مش بعد ما ينتهي. لو رايحين لصفحة تفاصيل تانية، releaseStatusBar() بتسيبه لها.
        if (!enter && isPoppingOut()) {
            releaseStatusBar()
            // نفس صفحة الألبوم: أنيميشن الرجوع بنفرضه إحنا بدل ما نعتمد على
            // popExitAnim بتاع الـ NavOptions اللي فتحت الصفحة (بعض مسارات الفتح
            // مبتحطهاش، فالرجوع كان بيبان من غير حركة).
            val dest = runCatching { findNavController().currentDestination?.id }.getOrNull()
            val toDetail = dest == R.id.albumDetailsFragment ||
                dest == R.id.playlistDetailsFragment ||
                dest == R.id.artistDetailsFragment ||
                dest == R.id.albumArtistDetailsFragment ||
                dest == R.id.artistAllSongsFragment ||
                dest == R.id.multiArtistDetailsFragment
            val exitAnim = if (toDetail) R.anim.nav_detail_out_right else R.anim.nav_slide_out_right
            return runCatching { AnimationUtils.loadAnimation(requireContext(), exitAnim) }.getOrNull()
        }
        val anim = super.onCreateAnimation(transit, enter, nextAnim)
            ?: if (enter && nextAnim != 0 &&
                runCatching { resources.getResourceTypeName(nextAnim) == "anim" }.getOrDefault(false)
            ) {
                runCatching { AnimationUtils.loadAnimation(requireContext(), nextAnim) }.getOrNull()
            } else null
        val finalAnim = anim ?: if (enter) forcedEnterAnim() else null
        if (enter) enterAnimHandled = true
        if (enter && finalAnim != null) {
            finalAnim.setAnimationListener(object : Animation.AnimationListener {
                override fun onAnimationStart(animation: Animation?) {}
                override fun onAnimationRepeat(animation: Animation?) {}
                override fun onAnimationEnd(animation: Animation?) {
                    markEnterSettled()
                }
            })
        }
        return finalAnim
    }

    // الهيدر (الصورة + اللون) جاهز.
    private fun markHeaderReady() {
        headerReady = true
        tryRelease()
    }

    // المحتوى (الأغاني + القوائم) اتبنى.
    private fun markContentReady() {
        contentReady = true
        tryRelease()
    }

    // الأنيميشن بيبدأ أول ما الاتنين يجهزوا (أو لما المهلة تخلص).
    private fun tryRelease() {
        if (headerReady && contentReady) releaseEnterTransition()
    }

    // بينفّذ الخطوات واحدة واحدة، كل خطوة على فريم لوحدها عشان مفيش فريم واحد تقيل.
    private fun runStaggered(steps: List<() -> Unit>) {
        fun next(index: Int) {
            val root = view ?: return
            if (_binding == null || index >= steps.size) return
            steps[index]()
            root.post { next(index + 1) }
        }
        view?.post { next(0) }
    }

    // الصورة + اللون. لو الأنيميشن لسه مابدأش (الصفحة متأجلة) بتتطبق فورًا وتظهر
    // من أول فريم. لو اتأخرت عن المهلة بتظهر بـ fade فوق الحركة.
    private fun applyHeader(bitmap: Bitmap, dominantColor: Int, gradientStops: IntArray) {
        if (_binding == null) return
        val late = transitionStarted
        if (late) binding.image.alpha = 0f
        binding.image.setImageBitmap(bitmap)
        setColors(dominantColor, gradientStops, animateBackground = late)
        if (late) {
            binding.image.animate()
                .alpha(1f)
                .setDuration(HEADER_FADE_MS)
                .setInterpolator(ENTER_EASING)
                .start()
        }
    }

    private fun animateRootBackground(target: Int) {
        val from = (binding.rootLayout.background as? ColorDrawable)?.color
        backgroundAnimator?.cancel()
        if (from == null || from == target) {
            binding.rootLayout.setBackgroundColor(target)
            return
        }
        backgroundAnimator = ValueAnimator.ofArgb(from, target).apply {
            duration = HEADER_FADE_MS
            interpolator = ENTER_EASING
            addUpdateListener {
                if (_binding != null) {
                    binding.rootLayout.setBackgroundColor(it.animatedValue as Int)
                }
            }
            start()
        }
    }

    private fun addArtistSongsToPlaylist() {
        lifecycleScope.launch(Dispatchers.IO) {
            val playlists = get<RealRepository>().fetchPlaylists()
            withContext(Dispatchers.Main) {
                if (_binding == null) return@withContext
                AddToPlaylistDialog.create(playlists, artist.songs)
                    .show(childFragmentManager, "ADD_PLAYLIST")
            }
        }
    }

    private fun setupRecyclerView() {
        // بنعمل كل RecyclerView "transition group" عشان الـ Container Transform ياخد
        // لقطة (snapshot) من الليست ككل بدل ما يحاول يتعامل مع كل عنصر جوه القائمة
        // لوحده وقت التحويل - ده اللي بيسبب التقل في الفنانين اللي عندهم عناصر كتير.
        // وبنشيل itemAnimator خالص من هنا عشان ميتعارضش مع أنيميشن الدخول (هيرجع بعدين).

        albumAdapter = HorizontalAlbumAdapter(requireActivity(), ArrayList(), this)
        binding.fragmentArtistContent.albumRecyclerView.apply {
            itemAnimator = null
            layoutManager = GridLayoutManager(this.context, 1, GridLayoutManager.HORIZONTAL, false)
            adapter = albumAdapter
        }

        singlesAdapter = HorizontalAlbumAdapter(requireActivity(), ArrayList(), this)
        binding.fragmentArtistContent.singlesRecyclerView.apply {
            itemAnimator = null
            layoutManager = GridLayoutManager(this.context, 1, GridLayoutManager.HORIZONTAL, false)
            adapter = singlesAdapter
        }

        appearsOnAdapter = HorizontalAlbumAdapter(requireActivity(), ArrayList(), this)
        binding.fragmentArtistContent.appearsOnRecyclerView.apply {
            itemAnimator = null
            layoutManager = GridLayoutManager(this.context, 1, GridLayoutManager.HORIZONTAL, false)
            adapter = appearsOnAdapter
        }

        songAdapter = SimpleSongAdapter(requireActivity(), ArrayList(), R.layout.item_song)
        binding.fragmentArtistContent.recyclerView.apply {
            itemAnimator = null
            layoutManager = LinearLayoutManager(this.context)
            adapter = songAdapter
        }
        
        // تم مسح كود view?.doOnPreDraw من هنا بالكامل عشان كان بيرجع الـ Animators
        // بدري جداً وبيبوظ التعديل.
    }

    private fun categorizeAlbums(artist: Artist): Triple<List<Album>, List<Album>, List<Album>> {
        val albums = mutableListOf<Album>()
        val singles = mutableListOf<Album>()
        val appearsOn = mutableListOf<Album>()
        for (album in artist.albums) {
            val albumArtistName = album.albumArtist
            val albumArtistNames = ArtistTagUtil.splitArtistNames(albumArtistName)
            val isPrimaryArtist = albumArtistNames.isEmpty() ||
                    albumArtistNames.any { it.equals(artist.name, ignoreCase = true) }
            when {
                !isPrimaryArtist -> appearsOn.add(album)
                album.songCount <= 1 -> singles.add(album)
                else -> albums.add(album)
            }
        }
        return Triple(albums, singles, appearsOn)
    }

    private fun showArtist(artist: Artist) {
        if (artist.songCount == 0) {
            // نفس السبب بالظبط: نصفّر أي Hold() عالق قبل ما نرجع تلقائيًا.
            exitTransition = null
            reenterTransition = null
            isExitingViaBack = true
            findNavController().navigateUp()
            return
        }

        this.artist = artist
        
        loadArtistImage(artist)
        loadAppleArt(artist)

        binding.artistTitle.text = artist.name

        // ملحوظة: مفيش postponeEnterTransition/startPostponedEnterTransition
        // هنا - جربناها وسببت مشكلة تانية (أنيميشن الرجوع بيتلخبط). الأنيميشن
        // دلوقتي View Animation بس متحكم فيه من NavOptions بتاعة الـ navigate().

        // لو ده نفس آخر فنان اتفتحت صفحته، اعرض القوائم المحفوظة فورًا من غير
        // أي حساب تصنيف تاني ولا تقسيم على فريمات (مش محتاج، البيانات جاهزة
        // والصور أصلاً في كاش Glide).
        // الكاش بيتطابق بالمفتاح + بصمة المحتوى، فلو الأغاني/الألبومات اتغيرت
        // (إضافة/مسح/تعديل تاج) بنعيد الحساب بدل ما نعرض بيانات قديمة.
        val dataKey = detailsViewModel.cacheKey
        val dataSignature = artist.contentSignature()
        val cachedData = lastVisitedDisplayData.takeIf {
            lastVisitedDataKey == dataKey && lastVisitedDataSignature == dataSignature
        } ?: instanceDisplayData.takeIf {
            instanceDataKey == dataKey && instanceDataSignature == dataSignature
        }
        if (cachedData != null) {
            instanceDisplayData = cachedData
            instanceDataKey = dataKey
            instanceDataSignature = dataSignature
            bindContentInstant(cachedData)
            return
        }

        lifecycleScope.launch(Dispatchers.Default) {
            val sortedSongsList = artist.sortedSongs
            val (albums, singles, appearsOn) = categorizeAlbums(artist)
            val data = ArtistDisplayData(sortedSongsList, albums, singles, appearsOn)

            withContext(Dispatchers.Main) {
                if (_binding == null) return@withContext
                lastVisitedDataKey = dataKey
                lastVisitedDataSignature = dataSignature
                lastVisitedDisplayData = data
                instanceDisplayData = data
                instanceDataKey = dataKey
                instanceDataSignature = dataSignature
                bindContentStaggered(data)
            }
        }
    }

    // نسخة فورية من البايندنج، من غير تقسيم على فريمات - بتتستخدم بس لما
    // البيانات جاية من كاش آخر فنان اتفتح، فمفيش خطر إن بايندنج تقيل يفضل
    // شغال أثناء الترانزيشن (أصلاً محسوبة وجاهزة من قبل).
    private fun bindContentInstant(data: ArtistDisplayData) {
        if (_binding == null) return
        val content = binding.fragmentArtistContent

        applySongsPreview(data.songs)

        val albumText = resources.getQuantityString(
            R.plurals.albums, data.albums.size, data.albums.size
        )
        content.albumTitle.text = albumText
        albumAdapter.swapDataSet(data.albums)
        content.albumTitle.isVisible = data.albums.isNotEmpty()
        content.albumRecyclerView.isVisible = data.albums.isNotEmpty()
        content.albumRecyclerView.itemAnimator = DefaultItemAnimator()

        singlesAdapter.swapDataSet(data.singles)
        content.singlesTitle.isVisible = data.singles.isNotEmpty()
        content.singlesRecyclerView.isVisible = data.singles.isNotEmpty()
        content.singlesRecyclerView.itemAnimator = DefaultItemAnimator()

        appearsOnAdapter.swapDataSet(data.appearsOn)
        content.appearsOnTitle.isVisible = data.appearsOn.isNotEmpty()
        content.appearsOnRecyclerView.isVisible = data.appearsOn.isNotEmpty()
        content.appearsOnRecyclerView.itemAnimator = DefaultItemAnimator()
        content.recyclerView.itemAnimator = DefaultItemAnimator()
        markContentReady()
    }

    // بايندنج مقسّم: أول 5 أغاني بس بتتبند مع الدخول، وكل الباقي (الأغنية السادسة والـ 3
    // RecyclerViews الأفقية) بيتأجل لحد ما أنيميشن الدخول يخلص، وكل قسم على فريم لوحده
    // عشان محدش ياخد فريم تقيل. العناصر دي أصلاً تحت الشاشة وقت فتح الصفحة.
    private fun bindContentStaggered(data: ArtistDisplayData) {
        if (_binding == null) return
        val content = binding.fragmentArtistContent

        applySongsPreview(data.songs, staggered = true)

        // التأجيل مبيحصلش غير لو الفنان عنده أكتر من 5 أغاني. لو 5 أو أقل، كل حاجة بتظهر مع الدخول.
        // لما يتأجل: كل قسم (ألبومات، سنجلز، يظهر في) بيتسجل ليتنفذ بعد ما أنيميشن الدخول يخلص،
        // وكل واحد على فريم لوحده (markEnterSettled).
        // الترتيب مهم: باقي الأغاني اتسجل الأول (في applySongsPreview)، وitemAnimator بتاع قايمة
        // الأغاني بيتفعّل في آخر خطوة، فالصف السادس مبيتحركش وهو بيظهر.
        val defer = data.songs.size > SONGS_IMMEDIATE
        fun whenReady(block: () -> Unit) {
            if (defer) runWhenEnterSettled(block) else block()
        }
        val steps = listOf<() -> Unit>(
            {
                whenReady {
                    val albumText = resources.getQuantityString(
                        R.plurals.albums, data.albums.size, data.albums.size
                    )
                    content.albumTitle.text = albumText
                    albumAdapter.swapDataSet(data.albums)
                    content.albumTitle.isVisible = data.albums.isNotEmpty()
                    content.albumRecyclerView.isVisible = data.albums.isNotEmpty()
                    content.albumRecyclerView.itemAnimator = DefaultItemAnimator()
                }
            },
            {
                whenReady {
                    singlesAdapter.swapDataSet(data.singles)
                    content.singlesTitle.isVisible = data.singles.isNotEmpty()
                    content.singlesRecyclerView.isVisible = data.singles.isNotEmpty()
                    content.singlesRecyclerView.itemAnimator = DefaultItemAnimator()
                }
            },
            {
                whenReady {
                    appearsOnAdapter.swapDataSet(data.appearsOn)
                    content.appearsOnTitle.isVisible = data.appearsOn.isNotEmpty()
                    content.appearsOnRecyclerView.isVisible = data.appearsOn.isNotEmpty()
                    content.appearsOnRecyclerView.itemAnimator = DefaultItemAnimator()
                    content.recyclerView.itemAnimator = DefaultItemAnimator()
                }
            },
            { markContentReady() }
        )
        runStaggered(steps)
    }

    // staggered = true بس في أول فتح لفنان (بيانات لسه متحسبة): أول SONGS_IMMEDIATE أغاني فورًا
    // والباقي بعد ما الأنيميشن يخلص. أي مسار تاني (رجوع، كاش، تغيير الترتيب) بيعرض الكل فورًا
    // عشان الصفحة ترجع زي ما كانت من غير "أول كام أغنية وبعدين الباقي".
    private fun applySongsPreview(sortedSongs: List<Song>, staggered: Boolean = false) {
        val hasMoreSongs = sortedSongs.size > SONGS_PREVIEW_COUNT
        val previewList = if (hasMoreSongs) sortedSongs.take(SONGS_PREVIEW_COUNT) else sortedSongs
        binding.fragmentArtistContent.seeAllSongs.isVisible = hasMoreSongs

        val version = ++songsPreviewVersion
        if (!staggered || enterSettled || previewList.size <= SONGS_IMMEDIATE) {
            songAdapter.swapDataSet(previewList)
            return
        }
        songAdapter.swapDataSet(previewList.subList(0, SONGS_IMMEDIATE))
        runWhenEnterSettled {
            if (version == songsPreviewVersion) songAdapter.swapDataSet(previewList)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Apple Music extras: logo, video, colour
    // ---------------------------------------------------------------------------------------

    private fun loadAppleArt(artist: Artist) {
        appleArtJob?.cancel()
        val app = requireContext().applicationContext
        val key = ArtistVideoStore.keyFor(artist.name)
        videoKey = key
        // A video saved on the device starts at once (after the enter animation), without
        // waiting for the lookup, so it works offline too. An unfinished download goes on.
        ArtistVideoStore.entry(app, key)?.let { stored ->
            runWhenEnterSettled {
                if (artistPlayer == null && _binding != null) {
                    stored.background?.let { applyAppleColor(it) }
                    startArtistVideo(stored.url, key)
                }
            }
            ArtistVideoStore.ensureDownloaded(app, key)
        }
        // The artist's titles in the library prove that Apple's artist of the same name is this one
        val titles = artist.songs.map { it.title } + artist.albums.map { it.title }
        appleArtJob = lifecycleScope.launch {
            val art = AppleArtistArtResolver.get(app).resolve(artist.name, titles) ?: return@launch
            if (_binding != null) applyAppleArt(art)
        }
    }

    private fun applyAppleArt(art: AppleArtistArtResolver.Art) {
        val b = _binding ?: return

        // 1) The logo takes the place of the name
        val logoUrl = art.logoUrl
        if (logoUrl != null) {
            val density = resources.displayMetrics.density
            var w = (resources.displayMetrics.widthPixels * 0.7f).toInt()
            var h = (w / art.logoAspect).toInt()
            val maxH = (90 * density).toInt()
            if (h > maxH) {
                h = maxH
                w = (h * art.logoAspect).toInt()
            }
            b.artistLogo.layoutParams = (b.artistLogo.layoutParams as FrameLayout.LayoutParams).apply {
                width = w
                height = h
            }
            Glide.with(this).load(logoUrl)
                .listener(object : RequestListener<Drawable> {
                    override fun onLoadFailed(
                        e: GlideException?,
                        model: Any?,
                        target: Target<Drawable>?,
                        isFirstResource: Boolean
                    ): Boolean = false

                    override fun onResourceReady(
                        resource: Drawable?,
                        model: Any?,
                        target: Target<Drawable>?,
                        dataSource: DataSource?,
                        isFirstResource: Boolean
                    ): Boolean {
                        // The plain name stays in place (the toolbar title and the scroll logic
                        // read it) but cannot be seen under the logo
                        _binding?.let {
                            it.artistTitle.alpha = 0f
                            it.artistLogo.visibility = View.VISIBLE
                        }
                        return false
                    }
                })
                .into(b.artistLogo)
        }

        // 2) The video, for the artists that have one
        val videoUrl = art.videoUrl
        if (videoUrl != null) {
            art.background?.let { applyAppleColor(it) }
            val key = videoKey
            if (key != null) {
                val app = requireContext().applicationContext
                ArtistVideoStore.remember(app, key, videoUrl, art.background)
                if (artistPlayer == null) {
                    startArtistVideo(ArtistVideoStore.entry(app, key)?.url ?: videoUrl, key)
                }
            } else if (artistPlayer == null) {
                startArtistVideo(videoUrl, null)
            }
        }
        // No video: the page keeps the colour taken from the photo itself (extractColorsAndApplyGradient);
        // Apple's colour is only used for the video
    }

    /** The page takes the colour of the video's first picture instead of the photo's. */
    private fun applyAppleColor(appleColor: Int) {
        if (_binding == null) return
        // A colour so light that the text would turn black is darkened just enough to keep it white
        val background = PageTone.keepWhiteText(appleColor)
        appleVideoColor = background
        val stops = ArtistPaletteEngine.buildSeamlessGradient(
            blendColor = background,
            fadeStart = FADE_START_FRACTION
        )
        dominantBackgroundColor = background
        cachedGradientStops = stops
        hasExtractedColors = true
        colorCache.put(detailsViewModel.cacheKey, background)
        if (lastVisitedKey == detailsViewModel.cacheKey) {
            lastVisitedDominantColor = background
            lastVisitedGradientStops = stops
        }
        setColors(background, stops, animateBackground = true)
        applyStatusBarAppearance(ColorUtils.calculateLuminance(background) > 0.45f)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun startArtistVideo(url: String, key: String?) {
        val b = _binding ?: return
        val app = requireContext().applicationContext
        val player = ExoPlayer.Builder(app).build()
        player.volume = 0f
        player.repeatMode = Player.REPEAT_MODE_ONE
        // A header does not need more than this, and less data is used
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(1080, 1080)
            .build()
        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                // The video fades in over the photo (or over the saved first picture)
                _binding?.artistVideo?.animate()?.alpha(1f)?.setDuration(HEADER_FADE_MS * 3)?.start()
                if (key != null) captureArtistPoster(key, 0)
            }

            override fun onPlayerError(error: PlaybackException) {
                // The saved address does not work any more: forget it so it is found again
                if (key != null && error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) {
                    ArtistVideoStore.forget(app, key)
                }
                // The photo stays
                releaseArtistVideo()
            }
        })
        b.artistVideo.player = player
        // The permanent cache: a video that was downloaded plays without any network
        val item = MediaItem.fromUri(url)
        if (url.contains(".m3u8")) {
            player.setMediaSource(
                HlsMediaSource.Factory(AlbumDetailsFragment.sharedCacheFactory(app))
                    .createMediaSource(item)
            )
        } else {
            player.setMediaItem(item)
        }
        player.prepare()
        player.playWhenReady = isResumed
        artistPlayer = player
    }

    // Saves the video's first picture (once per artist) so the next opening starts with it.
    // The picture can still be black right at the first frame, so it is tried a few times.
    private fun captureArtistPoster(key: String, attempt: Int) {
        val ctx = context?.applicationContext ?: return
        if (ArtistVideoStore.hasPoster(ctx, key)) return
        val textureView = _binding?.artistVideo?.videoSurfaceView as? TextureView ?: return
        textureView.postDelayed({
            if (_binding == null || textureView.width == 0 || textureView.height == 0) return@postDelayed
            val bitmap = try { textureView.bitmap } catch (e: Exception) { null }
            if (bitmap == null) {
                if (attempt < POSTER_CAPTURE_ATTEMPTS) captureArtistPoster(key, attempt + 1)
                return@postDelayed
            }
            lifecycleScope.launch(Dispatchers.IO) {
                val saved = ArtistVideoStore.savePoster(ctx, key, bitmap)
                if (!saved && attempt < POSTER_CAPTURE_ATTEMPTS) {
                    withContext(Dispatchers.Main) { captureArtistPoster(key, attempt + 1) }
                }
            }
        }, if (attempt == 0) 100L else 500L)
    }

    private fun releaseArtistVideo() {
        _binding?.artistVideo?.let {
            it.animate().cancel()
            it.alpha = 0f
            it.player = null
        }
        artistPlayer?.release()
        artistPlayer = null
    }

    /**
     * The artist has a video saved on the device: the header opens with the video's first
     * picture (and Apple's colour for it) straight from a local file, instead of waiting for the
     * photo or the video. The video then fades in over it. Returns false when there is none.
     */
    private fun showStoredPoster(artist: Artist): Boolean {
        val ctx = context?.applicationContext ?: return false
        val key = ArtistVideoStore.keyFor(artist.name)
        val entry = ArtistVideoStore.entry(ctx, key) ?: return false
        if (!ArtistVideoStore.hasPoster(ctx, key)) return false
        val maxSide = minOf((resources.displayMetrics.widthPixels * 3) / 2, MAX_IMAGE_SIDE_PX)
        val poster = ArtistVideoStore.loadPoster(ctx, key, maxSide) ?: return false
        entry.background?.let { appleVideoColor = PageTone.keepWhiteText(it) }
        if (cachedBitmap === poster && hasExtractedColors && cachedGradientStops != null) {
            binding.image.setImageBitmap(poster)
            setColors(dominantBackgroundColor, cachedGradientStops!!)
            view?.post { markHeaderReady() }
            return true
        }
        cachedBitmap = poster
        extractColorsAndApplyGradient(detailsViewModel.cacheKey, poster)
        return true
    }

    private fun loadArtistImage(artist: Artist) {
        if (showStoredPoster(artist)) return
        if (cachedBitmap != null && hasExtractedColors && cachedGradientStops != null) {
            binding.image.setImageBitmap(cachedBitmap)
            setColors(dominantBackgroundColor, cachedGradientStops!!)
            view?.post { markHeaderReady() }
            return
        }

        // لو ده نفس آخر فنان اتفتحت صفحته، استخدم الصورة واللون المحفوظين
        // فورًا - من غير ما نستنى Glide ولا نعيد حساب الألوان تاني.
        if (lastVisitedKey == detailsViewModel.cacheKey &&
            lastVisitedBitmap != null &&
            lastVisitedGradientStops != null
        ) {
            cachedBitmap = lastVisitedBitmap
            cachedGradientStops = lastVisitedGradientStops
            dominantBackgroundColor = lastVisitedDominantColor
            hasExtractedColors = true
            binding.image.setImageBitmap(cachedBitmap)
            setColors(dominantBackgroundColor, cachedGradientStops!!)
            view?.post { markHeaderReady() }
            return
        }

        // كان Glide بيفك الصورة بحجمها الأصلي (ممكن 3000px+ = عشرات الميجا في
        // الذاكرة، وبتتحول لـ texture ضخمة وقت الأنيميشن، وكمان استخراج
        // الألوان بيشتغل على بيكسلات أكتر بكتير من اللازم). بنحدد سقف للحجم
        // (1.5× عرض الشاشة، بحد أقصى MAX_IMAGE_SIDE_PX) من غير قص ولا تغيير في النسبة، فالصورة
        // والألوان المستخرجة شكلهم ما بيتغيرش، والفك أسرع بكتير.
        val maxImageSide = minOf((resources.displayMetrics.widthPixels * 3) / 2, MAX_IMAGE_SIDE_PX)
        val cacheKey = detailsViewModel.cacheKey
        Glide.with(requireContext())
            .asBitmap()
            .artistImageOptions(artist)
            .load(RetroGlideExtension.getArtistModel(artist))
            .override(maxImageSide)
            .downsample(DownsampleStrategy.CENTER_INSIDE)
            .dontAnimate()
            .into(object : CustomTarget<Bitmap>() {
                override fun onResourceReady(
                    resource: Bitmap,
                    transition: Transition<in Bitmap>?
                ) {
                    cachedBitmap = resource
                    extractColorsAndApplyGradient(cacheKey, resource)
                }

                override fun onLoadFailed(errorDrawable: Drawable?) {
                    // لو الصورة فشلت تتحمل خالص، منسيبش الأنيميشن معلقة لحد
                    // الأبد - نسيبها تبدأ باللون الافتراضي اللي اتحط بالفعل.
                    if (_binding != null && errorDrawable != null) {
                        binding.image.setImageDrawable(errorDrawable)
                    }
                    markHeaderReady()
                }

                override fun onLoadCleared(placeholder: Drawable?) {
                    if (_binding != null) {
                        binding.image.setImageDrawable(placeholder)
                    }
                }
            })
    }

    private fun extractColorsAndApplyGradient(key: String, bitmap: Bitmap) {
        lifecycleScope.launch(Dispatchers.Default) {
            // Apple's colour (video only) already went through PageTone.keepWhiteText (applyAppleColor).
            // The one taken from the photo is found the way the album page does it (edges of the
            // picture) and goes through PageTone too
            val dominantColor = appleVideoColor ?: PageTone.keepWhiteText(EdgePageColor.extract(bitmap))

            val gradientStops = ArtistPaletteEngine.buildSeamlessGradient(
                blendColor = dominantColor,
                fadeStart = FADE_START_FRACTION
            )

            withContext(Dispatchers.Main) {
                hasExtractedColors = true
                cachedGradientStops = gradientStops
                dominantBackgroundColor = dominantColor

                // نحدّث كاش آخر فنان بالصورة واللون الجداد، عشان لو رجعنا
                // لنفس الفنان تاني قبل ما نفتح فنان غيره يبانوا فورًا.
                lastVisitedKey = key
                lastVisitedBitmap = bitmap
                lastVisitedGradientStops = gradientStops
                lastVisitedDominantColor = dominantColor

                colorCache.put(key, dominantColor)

                // الصورة واللون بيتطبقوا أول ما يجهزوا، وبعدها الأنيميشن يبدأ
                // (أو بيظهروا بـ fade لو الأنيميشن بدأ بالفعل).
                if (_binding != null) {
                    applyHeader(bitmap, dominantColor, gradientStops)
                }
                markHeaderReady()
            }
        }
    }

    private fun setColors(
        backgroundColor: Int,
        gradientStops: IntArray,
        animateBackground: Boolean = false
    ) {
        if (_binding == null) return

        if (animateBackground) {
            animateRootBackground(backgroundColor)
        } else {
            backgroundAnimator?.cancel()
            binding.rootLayout.setBackgroundColor(backgroundColor)
        }
        
        binding.appBarLayout?.setBackgroundColor(ColorUtils.setAlphaComponent(backgroundColor, 0))

        val gradientDrawable = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            gradientStops
        )
        binding.headerGradient?.let { it.background = gradientDrawable }

        applyContrastingForegroundColor(backgroundColor)
    }

    private fun applyContrastingForegroundColor(backgroundColor: Int) {
        val isLightBackground = ColorUtils.calculateLuminance(backgroundColor) > 0.45f
        val foregroundColor = if (isLightBackground) Color.BLACK else Color.WHITE
        val secondaryForegroundColor = ColorUtils.setAlphaComponent(foregroundColor, 0xCC)

        binding.artistTitle.setTextColor(foregroundColor)

        val toolbar = binding.toolbar
        val iconColor = ColorUtils.setAlphaComponent(foregroundColor, TOOLBAR_ICON_ALPHA)
        currentToolbarIconColor = iconColor
        if (toolbar is TintableToolbar) {
            toolbar.navigationIcon?.let { DrawableCompat.setTint(it, iconColor) }
            customOverflowIcon?.drawable?.let { DrawableCompat.setTint(it.mutate(), iconColor) }
            toolbar.setTitleTextColor(foregroundColor)
        } else if (toolbar is androidx.appcompat.widget.Toolbar) {
            toolbar.navigationIcon?.let { DrawableCompat.setTint(it, iconColor) }
            toolbar.overflowIcon?.let { DrawableCompat.setTint(it, iconColor) }
            toolbar.setTitleTextColor(foregroundColor)
        }

        binding.fragmentArtistContent.songTitle.setTextColor(foregroundColor)
        binding.fragmentArtistContent.seeAllSongs.setTextColor(
            ColorUtils.setAlphaComponent(foregroundColor, SEE_ALL_ALPHA)
        )
        binding.fragmentArtistContent.albumTitle.setTextColor(foregroundColor)
        binding.fragmentArtistContent.singlesTitle.setTextColor(foregroundColor)
        binding.fragmentArtistContent.appearsOnTitle.setTextColor(foregroundColor)

        binding.fragmentArtistContent.biographyTitle.setTextColor(foregroundColor)
        binding.fragmentArtistContent.biographyText.setTextColor(secondaryForegroundColor)
        binding.fragmentArtistContent.biographyMore.setTextColor(foregroundColor)

        applyStatusBarAppearance(isLightBackground)

        binding.fragmentArtistContent.playAction.elevation = 0f

        binding.fragmentArtistContent.infoActionGlass.visibility = View.GONE
        binding.fragmentArtistContent.playActionGlass.visibility = View.GONE
        binding.fragmentArtistContent.shuffleActionGlass.visibility = View.GONE

        binding.fragmentArtistContent.infoAction.iconTint =
            android.content.res.ColorStateList.valueOf(foregroundColor)
        binding.fragmentArtistContent.shuffleAction.iconTint =
            android.content.res.ColorStateList.valueOf(foregroundColor)
        binding.fragmentArtistContent.playAction.imageTintList =
            android.content.res.ColorStateList.valueOf(foregroundColor)

        binding.fragmentArtistContent.biographyCardGlass.visibility = View.GONE
        applyRealGlass(backgroundColor)

        songAdapter.setDynamicTextColors(foregroundColor, secondaryForegroundColor)
        albumAdapter.setDynamicTextColors(foregroundColor, secondaryForegroundColor)
        singlesAdapter.setDynamicTextColors(foregroundColor, secondaryForegroundColor)
        appearsOnAdapter.setDynamicTextColors(foregroundColor, secondaryForegroundColor)
    }

    /**
     * زجاج حقيقي (GlassLayer) للدوائر وكارت البيوجرافي بدل LiquidGlassView.
     * الـ backdrop لازم يكون sibling مش parent، فبنستخدم appBarLayout.
     */
    private fun applyRealGlass(backgroundColor: Int) {
        // الـ mini player والـ bottom bar والقوايم بتاخد لون الصفحة من هنا
        glassPageColor = backgroundColor
        if (isResumed) GlassLayer.setPage(this, backgroundColor)
        val backdrop = binding.appBarLayout ?: return
        val circles = listOf<View>(
            binding.fragmentArtistContent.infoAction,
            binding.fragmentArtistContent.shuffleAction,
            binding.fragmentArtistContent.playAction,
        )
        for (button in circles) {
            val host = button.parent as? FrameLayout ?: continue
            // syncFill بيرفع الـ elevation للزرار فوق الزجاج
            GlassHelper.syncFill(host, backdrop, true, raiseContent = false)?.apply {
                baseColor = backgroundColor
                pageColor = backgroundColor // الزجاج بيحدد لون الخط من لون الصفحة نفسه
            }
        }
        val bioHost = binding.fragmentArtistContent.biographyCardGlass.parent as? FrameLayout
        if (bioHost != null) {
            GlassHelper.syncRounded(bioHost, backdrop, true, BIOGRAPHY_GLASS_CORNER_DP, raiseContent = false)
                ?.apply {
                    baseColor = backgroundColor
                    pageColor = backgroundColor
                }
        }
    }

    // صفحة تفاصيل فوق صفحة تفاصيل: نفس حركة Square بالظبط (AnimatedContent):
    // الصفحة الجديدة بتدخل بمسافة 25% والقديمة بتخرج في الاتجاه المعاكس مع fade
    // (nav_detail_*)، زي "See all" بالظبط.
    override fun onAlbumClick(albumId: Long, view: View) {
        val navOptions = NavOptions.Builder()
            .setEnterAnim(R.anim.nav_detail_in_right)
            .setExitAnim(R.anim.nav_detail_out_left)
            .setPopEnterAnim(R.anim.nav_detail_in_left)
            .setPopExitAnim(R.anim.nav_detail_out_right)
            .build()

        findNavController().navigate(
            R.id.albumDetailsFragment,
            bundleOf(EXTRA_ALBUM_ID to albumId),
            navOptions
        )
    }

    private fun handleSortOrderMenuItem(item: MenuItem): Boolean {
        val songs = artist.songs
        when (item.itemId) {
            R.id.action_play_next -> {
                MusicPlayerRemote.playNext(songs)
                return true
            }

            R.id.action_add_to_current_playing -> {
                MusicPlayerRemote.enqueue(songs)
                return true
            }

            R.id.action_add_to_playlist -> {
                lifecycleScope.launch(Dispatchers.IO) {
                    val playlists = get<RealRepository>().fetchPlaylists()
                    withContext(Dispatchers.Main) {
                        AddToPlaylistDialog.create(playlists, songs)
                            .show(childFragmentManager, "ADD_PLAYLIST")
                    }
                }
                return true
            }

            R.id.action_set_artist_image -> {
                selectImageLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
                return true
            }

            R.id.action_reset_artist_image -> {
                showToast(resources.getString(R.string.updating))
                lifecycleScope.launch {
                    CustomArtistImageUtil.getInstance(requireContext())
                        .resetCustomArtistImage(artist)
                    clearImageCache()
                }
                forceDownload = true
                return true
            }

            R.id.action_sort_order_title -> {
                item.isChecked = true
                setSaveSortOrder(SortOrder.ArtistSongSortOrder.SONG_A_Z)
                return true
            }

            R.id.action_sort_order_title_desc -> {
                item.isChecked = true
                setSaveSortOrder(SortOrder.ArtistSongSortOrder.SONG_Z_A)
                return true
            }

            R.id.action_sort_order_album -> {
                item.isChecked = true
                setSaveSortOrder(SortOrder.ArtistSongSortOrder.SONG_ALBUM)
                return true
            }

            R.id.action_sort_order_year -> {
                item.isChecked = true
                setSaveSortOrder(SortOrder.ArtistSongSortOrder.SONG_YEAR)
                return true
            }

            R.id.action_sort_order_song_duration -> {
                item.isChecked = true
                setSaveSortOrder(SortOrder.ArtistSongSortOrder.SONG_DURATION)
                return true
            }
        }
        return true
    }
    
    private fun neutralFallbackColor(): Int {
        val typedValue = android.util.TypedValue()
        val resolved = requireContext().theme.resolveAttribute(
            com.google.android.material.R.attr.colorSurface, typedValue, true
        )
        return if (resolved) typedValue.data else Color.BLACK
    }

    // الأيقونة كانت متحطة كـ child جوه التولبار نفسه، بس ده غلط: الـ Toolbar
    // بيحجز مساحة لزرار الـ overflow الحقيقي (ActionMenuView) بناءً على وجود
    // العناصر نفسها، مش على شفافية الأيقونة - يعني أي View تانية بنضيفها
    // جواه بتتحط *قبل* المساحة المحجوزة دي، مش في نهاية التولبار فعليًا.
    // وده كمان سبب "المنطقة الميتة": الزرار الحقيقي فاضل بحجمه الطبيعي كامل.
    //
    // الحل: نحط الأيقونة بتاعتنا كـ sibling للـ appBarLayout جوه rootLayout
    // (مش جوه التولبار خالص)، وناخد مكانها الفعلي بالقياس المباشر
    // (getLocationInWindow) من التولبار الحقيقي بعد ما يترسم - بعيد تمامًا
    // عن أي حسابات padding/inset ممكن تغلط. وبما إنها هتتحط فوق التولبار في
    // الترتيب (z-order)، أي ضغطة في مكانها هتوصلها هي الأول، فمش محتاجين
    // نلاقي الزرار الحقيقي ونعطله يدوي - بيبقى تلقائيًا تحتها ومقفول فعليًا.
    private fun actionBarSizePx(): Int {
        val typedValue = TypedValue()
        val resolved = requireContext().theme.resolveAttribute(androidx.appcompat.R.attr.actionBarSize, typedValue, true)
        return if (resolved) TypedValue.complexToDimensionPixelSize(typedValue.data, resources.displayMetrics) else (56 * resources.displayMetrics.density).toInt()
    }

    private fun setUpCustomOverflowIcon(toolbar: TintableToolbar) {
        val icon = toolbar.overflowIcon?.mutate() ?: return
        toolbar.overflowIcon = ColorDrawable(Color.TRANSPARENT)

        val sizePx = (48 * resources.displayMetrics.density).toInt()
        val iconPaddingPx = (12 * resources.displayMetrics.density).toInt()
        val backgroundTypedValue = TypedValue()
        requireContext().theme.resolveAttribute(
            android.R.attr.selectableItemBackgroundBorderless, backgroundTypedValue, true
        )

        val imageView = ImageView(requireContext()).apply {
            setImageDrawable(icon)
            setPadding(iconPaddingPx, iconPaddingPx, iconPaddingPx, iconPaddingPx)
            isClickable = true
            isFocusable = true
            if (backgroundTypedValue.resourceId != 0) {
                background = ContextCompat.getDrawable(requireContext(), backgroundTypedValue.resourceId)
            }
            setOnClickListener { GlassPopupMenu.showToolbarOverflow(toolbar, it) }
        }

        val rootLayout = binding.rootLayout as android.view.ViewGroup
        rootLayout.addView(imageView, sizePx, sizePx)
        imageView.bringToFront()
        customOverflowIcon = imageView

        // الأيقونة اتبنت دلوقتي، فلو لون الصفحة اتطبق قبل كده نطبقه عليها فورًا
        // (من غير ما نستنى applyContrastingForegroundColor يتنده تاني)
        currentToolbarIconColor?.let { DrawableCompat.setTint(icon, it) }

        fun repositionOverImageView() {
            val toolbarLoc = IntArray(2)
            toolbar.getLocationInWindow(toolbarLoc)
            val rootLoc = IntArray(2)
            rootLayout.getLocationInWindow(rootLoc)
            imageView.translationX =
                (toolbarLoc[0] - rootLoc[0] + toolbar.width - sizePx).toFloat()
            imageView.translationY =
                (toolbarLoc[1] - rootLoc[1] + (toolbar.height - sizePx) / 2).toFloat()
        }
        // نعيد الحساب كل مرة التولبار يتحرك/يتغير حجمه (تدوير الشاشة مثلًا)،
        // مش مرة واحدة بس.
        toolbar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> repositionOverImageView() }
        toolbar.post { repositionOverImageView() }
    }

    private fun clearImageCache() {
        // لازم نمسح كاش آخر فنان (الـ static) كمان، وإلا بعد تغيير/إعادة ضبط
        // صورة الفنان الصفحة هترجع تعرض الصورة القديمة من الكاش.
        lastVisitedKey = null
        lastVisitedBitmap = null
        lastVisitedGradientStops = null
        cachedBitmap = null
        cachedGradientStops = null
        hasExtractedColors = false
        colorCache.remove(detailsViewModel.cacheKey)
    }

    private fun setSaveSortOrder(sortOrder: String) {
        PreferenceUtil.artistDetailSongSortOrder = sortOrder
        lifecycleScope.launch(Dispatchers.Default) {
            val sortedSongsList = artist.sortedSongs
            withContext(Dispatchers.Main) {
                if (_binding != null) {
                    applySongsPreview(sortedSongsList)
                    // نحدّث الكاشات بالترتيب الجديد عشان الرجوع للصفحة مايرجّعش الترتيب القديم
                    instanceDisplayData = instanceDisplayData?.copy(songs = sortedSongsList)
                    if (lastVisitedDataKey == detailsViewModel.cacheKey) {
                        lastVisitedDisplayData = lastVisitedDisplayData?.copy(songs = sortedSongsList)
                    }
                }
            }
        }
    }

    private fun setUpSortOrderMenu(sortOrder: Menu) {
        when (savedSongSortOrder) {
            SortOrder.ArtistSongSortOrder.SONG_A_Z -> sortOrder.findItem(R.id.action_sort_order_title).isChecked =
                true

            SortOrder.ArtistSongSortOrder.SONG_Z_A -> sortOrder.findItem(R.id.action_sort_order_title_desc).isChecked =
                true

            SortOrder.ArtistSongSortOrder.SONG_ALBUM -> sortOrder.findItem(R.id.action_sort_order_album).isChecked =
                true

            SortOrder.ArtistSongSortOrder.SONG_YEAR -> sortOrder.findItem(R.id.action_sort_order_year).isChecked =
                true

            SortOrder.ArtistSongSortOrder.SONG_DURATION -> sortOrder.findItem(R.id.action_sort_order_song_duration).isChecked =
                true

            else -> {
                throw IllegalArgumentException("invalid $savedSongSortOrder")
            }
        }
    }

    private val selectImageLauncher =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            lifecycleScope.launch {
                if (uri != null) {
                    CustomArtistImageUtil.getInstance(requireContext())
                        .setCustomArtistImage(artist, uri)
                    clearImageCache()
                }
            }
        }

    private fun applyStatusBarAppearance(isLightBackground: Boolean) {
        if (!statusBarRegistered) return // الصفحة بدأت تتقفل: مننفضش على الستاتس بار تاني
        activity?.window?.let { window ->
            androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
                .isAppearanceLightStatusBars = isLightBackground
        }
    }

    // ---------- ستاتس بار: حفظ الحالة الأصلية مرة واحدة وإرجاعها لما آخر صفحة تفاصيل تتقفل ----------

    private fun readStatusBarLight(): Boolean? {
        val window = activity?.window ?: return null
        return androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars
    }

    // الصفحات اللي بتتحكم في لون الستاتس بار بنفسها. لو رايحين لواحدة منها (أو جايين منها)
    // مبنلمسش الستاتس بار عشان منكتبش فوق لونها.
    private fun isSelfManagedStatusBarDestination(id: Int?): Boolean = id != null && (
        id == R.id.albumDetailsFragment ||
            id == R.id.artistDetailsFragment ||
            id == R.id.albumArtistDetailsFragment ||
            id == R.id.multiArtistDetailsFragment ||
            id == R.id.artistAllSongsFragment
        )

    private fun registerStatusBar() {
        if (statusBarRegistered) return
        if (baseStatusBarLight == null) {
            val cameFromSelfManaged = runCatching {
                isSelfManagedStatusBarDestination(findNavController().previousBackStackEntry?.destination?.id)
            }.getOrDefault(false)
            // جايين من صفحة تفاصيل: الستاتس بار الحالي لونها هي مش الأصلي، فبنفترض الافتراضي (أيقونات فاتحة)
            baseStatusBarLight = if (cameFromSelfManaged) false else readStatusBarLight()
            baseStatusBarAssumed = cameFromSelfManaged
        }
        detailPagesAlive++
        statusBarRegistered = true
    }

    private fun releaseStatusBar() {
        if (!statusBarRegistered) return
        statusBarRegistered = false
        detailPagesAlive--
        if (detailPagesAlive > 0) return
        detailPagesAlive = 0

        // رايحين لصفحة تفاصيل تانية: هي بتلوّن الستاتس بار بنفسها، فمنرجّعش اللون الأصلي فوقها.
        // لو القيمة المحفوظة كانت مجرد افتراض بنمسحها عشان متفضلش معلقة لحد فتحة جاية من شاشة عادية.
        val destinationId = runCatching { findNavController().currentDestination?.id }.getOrNull()
        if (isSelfManagedStatusBarDestination(destinationId)) {
            if (baseStatusBarAssumed) {
                baseStatusBarLight = null
                baseStatusBarAssumed = false
            }
            return
        }

        val base = baseStatusBarLight
        baseStatusBarLight = null
        baseStatusBarAssumed = false
        if (base != null) {
            activity?.window?.let { window ->
                androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
                    .isAppearanceLightStatusBars = base
            }
        }
    }

    // true = الصفحة دي بتتقفل (رجوع). في الفتح (push) الصفحة بتفضل في الـ back stack،
    // وفي الرجوع (pop) بتتشال منه.
    private fun isPoppingOut(): Boolean {
        val entry = navEntry ?: return false
        val nav = runCatching { findNavController() }.getOrNull() ?: return false
        return entry != nav.currentBackStackEntry && entry != nav.previousBackStackEntry
    }

    override fun onResume() {
        super.onResume()
        artistPlayer?.playWhenReady = true
        applyStatusBarAppearance(ColorUtils.calculateLuminance(dominantBackgroundColor) > 0.45f)
        glassPageColor?.let { GlassLayer.setPage(this, it) }
    }

    override fun onPause() {
        super.onPause()
        artistPlayer?.playWhenReady = false
        GlassLayer.clearPage(this)
    }

    override fun onDestroyView() {
        appleArtJob?.cancel()
        appleArtJob = null
        releaseArtistVideo()
        appleVideoColor = null
        videoKey = null
        super.onDestroyView()
        releaseStatusBar()
        navEntry = null
        // الـ ViewModel كان بيتسجل كـ listener في onViewCreated ومبيتشالش أبدًا،
        // فكل فنان بتفتحه كان بيفضل شغال في الخلفية ويعمل استعلام MediaStore
        // + طلب سيرة ذاتية مع كل تغيير في المكتبة (وبيزيد مع كل صفحة تفتحها).
        mainActivity.removeMusicServiceEventListener(detailsViewModel)
        customOverflowIcon = null
        currentToolbarIconColor = null
        transitionStarted = false
        headerReady = false
        contentReady = false
        enterSettled = false
        settledCallbacks.clear()
        backgroundAnimator?.cancel()
        backgroundAnimator = null
        _binding?.image?.animate()?.cancel()
        _binding = null
    }
}
