package code.name.monkey.retromusic.service.fx

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import code.name.monkey.retromusic.service.SpatialFx
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp

/**
 * Software Reverb, Echo and 8D for the ExoPlayer engine. It works on the decoded PCM itself, so it
 * does not depend on what the device's audio effects library offers (which is what kept the
 * system reverb from working on some phones).
 *
 * The levels are read from [SpatialFx] on every buffer. Only 16-bit PCM with one or two channels
 * is processed; any other format goes through untouched.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class FxAudioProcessor : BaseAudioProcessor() {

    private var sampleRate = 44100
    private var channels = 2
    private var process = false

    // Reverb (Freeverb: 8 parallel combs + 4 allpasses per channel)
    private var combsL = arrayOf<Comb>()
    private var combsR = arrayOf<Comb>()
    private var allpassL = arrayOf<Allpass>()
    private var allpassR = arrayOf<Allpass>()

    // Echo
    private var echoL = FloatArray(0)
    private var echoR = FloatArray(0)
    private var echoIdx = 0

    private var gainL = 1f
    private var gainR = 1f

    /**
     * Bass handover for Auto Mix: 1 leaves the sound alone, 0 takes most of the low end out. Done
     * here, in software, so it does not depend on the phone's equalizer.
     */
    @Volatile
    var bassLevel = 1f

    private var bassAlpha = 0.02f
    private var lowL = 0f
    private var lowR = 0f
    private var cutNow = 0f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        sampleRate = inputAudioFormat.sampleRate
        channels = inputAudioFormat.channelCount
        process = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT && channels in 1..2
        bassAlpha = (1.0 - exp(-2.0 * Math.PI * BASS_SPLIT_HZ / sampleRate)).toFloat()
        buildState()
        return inputAudioFormat
    }

    private fun buildState() {
        val scale = sampleRate / 44100f
        fun size(n: Int) = maxOf(1, (n * scale).toInt())
        combsL = COMB_TUNING.map { Comb(size(it)) }.toTypedArray()
        combsR = COMB_TUNING.map { Comb(size(it + STEREO_SPREAD)) }.toTypedArray()
        allpassL = ALLPASS_TUNING.map { Allpass(size(it)) }.toTypedArray()
        allpassR = ALLPASS_TUNING.map { Allpass(size(it + STEREO_SPREAD)) }.toTypedArray()
        val echoSize = maxOf(1, (sampleRate * ECHO_MS / 1000f).toInt())
        echoL = FloatArray(echoSize)
        echoR = FloatArray(echoSize)
        echoIdx = 0
    }

    override fun onFlush() {
        // A seek or a new song: do not carry the old tail over
        if (process) buildState()
        gainL = 1f
        gainR = 1f
        lowL = 0f
        lowR = 0f
        cutNow = 0f
    }

    override fun onReset() {
        process = false
        combsL = arrayOf()
        combsR = arrayOf()
        allpassL = arrayOf()
        allpassR = arrayOf()
        echoL = FloatArray(0)
        echoR = FloatArray(0)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val out = replaceOutputBuffer(size)
        val frames = size / (2 * channels)
        if (!process || frames == 0) {
            out.put(inputBuffer)
        } else {
            processFrames(inputBuffer, out, frames)
        }
        out.flip()
    }

    private fun processFrames(input: ByteBuffer, out: ByteBuffer, frames: Int) {
        val reverbAmt = SpatialFx.reverbLevel / 100f
        val echoAmt = SpatialFx.echoLevel / 100f
        val doReverb = reverbAmt > 0f
        val doEcho = echoAmt > 0f
        val stereo = channels == 2

        // 8D: the gains glide from where they were to where they should be by the end of the buffer
        val targetL = if (stereo) SpatialFx.left() else 1f
        val targetR = if (stereo) SpatialFx.right() else 1f
        val stepL = (targetL - gainL) / frames
        val stepR = (targetR - gainR) / frames
        var gl = gainL
        var gr = gainR

        val dry = 1f - 0.25f * reverbAmt
        val wetGain = reverbAmt * WET_SCALE
        val feedback = ROOM_FEEDBACK
        val damp1 = DAMP
        val damp2 = 1f - DAMP
        val echoMix = echoAmt * 0.7f
        val echoFeedback = 0.3f + echoAmt * 0.3f

        val cutTarget = (1f - bassLevel).coerceIn(0f, 1f) * BASS_CUT_MAX
        val doCut = cutTarget > 0f || cutNow > 0f
        val cutStep = (cutTarget - cutNow) / frames

        for (i in 0 until frames) {
            var l = input.getShort() / 32768f
            var r = if (stereo) input.getShort() / 32768f else l
            if (doCut) {
                cutNow += cutStep
                lowL += bassAlpha * (l - lowL)
                l -= cutNow * lowL
                if (stereo) {
                    lowR += bassAlpha * (r - lowR)
                    r -= cutNow * lowR
                } else {
                    r = l
                }
            }
            val inL = l
            val inR = r

            if (doReverb) {
                val feed = (inL + inR) * FIXED_GAIN
                var wl = 0f
                var wr = 0f
                for (c in combsL) wl += c.process(feed, feedback, damp1, damp2)
                for (c in combsR) wr += c.process(feed, feedback, damp1, damp2)
                for (a in allpassL) wl = a.process(wl)
                for (a in allpassR) wr = a.process(wr)
                l = inL * dry + wl * wetGain
                r = inR * dry + wr * wetGain
            }

            if (doEcho) {
                val dl = echoL[echoIdx]
                val dr = echoR[echoIdx]
                // Ping-pong: each side repeats into the other one
                echoL[echoIdx] = l + dr * echoFeedback
                echoR[echoIdx] = r + dl * echoFeedback
                l += dl * echoMix
                r += dr * echoMix
                if (++echoIdx >= echoL.size) echoIdx = 0
            }

            gl += stepL
            gr += stepR
            l *= gl
            r *= gr

            out.putShort(toShort(l))
            if (stereo) out.putShort(toShort(r))
        }
        gainL = targetL
        gainR = targetR
    }

    private fun toShort(v: Float): Short =
        (v * 32767f).toInt().coerceIn(-32768, 32767).toShort()

    private class Comb(size: Int) {
        private val buf = FloatArray(size)
        private var idx = 0
        private var store = 0f

        fun process(input: Float, feedback: Float, damp1: Float, damp2: Float): Float {
            val out = buf[idx]
            store = out * damp2 + store * damp1
            if (abs(store) < 1e-15f) store = 0f
            buf[idx] = input + store * feedback
            if (++idx >= buf.size) idx = 0
            return out
        }
    }

    private class Allpass(size: Int) {
        private val buf = FloatArray(size)
        private var idx = 0

        fun process(input: Float): Float {
            val b = buf[idx]
            val out = -input + b
            buf[idx] = input + b * 0.5f
            if (++idx >= buf.size) idx = 0
            return out
        }
    }

    private companion object {
        val COMB_TUNING = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617)
        val ALLPASS_TUNING = intArrayOf(556, 441, 341, 225)
        const val STEREO_SPREAD = 23
        const val FIXED_GAIN = 0.015f
        const val WET_SCALE = 1.4f

        // A big hall: long tail, soft highs ("slowed + reverb")
        const val ROOM_FEEDBACK = 0.28f * 0.9f + 0.7f
        const val DAMP = 0.3f * 0.4f
        const val ECHO_MS = 380f

        const val BASS_SPLIT_HZ = 150.0
        const val BASS_CUT_MAX = 0.9f
    }
}
