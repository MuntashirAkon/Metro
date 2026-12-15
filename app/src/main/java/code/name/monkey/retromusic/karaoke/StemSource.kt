package code.name.monkey.retromusic.karaoke

/** Where [StemPlayer] gets the two parts of a song from, as 16-bit stereo frames. */
interface StemSource {
    val rate: Int
    val durationMs: Int

    /**
     * Up to [frames] frames of each part. 0 means nothing yet (live work is
     * still going), -1 means the song is over.
     */
    fun read(music: ShortArray, voice: ShortArray, frames: Int): Int

    fun seek(us: Long)
    fun release()
}
