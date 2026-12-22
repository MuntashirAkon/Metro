package code.name.monkey.retromusic.util

import android.os.ParcelFileDescriptor
import android.util.Log
import com.kyant.taglib.Picture
import com.kyant.taglib.TagLib
import org.jaudiotagger.tag.FieldKey
import java.io.File

/**
 * Reads and writes song tags with TagLib. It handles the files jaudiotagger refused: Opus, WAV,
 * AAC, fragmented MP4 and files whose extension does not match their content.
 * [FieldKey] is only used as the name of a field.
 */
object AudioTags {

    private const val TAG = "AudioTags"

    private val NAMES = mapOf(
        FieldKey.TITLE to "TITLE",
        FieldKey.ALBUM to "ALBUM",
        FieldKey.ARTIST to "ARTIST",
        FieldKey.ALBUM_ARTIST to "ALBUMARTIST",
        FieldKey.COMPOSER to "COMPOSER",
        FieldKey.GENRE to "GENRE",
        FieldKey.YEAR to "DATE",
        FieldKey.TRACK to "TRACKNUMBER",
        FieldKey.TRACK_TOTAL to "TRACKTOTAL",
        FieldKey.DISC_NO to "DISCNUMBER",
        FieldKey.DISC_TOTAL to "DISCTOTAL",
        FieldKey.LYRICS to "LYRICS"
    )

    // Formats that keep "number/total" in one field
    private val COMBINED = setOf("mp3", "m4a", "m4b", "mp4", "aac", "wav", "aif", "aiff")

    private fun open(file: File, mode: Int) = ParcelFileDescriptor.open(file, mode).detachFd()

    private fun properties(file: File): HashMap<String, Array<String>>? = try {
        TagLib.getMetadata(open(file, ParcelFileDescriptor.MODE_READ_ONLY), false)?.propertyMap
    } catch (e: Exception) {
        Log.w(TAG, "Cannot read ${file.name}", e)
        null
    }

    /** All the fields of the file, or null if it cannot be read. */
    fun read(path: String): Map<FieldKey, String>? {
        val map = properties(File(path)) ?: return null
        val fields = NAMES.mapValues { map[it.value]?.firstOrNull().orEmpty() }.toMutableMap()
        for ((number, total) in listOf(
            FieldKey.TRACK to FieldKey.TRACK_TOTAL, FieldKey.DISC_NO to FieldKey.DISC_TOTAL
        )) {
            val value = fields.getValue(number)
            if ('/' in value) {
                fields[number] = value.substringBefore('/')
                fields[total] = value.substringAfter('/')
            }
        }
        return fields
    }

    fun lyrics(path: String): String? = read(path)?.get(FieldKey.LYRICS)

    fun cover(path: String): ByteArray? = try {
        TagLib.getFrontCover(open(File(path), ParcelFileDescriptor.MODE_READ_ONLY))?.data
    } catch (e: Exception) {
        Log.w(TAG, "Cannot read the cover of $path", e)
        null
    }

    /** Changes only the fields that differ; a blank value removes the field. */
    fun write(file: File, values: Map<FieldKey, String>): Boolean {
        val map = properties(file) ?: return false
        var changed = false
        fun set(name: String, value: String) {
            if (map[name]?.firstOrNull().orEmpty() == value) return
            if (value.isBlank()) map.remove(name) else map[name] = arrayOf(value)
            changed = true
        }

        fun setPair(number: FieldKey, total: FieldKey) {
            if (number !in values && total !in values) return
            val name = NAMES.getValue(number)
            val totalName = NAMES.getValue(total)
            val old = map[name]?.firstOrNull().orEmpty()
            val newNumber = values[number] ?: old.substringBefore('/')
            val newTotal = values[total]
                ?: if ('/' in old) old.substringAfter('/') else map[totalName]?.firstOrNull().orEmpty()
            val combined = '/' in old ||
                (totalName !in map && file.extension.lowercase() in COMBINED)
            if (combined) {
                set(name, if (newTotal.isBlank()) newNumber else "$newNumber/$newTotal")
            } else {
                set(name, newNumber)
                set(totalName, newTotal)
            }
        }

        val paired = setOf(FieldKey.TRACK, FieldKey.TRACK_TOTAL, FieldKey.DISC_NO, FieldKey.DISC_TOTAL)
        for ((key, value) in values) {
            if (key !in paired) set(NAMES[key] ?: continue, value)
        }
        setPair(FieldKey.TRACK, FieldKey.TRACK_TOTAL)
        setPair(FieldKey.DISC_NO, FieldKey.DISC_TOTAL)
        if (!changed) return true
        return try {
            TagLib.savePropertyMap(open(file, ParcelFileDescriptor.MODE_READ_WRITE), map)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot write ${file.name}", e)
            false
        }
    }

    /** Replaces the cover with [jpeg], or removes it when null. */
    fun writeCover(file: File, jpeg: ByteArray?): Boolean = try {
        val pictures: Array<Picture> =
            if (jpeg == null) emptyArray()
            else arrayOf(Picture(jpeg, "", "Front Cover", "image/jpeg"))
        TagLib.savePictures(open(file, ParcelFileDescriptor.MODE_READ_WRITE), pictures)
    } catch (e: Exception) {
        Log.w(TAG, "Cannot write the cover of ${file.name}", e)
        false
    }
}
