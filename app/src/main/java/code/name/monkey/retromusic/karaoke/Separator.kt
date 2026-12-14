package code.name.monkey.retromusic.karaoke

/**
 * A model that finds the singing in a spectrogram. It is run on blocks of
 * [block] frames, of which the middle [core] are kept and [context] either
 * side are only heard.
 */
interface Separator : AutoCloseable {
    val nFft: Int
    val core: Int
    val context: Int
    val block: Int get() = core + 2 * context

    /**
     * [spectra] holds [block] frames, each four planes of [VocalRemover.BINS]
     * (left real, left imaginary, right real, right imaginary). Replaces the
     * mix in them with the voice alone.
     */
    fun separate(spectra: Array<FloatArray>)
}
