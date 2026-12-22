package code.name.monkey.retromusic.network

/** بصمة صوتية ناتجة من Chromaprint (نفس ناتج fpcalc). */
class AudioFingerprint(val fingerprint: String, val durationSec: Int)

/**
 * مولّد البصمة الصوتية. AcoustID بياخد البصمة (Chromaprint) مش الملف نفسه، وتوليدها
 * محتاج مكتبة native (C/C++) مش موجودة في المشروع حالياً.
 *
 * لحد ما تضيف مكتبة Chromaprint للأندرويد (JNI)، الـ [ChromaprintFingerprinter] بيرجّع null
 * والـ pipeline بيكمّل عادي بباقي المصادر. لما تجهز المكتبة، نفّذ [fingerprint] هناك وخلاص.
 */
fun interface AudioFingerprinter {
    suspend fun fingerprint(path: String, durationSec: Int): AudioFingerprint?
}

object ChromaprintFingerprinter : AudioFingerprinter {
    override suspend fun fingerprint(path: String, durationSec: Int): AudioFingerprint? {
        // TODO: استدعاء Chromaprint native (decode الصوت -> chromaprint_get_fingerprint)
        return null
    }
}
