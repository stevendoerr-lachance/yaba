package dev.steven.s3control

import dev.steven.s3control.SoundTestData.factory
import dev.steven.s3control.SoundTestData.item
import dev.steven.s3control.SoundTestData.pack
import dev.steven.s3control.SoundTestData.silent
import dev.steven.s3control.SoundTestData.yaba
import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.BundledBell
import dev.steven.s3control.audio.PlaceView
import dev.steven.s3control.audio.Places
import dev.steven.s3control.audio.SlotChange
import dev.steven.s3control.audio.SlotCheck
import dev.steven.s3control.audio.SlotState
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.SoundPlan
import dev.steven.s3control.audio.SoundPlans
import dev.steven.s3control.audio.SoundQueueState
import dev.steven.s3control.audio.SoundSetFamily
import dev.steven.s3control.audio.SoundSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The checks at the send moment and the plans (UX 1.2 sections 6.7, 6.9, 6.13). */
class SoundPlanTest {
    private val mac = "74:D2:85:AA:AA:01"

    private fun views(slots: Map<SoundPlace, SlotState>, items: List<dev.steven.s3control.audio.ArchiveItem> = emptyList(), withPack: Boolean = false): List<PlaceView> {
        val all = SoundPlace.entries.associateWith { factory(it) } + slots
        return Places.views(all, items, mac, if (withPack) pack else emptyList(), SoundQueueState.Idle)
    }

    private fun change(place: SoundPlace) = SlotChange(place, SoundSource.Bundled(BundledBell.TRAM), "Tram")

    @Test fun everyCheck() {
        val sent = item("0000abcd", ArchiveKind.SENT, 0x0C)
        val dump = item("d000000d", ArchiveKind.DUMP, 0x0D, dumpSlot = 0x0D)
        val rec = item("e0000010", ArchiveKind.RECORDED, 0x10, mac = mac)
        val v = views(
            mapOf(SoundPlace.LOCK to yaba(SoundPlace.LOCK, sent), SoundPlace.SHUTDOWN to silent(SoundPlace.SHUTDOWN, null)),
            items = listOf(sent, dump, rec),
        ).associateBy { it.place }
        // The same file again.
        assertEquals(SlotCheck.SAME, SoundPlans.check(change(SoundPlace.LOCK), v.getValue(SoundPlace.LOCK), 0xabcdL, null))
        assertEquals(SlotCheck.YABA_SOUND, SoundPlans.check(change(SoundPlace.LOCK), v.getValue(SoundPlace.LOCK), 0x1234L, null))
        assertEquals(SlotCheck.SILENT, SoundPlans.check(change(SoundPlace.SHUTDOWN), v.getValue(SoundPlace.SHUTDOWN), null, null))
        assertEquals(SlotCheck.FACTORY_EXACT_COPY, SoundPlans.check(change(SoundPlace.UNLOCK), v.getValue(SoundPlace.UNLOCK), null, null))
        assertEquals(SlotCheck.FACTORY_RECORDED_COPY, SoundPlans.check(change(SoundPlace.STARTUP), v.getValue(SoundPlace.STARTUP), null, null))
        assertEquals(SlotCheck.FACTORY_NO_COPY, SoundPlans.check(change(SoundPlace.CHARGING), v.getValue(SoundPlace.CHARGING), null, null))
        assertTrue(SoundPlans.losesFactory(SlotCheck.FACTORY_NO_COPY))
        assertTrue(SoundPlans.losesFactory(SlotCheck.FACTORY_RECORDED_COPY))
        assertFalse(SoundPlans.losesFactory(SlotCheck.FACTORY_EXACT_COPY))
    }

    @Test fun aPackCopyIsExactAndTheSameOriginalIsSkipped() {
        val v = views(emptyMap(), withPack = true).associateBy { it.place }
        val bell = v.getValue(SoundPlace.BELL)
        assertEquals(SlotCheck.FACTORY_EXACT_COPY, SoundPlans.check(change(SoundPlace.BELL), bell, 0x1L, 0xb97aa41fL))
        assertEquals(SlotCheck.SAME, SoundPlans.check(change(SoundPlace.BELL), bell, 0xb97aa41fL, 0xb97aa41fL))
    }

    @Test fun s6PicksBellAndFiveTones() {
        val plan = SoundPlans.s6(pack)!!
        assertEquals("s6", plan.setId)
        assertEquals(SoundPlace.entries, plan.changes.map { it.place })
        val names = plan.changes.associate { it.place to (it.source as SoundSource.S6).sound.name }
        assertEquals("S6 · Bell Ping", names[SoundPlace.BELL])
        assertEquals("S6 · Lock", names[SoundPlace.LOCK])
        assertEquals("S6 · Positive", names[SoundPlace.UNLOCK])
        assertEquals("S6 · Charging", names[SoundPlace.CHARGING])
        // Stored under the pack name, so the emoji and the display name find their way back.
        assertEquals("S6 · Lock", plan.changes.first { it.place == SoundPlace.LOCK }.name)
        assertNull(SoundPlans.s6(emptyList()))
        // Without a charging tone the plan has five changes.
        assertEquals(5, SoundPlans.s6(pack.filter { it.soundId != 0x12 })!!.changes.size)
    }

    @Test fun synthLeavesTheChargingToneAlone() {
        SoundSetFamily.entries.forEach { f ->
            val plan = SoundPlans.synth(f, "Messing")
            assertEquals(f.id, plan.setId)
            assertEquals(listOf(SoundPlace.BELL, SoundPlace.LOCK, SoundPlace.UNLOCK, SoundPlace.STARTUP, SoundPlace.SHUTDOWN), plan.changes.map { it.place })
            assertTrue(plan.changes.all { it.name == "Messing" })
        }
    }

    @Test fun factoryPlanUsesCopiesAndNamesTheRest() {
        val sentLock = item("s000000c", ArchiveKind.SENT, 0x0C)
        val sentUnlock = item("s000000d", ArchiveKind.SENT, 0x0D)
        val sentStart = item("s0000010", ArchiveKind.SENT, 0x10)
        val recLock = item("e000000c", ArchiveKind.RECORDED, 0x0C, mac = mac, firstSeenAt = 500L)
        val v = views(
            mapOf(
                SoundPlace.LOCK to yaba(SoundPlace.LOCK, sentLock),
                SoundPlace.UNLOCK to yaba(SoundPlace.UNLOCK, sentUnlock),
                SoundPlace.STARTUP to yaba(SoundPlace.STARTUP, sentStart),
            ),
            items = listOf(sentLock, sentUnlock, sentStart, recLock),
            withPack = true,
        )
        val (plan, unavailable) = SoundPlans.factory(v)
        assertEquals(listOf(SoundPlace.LOCK, SoundPlace.UNLOCK), plan.changes.map { it.place })
        assertTrue(plan.changes.all { it.source is SoundSource.Factory })
        assertEquals(listOf(SoundPlace.STARTUP), unavailable)
        // Its sends are marked as factory tones: a converted microphone copy has a CRC of its own.
        assertEquals(SoundPlan.FACTORY, plan.setId)
    }

    @Test fun holdingCountsBySetIdOrBySameFile() {
        val s6Lock = pack.first { it.name == "S6 · Lock" }
        // Sent by 1.1.5: the very S6 file, but no set id.
        val legacy = item(s6Lock.id, ArchiveKind.SENT, 0x0C, name = "S6 · Lock")
        val bell = item("4b382830", ArchiveKind.SENT, 0x18, name = "S6 · Bell Ping")
        val v = views(
            mapOf(SoundPlace.LOCK to yaba(SoundPlace.LOCK, legacy), SoundPlace.BELL to yaba(SoundPlace.BELL, bell, "s6")),
            items = listOf(legacy, bell),
            withPack = true,
        )
        val plan = SoundPlans.s6(pack)!!
        assertEquals(2, SoundPlans.holding(plan, v))
        assertTrue(SoundPlans.holds(plan.changes.first { it.place == SoundPlace.LOCK }, v.first { it.place == SoundPlace.LOCK }, plan.setId))
        assertFalse(SoundPlans.holds(plan.changes.first { it.place == SoundPlace.STARTUP }, v.first { it.place == SoundPlace.STARTUP }, plan.setId))
    }

    @Test fun secureOffersOnlyFactoryPlacesWithoutCopy() {
        val sent = item("s0000011", ArchiveKind.SENT, 0x11)
        val v = views(mapOf(SoundPlace.SHUTDOWN to yaba(SoundPlace.SHUTDOWN, sent)), items = listOf(sent), withPack = true)
        // BELL and UNLOCK have pack copies, SHUTDOWN is overwritten: LOCK, STARTUP, CHARGING remain.
        assertEquals(listOf(SoundPlace.LOCK, SoundPlace.STARTUP, SoundPlace.CHARGING), SoundPlans.secure(v))
        assertEquals(listOf(SoundPlace.SHUTDOWN), SoundPlans.lost(v))
    }
}
