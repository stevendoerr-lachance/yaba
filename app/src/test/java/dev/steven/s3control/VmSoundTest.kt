package dev.steven.s3control

import dev.steven.s3control.audio.BellConverter
import dev.steven.s3control.audio.ClipSlot
import dev.steven.s3control.audio.SoundSetFamily
import dev.steven.s3control.audio.VmSound
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VmSoundTest {

    private fun canonicalWav(
        pcmBytes: Int = 400,
        rate: Int = 44_100,
        channels: Int = 1,
        bits: Int = 16,
        format: Int = 1,
        fmtSize: Int = 16,
    ): ByteArray {
        val blockAlign = (channels * bits) / 8
        val byteRate = rate * blockAlign
        val out = ByteArray(44 + pcmBytes)
        val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray(Charsets.US_ASCII))
        b.putInt(36 + pcmBytes)
        b.put("WAVE".toByteArray(Charsets.US_ASCII))
        b.put("fmt ".toByteArray(Charsets.US_ASCII))
        b.putInt(fmtSize)
        b.putShort(format.toShort())
        b.putShort(channels.toShort())
        b.putInt(rate)
        b.putInt(byteRate)
        b.putShort(blockAlign.toShort())
        b.putShort(bits.toShort())
        b.put("data".toByteArray(Charsets.US_ASCII))
        b.putInt(pcmBytes)
        return out
    }

    private fun validVmSound(pcmBytes: Int = 400): ByteArray =
        BellConverter.vmSound(canonicalWav(pcmBytes = pcmBytes))

    private fun expectError(bytes: ByteArray, expected: VmSound.Error, forUpload: Boolean = true) {
        val res = VmSound.inspect(bytes, forUpload = forUpload)
        assertTrue("expected failure $expected", res.isFailure)
        val err = (res.exceptionOrNull() as VmSound.InvalidException).reason
        assertEquals(expected, err)
    }

    @Test
    fun acceptsValidVmSoundAndRoundTripsCanonicalWavLosslessly() {
        val samples = ShortArray(600) { i -> ((i * 97) % 24_000 - 12_000).toShort() }
        val wav = BellConverter.wav(samples, 44_100)
        val wrapped = VmSound.wrapCanonicalWav(wav)
        assertNotNull(wrapped)
        val info = VmSound.check(wrapped!!)
        assertNotNull(info)
        assertEquals(44_100, info!!.sampleRate)
        assertEquals(1, info.channels)
        assertEquals(16, info.bitsPerSample)
        assertEquals(1_200, info.dataBytes)
        assertArrayEquals(wav, VmSound.unwrapWav(wrapped))
    }

    @Test
    fun enforcesAllElevenFirmwareWavHeaderChecksAndContainerRules() {
        expectError(ByteArray(40), VmSound.Error.TOO_SHORT)
        expectError(ByteArray(80), VmSound.Error.BAD_MAGIC)

        // Container declared WAV size mismatch.
        validVmSound().also {
            it[24] = 99
            expectError(it, VmSound.Error.LENGTH_MISMATCH)
        }

        // -1: bad RIFF
        validVmSound().also { it[28] = 'X'.code.toByte(); expectError(it, VmSound.Error.BAD_RIFF) }
        // -2: bad WAVE
        validVmSound().also { it[36] = 'X'.code.toByte(); expectError(it, VmSound.Error.BAD_WAVE) }
        // -3: bad fmt
        validVmSound().also { it[40] = 'X'.code.toByte(); expectError(it, VmSound.Error.BAD_FMT) }
        // -4: fmt_size != 16
        validVmSound().also { it[44] = 18; expectError(it, VmSound.Error.BAD_FMT_SIZE) }
        // -5: format != 1 (e.g. IEEE float 3)
        validVmSound().also { it[48] = 3; expectError(it, VmSound.Error.NOT_PCM) }
        // -6: channels not 1 or 2
        validVmSound().also { it[50] = 3; expectError(it, VmSound.Error.BAD_CHANNELS) }
        // -7: sample_rate == 0
        validVmSound().also {
            ByteBuffer.wrap(it, 52, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(0)
            expectError(it, VmSound.Error.ZERO_SAMPLE_RATE)
        }
        // -8: bits_per_sample not multiple of 8 in 8..32
        validVmSound().also {
            ByteBuffer.wrap(it, 62, 2).order(ByteOrder.LITTLE_ENDIAN).putShort(12)
            expectError(it, VmSound.Error.BAD_BITS_PER_SAMPLE)
        }
        // -9: byte_rate mismatch
        validVmSound().also {
            ByteBuffer.wrap(it, 56, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(12_345)
            expectError(it, VmSound.Error.BAD_BYTE_RATE)
        }
        // -10: block_align mismatch
        validVmSound().also {
            ByteBuffer.wrap(it, 60, 2).order(ByteOrder.LITTLE_ENDIAN).putShort(4)
            expectError(it, VmSound.Error.BAD_BLOCK_ALIGN)
        }
        // -11: LIST/JUNK chunk where 'data' must stand (+64)
        validVmSound().also {
            "LIST".toByteArray(Charsets.US_ASCII).copyInto(it, 64)
            expectError(it, VmSound.Error.BAD_DATA_TAG)
            assertNull("non-canonical WAV with LIST chunk must not wrap losslessly", VmSound.wrapCanonicalWav(it.copyOfRange(28, it.size)))
        }
        // Truncated PCM data
        validVmSound(pcmBytes = 100).also {
            ByteBuffer.wrap(it, 68, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(500)
            expectError(it, VmSound.Error.DATA_TRUNCATED)
        }
    }

    @Test
    fun capsUploadsAt508KiBToAvoidOadSectorBoundaryBugWhileAllowingMultiSlotDumps() {
        assertEquals(0x80000 - 0x1000, VmSound.MAX_UPLOAD_BYTES)
        assertEquals(VmSound.MAX_UPLOAD_BYTES, ClipSlot.MAX_CLIP_BYTES)

        val exactCapPcm = VmSound.MAX_UPLOAD_BYTES - VmSound.MIN_BYTES
        val atCap = validVmSound(pcmBytes = exactCapPcm)
        assertEquals(VmSound.MAX_UPLOAD_BYTES, atCap.size)
        assertNotNull(VmSound.check(atCap, forUpload = true))

        // 512 KiB exact (0x80000) would erase the header of slot + 1 in oad.c: rejected for upload, accepted from dump.
        val at512KiB = validVmSound(pcmBytes = 0x80000 - VmSound.MIN_BYTES)
        assertEquals(0x80000, at512KiB.size)
        expectError(at512KiB, VmSound.Error.TOO_LARGE_FOR_UPLOAD, forUpload = true)
        val dumpInfo = VmSound.check(at512KiB, forUpload = false)
        assertNotNull(dumpInfo)
        assertFalse(dumpInfo!!.uploadable)
    }

    @Test
    fun synthesisedCc0SoundSetsProduceValidUploadableVmSoundClips() {
        for (family in SoundSetFamily.entries) {
            val set = family.synthesize(
                familyTitle = family.id,
                bellLabel = "Bell",
                slotLabel = { it.name },
            )
            assertNotNull(VmSound.check(set.bell.bytes, forUpload = true))
            assertEquals(4, set.slots.size)
            for ((slot, clip) in set.slots) {
                val info = VmSound.check(clip.bytes, forUpload = true)
                assertNotNull("slot $slot in $family must be valid VM_SOUND", info)
                assertTrue(clip.bytes.size <= VmSound.MAX_UPLOAD_BYTES)
                assertEquals(24, VmSound.waveformColumns(clip.bytes, 24).size)
            }
        }
    }
}
