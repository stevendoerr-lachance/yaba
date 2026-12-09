package dev.steven.s3control.audio

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure onset + silence trimmer for microphone recordings of bike sounds ([dev.steven.s3control.ble.SoundRunner]).
 *
 * Since S3 firmware neither reports a clip's length over BLE nor emits a BLE notification when playback
 * finishes (`audiotask.c:323-326` only messages the motor MCU), each take listens for a sustained onset
 * above the ambient floor, keeps a short pre-roll (`80 ms`), and finishes after `800 ms` of post-onset
 * silence (or at [maxDurationMs]), applying short edge fades so the resulting WAV never clicks.
 */
object TakeTrim {
    const val DEFAULT_SAMPLE_RATE = 44_100
    const val PRE_ROLL_MS = 80
    const val SILENCE_HOLD_MS = 800
    const val MAX_TAKE_MS = 14_000
    const val MIN_ONSET_PEAK = 520
    const val MIN_SILENCE_PEAK = 360

    sealed interface Outcome {
        data class Saved(
            val samples: ShortArray,
            val sampleRate: Int,
            val seconds: Float,
            val peak: Int,
            val hitCap: Boolean,
        ) : Outcome

        data class Silent(val noisePeak: Int) : Outcome
        data object Disturbed : Outcome
    }

    /**
     * Trims a completed raw mono 16-bit buffer (used by unit tests and offline/demo scripted takes).
     */
    fun trim(
        raw: ShortArray,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        silenceHoldMs: Int = SILENCE_HOLD_MS,
        preRollMs: Int = PRE_ROLL_MS,
        maxTakeMs: Int = MAX_TAKE_MS,
    ): Outcome {
        if (raw.isEmpty() || sampleRate <= 0) return Outcome.Silent(0)
        val windowSamples = max(1, sampleRate * 20 / 1000) // 20 ms energy windows
        val totalWindows = (raw.size + windowSamples - 1) / windowSamples
        if (totalWindows == 0) return Outcome.Silent(0)

        val winPeaks = IntArray(totalWindows)
        var globalPeak = 0
        for (w in 0 until totalWindows) {
            val start = w * windowSamples
            val end = min(raw.size, start + windowSamples)
            var p = 0
            for (i in start until end) {
                val a = abs(raw[i].toInt())
                if (a > p) p = a
            }
            winPeaks[w] = p
            if (p > globalPeak) globalPeak = p
        }

        // Ambient estimate from the quietest initial windows (first 160 ms).
        val probeCount = min(totalWindows, 8)
        val sortedProbe = winPeaks.copyOf(probeCount).sorted()
        val ambient = sortedProbe[probeCount / 2]
        val onsetThr = max(MIN_ONSET_PEAK, (ambient * 2.6f).toInt().coerceAtMost(6_000))
        val silenceThr = max(MIN_SILENCE_PEAK, (ambient * 1.7f).toInt().coerceAtMost(onsetThr - 80))

        // Require either 2 consecutive windows >= onsetThr or 1 strong window >= onsetThr * 1.5.
        var onsetWin = -1
        for (w in 0 until totalWindows) {
            val strong = winPeaks[w] >= (onsetThr * 3) / 2
            val sustained = winPeaks[w] >= onsetThr && (w + 1 < totalWindows && winPeaks[w + 1] >= onsetThr)
            if (strong || sustained) {
                onsetWin = w
                break
            }
        }
        if (onsetWin < 0) return Outcome.Silent(globalPeak)

        val silenceWinsNeeded = max(1, silenceHoldMs / 20)
        val maxWins = max(1, maxTakeMs / 20)
        var quietRun = 0
        var lastActiveWin = onsetWin
        var hitCap = false

        for (w in onsetWin until totalWindows) {
            if (w - onsetWin >= maxWins) {
                lastActiveWin = w
                hitCap = true
                break
            }
            if (winPeaks[w] >= silenceThr) {
                lastActiveWin = w
                quietRun = 0
            } else {
                quietRun++
                if (quietRun >= silenceWinsNeeded) break
            }
        }

        val preRollSamples = (sampleRate.toLong() * preRollMs / 1000L).toInt()
        val tailPadSamples = (sampleRate.toLong() * 60 / 1000L).toInt() // 60 ms natural decay tail
        val startSample = (onsetWin * windowSamples - preRollSamples).coerceAtLeast(0)
        val maxSamples = (sampleRate.toLong() * maxTakeMs / 1000L).toInt()
        val endSample = min(raw.size, min(startSample + maxSamples, (lastActiveWin + 1) * windowSamples + tailPadSamples))
        if (endSample <= startSample) return Outcome.Silent(globalPeak)

        val clipped = raw.copyOfRange(startSample, endSample)
        applyEdgeFade(clipped, sampleRate)
        var peak = 0
        for (s in clipped) {
            val a = abs(s.toInt())
            if (a > peak) peak = a
        }
        return Outcome.Saved(
            samples = clipped,
            sampleRate = sampleRate,
            seconds = clipped.size / sampleRate.toFloat(),
            peak = peak,
            hitCap = hitCap,
        )
    }

    /** Maps a window peak amplitude (`0..32767`) to a 7-row dot-matrix column mask (`0b0001000`..`0b1111111`). */
    fun levelColumnMask(peak: Int): Int = when {
        peak < 350 -> 0b0001000
        peak < 1_400 -> 0b0011100
        peak < 4_500 -> 0b0111110
        else -> 0b1111111
    }

    private fun applyEdgeFade(pcm: ShortArray, sampleRate: Int) {
        val fadeIn = min(pcm.size / 2, max(1, sampleRate / 200))  // 5 ms
        val fadeOut = min(pcm.size / 2, max(1, sampleRate / 66))  // 15 ms
        for (i in 0 until fadeIn) {
            pcm[i] = (pcm[i] * (i / fadeIn.toFloat())).toInt().toShort()
        }
        for (i in 0 until fadeOut) {
            val idx = pcm.size - 1 - i
            pcm[idx] = (pcm[idx] * (i / fadeOut.toFloat())).toInt().toShort()
        }
    }
}
