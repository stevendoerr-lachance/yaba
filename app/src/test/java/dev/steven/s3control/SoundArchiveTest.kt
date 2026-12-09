package dev.steven.s3control

import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.BellConverter
import dev.steven.s3control.audio.BellSlotRecord
import dev.steven.s3control.audio.BellSlotStore
import dev.steven.s3control.audio.ClipSlot
import dev.steven.s3control.audio.SoundArchive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Properties
import java.util.zip.ZipInputStream

class SoundArchiveTest {

    private fun makeVms(seed: Int, count: Int = 600): ByteArray {
        val pcm = ShortArray(count) { i -> ((i * (seed + 31)) % 24_000 - 12_000).toShort() }
        return BellConverter.vmSound(BellConverter.wav(pcm, 44_100))
    }

    private fun makeWav(seed: Int, count: Int = 600): ByteArray {
        val pcm = ShortArray(count) { i -> ((i * (seed + 19)) % 20_000 - 10_000).toShort() }
        return BellConverter.wav(pcm, 44_100)
    }

    @Test
    fun deduplicatesByCrcNeverAutoPrunesAndIsolatesPerMacSlotState() {
        val root = Files.createTempDirectory("soundarchive").toFile()
        try {
            val archive = SoundArchive(root)
            // Store 15 distinct clips (more than old BellSlotStore.MAX_KEPT = 10) -> none are pruned.
            repeat(15) { i ->
                archive.store(makeVms(i + 1), name = "Bell $i", kind = ArchiveKind.SENT, nowMillis = 1_000L + i)
            }
            assertEquals(15, archive.items().size)

            // Storing identical bytes merges metadata and keeps higher-provenance kind (DUMP > SENT).
            val bytes = makeVms(99)
            val sent = archive.store(bytes, name = "Custom Lock", kind = ArchiveKind.SENT, soundId = 0x0C)
            val dump = archive.store(bytes, name = "Factory Lock", kind = ArchiveKind.DUMP, soundId = 0x0C, dumpSlot = 0x0C)
            assertEquals(sent.id, dump.id)
            assertEquals(ArchiveKind.DUMP, archive.item(sent.id)?.kind)
            assertEquals(16, archive.items().size)

            // Per-MAC isolation: Bike A customizes LOCK, Bike B still shows untouched factory state.
            val macA = "74:D2:85:AA:AA:01"
            val macB = "74:D2:85:BB:BB:02"
            val lockKey = SoundArchive.slotKeyOf(ClipSlot.LOCK)
            archive.markSlotTouched(macA, lockKey, sent.id)
            archive.finishSlotTransfer(macA, lockKey, sent.id, ok = true, touched = true, nowMillis = 5_000L)

            val stateA = archive.slotState(macA, lockKey)
            val stateB = archive.slotState(macB, lockKey)
            assertEquals(sent.id, stateA.currentId)
            assertFalse(stateA.isFactory)
            assertNull(stateB.currentId)
            assertTrue("Bike B must still report untouched factory slot", stateB.isFactory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun writeAheadStoreLeavesSlotFactoryIfLinkDropsBeforeFirstBlockAndMarksDamagedAfterTouch() {
        val root = Files.createTempDirectory("soundarchive_touch").toFile()
        try {
            val archive = SoundArchive(root)
            val mac = "74:D2:85:11:22:33"
            val item = archive.store(makeVms(7), name = "Tram", kind = ArchiveKind.SENT, soundId = 0x18, bundledId = "TRAM")

            // 1. Failure BEFORE markSlotTouched (e.g. challenge read or metadata write failed): slot is STILL factory!
            archive.finishSlotTransfer(mac, SoundArchive.BELL_SLOT_KEY, item.id, ok = false, touched = false)
            val untouched = archive.slotState(mac, SoundArchive.BELL_SLOT_KEY)
            assertTrue("slot must stay factory when no data block reached the bike", untouched.isFactory)
            assertFalse(untouched.empty)
            assertNull(untouched.damagedId)

            // 2. First data block sent -> markSlotTouched -> simulated crash before finishSlotTransfer:
            archive.markSlotTouched(mac, SoundArchive.BELL_SLOT_KEY, item.id, bundledId = "TRAM")
            val crashed = archive.slotState(mac, SoundArchive.BELL_SLOT_KEY)
            assertTrue("leftover pending mark after mid-transfer crash must report slot erased", crashed.empty)
            assertEquals(item.id, crashed.damagedId)

            // 3. Explicit failure after touch also keeps damagedId for self-healing resend + records Ding-Dong fallback.
            archive.finishSlotTransfer(mac, SoundArchive.BELL_SLOT_KEY, item.id, ok = false, touched = true)
            archive.markFallbackBellApplied(mac)
            val damaged = archive.slotState(mac, SoundArchive.BELL_SLOT_KEY)
            assertTrue(damaged.empty)
            assertEquals(item.id, damaged.damagedId)
            assertTrue(damaged.fallbackBellApplied)

            // 4. Clean self-healing resend clears empty, damagedId, and fallbackBellApplied.
            archive.markSlotTouched(mac, SoundArchive.BELL_SLOT_KEY, item.id, bundledId = "TRAM")
            archive.finishSlotTransfer(mac, SoundArchive.BELL_SLOT_KEY, item.id, ok = true, touched = true, bundledId = "TRAM")
            val healed = archive.slotState(mac, SoundArchive.BELL_SLOT_KEY)
            assertEquals(item.id, healed.currentId)
            assertFalse(healed.empty)
            assertNull(healed.damagedId)
            assertFalse(healed.fallbackBellApplied)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun adoptsLegacyBellSlotAndSoundLabStoresAndRoundTripsZipWithPlayableWavs() {
        val filesDir = Files.createTempDirectory("legacy_files").toFile()
        try {
            val mac = "74:D2:85:44:55:66"
            // Seed legacy bellslot store
            val bellStore = BellSlotStore(File(filesDir, "bellslot"))
            val bellVms = makeVms(42)
            bellStore.save(mac, BellSlotRecord("Ufo", "UFO", 1.8f, intArrayOf(8, 28, 62), 9_000L), bellVms)

            // Seed legacy soundlab/startup folder
            val startupDir = File(filesDir, "soundlab/startup").apply { mkdirs() }
            val startupVms = makeVms(55)
            val startupId = dev.steven.s3control.audio.VmSound.crcId(startupVms)
            File(startupDir, "$startupId.vms").writeBytes(startupVms)
            File(startupDir, "$startupId.properties").outputStream().use {
                Properties().apply {
                    setProperty("name", "Synth Start")
                    setProperty("seconds", "2.1")
                    setProperty("sentAt", "12000")
                }.store(it, null)
            }
            File(startupDir, "slot.properties").outputStream().use {
                Properties().apply {
                    setProperty("current", startupId)
                    setProperty("empty", "false")
                }.store(it, null)
            }

            val archive = SoundArchive(File(filesDir, "soundarchive"))
            archive.adoptLegacyIfNeeded(filesDir, singleS3Mac = mac)
            // Also store a mic-recorded .wav
            val recWav = makeWav(77)
            archive.store(recWav, name = "Lock Recording", kind = ArchiveKind.RECORDED, soundId = 0x0C, mac = mac)

            assertEquals(3, archive.items().size)
            assertEquals("Ufo", archive.bellSlotRecord(mac)?.name)
            assertEquals(startupId, archive.slotState(mac, SoundArchive.slotKeyOf(ClipSlot.STARTUP)).currentId)
            assertTrue(archive.hasOriginalBackup(mac, 0x0C))
            assertFalse("unlock 0x0D has neither recording nor replacement yet", archive.hasOriginalBackup(mac, 0x0D))

            // Export ZIP -> verify standalone wav/*.wav files are inside -> restore into fresh SoundArchive.
            val zipBuf = ByteArrayOutputStream()
            assertEquals(3, archive.exportZip(zipBuf))
            val zipBytes = zipBuf.toByteArray()

            val wavEntries = ArrayList<String>()
            ZipInputStream(zipBytes.inputStream()).use { z ->
                var e = z.nextEntry
                while (e != null) {
                    if (e.name.startsWith("wav/") && e.name.endsWith(".wav")) wavEntries += e.name
                    e = z.nextEntry
                }
            }
            assertEquals(3, wavEntries.size)

            val restoredDir = Files.createTempDirectory("restored_archive").toFile()
            try {
                val restored = SoundArchive(restoredDir)
                assertEquals(3, restored.importArchiveZip(zipBytes.inputStream()))
                assertEquals(archive.items().map { it.id }.toSet(), restored.items().map { it.id }.toSet())
            } finally {
                restoredDir.deleteRecursively()
            }
        } finally {
            filesDir.deleteRecursively()
        }
    }
}
