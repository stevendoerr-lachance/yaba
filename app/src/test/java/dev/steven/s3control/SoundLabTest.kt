package dev.steven.s3control

import dev.steven.s3control.audio.BellSlotRecord
import dev.steven.s3control.audio.BellSlotStore
import dev.steven.s3control.audio.ClipSlot
import dev.steven.s3control.ble.SoundTiers
import dev.steven.s3control.ble.crc32BigEndian
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundLabTest {

    // --- SoundTiers 5572 ----------------------------------------------------------------------
    @Test fun encodeDecodeRoundTrip() {
        val t = SoundTiers.DEFAULT_1_9_1
        assertEquals(12, t.encode().size)
        assertEquals(t, SoundTiers.decode(t.encode()))
    }

    @Test fun encodeIsThreeBigEndianU32() {
        val t = SoundTiers(0x00000001L, 0x00000002L, 0xFF000003L)
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 1, 0, 0, 0, 2, 0xFF.toByte(), 0, 0, 3),
            t.encode(),
        )
    }

    @Test fun lowBeatsMediumBeatsHigh() {
        val bit = 1L
        assertEquals(SoundTiers.Tier.LOW, SoundTiers(bit, bit, bit).tierOf(0))
        assertEquals(SoundTiers.Tier.MEDIUM, SoundTiers(0, bit, bit).tierOf(0))
        assertEquals(SoundTiers.Tier.HIGH, SoundTiers(0, 0, bit).tierOf(0))
        assertEquals(SoundTiers.Tier.SILENT, SoundTiers(0, 0, 0).tierOf(0))
    }

    @Test fun withTierMovesAndClears() {
        var t = SoundTiers(0, 0, 0)
        t = t.withTier(0x0C, SoundTiers.Tier.MEDIUM)
        assertEquals(SoundTiers.Tier.MEDIUM, t.tierOf(0x0C))
        t = t.withTier(0x0C, SoundTiers.Tier.HIGH)
        assertEquals(SoundTiers.Tier.HIGH, t.tierOf(0x0C))
        assertEquals(0L, t.medium and (1L shl 0x0C))  // cleared from the old tier
        t = t.withTier(0x0C, SoundTiers.Tier.SILENT)
        assertEquals(SoundTiers.Tier.SILENT, t.tierOf(0x0C))
    }

    @Test fun defaultsKeepBellAudibleAndAlarmPresent() {
        val t = SoundTiers.DEFAULT_1_9_1
        assertFalse("factory config leaves the bell audible", t.mutesBell)
        assertFalse("factory config keeps an alarm tone", t.weakensAlarm)
    }

    @Test fun mutingEveryBellIsReportedButNotBlocked() {
        // The owner may mute anything on his own bike; the model only reports it.
        val muted = SoundTiers(0, 0, 0)
        assertTrue(muted.mutesBell)
    }

    // --- Clip replace 2.2 ---------------------------------------------------------------------
    private fun fakeVmSound(bytes: Int = 80): ByteArray {
        val pcmBytes = (bytes - 72).coerceAtLeast(0)
        val wavSize = 44 + pcmBytes
        val out = ByteArray(72 + pcmBytes)
        "VM_SOUND".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        java.nio.ByteBuffer.wrap(out, 24, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(wavSize)
        val wav = java.nio.ByteBuffer.wrap(out, 28, 44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray(Charsets.US_ASCII))
        wav.putInt(36 + pcmBytes)
        wav.put("WAVE".toByteArray(Charsets.US_ASCII))
        wav.put("fmt ".toByteArray(Charsets.US_ASCII))
        wav.putInt(16)
        wav.putShort(1) // PCM
        wav.putShort(1) // mono
        wav.putInt(44_100)
        wav.putInt(88_200)
        wav.putShort(2)
        wav.putShort(16)
        wav.put("data".toByteArray(Charsets.US_ASCII))
        wav.putInt(pcmBytes)
        return out
    }

    @Test fun slotFiletypesAreSoundIdPlusOne() {
        assertEquals(0x0D, ClipSlot.LOCK.filetype)
        assertEquals(0x0C, ClipSlot.LOCK.soundId)
        assertEquals(ClipSlot.CHARGING, ClipSlot.forSoundId(0x12))
        assertNull(ClipSlot.forSoundId(0x0E))  // unlock-sound-id 0x0D maps, 0x0E is a filetype not a slot id
    }

    @Test fun brickSlotIsFiletypeZero() {
        assertTrue(ClipSlot.isBrickSlot(0))
        assertFalse(ClipSlot.isBrickSlot(ClipSlot.STARTUP.filetype))
    }

    @Test fun metadataIsFiletypeSizeAndCrc() {
        val file = fakeVmSound(80)
        val meta = ClipSlot.metadata(ClipSlot.LOCK, file)
        assertEquals(9, meta.size)
        assertEquals(0x0D.toByte(), meta[0])
        // size BE u32 == 80 (mask the bytes so values above 127 do not sign-extend)
        val size = ((meta[1].toInt() and 0xFF) shl 24) or ((meta[2].toInt() and 0xFF) shl 16) or
            ((meta[3].toInt() and 0xFF) shl 8) or (meta[4].toInt() and 0xFF)
        assertEquals(80, size)
        // last 4 bytes are the big-endian CRC-32 of the file
        assertArrayEquals(crc32BigEndian(file), meta.copyOfRange(5, 9))
    }

    @Test fun metadataSizeDoesNotSignExtendAboveOneTwentySeven() {
        // A size with 0x80+ in a byte would break a shl without an & 0xFF mask; verify the decode holds.
        val file = fakeVmSound(200)  // 0x0000_00C8
        val meta = ClipSlot.metadata(ClipSlot.LOCK, file)
        assertEquals(0xC8.toByte(), meta[4])
        val size = ((meta[1].toInt() and 0xFF) shl 24) or ((meta[2].toInt() and 0xFF) shl 16) or
            ((meta[3].toInt() and 0xFF) shl 8) or (meta[4].toInt() and 0xFF)
        assertEquals(200, size)
        assertArrayEquals(crc32BigEndian(file), meta.copyOfRange(5, 9))
    }

    @Test fun metadataRejectsNonVmSoundAndOversize() {
        try { ClipSlot.metadata(ClipSlot.LOCK, ByteArray(80)); error("plain bytes should throw") } catch (e: IllegalArgumentException) {}
        try { ClipSlot.metadata(ClipSlot.LOCK, ByteArray(0)); error("empty should throw") } catch (e: IllegalArgumentException) {}
        val huge = fakeVmSound(ClipSlot.MAX_CLIP_BYTES + 1)
        try { ClipSlot.metadata(ClipSlot.LOCK, huge); error("oversize should throw") } catch (e: IllegalArgumentException) {}
    }

    @Test fun looksLikeVmSoundNeedsMagicAndRiffWave() {
        assertTrue(ClipSlot.looksLikeVmSound(fakeVmSound()))
        assertFalse(ClipSlot.looksLikeVmSound(ByteArray(80)))
        assertFalse(ClipSlot.looksLikeVmSound("VM_SOUND".toByteArray()))  // too short
    }

    // --- Custom bell slot record --------------------------------------------------------------
    private fun record(name: String = "Ufo", at: Long = 1_792_000_000_000L) = BellSlotRecord(
        name = name,
        bundledId = "UFO",
        seconds = 1.9f,
        wave = intArrayOf(8, 28, 62, 127, 8),
        sentAt = at,
    )

    /** A record as YABA up to 1.1.5 wrote it to `bellslot/bikes/<mac>.properties`. */
    private fun props(r: BellSlotRecord) = java.util.Properties().apply {
        setProperty("name", r.name)
        r.bundledId?.let { setProperty("bundled", it) }
        setProperty("seconds", r.seconds.toString())
        r.wave?.let { w -> setProperty("wave", w.joinToString(",")) }
        setProperty("sentAt", r.sentAt.toString())
        r.keptId?.let { setProperty("kept", it) }
    }

    @Test fun bellSlotRecordIsReadFromItsProperties() {
        val r = record()
        assertEquals(r, BellSlotRecord.fromProperties(props(r)))
        val picked = BellSlotRecord("my bell", null, 4.2f, null, 1L, keptId = "0a0b0c0d")
        assertEquals(picked, BellSlotRecord.fromProperties(props(picked)))
    }

    @Test fun bellSlotRecordNeedsNameAndDate() {
        assertNull(BellSlotRecord.fromProperties(java.util.Properties()))
        val noDate = props(record()).apply { remove("sentAt") }
        assertNull(BellSlotRecord.fromProperties(noDate))
    }

    @Test fun bellSlotStoreReadsARecordPerBikeAndDropsIt() {
        val dir = java.nio.file.Files.createTempDirectory("bellslot").toFile()
        try {
            val bikes = java.io.File(dir, "bikes").apply { mkdirs() }
            java.io.File(bikes, "f88a5e010203.properties").outputStream().use { props(record()).store(it, null) }
            val store = BellSlotStore(dir)
            // The MAC is a key, whatever its spelling.
            assertEquals(record(), store.load("F8:8A:5E:01:02:03"))
            assertEquals(record(), store.load("f8:8a:5e:01:02:03"))
            assertNull(store.load("00:00:00:00:00:01"))
            // A broken transfer after the erase leaves none.
            store.clear("F8:8A:5E:01:02:03")
            assertNull(store.load("F8:8A:5E:01:02:03"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
