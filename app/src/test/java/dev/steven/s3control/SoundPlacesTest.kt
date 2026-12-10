package dev.steven.s3control

import dev.steven.s3control.SoundTestData.factory
import dev.steven.s3control.SoundTestData.item
import dev.steven.s3control.SoundTestData.missing
import dev.steven.s3control.SoundTestData.pack
import dev.steven.s3control.SoundTestData.silent
import dev.steven.s3control.SoundTestData.yaba
import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.CopySource
import dev.steven.s3control.audio.FactoryStatus
import dev.steven.s3control.audio.PlaceContent
import dev.steven.s3control.audio.Places
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.SoundPlan
import dev.steven.s3control.audio.SoundQueueState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a place holds and whether its factory tone can come back (UX 1.2 section 6.3). */
class SoundPlacesTest {
    private val mac = "74:D2:85:AA:AA:01"

    @Test fun placesMatchTheSlots() {
        assertEquals(listOf(0x18, 0x0C, 0x0D, 0x10, 0x11, 0x12), SoundPlace.entries.map { it.soundId })
        assertEquals(listOf("bell", "lock", "unlock", "startup", "shutdown", "charging"), SoundPlace.entries.map { it.slotKey })
        assertNull(SoundPlace.BELL.clip)
        SoundPlace.entries.drop(1).forEach { assertEquals(it.soundId, it.clip!!.soundId) }
    }

    @Test fun contentPerSlot() {
        val sent = item("aaaa0001", ArchiveKind.SENT, 0x0C)
        assertEquals(PlaceContent.Factory, Places.content(factory(SoundPlace.LOCK)))
        assertEquals(PlaceContent.Yaba(sent, 5_000L, "s6"), Places.content(yaba(SoundPlace.LOCK, sent, "s6")))
        assertEquals(PlaceContent.Silent(sent), Places.content(silent(SoundPlace.LOCK, sent)))
        assertEquals(PlaceContent.Missing("dead0001", 5_000L, null), Places.content(missing(SoundPlace.LOCK, "dead0001")))
        // A place whose sent file was deleted is not factory any more.
        assertFalse(missing(SoundPlace.LOCK, "dead0001").isFactory)
    }

    @Test fun copyPriorityIsDumpThenPackThenRecording() {
        val dump = item("d0000018", ArchiveKind.DUMP, 0x18, dumpSlot = 0x18)
        val rec = item("r0000018", ArchiveKind.RECORDED, 0x18, mac = mac)
        assertEquals(CopySource.DUMP, Places.factoryCopy(SoundPlace.BELL, listOf(rec, dump), mac, pack)?.source)
        assertEquals(CopySource.PACK, Places.factoryCopy(SoundPlace.BELL, listOf(rec), mac, pack)?.source)
        assertEquals(CopySource.RECORDED, Places.factoryCopy(SoundPlace.BELL, listOf(rec), mac, emptyList())?.source)
        assertNull(Places.factoryCopy(SoundPlace.BELL, emptyList(), mac, emptyList()))
    }

    @Test fun dumpMatchesBySoundIdOrDumpSlot() {
        val bySlot = item("d000000c", ArchiveKind.DUMP, soundId = null, dumpSlot = 0x0C)
        assertEquals(CopySource.DUMP, Places.factoryCopy(SoundPlace.LOCK, listOf(bySlot), mac, emptyList())?.source)
    }

    @Test fun aDumpClipBelongsToThePlaceItWasCutFromNotToThePlaceItWasSentTo() {
        // The UNLOCK dump clip was sent to LOCK: the archive entry now carries LOCK's sound id (0x0C).
        val resent = item("d000000d", ArchiveKind.DUMP, soundId = 0x0C, dumpSlot = 0x0D)
        assertNull(Places.factoryCopy(SoundPlace.LOCK, listOf(resent), mac, emptyList()))
        assertEquals("d000000d", Places.factoryCopy(SoundPlace.UNLOCK, listOf(resent), mac, emptyList())?.item?.id)
        val slots = SoundPlace.entries.associateWith { factory(it) } + (SoundPlace.LOCK to yaba(SoundPlace.LOCK, resent))
        val lock = Places.views(slots, listOf(resent), mac, emptyList(), SoundQueueState.Idle).first { it.place == SoundPlace.LOCK }
        assertFalse(Places.holdsFactory(lock))
        assertEquals(FactoryStatus.GONE, lock.status)
        // An older dump entry without a dump slot still counts by its sound id.
        val legacy = item("d100000c", ArchiveKind.DUMP, soundId = 0x0C, dumpSlot = null)
        assertEquals(CopySource.DUMP, Places.factoryCopy(SoundPlace.LOCK, listOf(legacy), mac, emptyList())?.source)
    }

    @Test fun anS3OriginalOfAnotherPlaceIsNotThisPlacesFactoryTone() {
        // "S3 Original · Positive" (the pack's UNLOCK original) was sent to LOCK: same entry, sound id rewritten to 0x0C.
        val positive = item("1cd52f8e", ArchiveKind.SENT, soundId = 0x0C, name = "S3 Original · Positive", sourceTag = "S3_ORIG")
        val onLock = SoundPlace.entries.associateWith { factory(it) } + (SoundPlace.LOCK to yaba(SoundPlace.LOCK, positive))
        val lock = Places.views(onLock, listOf(positive), mac, pack, SoundQueueState.Idle).first { it.place == SoundPlace.LOCK }
        assertFalse(Places.holdsFactory(lock))
        // On its own place it is the factory tone, also when a flash dump outranks the pack as the copy.
        val dump = item("d000000d", ArchiveKind.DUMP, soundId = 0x0D, dumpSlot = 0x0D)
        val onUnlock = SoundPlace.entries.associateWith { factory(it) } + (SoundPlace.UNLOCK to yaba(SoundPlace.UNLOCK, positive))
        val unlock = Places.views(onUnlock, listOf(positive, dump), mac, pack, SoundQueueState.Idle).first { it.place == SoundPlace.UNLOCK }
        assertEquals(CopySource.DUMP, unlock.copy?.source)
        assertEquals("1cd52f8e", unlock.packOriginalId)
        assertTrue(Places.holdsFactory(unlock))
        // The bell: "Ping" is an S3 original with the bell's id, but the factory tone of the place is Nebelhorn.
        val ping = item("d5147029", ArchiveKind.SENT, soundId = 0x18, name = "S3 Original · Ping", sourceTag = "S3_ORIG")
        val onBell = SoundPlace.entries.associateWith { factory(it) } + (SoundPlace.BELL to yaba(SoundPlace.BELL, ping))
        assertFalse(Places.holdsFactory(Places.views(onBell, listOf(ping), mac, pack, SoundQueueState.Idle).first { it.place == SoundPlace.BELL }))
    }

    @Test fun packMatchesTheS3OriginalByIdAndTheBellPicksNebelhorn() {
        assertEquals("b97aa41f", Places.factoryCopy(SoundPlace.BELL, emptyList(), mac, pack)?.pack?.id)
        assertEquals("1cd52f8e", Places.factoryCopy(SoundPlace.UNLOCK, emptyList(), mac, pack)?.pack?.id)
        // S6 sounds are no factory copies, even with the place's id: LOCK has no S3 original in the pack.
        assertNull(Places.factoryCopy(SoundPlace.LOCK, emptyList(), mac, pack))
    }

    @Test fun recordingsCountForThisBikeOrNoBikeAndOnlyBeforeTheFirstOverwrite() {
        val other = item("r1", ArchiveKind.RECORDED, 0x0C, mac = "74:D2:85:BB:BB:02")
        assertNull(Places.factoryCopy(SoundPlace.LOCK, listOf(other), mac, emptyList()))
        val noMac = item("r2", ArchiveKind.RECORDED, 0x0C)
        assertEquals(CopySource.RECORDED, Places.factoryCopy(SoundPlace.LOCK, listOf(noMac), mac, emptyList())?.source)
        val late = item("r3", ArchiveKind.RECORDED, 0x0C, mac = mac, firstSeenAt = 9_000L)
        assertNull(Places.factoryCopy(SoundPlace.LOCK, listOf(late), mac, emptyList(), overwrittenSince = 8_000L))
        assertEquals(CopySource.RECORDED, Places.factoryCopy(SoundPlace.LOCK, listOf(late), mac, emptyList(), overwrittenSince = 10_000L)?.source)
    }

    @Test fun statusPerCase() {
        val rec = item("r0000011", ArchiveKind.RECORDED, 0x11, mac = mac)
        val copy = Places.factoryCopy(SoundPlace.SHUTDOWN, listOf(rec), mac, emptyList())
        assertEquals(FactoryStatus.SECURED, Places.status(PlaceContent.Factory, copy))
        assertEquals(FactoryStatus.UNSECURED, Places.status(PlaceContent.Factory, null))
        val sent = item("s1", ArchiveKind.SENT, 0x11)
        assertEquals(FactoryStatus.GONE, Places.status(PlaceContent.Yaba(sent, 1L, null), null))
        assertEquals(FactoryStatus.SECURED, Places.status(PlaceContent.Yaba(sent, 1L, null), copy))
        assertEquals(FactoryStatus.GONE, Places.status(PlaceContent.Silent(null), null))
    }

    @Test fun viewsLayTheQueueOver() {
        val slots = SoundPlace.entries.associateWith { factory(it) }
        val views = Places.views(slots, emptyList(), mac, pack, SoundQueueState.Idle)
        assertEquals(6, views.size)
        assertEquals(FactoryStatus.SECURED, views.first { it.place == SoundPlace.BELL }.status)
        assertEquals(FactoryStatus.UNSECURED, views.first { it.place == SoundPlace.LOCK }.status)
        assertTrue(views.all { it.step == null })
        assertTrue(views.all { Places.holdsFactory(it) })
    }

    @Test fun aPlaceRestoredFromAMicrophoneCopyCountsAsFactoryAgain() {
        // "Werkstöne zurückholen" converts the WAV take into a new file (new CRC) and stores it with the set id "factory".
        val take = item("e000000c", ArchiveKind.RECORDED, 0x0C, mac = mac, firstSeenAt = 1_000L)
        val restored = item("f000000c", ArchiveKind.SENT, 0x0C, name = "Sperrton", firstSeenAt = 9_000L)
        val slots = SoundPlace.entries.associateWith { factory(it) } +
            (SoundPlace.LOCK to yaba(SoundPlace.LOCK, restored, setId = SoundPlan.FACTORY, firstTouchedAt = 5_000L))
        val view = Places.views(slots, listOf(take, restored), mac, emptyList(), SoundQueueState.Idle).first { it.place == SoundPlace.LOCK }
        assertTrue(Places.holdsFactory(view))
        assertEquals(FactoryStatus.SECURED, view.status)
        assertEquals(5_000L, view.overwrittenSince)
        // Without the set id it is a sound of its own.
        val single = slots + (SoundPlace.LOCK to yaba(SoundPlace.LOCK, restored, firstTouchedAt = 5_000L))
        assertFalse(Places.holdsFactory(Places.views(single, listOf(take, restored), mac, emptyList(), SoundQueueState.Idle).first { it.place == SoundPlace.LOCK }))
    }

    @Test fun theDeleteQuestionUsesTheBoardsSince() {
        // A (the factory take) before YABA's first write, B (a take of YABA's own sound) after it.
        val a = item("a000000c", ArchiveKind.RECORDED, 0x0C, mac = mac, firstSeenAt = 1_000L)
        val b = item("b000000c", ArchiveKind.RECORDED, 0x0C, mac = mac, firstSeenAt = 9_000L)
        val sent = item("c000000c", ArchiveKind.SENT, 0x0C, firstSeenAt = 4_000L)
        val slots = SoundPlace.entries.associateWith { factory(it) } +
            (SoundPlace.LOCK to yaba(SoundPlace.LOCK, sent, firstTouchedAt = 5_000L))
        val view = Places.views(slots, listOf(a, b, sent), mac, emptyList(), SoundQueueState.Idle).first { it.place == SoundPlace.LOCK }
        assertEquals("a000000c", view.copy?.item?.id)
        // Without A, B must not stand in as the copy: the dialog warns.
        assertNull(Places.factoryCopy(SoundPlace.LOCK, listOf(b, sent), mac, emptyList(), view.overwrittenSince))
    }

    @Test fun aRestoredFactoryCopyCountsAsFactory() {
        val dump = item("d000000c", ArchiveKind.DUMP, 0x0C, dumpSlot = 0x0C)
        val slots = SoundPlace.entries.associateWith { factory(it) } + (SoundPlace.LOCK to yaba(SoundPlace.LOCK, dump))
        val view = Places.views(slots, listOf(dump), mac, emptyList(), SoundQueueState.Idle).first { it.place == SoundPlace.LOCK }
        assertTrue(Places.holdsFactory(view))
        val other = item("s000000c", ArchiveKind.SENT, 0x0C)
        val slots2 = slots + (SoundPlace.LOCK to yaba(SoundPlace.LOCK, other))
        val view2 = Places.views(slots2, listOf(dump, other), mac, emptyList(), SoundQueueState.Idle).first { it.place == SoundPlace.LOCK }
        assertFalse(Places.holdsFactory(view2))
    }
}
