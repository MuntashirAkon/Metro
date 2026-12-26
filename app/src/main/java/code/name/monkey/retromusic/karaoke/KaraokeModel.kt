package code.name.monkey.retromusic.karaoke

import android.content.Context
import androidx.preference.PreferenceManager

/** The models to choose from in the audio settings. */
enum class KaraokeModel(
    val value: String,
    /** Added to the saved files' names, so each model keeps its own result. */
    val suffix: String,
    private val directory: String,
    private val file: ModelFile,
    private val parts: List<String>,
) {
    /** Spleeter: fast, leaves some of the voice and band mixed. */
    LIGHT(
        "light", "", "karaoke-model",
        ModelFile(
            "spleeter_2stems_128.bin", 39_339_964L,
            "170273945af2a6398717797e0ca900e95875ccf3ae0b874816e67038632eb0c3",
        ),
        listOf("voice", "band"),
    ),

    /** MDX-Net: a cleaner separation, much more work (wants the GPU). */
    QUALITY(
        "quality", "-hq", "karaoke-model-hq",
        ModelFile(
            "kuielab_a_vocals_96_parts.bin", 14_905_600L,
            "85cd4ad914b4ae065177a87c2225c49c6b5d7b634e8060cb95ceb653bf9c8ab9",
        ),
        List(6) { "part$it" },
    );

    /** Whether the model is already on the phone (no download needed). */
    fun isHere(context: Context): Boolean = java.io.File(context.filesDir, "$directory/ready").exists()

    /** Downloads the model if it is not here yet, and loads it. */
    fun open(context: Context, checkCancelled: () -> Unit, onDownload: (Float) -> Unit): Separator =
        load(fetch(context, checkCancelled, onDownload))

    /** Downloads the model if it is not here yet. */
    fun fetch(context: Context, checkCancelled: () -> Unit, onDownload: (Float) -> Unit): List<java.io.File> =
        file.fetch(context, directory, parts, checkCancelled, onDownload)

    /** Loads the model; a GPU model must then be run on this same thread. */
    fun load(files: List<java.io.File>): Separator {
        return when (this) {
            LIGHT -> SpleeterModel.load(files)
            QUALITY -> MdxModel.load(files)
        }
    }

    companion object {
        const val PREFERENCE = "karaoke_model"

        fun chosen(context: Context): KaraokeModel {
            val saved = PreferenceManager.getDefaultSharedPreferences(context)
                .getString(PREFERENCE, LIGHT.value)
            return values().firstOrNull { it.value == saved } ?: LIGHT
        }
    }
}
