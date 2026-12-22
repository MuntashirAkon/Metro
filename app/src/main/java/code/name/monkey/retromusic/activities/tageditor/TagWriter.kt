package code.name.monkey.retromusic.activities.tageditor

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.media.MediaScannerConnection
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import code.name.monkey.retromusic.extensions.showToast
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.misc.UpdateToastMediaScannerCompletionListener
import code.name.monkey.retromusic.model.AudioTagInfo
import code.name.monkey.retromusic.util.AudioTags
import code.name.monkey.retromusic.util.MusicUtil.createAlbumArtFile
import code.name.monkey.retromusic.util.MusicUtil.deleteAlbumArt
import code.name.monkey.retromusic.util.MusicUtil.insertAlbumArt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class TagWriter {

    companion object {

        suspend fun scan(context: Context, toBeScanned: List<String?>?) {
            if (toBeScanned.isNullOrEmpty()) {
                Log.i("scan", "scan: Empty")
                context.showToast("Scan file from folder")
                return
            }
            MediaScannerConnection.scanFile(
                context,
                toBeScanned.toTypedArray(),
                null,
                withContext(Dispatchers.Main) {
                    if (context is Activity) UpdateToastMediaScannerCompletionListener(
                        context, toBeScanned
                    ) else null
                }
            )
        }

        /** The new cover as a JPEG (also kept as a file for the MediaStore), if there is one. */
        private fun createCover(context: Context, info: AudioTagInfo): File? {
            val bitmap = info.artworkInfo?.artwork ?: return null
            return try {
                createAlbumArtFile(context).canonicalFile.also { file ->
                    file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it) }
                }
            } catch (e: IOException) {
                e.printStackTrace()
                null
            }
        }

        private fun writeFile(file: File, info: AudioTagInfo, cover: File?): Boolean {
            val fields = info.fieldKeyValueMap
            if (fields != null && !AudioTags.write(file, fields)) return false
            val artwork = info.artworkInfo ?: return true
            // A new cover that could not be prepared must not remove the old one
            if (artwork.artwork != null && cover == null) return false
            return AudioTags.writeCover(file, cover?.readBytes())
        }

        private fun updateAlbumArt(context: Context, info: AudioTagInfo, cover: File?) {
            val artwork = info.artworkInfo ?: return
            if (cover != null) {
                insertAlbumArt(context, artwork.albumId, cover.path)
            } else if (artwork.artwork == null) {
                deleteAlbumArt(context, artwork.albumId)
            }
        }

        /** Writes straight into the files (before Android 11). False if any file was not written. */
        suspend fun writeTagsToFiles(context: Context, info: AudioTagInfo): Boolean {
            val edit = withContext(Dispatchers.Main) {
                MusicPlayerRemote.musicService?.beginFileEdit(info.filePaths.orEmpty())
            }
            return try {
                withContext(Dispatchers.IO) {
                    val cover = createCover(context, info)
                    var ok = true
                    for (path in info.filePaths!!) {
                        ok = writeFile(File(path), info, cover) && ok
                    }
                    updateAlbumArt(context, info, cover)
                    scan(context, info.filePaths)
                    ok
                }
            } finally {
                withContext(Dispatchers.Main) {
                    MusicPlayerRemote.musicService?.endFileEdit(edit)
                }
            }
        }

        /** Tags a copy of each song in the cache. An entry is null when its file was not written. */
        @RequiresApi(Build.VERSION_CODES.R)
        suspend fun writeTagsToFilesR(context: Context, info: AudioTagInfo): List<File?> =
            withContext(Dispatchers.IO) {
                val cover = createCover(context, info)
                val cacheFiles = info.filePaths!!.mapIndexed { index, path ->
                    try {
                        val originFile = File(path)
                        // Unique name: two songs of an album may share a file name
                        val cacheFile = File(context.cacheDir, "tag_${index}_${originFile.name}")
                        originFile.copyTo(cacheFile, overwrite = true)
                        cacheFile.takeIf { writeFile(it, info, cover) }
                    } catch (e: IOException) {
                        e.printStackTrace()
                        null
                    }
                }
                updateAlbumArt(context, info, cover)
                if (cacheFiles.all { it == null }) listOf() else cacheFiles
            }

        /**
         * Copies the tagged copies over the songs, after the user allowed the write. The player is
         * paused meanwhile and reopens the song where it was: the file changes under its feet.
         * False if any song was not written.
         */
        suspend fun commitCacheFiles(
            context: Context,
            cacheFiles: List<File?>,
            uris: List<Uri>,
            paths: List<String>
        ): Boolean {
            if (cacheFiles.isEmpty() || cacheFiles.size != uris.size) return false
            val edit = withContext(Dispatchers.Main) {
                MusicPlayerRemote.musicService?.beginFileEdit(paths)
            }
            return try {
                withContext(Dispatchers.IO) {
                    var ok = true
                    cacheFiles.forEachIndexed { i, file ->
                        val written = try {
                            // "rwt" truncates: plain "w" may leave the old file's tail behind
                            file != null && context.contentResolver.openOutputStream(uris[i], "rwt")
                                ?.use { output -> file.inputStream().use { it.copyTo(output) } } != null
                        } catch (e: Exception) {
                            e.printStackTrace()
                            false
                        }
                        ok = written && ok
                    }
                    ok
                }
            } finally {
                withContext(Dispatchers.Main) {
                    MusicPlayerRemote.musicService?.endFileEdit(edit)
                }
            }
        }
    }
}