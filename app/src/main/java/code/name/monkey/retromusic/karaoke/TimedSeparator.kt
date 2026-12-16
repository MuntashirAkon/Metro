package code.name.monkey.retromusic.karaoke

import android.os.Handler
import android.os.Looper

/**
 * Times the first blocks a live separation runs and says, once, whether the phone
 * keeps up: [report] gets the text to show. Everything else is passed on.
 */
class TimedSeparator(
    private val inner: Separator,
    private val rate: Int,
    private val report: (String) -> Unit,
) : Separator {
    override val nFft get() = inner.nFft
    override val core get() = inner.core
    override val context get() = inner.context

    private var blocks = 0
    private var spentNs = 0L

    override fun separate(spectra: Array<FloatArray>) {
        val start = System.nanoTime()
        inner.separate(spectra)
        if (blocks < SAMPLE) {
            spentNs += System.nanoTime() - start
            if (++blocks == SAMPLE) {
                val perBlockMs = spentNs / SAMPLE / 1_000_000.0
                val musicMs = core * VocalRemover.HOP * 1000.0 / rate
                val where = (inner as? MdxModel)?.let { if (it.usesGpu) "GPU" else "CPU" } ?: "CPU"
                val speed = musicMs / perBlockMs
                val text = String.format(
                    java.util.Locale.US, "%s: %.0f ms per %.0f ms of music (%.1fx real time)%s",
                    where, perBlockMs, musicMs, speed, (if (speed < 1.2) " - too slow" else "") + (if (inner is MdxModel && !inner.usesGpu) "\n" + MdxModel.gpuNote else "")
                )
                Handler(Looper.getMainLooper()).post { report(text) }
            }
        }
    }

    override fun close() = inner.close()

    private companion object {
        const val SAMPLE = 3
    }
}
