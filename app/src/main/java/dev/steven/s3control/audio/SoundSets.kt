package dev.steven.s3control.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Pure-Kotlin CC0 synthesised sound families for the S3/X3:
 *  - Bell (`0x18` Foghorn), Lock (`0x0C`), Unlock (`0x0D`), Startup (`0x10`), Shutdown (`0x11`).
 *
 * Synthesised in memory on demand (zero files added to `res/raw`), each with a 0.42 s silent lead-in
 * so the bike's class-D amplifier wakes before the first attack transient, peak-normalised to -1 dBFS,
 * and wrapped in a verified `VM_SOUND` container (`<= 508 KiB`).
 */
enum class SoundSetFamily(val id: String) {
    CRYSTAL("crystal"),
    ANALOG("analog"),
    GRACHT("gracht");

    data class GeneratedSet(
        val family: SoundSetFamily,
        val bell: Clip,
        val slots: Map<ClipSlot, Clip>,
    )

    fun synthesize(
        familyTitle: String,
        bellLabel: String,
        slotLabel: (ClipSlot) -> String,
        sampleRate: Int = 22_050,
    ): GeneratedSet {
        val bellClip = makeClip("$familyTitle · $bellLabel", sampleRate, leadInSec = 0.42f, renderBell(sampleRate))
        val lockClip = makeClip("$familyTitle · ${slotLabel(ClipSlot.LOCK)}", sampleRate, leadInSec = 0.12f, renderLock(sampleRate))
        val unlockClip = makeClip("$familyTitle · ${slotLabel(ClipSlot.UNLOCK)}", sampleRate, leadInSec = 0.12f, renderUnlock(sampleRate))
        val startupClip = makeClip("$familyTitle · ${slotLabel(ClipSlot.STARTUP)}", sampleRate, leadInSec = 0.15f, renderStartup(sampleRate))
        val shutdownClip = makeClip("$familyTitle · ${slotLabel(ClipSlot.SHUTDOWN)}", sampleRate, leadInSec = 0.12f, renderShutdown(sampleRate))
        return GeneratedSet(
            family = this,
            bell = bellClip,
            slots = linkedMapOf(
                ClipSlot.LOCK to lockClip,
                ClipSlot.UNLOCK to unlockClip,
                ClipSlot.STARTUP to startupClip,
                ClipSlot.SHUTDOWN to shutdownClip,
            ),
        )
    }

    private fun makeClip(name: String, rate: Int, leadInSec: Float, activeSamples: ShortArray): Clip {
        val lead = ShortArray((leadInSec * rate).toInt())
        val full = lead + activeSamples
        val vm = BellConverter.vmSound(BellConverter.wav(full, rate))
        return Clip(
            bytes = vm,
            name = name,
            seconds = full.size / rate.toFloat(),
            sampleRate = rate,
            trimmed = false,
            sourceTag = "CC0",
        )
    }

    private fun renderBell(rate: Int): ShortArray = when (this) {
        CRYSTAL -> renderNotes(
            rate = rate,
            durationSec = 1.25f,
            notes = listOf(
                Note(startSec = 0.00f, lenSec = 0.65f, freqHz = 880.0, partials = CHIME_PARTIALS, decay = 4.2),
                Note(startSec = 0.16f, lenSec = 1.05f, freqHz = 1318.5, partials = CHIME_PARTIALS, decay = 3.2),
            ),
        )
        ANALOG -> renderNotes(
            rate = rate,
            durationSec = 0.95f,
            notes = listOf(
                Note(startSec = 0.00f, lenSec = 0.34f, freqHz = 587.33, partials = ANALOG_PARTIALS, decay = 5.5),
                Note(startSec = 0.18f, lenSec = 0.72f, freqHz = 880.00, partials = ANALOG_PARTIALS, decay = 3.8),
                Note(startSec = 0.18f, lenSec = 0.72f, freqHz = 1174.66, partials = ANALOG_SUB, decay = 4.4),
            ),
        )
        GRACHT -> renderNotes(
            rate = rate,
            durationSec = 1.35f,
            notes = listOf(
                Note(startSec = 0.00f, lenSec = 0.55f, freqHz = 1046.5, partials = BRASS_BELL_PARTIALS, decay = 5.0),
                Note(startSec = 0.11f, lenSec = 1.20f, freqHz = 1174.66, partials = BRASS_BELL_PARTIALS, decay = 2.7),
            ),
        )
    }

    private fun renderLock(rate: Int): ShortArray = when (this) {
        CRYSTAL -> renderNotes(
            rate, 0.72f,
            listOf(
                Note(0.00f, 0.28f, 783.99, CHIME_PARTIALS, 7.0),
                Note(0.16f, 0.54f, 523.25, CHIME_PARTIALS, 5.2),
            ),
        )
        ANALOG -> renderNotes(
            rate, 0.60f,
            listOf(
                Note(0.00f, 0.20f, 659.25, ANALOG_PARTIALS, 8.5),
                Note(0.14f, 0.44f, 440.00, ANALOG_PARTIALS, 6.2),
            ),
        )
        GRACHT -> renderNotes(
            rate, 0.68f,
            listOf(
                Note(0.00f, 0.22f, 698.46, BRASS_BELL_PARTIALS, 8.0),
                Note(0.15f, 0.50f, 466.16, BRASS_BELL_PARTIALS, 5.5),
            ),
        )
    }

    private fun renderUnlock(rate: Int): ShortArray = when (this) {
        CRYSTAL -> renderNotes(
            rate, 0.80f,
            listOf(
                Note(0.00f, 0.30f, 523.25, CHIME_PARTIALS, 6.8),
                Note(0.14f, 0.62f, 783.99, CHIME_PARTIALS, 4.4),
                Note(0.28f, 0.50f, 1046.50, CHIME_SUB, 4.8),
            ),
        )
        ANALOG -> renderNotes(
            rate, 0.68f,
            listOf(
                Note(0.00f, 0.22f, 440.00, ANALOG_PARTIALS, 7.5),
                Note(0.14f, 0.52f, 659.25, ANALOG_PARTIALS, 5.0),
            ),
        )
        GRACHT -> renderNotes(
            rate, 0.75f,
            listOf(
                Note(0.00f, 0.24f, 587.33, BRASS_BELL_PARTIALS, 7.2),
                Note(0.14f, 0.58f, 880.00, BRASS_BELL_PARTIALS, 4.3),
            ),
        )
    }

    private fun renderStartup(rate: Int): ShortArray = when (this) {
        CRYSTAL -> renderNotes(
            rate, 1.45f,
            listOf(
                Note(0.00f, 0.45f, 523.25, CHIME_PARTIALS, 5.0),
                Note(0.16f, 0.50f, 659.25, CHIME_PARTIALS, 4.6),
                Note(0.32f, 0.55f, 783.99, CHIME_PARTIALS, 4.2),
                Note(0.48f, 0.95f, 1174.66, CHIME_PARTIALS, 2.9),
            ),
        )
        ANALOG -> renderNotes(
            rate, 1.25f,
            listOf(
                Note(0.00f, 0.38f, 329.63, ANALOG_PARTIALS, 5.2),
                Note(0.18f, 0.42f, 440.00, ANALOG_PARTIALS, 4.8),
                Note(0.36f, 0.86f, 659.25, ANALOG_PARTIALS, 3.2),
            ),
        )
        GRACHT -> renderNotes(
            rate, 1.35f,
            listOf(
                Note(0.00f, 0.40f, 440.00, BRASS_BELL_PARTIALS, 5.2),
                Note(0.18f, 0.45f, 554.37, BRASS_BELL_PARTIALS, 4.6),
                Note(0.36f, 0.96f, 880.00, BRASS_BELL_PARTIALS, 2.8),
            ),
        )
    }

    private fun renderShutdown(rate: Int): ShortArray = when (this) {
        CRYSTAL -> renderNotes(
            rate, 1.25f,
            listOf(
                Note(0.00f, 0.42f, 987.77, CHIME_PARTIALS, 5.2),
                Note(0.20f, 0.45f, 783.99, CHIME_PARTIALS, 4.8),
                Note(0.42f, 0.80f, 523.25, CHIME_PARTIALS, 3.4),
            ),
        )
        ANALOG -> renderNotes(
            rate, 1.10f,
            listOf(
                Note(0.00f, 0.35f, 659.25, ANALOG_PARTIALS, 5.6),
                Note(0.20f, 0.38f, 493.88, ANALOG_PARTIALS, 5.2),
                Note(0.40f, 0.68f, 329.63, ANALOG_PARTIALS, 3.8),
            ),
        )
        GRACHT -> renderNotes(
            rate, 1.15f,
            listOf(
                Note(0.00f, 0.36f, 880.00, BRASS_BELL_PARTIALS, 5.4),
                Note(0.22f, 0.40f, 659.25, BRASS_BELL_PARTIALS, 4.8),
                Note(0.44f, 0.70f, 440.00, BRASS_BELL_PARTIALS, 3.5),
            ),
        )
    }

    private class Partial(val ratio: Double, val gain: Double, val decayMult: Double = 1.0)
    private class Note(
        val startSec: Float,
        val lenSec: Float,
        val freqHz: Double,
        val partials: List<Partial>,
        val decay: Double,
    )

    private companion object {
        val CHIME_PARTIALS = listOf(
            Partial(1.0, 1.00, 1.0),
            Partial(2.0, 0.42, 1.5),
            Partial(3.0, 0.18, 2.2),
            Partial(4.02, 0.11, 3.1),
        )
        val CHIME_SUB = listOf(Partial(1.0, 0.55, 1.2), Partial(2.0, 0.20, 1.8))

        val ANALOG_PARTIALS = listOf(
            Partial(1.0, 1.00, 1.0),
            Partial(3.0, 0.28, 1.3),
            Partial(5.0, 0.11, 1.7),
            Partial(2.0, 0.15, 1.4),
        )
        val ANALOG_SUB = listOf(Partial(1.0, 0.45, 1.1), Partial(3.0, 0.14, 1.5))

        // Classic bronze bicycle bell modal partials (inharmonic ring).
        val BRASS_BELL_PARTIALS = listOf(
            Partial(1.00, 1.00, 1.0),
            Partial(2.00, 0.52, 1.4),
            Partial(2.76, 0.34, 2.0),
            Partial(4.07, 0.19, 2.9),
        )

        fun renderNotes(rate: Int, durationSec: Float, notes: List<Note>): ShortArray {
            val nSamples = (durationSec * rate).toInt().coerceAtLeast(1)
            val mix = DoubleArray(nSamples)
            val nyquist = rate * 0.45

            for (note in notes) {
                val startIdx = (note.startSec * rate).toInt().coerceIn(0, nSamples - 1)
                val count = min((note.lenSec * rate).toInt(), nSamples - startIdx)
                val attackSamples = (0.004 * rate).toInt().coerceAtLeast(1)
                val releaseSamples = (0.018 * rate).toInt().coerceAtLeast(1)

                for (i in 0 until count) {
                    val t = i.toDouble() / rate
                    val attack = if (i < attackSamples) i.toDouble() / attackSamples else 1.0
                    val release = if (i > count - releaseSamples) (count - i).toDouble() / releaseSamples else 1.0
                    var s = 0.0
                    for (p in note.partials) {
                        val f = note.freqHz * p.ratio
                        if (f < nyquist) {
                            s += p.gain * exp(-note.decay * p.decayMult * t) * sin(2.0 * PI * f * t)
                        }
                    }
                    mix[startIdx + i] += s * attack * release
                }
            }

            // Soft saturation + peak normalisation to -1 dBFS (29,200).
            var peak = 1e-6
            for (i in mix.indices) {
                mix[i] = tanh(mix[i] * 0.85)
                val a = abs(mix[i])
                if (a > peak) peak = a
            }
            val scale = 29_200.0 / peak
            return ShortArray(nSamples) { i ->
                (mix[i] * scale).coerceIn(-32768.0, 32767.0).toInt().toShort()
            }
        }
    }
}
