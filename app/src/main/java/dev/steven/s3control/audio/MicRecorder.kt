package dev.steven.s3control.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

/**
 * Microphone seam so [dev.steven.s3control.ble.SoundRunner] runs against scripted PCM samples in JVM
 * unit tests and emulator demo mode, and against [AndroidSoundMic] on a real phone.
 */
interface SoundMic {
    suspend fun recordTake(
        onReadyToTrigger: suspend () -> Unit,
        isDisturbed: () -> Boolean,
        onLevelMask: (Int) -> Unit,
        maxDurationMs: Int = TakeTrim.MAX_TAKE_MS,
        silenceHoldMs: Int = TakeTrim.SILENCE_HOLD_MS,
    ): TakeTrim.Outcome
}

class AndroidSoundMic(context: Context) : SoundMic {
    private val app = context.applicationContext

    @SuppressLint("MissingPermission")
    override suspend fun recordTake(
        onReadyToTrigger: suspend () -> Unit,
        isDisturbed: () -> Boolean,
        onLevelMask: (Int) -> Unit,
        maxDurationMs: Int,
        silenceHoldMs: Int,
    ): TakeTrim.Outcome = withContext(Dispatchers.IO) {
        val rate = TakeTrim.DEFAULT_SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(rate / 5 * 2)
        val bufBytes = max(minBuf * 2, 16 * 1024)

        val audioManager = app.getSystemService(AudioManager::class.java)
        val supportsUnprocessed = audioManager?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val recorder = createRecorder(rate, bufBytes, supportsUnprocessed)
            ?: return@withContext TakeTrim.Outcome.Silent(0)

        try {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                return@withContext TakeTrim.Outcome.Silent(0)
            }

            val chunkSamples = rate * 20 / 1000 // 20 ms chunks (882 samples @ 44.1 kHz)
            val chunk = ShortArray(chunkSamples)
            val maxSamples = (rate.toLong() * (maxDurationMs + 1_200) / 1000L).toInt()
            var collected = ShortArray(minOf(maxSamples, rate * 4))
            var size = 0

            fun append(buf: ShortArray, count: Int): Int {
                var peak = 0
                if (size + count > collected.size) {
                    val nextCap = max(size + count, collected.size * 2).coerceAtMost(maxSamples + chunkSamples)
                    collected = collected.copyOf(nextCap)
                }
                val copyLen = minOf(count, collected.size - size)
                for (i in 0 until copyLen) {
                    val s = buf[i]
                    val a = abs(s.toInt())
                    if (a > peak) peak = a
                    collected[size++] = s
                }
                return peak
            }

            // Capture 120 ms ambient floor BEFORE firing PLAY_SOUND so onset is never clipped and threshold adapts.
            var ambientSum = 0
            var ambientReads = 0
            repeat(6) {
                currentCoroutineContext().ensureActive()
                val n = recorder.read(chunk, 0, chunk.size)
                if (n > 0) {
                    val p = append(chunk, n)
                    ambientSum += p
                    ambientReads++
                    onLevelMask(TakeTrim.levelColumnMask(p))
                }
            }
            val ambient = if (ambientReads > 0) ambientSum / ambientReads else 200
            val onsetThr = max(TakeTrim.MIN_ONSET_PEAK, (ambient * 2.6f).toInt().coerceAtMost(6_000))
            val silenceThr = max(TakeTrim.MIN_SILENCE_PEAK, (ambient * 1.7f).toInt().coerceAtMost(onsetThr - 80))

            // Trigger the bike sound while AudioRecord is already rolling!
            onReadyToTrigger()

            var onsetSeen = false
            var prevAboveOnset = false
            var quietMs = 0
            var elapsedAfterTriggerMs = 0
            val noOnsetTimeoutMs = 3_200

            while (elapsedAfterTriggerMs < maxDurationMs && size < maxSamples) {
                currentCoroutineContext().ensureActive()
                if (isDisturbed()) return@withContext TakeTrim.Outcome.Disturbed
                val n = recorder.read(chunk, 0, chunk.size)
                if (n <= 0) break
                val p = append(chunk, n)
                onLevelMask(TakeTrim.levelColumnMask(p))
                val winMs = (n * 1000) / rate
                elapsedAfterTriggerMs += winMs

                if (!onsetSeen) {
                    val strong = p >= (onsetThr * 3) / 2
                    val sustained = p >= onsetThr && prevAboveOnset
                    prevAboveOnset = p >= onsetThr
                    if (strong || sustained) {
                        onsetSeen = true
                        quietMs = 0
                    } else if (elapsedAfterTriggerMs >= noOnsetTimeoutMs) {
                        break
                    }
                } else {
                    if (p >= silenceThr) {
                        quietMs = 0
                    } else {
                        quietMs += winMs
                        if (quietMs >= silenceHoldMs) break
                    }
                }
            }

            TakeTrim.trim(
                raw = collected.copyOf(size),
                sampleRate = rate,
                silenceHoldMs = silenceHoldMs,
                maxTakeMs = maxDurationMs,
            )
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(rate: Int, bufBytes: Int, tryUnprocessed: Boolean): AudioRecord? {
        val sources = if (tryUnprocessed) {
            intArrayOf(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        } else {
            intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        }
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) return rec
            rec?.release()
        }
        return null
    }
}
