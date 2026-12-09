package dev.steven.s3control

import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.SoundArchive
import dev.steven.s3control.audio.SoundMic
import dev.steven.s3control.audio.TakeTrim
import dev.steven.s3control.ble.LockState
import dev.steven.s3control.ble.SoundRunBlock
import dev.steven.s3control.ble.SoundRunOps
import dev.steven.s3control.ble.SoundRunPolicy
import dev.steven.s3control.ble.SoundRunner
import dev.steven.s3control.ble.SoundTiers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin

class SoundRunTest {

    private fun synthTakePcm(
        leadQuietMs: Int = 220,
        toneMs: Int = 600,
        tailQuietMs: Int = 1_000,
        amp: Int = 14_000,
        freqHz: Double = 880.0,
        rate: Int = 44_100,
    ): ShortArray {
        val lead = rate * leadQuietMs / 1000
        val tone = rate * toneMs / 1000
        val tail = rate * tailQuietMs / 1000
        val out = ShortArray(lead + tone + tail)
        for (i in 0 until lead) out[i] = 40
        for (i in 0 until tone) {
            out[lead + i] = (amp * sin(2.0 * PI * freqHz * i / rate)).toInt().toShort()
        }
        for (i in 0 until tail) out[lead + tone + i] = 35
        return out
    }

    private class FakeOps : SoundRunOps {
        var block: SoundRunBlock? = null
        var disturbed = false
        var lock: LockState? = LockState.LOCKED
        val mutedIds = mutableSetOf<Int>()
        val played = mutableListOf<Int>()
        var activeCalls = mutableListOf<Boolean>()

        override fun blocked(): SoundRunBlock? = block
        override fun isDisturbed(initialLock: LockState?): Boolean = disturbed || (initialLock != null && lock != initialLock)
        override fun currentLock(): LockState? = lock
        override fun tierOf(soundId: Int): SoundTiers.Tier =
            if (soundId in mutedIds) SoundTiers.Tier.SILENT else SoundTiers.Tier.MEDIUM
        override fun bikeInfo(): Triple<String?, String?, String?> = Triple("74:D2:85:AB:CD:EF", "My S3", "1.9.3")
        override fun soundLabel(soundId: Int): String = "Sound_0x${soundId.toString(16)}"
        override suspend fun playNow(soundId: Int) { played += soundId }
        override suspend fun pause(ms: Long) {}
        override fun onRunActive(active: Boolean) { activeCalls += active }
    }

    @Test
    fun policyNeverIncludesFindMyOrAlarmIdsInAutomaticRuns() {
        val expectedNever = setOf(0x05, 0x0E, 0x0F, 0x1A, 0x1B, 0x1C, 0x1D, 0x1E)
        assertEquals(expectedNever, SoundRunPolicy.NEVER_AUTO)
        val medium = SoundRunPolicy.plannedIds(includeLoud = false)
        val loud = SoundRunPolicy.plannedIds(includeLoud = true)
        assertEquals(16, medium.size)
        assertEquals(22, loud.size)
        assertTrue(medium.intersect(expectedNever).isEmpty())
        assertTrue(loud.intersect(expectedNever).isEmpty())
    }

    @Test
    fun takeTrimFindsLateOnsetCutsTrailingSilenceCapsLongToneAndFlagsPureSilence() {
        // 1. Late onset (500 ms quiet, 450 ms tone, 1.2 s quiet) -> trims to ~0.59 s (80 ms pre-roll + 450 ms + 60 ms tail).
        val late = synthTakePcm(leadQuietMs = 500, toneMs = 450, tailQuietMs = 1_200)
        val saved = TakeTrim.trim(late) as TakeTrim.Outcome.Saved
        assertTrue("expected trimmed clip between 0.45 s and 0.70 s, got ${saved.seconds}", saved.seconds in 0.45f..0.70f)
        assertFalse(saved.hitCap)

        // 2. Pure ambient quiet -> Silent.
        val quiet = ShortArray(44_100) { 60 }
        assertTrue(TakeTrim.trim(quiet) is TakeTrim.Outcome.Silent)

        // 3. Continuous tone exceeding maxTakeMs -> capped cleanly with hitCap = true.
        val longTone = synthTakePcm(leadQuietMs = 100, toneMs = 3_000, tailQuietMs = 0)
        val capped = TakeTrim.trim(longTone, maxTakeMs = 1_500) as TakeTrim.Outcome.Saved
        assertTrue(capped.hitCap)
        assertTrue(capped.seconds <= 1.55f)
    }

    @Test
    fun runnerRecordsSoundsSkipsMutedTiersHandlesSilentTakeAndRefusesNeverAuto() = runBlocking {
        val dir = Files.createTempDirectory("soundrun_test").toFile()
        try {
            val archive = SoundArchive(dir)
            val ops = FakeOps().apply { mutedIds += 0x02 }
            var currentPlayingId = 0
            val mic = object : SoundMic {
                override suspend fun recordTake(
                    onReadyToTrigger: suspend () -> Unit,
                    isDisturbed: () -> Boolean,
                    onLevelMask: (Int) -> Unit,
                    maxDurationMs: Int,
                    silenceHoldMs: Int,
                ): TakeTrim.Outcome {
                    onReadyToTrigger()
                    currentPlayingId = ops.played.last()
                    onLevelMask(0b0111110)
                    return if (currentPlayingId == 0x03) {
                        TakeTrim.Outcome.Silent(80)
                    } else {
                        TakeTrim.trim(synthTakePcm(toneMs = 400, freqHz = 520.0 + currentPlayingId * 45.0))
                    }
                }
            }
            val runner = SoundRunner(archive, ops, mic, CoroutineScope(Dispatchers.Unconfined), gapBetweenTakesMs = 0L)

            // Refuses NEVER_AUTO in non-single automatic mode.
            try {
                runner.executeBlocking(listOf(0x01, 0x05), singleTake = false)
                fail("automatic run must refuse NEVER_AUTO id 0x05")
            } catch (_: IllegalArgumentException) {}

            val (endState, _) = runner.executeBlocking(listOf(0x01, 0x02, 0x03, 0x0C), singleTake = false)
            assertFalse(endState.running)
            assertEquals(setOf(0x01, 0x0C), endState.savedIds)
            assertEquals(setOf(0x02), endState.skippedMutedIds)
            assertEquals(setOf(0x03), endState.silentIds)
            assertEquals(listOf(0x01, 0x03, 0x0C), ops.played)
            assertEquals(listOf(true, false), ops.activeCalls)

            val items = archive.items()
            assertEquals(2, items.size)
            assertTrue(items.all { it.kind == ArchiveKind.RECORDED && it.firmware == "1.9.3" })

            // Single take ("Erst aufnehmen" / manual button) CAN record 0x18 or 0x05 when parked.
            val (_, singleSaved) = runner.executeBlocking(listOf(0x18), singleTake = true)
            assertNotNull(singleSaved)
            assertEquals(0x18, singleSaved!!.soundId)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun runnerStopsCleanlyWhenBikeStartsMovingMidRunKeepingCompletedTakes() = runBlocking {
        val dir = Files.createTempDirectory("soundrun_disturbed").toFile()
        try {
            val archive = SoundArchive(dir)
            val ops = FakeOps()
            val mic = object : SoundMic {
                override suspend fun recordTake(
                    onReadyToTrigger: suspend () -> Unit,
                    isDisturbed: () -> Boolean,
                    onLevelMask: (Int) -> Unit,
                    maxDurationMs: Int,
                    silenceHoldMs: Int,
                ): TakeTrim.Outcome {
                    onReadyToTrigger()
                    if (ops.played.last() == 0x0D) {
                        // Rider unlocks and rolls away during the second take!
                        ops.disturbed = true
                        ops.block = SoundRunBlock.NOT_PARKED
                    }
                    if (isDisturbed()) return TakeTrim.Outcome.Disturbed
                    return TakeTrim.trim(synthTakePcm(toneMs = 350))
                }
            }
            val runner = SoundRunner(archive, ops, mic, CoroutineScope(Dispatchers.Unconfined), gapBetweenTakesMs = 0L)
            val (st, _) = runner.executeBlocking(listOf(0x0C, 0x0D, 0x10), singleTake = false)

            assertFalse(st.running)
            assertTrue(st.disturbedStopped)
            assertEquals(SoundRunBlock.NOT_PARKED, st.blocked)
            assertEquals(setOf(0x0C), st.savedIds)
            assertEquals(1, archive.items().size)
        } finally {
            dir.deleteRecursively()
        }
    }
}
