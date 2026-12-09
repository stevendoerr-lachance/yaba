package dev.steven.s3control

import dev.steven.s3control.audio.BellConverter
import dev.steven.s3control.audio.FlashDump
import dev.steven.s3control.audio.S6AudioPak
import dev.steven.s3control.audio.SeekableBytes
import dev.steven.s3control.audio.VmSound
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap

class FlashDumpTest {

    /**
     * Sparse 64 MiB virtual flash image that fails the test immediately if any read ever touches
     * `[0x000000, 0x200000)` (where `0x05A000` BLE keys and `0x07B000` Find My blobs live).
     */
    private class GuardedSparseFlash(
        override val size: Long = FlashDump.FULL_DUMP_BYTES,
        private val forbidBelowAudioBase: Boolean = true,
    ) : SeekableBytes {
        private val patches = TreeMap<Long, ByteArray>()

        fun put(offset: Long, data: ByteArray) {
            patches[offset] = data
        }

        override fun readAt(offset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
            if (forbidBelowAudioBase && offset < FlashDump.AUDIO_REGION_BASE) {
                fail("FlashDump must never read below 0x200000 (attempted read at 0x${offset.toString(16)})")
            }
            if (offset < 0 || offset >= size || len <= 0) return 0
            val n = minOf(len.toLong(), size - offset).toInt()
            // Default erased NOR flash fill = 0xFF.
            for (i in 0 until n) dst[dstOff + i] = 0xFF.toByte()
            val reqEnd = offset + n
            for ((pOff, bytes) in patches) {
                val pEnd = pOff + bytes.size
                if (pEnd <= offset || pOff >= reqEnd) continue
                val start = maxOf(offset, pOff)
                val end = minOf(reqEnd, pEnd)
                for (pos in start until end) {
                    dst[dstOff + (pos - offset).toInt()] = bytes[(pos - pOff).toInt()]
                }
            }
            return n
        }

        override fun close() {}
    }

    private fun clipBytes(seed: Int, sampleCount: Int = 500, rate: Int = 44_100): ByteArray {
        val pcm = ShortArray(sampleCount) { i -> ((i * (seed + 17)) % 20_000 - 10_000).toShort() }
        return BellConverter.vmSound(BellConverter.wav(pcm, rate))
    }

    @Test
    fun extractsAlignedSlotsFrom64MiBDumpWithoutEverReadingSecretRegionOrUnalignedFalseHits() {
        val flash = GuardedSparseFlash(size = FlashDump.FULL_DUMP_BYTES, forbidBelowAudioBase = true)

        // Unaligned "VM_SOUND" string inside firmware/secrets below 0x200000 and mid-slot at +0x1234.
        flash.put(0x05A000L, "SECRET_KEY_AND_VM_SOUND_FALSE_HIT".toByteArray(Charsets.US_ASCII))
        flash.put(FlashDump.AUDIO_REGION_BASE + 0x1234L, "VM_SOUND_MID_SLOT_FALSE_HIT".toByteArray(Charsets.US_ASCII))

        val lockClip = clipBytes(seed = 12, sampleCount = 800)
        val bellClip = clipBytes(seed = 24, sampleCount = 1_200)
        val fmnClip = clipBytes(seed = 30, sampleCount = 600)

        flash.put(FlashDump.AUDIO_REGION_BASE + 0x0C * FlashDump.SLOT_STRIDE, lockClip)
        flash.put(FlashDump.AUDIO_REGION_BASE + 0x18 * FlashDump.SLOT_STRIDE, bellClip)
        flash.put(FlashDump.AUDIO_REGION_BASE + 0x1E * FlashDump.SLOT_STRIDE, fmnClip)
        // Corrupt header in slot 0x0D (magic present, invalid WAV).
        flash.put(FlashDump.AUDIO_REGION_BASE + 0x0D * FlashDump.SLOT_STRIDE, "VM_SOUND_CORRUPT_SLOT_DATA_0000000000000000000000000000000000000000000000000".toByteArray())

        val report = FlashDump.extractSpiDump(flash) { id -> "Sound_$id" }
        assertEquals(FlashDump.Layout.FULL_OR_PARTIAL_SPI, report.layout)
        assertEquals(listOf(0x0C, 0x18, 0x1E), report.clips.map { it.dumpSlot })
        assertEquals(listOf(0x0D), report.skippedInvalidSlots)
        assertArrayEquals(lockClip, report.clips[0].vmSound)
        assertArrayEquals(bellClip, report.clips[1].vmSound)
        assertArrayEquals(fmnClip, report.clips[2].vmSound)
    }

    @Test
    fun supportsKeyFreeAudioOnlySliceFromDdSkip4AndStreamedDump() {
        // Key-free slice starting at 0x200000 (slot 0 empty 0xFF, slot 1 at +0x80000, slot 12 at +12*0x80000).
        val sliceSize = 16 * FlashDump.SLOT_STRIDE
        val slice = GuardedSparseFlash(size = sliceSize, forbidBelowAudioBase = false)
        val c1 = clipBytes(seed = 1)
        val c12 = clipBytes(seed = 12)
        slice.put(1 * FlashDump.SLOT_STRIDE, c1)
        slice.put(0x0C * FlashDump.SLOT_STRIDE, c12)

        val rep = FlashDump.extractSpiDump(slice)
        assertEquals(FlashDump.Layout.AUDIO_SLICE_FROM_SLOT_0, rep.layout)
        assertEquals(listOf(1, 0x0C), rep.clips.map { it.dumpSlot })
        assertArrayEquals(c1, rep.clips[0].vmSound)
        assertArrayEquals(c12, rep.clips[1].vmSound)

        // Streamed full-dump extraction (used for zipped .rom files).
        val miniDump = ByteArray((FlashDump.AUDIO_REGION_BASE + 3 * FlashDump.SLOT_STRIDE).toInt()) { 0xFF.toByte() }
        c1.copyInto(miniDump, (FlashDump.AUDIO_REGION_BASE + 1 * FlashDump.SLOT_STRIDE).toInt())
        val streamRep = FlashDump.extractSpiDumpStream(miniDump.inputStream(), miniDump.size.toLong())
        assertEquals(listOf(1), streamRep.clips.map { it.dumpSlot })
        assertArrayEquals(c1, streamRep.clips.single().vmSound)
    }

    @Test
    fun s6AudioPakExtractsResamples41666HzAndDownsamplesLongWelcomeClipUnder508KiB() {
        // Build a synthetic Quake-style PACK with 3 S6 clips:
        //  1) 23_lock.wav @ 41,666 Hz (short -> 44,100 Hz)
        //  2) 100_bell_ping_push.wav (button fragment -> skipped)
        //  3) 2_welcome.wav @ 41,666 Hz, 10.5 s (~874 KB raw -> @44.1k would exceed 508 KiB -> auto-downsampled to 22,050 Hz!)
        val lockWav = BellConverter.wav(ShortArray(4_000) { (it * 25).toShort() }, 41_666)
        val pushWav = BellConverter.wav(ShortArray(1_000) { 1000 }, 41_666)
        val welcomeSamples = (41_666 * 10.5f).toInt() // 437,493 samples -> 874,986 B PCM
        val welcomeWav = BellConverter.wav(ShortArray(welcomeSamples) { i -> ((i * 19) % 16_000 - 8_000).toShort() }, 41_666)

        val entries = listOf(
            "23_lock.wav" to lockWav,
            "100_bell_ping_push.wav" to pushWav,
            "2_welcome.wav" to welcomeWav,
        )

        val body = ByteArrayOutputStream()
        // Reserve 12-byte PACK header
        body.write(ByteArray(12))
        val records = ArrayList<Triple<String, Int, Int>>()
        for ((name, data) in entries) {
            val off = body.size()
            body.write(data)
            records += Triple(name, off, data.size)
        }
        val dirOff = body.size()
        for ((name, off, len) in records) {
            val rec = ByteArray(64)
            val nb = name.toByteArray(Charsets.US_ASCII)
            nb.copyInto(rec, 0, 0, minOf(55, nb.size))
            ByteBuffer.wrap(rec, 56, 8).order(ByteOrder.LITTLE_ENDIAN).putInt(off).putInt(len)
            body.write(rec)
        }
        val dirLen = records.size * 64
        val pak = body.toByteArray()
        "PACK".toByteArray(Charsets.US_ASCII).copyInto(pak, 0)
        ByteBuffer.wrap(pak, 4, 8).order(ByteOrder.LITTLE_ENDIAN).putInt(dirOff).putInt(dirLen)

        val extracted = S6AudioPak.extract(SeekableBytes.ofBytes(pak))
        assertEquals(2, extracted.size)

        val lock = extracted[0]
        assertEquals(0x0C, lock.soundId)
        assertEquals("S6 · Lock", lock.name)
        assertEquals(44_100, lock.info.sampleRate)
        assertNotNull(VmSound.check(lock.vmSound, forUpload = true))

        val welcome = extracted[1]
        assertEquals(0x10, welcome.soundId)
        assertEquals("S6 · Welcome", welcome.name)
        assertEquals(22_050, welcome.info.sampleRate)
        assertTrue("downsampled welcome clip must fit 508 KiB upload cap", welcome.vmSound.size <= VmSound.MAX_UPLOAD_BYTES)
        assertNotNull(VmSound.check(welcome.vmSound, forUpload = true))
    }

    @Test
    fun bundledS6SplitAndSoundSetPicks() {
        fun item(id: String, short: String, sid: Int?, bell: Boolean) = dev.steven.s3control.audio.BundledS6Sound(
            id = id, name = "S6 · $short", shortName = short, seconds = 1.2f, sampleRate = 44_100,
            bytes = 40_000, soundId = sid, wave24 = IntArray(24) { 0b0011100 }, emoji = "🔔", isBell = bell,
        )
        val catalog = listOf(
            item("01", "Bell Ping", 0x18, bell = true),
            item("02", "Bell Bramm", 0x18, bell = true),
            item("03", "Lock", 0x0C, bell = false),
            item("04", "Positive", 0x03, bell = false),
            item("05", "Startup", 0x10, bell = false),
            item("06", "Welcome", 0x10, bell = false),
            item("07", "Shutdown", 0x11, bell = false),
            item("08", "Charging", 0x12, bell = false),
            item("09", "Nav Left", null, bell = false),
        )
        val (bellFeatured, bellRest) = dev.steven.s3control.audio.BundledS6.splitForTarget(catalog, dev.steven.s3control.audio.ClipSlot.BELL_SOUND_ID)
        assertEquals(listOf("Bell Ping", "Bell Bramm"), bellFeatured.map { it.shortName })
        assertEquals(7, bellRest.size)

        val (startFeatured, _) = dev.steven.s3control.audio.BundledS6.splitForTarget(catalog, dev.steven.s3control.audio.ClipSlot.STARTUP.soundId)
        assertEquals("Startup", startFeatured[0].shortName)
        assertEquals("Welcome", startFeatured[1].shortName)

        val picks = dev.steven.s3control.audio.BundledS6.soundSetPicks(catalog)
        assertNotNull(picks)
        assertEquals("Bell Ping", picks!!.bell.shortName)
        assertEquals(5, picks.slots.size)
    }
}
