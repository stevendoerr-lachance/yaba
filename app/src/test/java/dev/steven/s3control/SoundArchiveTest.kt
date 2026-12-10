package dev.steven.s3control

import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.BellConverter
import dev.steven.s3control.audio.ClipSlot
import dev.steven.s3control.audio.CopySource
import dev.steven.s3control.audio.Places
import dev.steven.s3control.audio.SoundArchive
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.VmSound
import dev.steven.s3control.audio.ZipNameException
import dev.steven.s3control.audio.readZipWithNameFallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            // Store 15 distinct clips (the bell store up to 1.1.5 kept only the newest 10) -> none are pruned.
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
            // Seed the bell store as YABA up to 1.1.5 wrote it: bikes/<mac>.properties and kept/<crc>.vms + .properties.
            val bellVms = makeVms(42)
            val bellId = VmSound.crcId(bellVms)
            val bellProps = Properties().apply {
                setProperty("name", "Ufo")
                setProperty("bundled", "UFO")
                setProperty("seconds", "1.8")
                setProperty("wave", "8,28,62")
                setProperty("sentAt", "9000")
            }
            val keptDir = File(filesDir, "bellslot/kept").apply { mkdirs() }
            File(keptDir, "$bellId.vms").writeBytes(bellVms)
            File(keptDir, "$bellId.properties").outputStream().use { bellProps.store(it, null) }
            val bikesDir = File(filesDir, "bellslot/bikes").apply { mkdirs() }
            File(bikesDir, SoundArchive.macKey(mac) + ".properties").outputStream().use {
                Properties().apply { putAll(bellProps); setProperty("kept", bellId) }.store(it, null)
            }

            // Seed legacy soundlab/startup folder
            val startupDir = File(filesDir, "soundlab/startup").apply { mkdirs() }
            val startupVms = makeVms(55)
            val startupId = VmSound.crcId(startupVms)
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
            assertEquals(bellId, archive.slotState(mac, SoundArchive.BELL_SLOT_KEY).currentId)
            assertEquals("UFO", archive.slotState(mac, SoundArchive.BELL_SLOT_KEY).bundledId)
            assertEquals(startupId, archive.slotState(mac, SoundArchive.slotKeyOf(ClipSlot.STARTUP)).currentId)
            // The recording is the copy of LOCK's factory tone; UNLOCK is untouched and has none.
            assertEquals(CopySource.RECORDED, Places.factoryCopy(SoundPlace.LOCK, archive.items(), mac, emptyList())?.source)
            assertTrue(archive.slotState(mac, SoundPlace.UNLOCK.slotKey).isFactory)
            assertNull("unlock 0x0D has neither recording nor replacement yet", Places.factoryCopy(SoundPlace.UNLOCK, archive.items(), mac, emptyList()))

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

    // --- Klang 1.2: names, ZIP import, groups, set ids (UX 1.2 sections 6.10, 6.12, 6.13) ------------------------

    @Test
    fun namesV2MigrationRepairsOnceAndIsIdempotent() {
        val root = Files.createTempDirectory("soundarchive").toFile()
        try {
            val archive = SoundArchive(root)
            val good = archive.store(makeVms(1), name = "Tram", kind = ArchiveKind.SENT)
            val broken = archive.store(makeVms(2), name = "S6 Â· Power2", kind = ArchiveKind.IMPORTED, sourceTag = "S6")
            // Display reads already repair the name.
            assertEquals("S6 · Power2", archive.item(broken.id)?.name)
            // On disk it is still broken until the migration runs.
            val meta = File(root, "entries/${broken.id}.properties")
            assertTrue(dev.steven.s3control.audio.loadPropertiesLenient(meta).getProperty("name").contains("Â"))
            assertEquals(1, archive.migrateNamesIfNeeded())
            assertEquals("S6 · Power2", dev.steven.s3control.audio.loadPropertiesLenient(meta).getProperty("name"))
            assertEquals("Tram", archive.item(good.id)?.name)
            // The marker stops a second run; running again changes nothing.
            assertTrue(File(root, SoundArchive.NAMES_MARKER).isFile)
            assertEquals(0, archive.migrateNamesIfNeeded())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun setsV1MigrationGivesLegacyKlangbilderTheirSetId() {
        val root = Files.createTempDirectory("soundarchive").toFile()
        val mac = "74:D2:85:AA:AA:01"
        try {
            val archive = SoundArchive(root)
            // YABA 1.1.5 sent "Kristall" to the bell and the lock tone, named "<family> · <place>", without a set id.
            listOf("bell" to "Kristall · Klingel", "lock" to "Kristall · Sperrton").forEachIndexed { i, (slot, name) ->
                val item = archive.store(makeVms(10 + i), name = name, kind = ArchiveKind.SENT, sourceTag = "CC0")
                archive.markSlotTouched(mac, slot, item.id)
                archive.finishSlotTransfer(mac, slot, item.id, ok = true, touched = true)
            }
            // Two S6 sounds only: no S6 set (a single S6 bell is no Klangbild).
            listOf("unlock" to "S6 · Positive", "startup" to "S6 · Startup").forEachIndexed { i, (slot, name) ->
                val item = archive.store(makeVms(20 + i), name = name, kind = ArchiveKind.SENT, sourceTag = "S6")
                archive.markSlotTouched(mac, slot, item.id)
                archive.finishSlotTransfer(mac, slot, item.id, ok = true, touched = true)
            }
            assertEquals(null, archive.slotState(mac, "lock").setId)
            assertEquals(2, archive.migrateSetIdsIfNeeded())
            assertEquals("crystal", archive.slotState(mac, "bell").setId)
            assertEquals("crystal", archive.slotState(mac, "lock").setId)
            assertEquals(null, archive.slotState(mac, "unlock").setId)
            assertTrue(File(root, SoundArchive.SETS_MARKER).isFile)
            assertEquals(0, archive.migrateSetIdsIfNeeded())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun setsV1MigrationNamesALegacyS6SetFromThreePlacesOn() {
        val root = Files.createTempDirectory("soundarchive").toFile()
        val mac = "74:D2:85:AA:AA:02"
        try {
            val archive = SoundArchive(root)
            listOf("bell" to "S6 · Bell Ping", "lock" to "S6 Â· Lock", "unlock" to "S6 · Positive").forEachIndexed { i, (slot, name) ->
                val item = archive.store(makeVms(30 + i), name = name, kind = ArchiveKind.SENT)
                archive.markSlotTouched(mac, slot, item.id)
                archive.finishSlotTransfer(mac, slot, item.id, ok = true, touched = true)
            }
            // A slot that already has a set id keeps it.
            val gracht = archive.store(makeVms(40), name = "Gracht · Startton", kind = ArchiveKind.SENT)
            archive.markSlotTouched(mac, "startup", gracht.id, setId = "analog")
            archive.finishSlotTransfer(mac, "startup", gracht.id, ok = true, touched = true)
            assertEquals(3, archive.migrateSetIdsIfNeeded())
            listOf("bell", "lock", "unlock").forEach { assertEquals("s6", archive.slotState(mac, it).setId) }
            assertEquals("analog", archive.slotState(mac, "startup").setId)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun zipImportReadsUtf8Names() {
        val root = Files.createTempDirectory("soundarchive").toFile()
        try {
            val bytes = makeVms(7)
            val id = java.lang.String.format(java.util.Locale.ROOT, "%08x", java.util.zip.CRC32().apply { update(bytes) }.value)
            val zip = ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(zip).use { z ->
                z.putNextEntry(java.util.zip.ZipEntry(SoundArchive.ZIP_MANIFEST)); z.write("format=1\n".toByteArray()); z.closeEntry()
                z.putNextEntry(java.util.zip.ZipEntry("entries/$id.vms")); z.write(bytes); z.closeEntry()
                z.putNextEntry(java.util.zip.ZipEntry("entries/$id.properties"))
                z.write("name=S3 Original · Nebelhorn\nkind=IMPORTED\nsourceTag=S3_ORIG\nsoundId=24\n".toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
            val archive = SoundArchive(root)
            assertEquals(1, archive.importArchiveZip(zip.toByteArray().inputStream()))
            assertEquals("S3 Original · Nebelhorn", archive.item(id)?.name)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aWriteAheadThatNeverFinishedIsNotGesendet() {
        val root = Files.createTempDirectory("soundarchive").toFile()
        try {
            val archive = SoundArchive(root)
            val mac = "74:D2:85:AA:AA:01"
            val lockKey = SoundArchive.slotKeyOf(ClipSlot.LOCK)
            val unsent = archive.store(makeVms(11), name = "Lost", kind = ArchiveKind.SENT, soundId = 0x0C)
            val sent = archive.store(makeVms(12), name = "Arrived", kind = ArchiveKind.SENT, soundId = 0x0D)
            archive.markSlotTouched(mac, "unlock", sent.id, setId = "crystal")
            archive.finishSlotTransfer(mac, "unlock", sent.id, ok = true, touched = true, nowMillis = 9_000L)
            val onBike = archive.slotStates(mac).values.mapNotNull { it.current?.id }.toSet()
            val items = archive.items().associateBy { it.id }
            assertEquals(dev.steven.s3control.ui.components.ArchiveGroup.NOT_ARRIVED,
                dev.steven.s3control.ui.components.archiveGroup(items.getValue(unsent.id), onBike))
            assertEquals(dev.steven.s3control.ui.components.ArchiveGroup.ON_BIKE,
                dev.steven.s3control.ui.components.archiveGroup(items.getValue(sent.id), onBike))
            assertEquals(dev.steven.s3control.ui.components.ArchiveGroup.SENT,
                dev.steven.s3control.ui.components.archiveGroup(items.getValue(sent.id), emptySet()))
            // The set id travels from the write-ahead to the slot; the first touch is kept.
            val st = archive.slotState(mac, "unlock")
            assertEquals("crystal", st.setId)
            assertTrue(st.firstTouchedAt > 0L)
            assertEquals(lockKey, "lock")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aDeletedCurrentSoundIsNotFactory() {
        val root = Files.createTempDirectory("soundarchive").toFile()
        try {
            val archive = SoundArchive(root)
            val mac = "74:D2:85:AA:AA:01"
            val item = archive.store(makeVms(21), name = "Mine", kind = ArchiveKind.SENT, soundId = 0x10)
            archive.markSlotTouched(mac, "startup", item.id)
            archive.finishSlotTransfer(mac, "startup", item.id, ok = true, touched = true)
            archive.delete(item.id)
            val st = archive.slotState(mac, "startup")
            assertNull(st.current)
            assertEquals(item.id, st.heldId)
            assertFalse(st.isFactory)
            // Nothing to protect any more, and no copy either: the factory tone is gone.
            val view = Places.views(
                mapOf(SoundPlace.STARTUP to st), archive.items(), mac, emptyList(), dev.steven.s3control.audio.SoundQueueState.Idle,
            ).first { it.place == SoundPlace.STARTUP }
            assertEquals(dev.steven.s3control.audio.FactoryStatus.GONE, view.status)
        } finally {
            root.deleteRecursively()
        }
    }

    // --- Review fixes ------------------------------------------------------------------------------------------

    @Test
    fun aDumpClipOrATakeKeepsItsSoundIdWhenItIsSentToAnotherPlace() {
        val root = Files.createTempDirectory("soundarchive").toFile()
        try {
            val archive = SoundArchive(root)
            val dumpBytes = makeVms(61)
            archive.store(dumpBytes, name = "Entsperrton", kind = ArchiveKind.DUMP, soundId = 0x0D, dumpSlot = 0x0D)
            // The queue's write-ahead for a send to LOCK stores the same bytes with LOCK's sound id.
            val resent = archive.store(dumpBytes, name = "Entsperrton", kind = ArchiveKind.SENT, soundId = 0x0C)
            assertEquals(ArchiveKind.DUMP, resent.kind)
            assertEquals(0x0D, resent.soundId)
            assertEquals(0x0D, resent.dumpSlot)

            val take = makeWav(62)
            archive.store(take, name = "Startton", kind = ArchiveKind.RECORDED, soundId = 0x10)
            assertEquals(0x10, archive.store(take, name = "Startton", kind = ArchiveKind.SENT, soundId = 0x11).soundId)

            // A sound of YABA's own follows the place it was last sent to, as before.
            val own = makeVms(63)
            archive.store(own, name = "Tram", kind = ArchiveKind.SENT, soundId = 0x0C)
            assertEquals(0x0D, archive.store(own, name = "Tram", kind = ArchiveKind.SENT, soundId = 0x0D).soundId)
            // A dump entry stored without a sound id still gets one.
            val bare = makeVms(64)
            archive.store(bare, name = "Slot", kind = ArchiveKind.DUMP, dumpSlot = 0x12)
            assertEquals(0x12, archive.store(bare, name = "Slot", kind = ArchiveKind.SENT, soundId = 0x12).soundId)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun theFirstTouchOfASlotWrittenBefore12IsItsOldSendNotNow() {
        val root = Files.createTempDirectory("soundarchive").toFile()
        try {
            val archive = SoundArchive(root)
            val mac = "74:D2:85:AA:AA:01"
            val item = archive.store(makeVms(71), name = "Tram", kind = ArchiveKind.SENT, soundId = 0x0C)
            // A slot file as 1.1.5 left it: LOCK sent on "Monday" (5 000), CHARGING broken off, no firstTouchedAt.
            val slots = File(root, "slots").apply { mkdirs() }
            File(slots, SoundArchive.macKey(mac) + ".properties").outputStream().use {
                Properties().apply {
                    setProperty("lock.current", item.id)
                    setProperty("lock.empty", "false")
                    setProperty("lock.sentAt", "5000")
                    setProperty("charging.empty", "true")
                    setProperty("charging.damaged", item.id)
                }.store(it, null)
            }
            assertEquals(0L, archive.slotState(mac, "lock").firstTouchedAt)

            archive.markSlotTouched(mac, "lock", item.id, nowMillis = 99_000L)
            assertEquals(5_000L, archive.slotState(mac, "lock").firstTouchedAt)
            // No send time left either: nothing recorded later may count as the factory tone.
            archive.markSlotTouched(mac, "charging", item.id, nowMillis = 99_000L)
            assertEquals(1L, archive.slotState(mac, "charging").firstTouchedAt)
            // An untouched place gets the time of this first write, and keeps it.
            archive.markSlotTouched(mac, "unlock", item.id, nowMillis = 99_000L)
            archive.markSlotTouched(mac, "unlock", item.id, nowMillis = 120_000L)
            assertEquals(99_000L, archive.slotState(mac, "unlock").firstTouchedAt)

            // The case from the field: a take of YABA's own sound, made between the 1.1.5 send and the first 1.2 send.
            archive.finishSlotTransfer(mac, "lock", item.id, ok = true, touched = true, nowMillis = 100_000L)
            archive.store(makeWav(72), name = "Sperrton", kind = ArchiveKind.RECORDED, soundId = 0x0C, mac = mac, nowMillis = 50_000L)
            val view = Places.views(
                mapOf(SoundPlace.LOCK to archive.slotState(mac, "lock")), archive.items(), mac, emptyList(),
                dev.steven.s3control.audio.SoundQueueState.Idle,
            ).first { it.place == SoundPlace.LOCK }
            assertNull("a take made after YABA's first write is no factory copy", view.copy)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aZipWithNamesThatAreNotUtf8IsReadWithTheFallbackCharset() {
        val root = Files.createTempDirectory("soundarchive").toFile()
        try {
            val bytes = makeVms(81)
            val id = VmSound.crcId(bytes)
            // An older Windows ZIP: names in code page 437 without the UTF-8 flag ("ü" is the single byte 0x81).
            val zip = ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(zip, java.nio.charset.Charset.forName("IBM437")).use { z ->
                z.putNextEntry(java.util.zip.ZipEntry(SoundArchive.ZIP_MANIFEST)); z.write("format=1\n".toByteArray()); z.closeEntry()
                z.putNextEntry(java.util.zip.ZipEntry("wav/gl\u00fcck.txt")); z.write(1); z.closeEntry()
                z.putNextEntry(java.util.zip.ZipEntry("entries/$id.vms")); z.write(bytes); z.closeEntry()
            }
            val raw = zip.toByteArray()
            assertTrue("the name must be on disk as one byte 0x81", raw.indexOfSlice("gl".toByteArray() + 0x81.toByte() + "ck".toByteArray()) >= 0)

            val archive = SoundArchive(root)
            try {
                archive.importArchiveZip(raw.inputStream())
                org.junit.Assert.fail("a name that is not UTF-8 must not be read as UTF-8")
            } catch (_: ZipNameException) {
            }
            assertEquals("nothing is stored from a pass that failed", 0, archive.items().size)
            assertEquals(1, readZipWithNameFallback { names -> archive.importArchiveZip(raw.inputStream(), names) })
            assertEquals(id, archive.items().single().id)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun ByteArray.indexOfSlice(needle: ByteArray): Int =
        (0..size - needle.size).firstOrNull { i -> needle.indices.all { this[i + it] == needle[it] } } ?: -1
}
