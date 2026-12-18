package code.name.monkey.retromusic.util

import android.content.Context
import android.os.Bundle
import code.name.monkey.retromusic.EXTRA_ALBUM_ID
import code.name.monkey.retromusic.EXTRA_ARTIST_ID
import code.name.monkey.retromusic.EXTRA_ARTIST_NAME
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.fragments.artists.ArtistDetailsCache
import code.name.monkey.retromusic.glide.RetroGlideExtension
import code.name.monkey.retromusic.glide.RetroGlideExtension.albumCoverOptions
import code.name.monkey.retromusic.glide.RetroGlideExtension.artistImageOptions
import code.name.monkey.retromusic.model.Artist
import code.name.monkey.retromusic.repository.Repository
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/**
 * Starts loading the header picture of an album / artist page the moment the navigation to it
 * begins. The page itself first loads its data (MediaStore query) and only then asks Glide for
 * the picture; this runs both at the same time, so the picture is usually in Glide's memory
 * cache when the page asks for it.
 *
 * The request must be built exactly like the one in AlbumDetailsFragment / AbsArtistDetailsFragment
 * (same options, size, downsample, dontAnimate), otherwise Glide treats it as another picture and
 * the prefetch is wasted. Keep them in sync.
 */
object DetailPrefetch : KoinComponent {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // same cap as MAX_IMAGE_SIDE_PX in AbsArtistDetailsFragment
    private const val ARTIST_MAX_SIDE_PX = 1200
    private const val ALBUM_MAX_SIDE_PX = 2048

    fun onDestination(context: Context, destinationId: Int, args: Bundle?) {
        args ?: return
        val app = context.applicationContext
        when (destinationId) {
            R.id.albumDetailsFragment -> {
                val id = args.getLong(EXTRA_ALBUM_ID, -1L)
                if (id >= 0) album(app, id)
            }
            R.id.artistDetailsFragment -> {
                val id = args.getLong(EXTRA_ARTIST_ID, -1L)
                if (id >= 0) artist(app) {
                    ArtistDetailsCache.get(ArtistDetailsCache.keyForId(id))
                        ?: get<Repository>().artistById(id)
                }
            }
            R.id.albumArtistDetailsFragment -> {
                val name = args.getString(EXTRA_ARTIST_NAME)
                if (!name.isNullOrEmpty()) artist(app) {
                    ArtistDetailsCache.get(ArtistDetailsCache.keyForAlbumArtist(name))
                        ?: get<Repository>().albumArtistByName(name)
                }
            }
        }
    }

    private fun album(app: Context, albumId: Long) {
        scope.launch {
            runCatching {
                val song = get<Repository>().albumByIdAsync(albumId).safeGetFirstSong()
                val side = minOf(app.resources.displayMetrics.widthPixels * 3 / 2, ALBUM_MAX_SIDE_PX)
                withContext(Dispatchers.Main) {
                    Glide.with(app)
                        .asBitmap()
                        .albumCoverOptions(song)
                        .load(RetroGlideExtension.getSongModel(song))
                        .override(side)
                        .downsample(DownsampleStrategy.CENTER_INSIDE)
                        .dontAnimate()
                        .preload()
                }
            }
        }
    }

    private fun artist(app: Context, find: suspend () -> Artist?) {
        scope.launch {
            runCatching {
                val artist = find() ?: return@launch
                if (artist.songCount == 0) return@launch
                val side = minOf(app.resources.displayMetrics.widthPixels * 3 / 2, ARTIST_MAX_SIDE_PX)
                withContext(Dispatchers.Main) {
                    Glide.with(app)
                        .asBitmap()
                        .artistImageOptions(artist)
                        .load(RetroGlideExtension.getArtistModel(artist))
                        .override(side)
                        .downsample(DownsampleStrategy.CENTER_INSIDE)
                        .dontAnimate()
                        .preload()
                }
            }
        }
    }
}
