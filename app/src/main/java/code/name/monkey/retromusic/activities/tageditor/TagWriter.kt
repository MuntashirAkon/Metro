package code.name.monkey.retromusic.activities.tageditor

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.media.MediaScannerConnection
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.extensions.showToast
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.misc.UpdateToastMediaScannerCompletionListener
import code.name.monkey.retromusic.model.AudioTagInfo
import code.name.monkey.retromusic.util.MusicUtil.createAlbumArtFile
import code.name.monkey.retromusic.util.MusicUtil.deleteAlbumArt
import code.name.monkey.retromusic.util.MusicUtil.insertAlbumArt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.audio.exceptions.CannotReadException
import org.jaudiotagger.audio.exceptions.CannotWriteException
import org.jaudiotagger.audio.exceptions.InvalidAudioFrameException
import org.jaudiotagger.audio.exceptions.ReadOnlyFileException
import org.jaudiotagger.tag.FieldDataInvalidException
import org.jaudiotagger.tag.TagException
import org.jaudiotagger.tag.images.AndroidArtwork
import org.jaudiotagger.tag.images.Artwork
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

        /** Writes straight into the files (before Android 11). False if any file was not written. */
        suspend fun writeTagsToFiles(context: Context, info: AudioTagInfo): Boolean {
            val edit = withContext(Dispatchers.Main) {
                MusicPlayerRemote.musicService?.beginFileEdit(info.filePaths.orEmpty())
            }
            var failed = false
            return withContext(Dispatchers.IO) {
                var artwork: Artwork? = null
                var albumArtFile: File? = null
                if (info.artworkInfo?.artwork != null) {
                    try {
                        albumArtFile = createAlbumArtFile(context).canonicalFile
                        info.artworkInfo.artwork.compress(
                            Bitmap.CompressFormat.JPEG,
                            100,
                            albumArtFile.outputStream()
                        )
                        artwork = AndroidArtwork.createArtworkFromFile(albumArtFile)
                    } catch (e: IOException) {
                        e.printStackTrace()
                    }
                }
                var wroteArtwork = false
                var deletedArtwork = false
                for (filePath in info.filePaths!!) {
                    try {
                        val audioFile = AudioFileIO.read(File(filePath))
                        val tag = audioFile.tagOrCreateAndSetDefault
                        if (info.fieldKeyValueMap != null) {
                            for ((key, value) in info.fieldKeyValueMap) {
                                try {
                                    if (value.isBlank()) tag.deleteField(key) else tag.setField(key, value)
                                } catch (e: FieldDataInvalidException) {
                                    withContext(Dispatchers.Main) {
                                        context.showToast(R.string.could_not_write_tags_to_file)
                                    }
                                    return@withContext false
                                } catch (e: Exception) {
                                    e.printStackTrace()
                                }
                            }
                        }
                        if (info.artworkInfo != null) {
                            if (info.artworkInfo.artwork == null) {
                                tag.deleteArtworkField()
                                deletedArtwork = true
                            } else if (artwork != null) {
                                tag.deleteArtworkField()
                                tag.setField(artwork)
                                wroteArtwork = true
                            }
                        }
                        audioFile.commit()
                    } catch (e: CannotReadException) {
                        e.printStackTrace()
                        failed = true
                    } catch (e: IOException) {
                        e.printStackTrace()
                        failed = true
                    } catch (e: CannotWriteException) {
                        e.printStackTrace()
                        failed = true
                    } catch (e: TagException) {
                        e.printStackTrace()
                        failed = true
                    } catch (e: ReadOnlyFileException) {
                        e.printStackTrace()
                        failed = true
                    } catch (e: InvalidAudioFrameException) {
                        e.printStackTrace()
                        failed = true
                    }
                }
                if (wroteArtwork) {
                    insertAlbumArt(context, info.artworkInfo!!.albumId, albumArtFile!!.path)
                } else if (deletedArtwork) {
                    deleteAlbumArt(context, info.artworkInfo!!.albumId)
                }
                scan(context, info.filePaths)
                !failed
            }.also {
                withContext(Dispatchers.Main) {
                    MusicPlayerRemote.musicService?.endFileEdit(edit)
                }
            }
        }

        @RequiresApi(Build.VERSION_CODES.R)
        suspend fun writeTagsToFilesR(context: Context, info: AudioTagInfo): List<File?> =
            withContext(Dispatchers.IO) {
                val cacheFiles = mutableListOf<File?>()
                var artwork: Artwork? = null
                var albumArtFile: File? = null
                if (info.artworkInfo?.artwork != null) {
                    try {
                        albumArtFile = createAlbumArtFile(context).canonicalFile
                        info.artworkInfo.artwork.compress(
                            Bitmap.CompressFormat.JPEG,
                            100,
                            albumArtFile.outputStream()
                        )
                        artwork = AndroidArtwork.createArtworkFromFile(albumArtFile)
                    } catch (e: IOException) {
                        e.printStackTrace()
                    }
                }
                var wroteArtwork = false
                var deletedArtwork = false
                for ((index, filePath) in info.filePaths!!.withIndex()) {
                    var written: File? = null
                    try {
                        val originFile = File(filePath)
                        // Unique name: two songs of an album may share a file name
                        val cacheFile = File(context.cacheDir, "tag_${index}_${originFile.name}")
                        originFile.inputStream().use { input ->
                            cacheFile.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                        val audioFile = AudioFileIO.read(cacheFile)
                        val tag = audioFile.tagOrCreateAndSetDefault
                        if (info.fieldKeyValueMap != null) {
                            for ((key, value) in info.fieldKeyValueMap) {
                                try {
                                    if (value.isBlank()) tag.deleteField(key) else tag.setField(key, value)
                                } catch (e: FieldDataInvalidException) {
                                    withContext(Dispatchers.Main) {
                                        context.showToast(R.string.could_not_write_tags_to_file)
                                    }
                                    return@withContext listOf<File?>()
                                } catch (e: Exception) {
                                    e.printStackTrace()
                                }
                            }
                        }
                        if (info.artworkInfo != null) {
                            if (info.artworkInfo.artwork == null) {
                                tag.deleteArtworkField()
                                deletedArtwork = true
                            } else if (artwork != null) {
                                tag.deleteArtworkField()
                                tag.setField(artwork)
                                wroteArtwork = true
                            }
                        }
                        audioFile.commit()
                        written = cacheFile
                    } catch (e: CannotReadException) {
                        e.printStackTrace()
                    } catch (e: IOException) {
                        e.printStackTrace()
                    } catch (e: CannotWriteException) {
                        e.printStackTrace()
                    } catch (e: TagException) {
                        e.printStackTrace()
                    } catch (e: ReadOnlyFileException) {
                        e.printStackTrace()
                    } catch (e: InvalidAudioFrameException) {
                        e.printStackTrace()
                    }
                    cacheFiles.add(written)
                }
                if (wroteArtwork) {
                    insertAlbumArt(context, info.artworkInfo!!.albumId, albumArtFile!!.path)
                } else if (deletedArtwork) {
                    deleteAlbumArt(context, info.artworkInfo!!.albumId)
                }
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