package dev.steven.s3control

import dev.steven.s3control.SoundTestData.item
import dev.steven.s3control.audio.ArchiveItem
import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.BundledBell
import dev.steven.s3control.audio.Clip
import dev.steven.s3control.audio.RecordMiss
import dev.steven.s3control.audio.SlotChange
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.SoundPlan
import dev.steven.s3control.audio.SoundQueue
import dev.steven.s3control.audio.SoundQueueOps
import dev.steven.s3control.audio.SoundQueueState
import dev.steven.s3control.audio.SoundSource
import dev.steven.s3control.audio.StepState
import dev.steven.s3control.audio.recordMiss
import dev.steven.s3control.ble.BellTone
import dev.steven.s3control.ble.SoundRunBlock
import dev.steven.s3control.ble.SoundRunState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one send engine (UX 1.2 section 6.13) against a fake bike: order, write-ahead, guards, failure and resume. */
class SoundQueueTest {

    private open class FakeOps : SoundQueueOps {
        val log = ArrayList<String>()
        var blockReason: String? = null
        var blockBeforeTransfer: Int = -1
        var transfers = 0
        var failPlace: SoundPlace? = null
        var failTouched = false
        var recordable: Set<SoundPlace> = SoundPlace.entries.toSet()
        var tone: BellTone? = BellTone.BELL
        val held = HashMap<SoundPlace, String>()
        val sets = HashMap<SoundPlace, String?>()

        override fun block(): String? {
            if (blockBeforeTransfer >= 0 && transfers == blockBeforeTransfer) return "blocked"
            return blockReason
        }

        override suspend fun record(places: List<SoundPlace>): Set<SoundPlace> {
            log += "record:" + places.joinToString(",")
            return places.filter { it in recordable }.toSet()
        }

        var missAsked: SoundPlace? = null

        override fun recordError(place: SoundPlace): String {
            missAsked = place
            return "too quiet"
        }

        override suspend fun load(change: SlotChange): Clip {
            log += "load:${change.place}"
            val bytes = ByteArray(10_000) { (change.place.ordinal + it).toByte() }
            return Clip(bytes, change.name, 1f, 44_100, false)
        }

        override suspend fun store(change: SlotChange, clip: Clip): ArchiveItem {
            log += "store:${change.place}"
            return item("id${change.place.ordinal}", ArchiveKind.SENT, change.place.soundId)
        }

        override fun identical(place: SoundPlace, item: ArchiveItem): Boolean = held[place] == item.id

        override suspend fun transfer(place: SoundPlace, clip: Clip, onProgress: (Float) -> Unit): Boolean {
            log += "transfer:$place"
            transfers++
            if (place == failPlace) {
                if (failTouched) onProgress(0.3f)
                return false
            }
            onProgress(0.5f)
            onProgress(1f)
            return true
        }

        override fun touched(place: SoundPlace, item: ArchiveItem, setId: String?) {
            log += "touched:$place"
        }

        override fun finished(place: SoundPlace, item: ArchiveItem, ok: Boolean, touched: Boolean, setId: String?) {
            log += "finished:$place:$ok:$touched"
            if (ok) {
                held[place] = item.id
                sets[place] = setId
            }
        }

        override fun transferError(): String = "link lost"
        override fun bellTone(): BellTone? = tone
        override fun selectFoghorn() {
            log += "foghorn"
            tone = BellTone.FOGHORN
        }

        override fun macKey(): String = "74d285aaaa01"
    }

    private fun plan(vararg places: SoundPlace, setId: String? = "s6") = SoundPlan(
        "test",
        places.map { SlotChange(it, SoundSource.Bundled(BundledBell.TRAM), "Tram") },
        setId,
    )

    private fun run(ops: FakeOps, block: suspend (SoundQueue) -> Unit): SoundQueueState = runBlocking {
        val queue = SoundQueue(ops, CoroutineScope(coroutineContext))
        block(queue)
        withTimeout(5_000) { queue.state.first { it is SoundQueueState.Done || it is SoundQueueState.Failed } }
    }

    @Test fun recordsFirstThenStoresEverythingThenSendsBellFirst() {
        val ops = FakeOps()
        val end = run(ops) { it.start(plan(SoundPlace.SHUTDOWN, SoundPlace.LOCK, SoundPlace.BELL), recordFirst = setOf(SoundPlace.LOCK)) }
        assertTrue(end is SoundQueueState.Done)
        assertEquals("record:LOCK", ops.log.first())
        val firstTransfer = ops.log.indexOfFirst { it.startsWith("transfer:") }
        val lastStore = ops.log.indexOfLast { it.startsWith("store:") }
        assertTrue("write-ahead before the first BLE write", lastStore < firstTransfer)
        assertEquals(listOf("transfer:BELL", "transfer:LOCK", "transfer:SHUTDOWN"), ops.log.filter { it.startsWith("transfer:") })
        assertTrue((end as SoundQueueState.Done).steps.all { it.state == StepState.Done })
    }

    @Test fun aMissedRecordingStopsBeforeAnythingIsSent() {
        val ops = FakeOps().apply { recordable = emptySet() }
        val end = run(ops) { it.start(plan(SoundPlace.LOCK), recordFirst = setOf(SoundPlace.LOCK)) }
        assertTrue(end is SoundQueueState.Failed)
        assertTrue(ops.log.none { it.startsWith("transfer:") || it.startsWith("store:") })
        val failed = (end as SoundQueueState.Failed).steps[end.index].state as StepState.Failed
        assertFalse(failed.touched)
        assertEquals("too quiet", failed.detail)
        assertEquals(SoundPlace.LOCK, ops.missAsked)
    }

    @Test fun theReasonForAMissedTakeNamesTheMutedTone() {
        // LOCK is muted in the volume tiers: the run skips it without a take. That is not a quiet recording.
        val muted = SoundRunState(plannedIds = listOf(0x0C, 0x0D), skippedMutedIds = setOf(0x0C), silentIds = setOf(0x0D))
        assertEquals(RecordMiss.MUTED, recordMiss(muted, SoundPlace.LOCK))
        assertEquals(RecordMiss.SILENT, recordMiss(muted, SoundPlace.UNLOCK))
        // What stopped the whole run comes first.
        assertEquals(RecordMiss.DISTURBED, recordMiss(muted.copy(disturbedStopped = true), SoundPlace.LOCK))
        assertEquals(RecordMiss.BLOCKED, recordMiss(muted.copy(blocked = SoundRunBlock.NOT_PARKED), SoundPlace.LOCK))
        assertEquals(RecordMiss.ERROR, recordMiss(muted.copy(errorDetail = "GATT 133"), SoundPlace.LOCK))
    }

    @Test fun stopsOnABlockAndResumesFromTheFailedStep() {
        val ops = FakeOps().apply { blockBeforeTransfer = 1 }
        runBlocking {
            val queue = SoundQueue(ops, CoroutineScope(coroutineContext))
            queue.start(plan(SoundPlace.BELL, SoundPlace.LOCK, SoundPlace.UNLOCK))
            val failed = withTimeout(5_000) { queue.state.first { it is SoundQueueState.Failed } } as SoundQueueState.Failed
            assertEquals(1, failed.index)
            assertEquals(StepState.Done, failed.steps[0].state)
            assertEquals(StepState.Failed(false, "blocked"), failed.steps[1].state)
            assertEquals(listOf("transfer:BELL"), ops.log.filter { it.startsWith("transfer:") })
            ops.blockBeforeTransfer = -1
            queue.resume()
            val done = withTimeout(5_000) { queue.state.first { it is SoundQueueState.Done } }
            assertTrue(done is SoundQueueState.Done)
            assertEquals(listOf("transfer:BELL", "transfer:LOCK", "transfer:UNLOCK"), ops.log.filter { it.startsWith("transfer:") })
            // Nothing is stored or converted twice.
            assertEquals(3, ops.log.count { it.startsWith("store:") })
        }
    }

    @Test fun resumeAfterAMissedRecordingSendsTheEarlierPlacesToo() {
        // BELL holds a YABA sound, LOCK and STARTUP are factory without copy; the LOCK take is too quiet.
        val ops = FakeOps().apply { recordable = setOf(SoundPlace.STARTUP) }
        runBlocking {
            val queue = SoundQueue(ops, CoroutineScope(coroutineContext))
            queue.start(
                plan(SoundPlace.BELL, SoundPlace.LOCK, SoundPlace.UNLOCK, SoundPlace.STARTUP),
                recordFirst = setOf(SoundPlace.LOCK, SoundPlace.STARTUP),
            )
            val failed = withTimeout(5_000) { queue.state.first { it is SoundQueueState.Failed } } as SoundQueueState.Failed
            assertEquals(1, failed.index)
            assertTrue(ops.log.none { it.startsWith("transfer:") })
            ops.recordable = SoundPlace.entries.toSet()
            queue.resume()
            val done = withTimeout(5_000) { queue.state.first { it is SoundQueueState.Done } } as SoundQueueState.Done
            assertEquals(
                listOf("transfer:BELL", "transfer:LOCK", "transfer:UNLOCK", "transfer:STARTUP"),
                ops.log.filter { it.startsWith("transfer:") },
            )
            assertTrue(done.steps.all { it.state == StepState.Done })
            // Only LOCK is recorded again; STARTUP's take from the first run is kept.
            assertEquals(listOf("record:LOCK,STARTUP", "record:LOCK"), ops.log.filter { it.startsWith("record:") })
        }
    }

    @Test fun resumeAfterALoadErrorStartsAtTheFirstUnsentPlace() {
        val ops = object : FakeOps() {
            var breakAt: SoundPlace? = SoundPlace.UNLOCK
            override suspend fun load(change: SlotChange): Clip {
                if (change.place == breakAt) error("cannot read")
                return super.load(change)
            }
        }
        runBlocking {
            val queue = SoundQueue(ops, CoroutineScope(coroutineContext))
            queue.start(plan(SoundPlace.BELL, SoundPlace.LOCK, SoundPlace.UNLOCK))
            val failed = withTimeout(5_000) { queue.state.first { it is SoundQueueState.Failed } } as SoundQueueState.Failed
            assertEquals(2, failed.index)
            ops.breakAt = null
            queue.resume()
            withTimeout(5_000) { queue.state.first { it is SoundQueueState.Done } }
            assertEquals(
                listOf("transfer:BELL", "transfer:LOCK", "transfer:UNLOCK"),
                ops.log.filter { it.startsWith("transfer:") },
            )
        }
    }

    @Test fun touchedAndUntouchedFailures() {
        val untouched = FakeOps().apply { failPlace = SoundPlace.LOCK }
        val a = run(untouched) { it.start(plan(SoundPlace.LOCK)) } as SoundQueueState.Failed
        assertEquals(false, (a.steps[0].state as StepState.Failed).touched)
        assertTrue("finished:LOCK:false:false" in untouched.log)

        val touched = FakeOps().apply { failPlace = SoundPlace.LOCK; failTouched = true }
        val b = run(touched) { it.start(plan(SoundPlace.LOCK)) } as SoundQueueState.Failed
        val state = b.steps[0].state as StepState.Failed
        assertTrue(state.touched)
        assertEquals(0.3f, state.fraction)
        assertTrue("touched:LOCK" in touched.log)
        assertTrue("finished:LOCK:false:true" in touched.log)
    }

    @Test fun theSetIdIsStored() {
        val ops = FakeOps()
        run(ops) { it.start(plan(SoundPlace.LOCK, SoundPlace.UNLOCK, setId = "crystal")) }
        assertEquals("crystal", ops.sets[SoundPlace.LOCK])
        assertEquals("crystal", ops.sets[SoundPlace.UNLOCK])
    }

    @Test fun identicalPlacesAreSkipped() {
        val ops = FakeOps().apply { held[SoundPlace.LOCK] = "id1" }
        val end = run(ops) { it.start(plan(SoundPlace.LOCK, SoundPlace.UNLOCK)) } as SoundQueueState.Done
        assertEquals(StepState.Skipped, end.steps.first { it.place == SoundPlace.LOCK }.state)
        assertEquals(listOf("transfer:UNLOCK"), ops.log.filter { it.startsWith("transfer:") })
    }

    @Test fun aNewBellSelectsNebelhornOnlyWhenAnotherToneWasActive() {
        val other = FakeOps().apply { tone = BellTone.SONAR }
        run(other) { it.start(plan(SoundPlace.BELL)) }
        assertTrue("foghorn" in other.log)

        val already = FakeOps().apply { tone = BellTone.FOGHORN }
        run(already) { it.start(plan(SoundPlace.BELL)) }
        assertFalse("foghorn" in already.log)

        val noBell = FakeOps().apply { tone = BellTone.SONAR }
        run(noBell) { it.start(plan(SoundPlace.LOCK)) }
        assertFalse("foghorn" in noBell.log)

        val unknown = FakeOps().apply { tone = null }
        run(unknown) { it.start(plan(SoundPlace.BELL)) }
        assertFalse("foghorn" in unknown.log)
    }

    @Test fun demoStateOverridesAndGoesBack() {
        val ops = FakeOps()
        runBlocking {
            val queue = SoundQueue(ops, CoroutineScope(coroutineContext))
            val demo = SoundQueueState.Failed(plan(SoundPlace.LOCK), emptyList(), 0)
            queue.demo(demo)
            assertEquals(demo, queue.state.value)
            queue.demo(null)
            assertEquals(SoundQueueState.Idle, queue.state.value)
        }
    }
}
