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
package code.name.monkey.retromusic.activities.tageditor

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import code.name.monkey.appthemehelper.util.MaterialValueHelper
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.databinding.ActivitySongTagEditorBinding
import code.name.monkey.retromusic.extensions.*
import code.name.monkey.retromusic.glide.RetroGlideExtension.asBitmapPalette
import code.name.monkey.retromusic.glide.palette.BitmapPaletteWrapper
import code.name.monkey.retromusic.model.ArtworkInfo
import code.name.monkey.retromusic.network.TagCandidate
import code.name.monkey.retromusic.network.TagMetadataFetcher
import code.name.monkey.retromusic.network.TagQuery
import code.name.monkey.retromusic.repository.SongRepository
import code.name.monkey.retromusic.util.ImageUtil
import code.name.monkey.retromusic.util.MusicUtil
import code.name.monkey.retromusic.util.RetroColorUtil
import code.name.monkey.retromusic.util.logD
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.request.target.ImageViewTarget
import com.bumptech.glide.request.transition.Transition
import com.google.android.material.shape.MaterialShapeDrawable
import org.jaudiotagger.tag.FieldKey
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import java.io.File
import java.util.*

class SongTagEditorActivity : AbsTagEditorActivity<ActivitySongTagEditorBinding>() {

    override val bindingInflater: (LayoutInflater) -> ActivitySongTagEditorBinding =
        ActivitySongTagEditorBinding::inflate


    private val songRepository by inject<SongRepository>()

    private var albumArtBitmap: Bitmap? = null
    private var deleteAlbumArt: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setUpViews()
        setSupportActionBar(binding.toolbar)
        binding.appBarLayout.statusBarForeground =
            MaterialShapeDrawable.createWithElevationOverlay(this)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setUpViews() {
        fillViewsWithFileTags()
        binding.songTextContainer.setTint(false)
        binding.composerContainer.setTint(false)
        binding.albumTextContainer.setTint(false)
        binding.artistContainer.setTint(false)
        binding.albumArtistContainer.setTint(false)
        binding.yearContainer.setTint(false)
        binding.genreContainer.setTint(false)
        binding.trackNumberContainer.setTint(false)
        binding.trackTotalContainer.setTint(false)
        binding.discNumberContainer.setTint(false)
        binding.discTotalContainer.setTint(false)

        binding.songText.appHandleColor().doAfterTextChanged { dataChanged() }
        binding.albumText.appHandleColor().doAfterTextChanged { dataChanged() }
        binding.albumArtistText.appHandleColor().doAfterTextChanged { dataChanged() }
        binding.artistText.appHandleColor().doAfterTextChanged { dataChanged() }
        binding.genreText.appHandleColor().doAfterTextChanged { dataChanged() }
        binding.yearText.appHandleColor().doAfterTextChanged { dataChanged() }
        binding.trackNumberText.appHandleColor().doAfterTextChanged { dataChanged() }
        binding.trackTotalText.appHandleColor().doAfterTextChanged { dataChanged() }
        binding.discNumberText.appHandleColor().doAfterTextChanged { dataChanged() }
        binding.discTotalText.appHandleColor().doAfterTextChanged { dataChanged() }
        binding.songComposerText.appHandleColor().doAfterTextChanged { dataChanged() }

        // الغلاف بقى بزراير مخصوصة بدل ما الصورة نفسها تفتح قايمة
        binding.editorImage.setOnClickListener(null)
        binding.editorImage.isClickable = false
        binding.editCoverButton.setOnClickListener { startImagePicker() }
        binding.deleteCoverButton.setOnClickListener { deleteImage() }
        binding.downloadCoverButton.setOnClickListener { chooseCover() }
        // اختيار الغلاف من شاشة النتايج
        supportFragmentManager.setFragmentResultListener(CoverArtPickerSheet.REQUEST_KEY, this) { _, bundle ->
            bundle.getString(CoverArtPickerSheet.RESULT_URL)?.let { loadImageFromFile(Uri.parse(it)) }
        }
        binding.downloadTagsButton.setOnClickListener { chooseTags() }
        // اختيار أغنية من نتايج Apple Music
        supportFragmentManager.setFragmentResultListener(TagResultPickerSheet.REQUEST_KEY, this) { _, bundle ->
            val id = bundle.getString(TagResultPickerSheet.RESULT_ID)
            val country = bundle.getString(TagResultPickerSheet.RESULT_COUNTRY)
            if (id != null && country != null) applyAppleSong(id, country)
        }
        // ضغطة مطوّلة: كل المصادر (Apple Music أساسي والباقي بيكمّل الخانات الفاضية)
        binding.downloadTagsButton.setOnLongClickListener {
            downloadTags(coverOnly = false, fullMode = true)
            true
        }
    }

    private fun fillViewsWithFileTags() {
        binding.songText.setText(songTitle)
        binding.albumArtistText.setText(albumArtist)
        binding.albumText.setText(albumTitle)
        binding.artistText.setText(artistName)
        binding.genreText.setText(genreName)
        binding.yearText.setText(songYear)
        binding.trackNumberText.setText(trackNumber)
        binding.trackTotalText.setText(trackTotal)
        binding.discNumberText.setText(discNumber)
        binding.discTotalText.setText(discTotal)
        binding.songComposerText.setText(composer)
        logD(songTitle + songYear)
    }

    // ───────────── Download tags ─────────────

    private fun buildQuery(): TagQuery {
        val song = songRepository.song(id)
        var title = binding.songText.text?.toString()?.trim().orEmpty()
        var artist = binding.artistText.text?.toString()?.trim().orEmpty()
        if (artist.isEmpty()) artist = binding.albumArtistText.text?.toString()?.trim().orEmpty()
        if (title.isEmpty()) {
            // مفيش عنوان في التاجات: نطلعه من اسم الملف ("Artist - Title" أو "01 Title")
            val name = File(song.data).nameWithoutExtension.replace('_', ' ').trim()
                .replace(Regex("^\\d{1,3}[.\\-)\\s]+"), "")
            if (name.contains(" - ")) {
                if (artist.isEmpty()) artist = name.substringBefore(" - ").trim()
                title = name.substringAfter(" - ").trim()
            } else {
                title = name
            }
        }
        if (MusicUtil.isArtistNameUnknown(artist)) artist = ""
        return TagQuery(
            title = title,
            artist = artist,
            album = binding.albumText.text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
            filePath = song.data,
            durationSec = (song.duration / 1000).toInt()
        )
    }

    private fun downloadTags(coverOnly: Boolean, fullMode: Boolean = false) {
        val query = buildQuery()
        setDownloading(true)
        lifecycleScope.launch {
            val result = try {
                TagMetadataFetcher.fetch(query, fullMode = fullMode)
            } catch (e: Exception) {
                null
            }
            setDownloading(false)
            if (result == null) {
                toast(getString(R.string.tag_not_found))
                return@launch
            }
            if (coverOnly) applyCover(result) else applyTags(result)
        }
    }

    /** الضغطة العادية: بيجيب نتايج بحث أغاني من Apple Music وبيفتحها في شاشة الاختيار. */
    private fun chooseTags() {
        val query = buildQuery()
        setDownloading(true)
        lifecycleScope.launch {
            val options = try {
                TagMetadataFetcher.appleSongOptions(query)
            } catch (e: Exception) {
                emptyList()
            }
            setDownloading(false)
            if (options.isEmpty()) {
                toast(getString(R.string.tag_not_found))
                return@launch
            }
            if (!supportFragmentManager.isStateSaved) {
                TagResultPickerSheet.newInstance(options, "Apple Music")
                    .show(supportFragmentManager, "tag_result_picker")
            }
        }
    }

    /** بيجيب تاجات الأغنية اللي اتختارت وبيملا بيها الخانات. */
    private fun applyAppleSong(id: String, country: String) {
        setDownloading(true)
        lifecycleScope.launch {
            val result = try {
                TagMetadataFetcher.appleTagsById(id, country)
            } catch (e: Exception) {
                null
            }
            setDownloading(false)
            if (result == null) {
                toast(getString(R.string.tag_not_found))
                return@launch
            }
            applyTags(result)
        }
    }

    /** زرار تحميل الصورة: بيجيب اختيارات من Apple Music وبيفتحها في شاشة الاختيار. */
    private fun chooseCover() {
        val query = buildQuery()
        setDownloading(true)
        lifecycleScope.launch {
            val options = try {
                TagMetadataFetcher.appleCoverOptions(query)
            } catch (e: Exception) {
                emptyList()
            }
            setDownloading(false)
            if (options.isEmpty()) {
                toast(getString(R.string.tag_cover_not_found))
                return@launch
            }
            if (!supportFragmentManager.isStateSaved) {
                CoverArtPickerSheet.newInstance(options, "Apple Music")
                    .show(supportFragmentManager, "cover_art_picker")
            }
        }
    }

    private fun setDownloading(active: Boolean) {
        binding.progressBar.visibility = if (active) View.VISIBLE else View.GONE
        binding.downloadTagsButton.isEnabled = !active
        binding.downloadCoverButton.isEnabled = !active
        binding.downloadTagsButton.text =
            getString(if (active) R.string.tag_downloading else R.string.tag_download_tags)
    }

    /** بيملا بس الخانات اللي المصادر لقتها، والباقي بيفضل زي ما هو. مفيش حفظ غير لما تدوس Save. */
    private fun applyTags(r: TagCandidate) {
        r.title?.let { binding.songText.setText(it) }
        r.album?.let { binding.albumText.setText(it) }
        r.artist?.let { binding.artistText.setText(it) }
        r.albumArtist?.let { binding.albumArtistText.setText(it) }
        r.composer?.let { binding.songComposerText.setText(it) }
        if (r.genres.isNotEmpty()) binding.genreText.setText(r.genres.joinToString(", "))
        r.year?.let { binding.yearText.setText(it) }
        r.trackNumber?.let { binding.trackNumberText.setText(it) }
        r.trackTotal?.let { binding.trackTotalText.setText(it) }
        r.discNumber?.let { binding.discNumberText.setText(it) }
        r.discTotal?.let { binding.discTotalText.setText(it) }
        // الغلاف مبيتغيرش هنا: بيتغير بس من زرار تحميل الصورة
        toast(getString(R.string.tag_downloaded_from, r.usedSources.distinct().joinToString(", ")))
    }

    private fun applyCover(r: TagCandidate) {
        val url = r.coverUrl
        if (url == null) {
            toast(getString(R.string.tag_cover_not_found))
        } else {
            loadImageFromFile(Uri.parse(url))
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    override fun loadCurrentImage() {
        val bitmap = albumArt
        setImageBitmap(
            bitmap,
            RetroColorUtil.getColor(
                RetroColorUtil.generatePalette(bitmap),
                defaultFooterColor()
            )
        )
        deleteAlbumArt = false
    }

    override fun searchImageOnWeb() {
        searchWebFor(binding.songText.text.toString(), binding.artistText.text.toString())
    }

    override fun deleteImage() {
        setImageBitmap(
            BitmapFactory.decodeResource(resources, R.drawable.default_audio_art),
            defaultFooterColor()
        )
        deleteAlbumArt = true
        dataChanged()
    }

    override fun setColors(color: Int) {
        super.setColors(color)
        saveFab.backgroundTintList = ColorStateList.valueOf(color)
        ColorStateList.valueOf(
            MaterialValueHelper.getPrimaryTextColor(
                this,
                color.isColorLight
            )
        ).also {
            saveFab.iconTint = it
            saveFab.setTextColor(it)
        }
    }

    override fun save() {
        val fieldKeyValueMap = EnumMap<FieldKey, String>(FieldKey::class.java)
        fieldKeyValueMap[FieldKey.TITLE] = binding.songText.text.toString()
        fieldKeyValueMap[FieldKey.ALBUM] = binding.albumText.text.toString()
        fieldKeyValueMap[FieldKey.ARTIST] = binding.artistText.text.toString()
        fieldKeyValueMap[FieldKey.GENRE] = binding.genreText.text.toString()
        fieldKeyValueMap[FieldKey.YEAR] = binding.yearText.text.toString()
        fieldKeyValueMap[FieldKey.TRACK] = binding.trackNumberText.text.toString()
        fieldKeyValueMap[FieldKey.DISC_NO] = binding.discNumberText.text.toString()
        // الإجماليات بنكتبها بس لو مكتوبة (عشان مانفضّيش تاج موجود بالغلط)
        binding.trackTotalText.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { fieldKeyValueMap[FieldKey.TRACK_TOTAL] = it }
        binding.discTotalText.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { fieldKeyValueMap[FieldKey.DISC_TOTAL] = it }
        fieldKeyValueMap[FieldKey.ALBUM_ARTIST] = binding.albumArtistText.text.toString()
        fieldKeyValueMap[FieldKey.COMPOSER] = binding.songComposerText.text.toString()
        writeValuesToFiles(
            fieldKeyValueMap, when {
                deleteAlbumArt -> ArtworkInfo(id, null)
                albumArtBitmap == null -> null
                else -> ArtworkInfo(id, albumArtBitmap!!)
            }
        )
    }

    override fun getSongPaths(): List<String> = listOf(songRepository.song(id).data)

    override fun getSongUris(): List<Uri> = listOf(MusicUtil.getSongFileUri(id))

    override fun loadImageFromFile(selectedFile: Uri?) {
        Glide.with(this@SongTagEditorActivity)
            .asBitmapPalette()
            .load(selectedFile)
            .diskCacheStrategy(DiskCacheStrategy.NONE)
            .skipMemoryCache(true)
            .into(object : ImageViewTarget<BitmapPaletteWrapper>(binding.editorImage) {
                override fun onResourceReady(
                    resource: BitmapPaletteWrapper,
                    transition: Transition<in BitmapPaletteWrapper>?
                ) {
                    RetroColorUtil.getColor(resource.palette, Color.TRANSPARENT)
                    albumArtBitmap = resource.bitmap?.let { ImageUtil.resizeBitmap(it, 2048) }
                    setImageBitmap(
                        albumArtBitmap,
                        RetroColorUtil.getColor(
                            resource.palette,
                            defaultFooterColor()
                        )
                    )
                    deleteAlbumArt = false
                    dataChanged()
                    setResult(Activity.RESULT_OK)
                }

                override fun onLoadFailed(errorDrawable: Drawable?) {
                    super.onLoadFailed(errorDrawable)
                    showToast(R.string.error_load_failed, Toast.LENGTH_LONG)
                }

                override fun setResource(resource: BitmapPaletteWrapper?) {}
            })
    }

    companion object {
        val TAG: String = SongTagEditorActivity::class.java.simpleName
    }

    override val editorImage: ImageView
        get() = binding.editorImage
}
