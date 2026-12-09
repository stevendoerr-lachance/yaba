package dev.steven.s3control.audio

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale

/**
 * Minimal random-access reader so 64 MiB SPI dumps and 6.5 MiB S6 `audio.pak` bundles are inspected in place
 * without ever loading or copying the whole image into memory.
 */
interface SeekableBytes : AutoCloseable {
    val size: Long
    fun readAt(offset: Long, dst: ByteArray, dstOff: Int = 0, len: Int = dst.size): Int

    companion object {
        fun ofFile(file: File): SeekableBytes = object : SeekableBytes {
            private val raf = RandomAccessFile(file, "r")
            override val size: Long = raf.length()
            override fun readAt(offset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
                if (offset < 0 || offset >= size || len <= 0) return 0
                raf.seek(offset)
                var total = 0
                while (total < len) {
                    val r = raf.read(dst, dstOff + total, len - total)
                    if (r <= 0) break
                    total += r
                }
                return total
            }
            override fun close() = raf.close()
        }

        fun ofChannel(channel: FileChannel): SeekableBytes = object : SeekableBytes {
            override val size: Long = channel.size()
            override fun readAt(offset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
                if (offset < 0 || offset >= size || len <= 0) return 0
                val buf = ByteBuffer.wrap(dst, dstOff, len)
                var pos = offset
                var total = 0
                while (buf.hasRemaining() && pos < size) {
                    val r = channel.read(buf, pos)
                    if (r <= 0) break
                    pos += r
                    total += r
                }
                return total
            }
            override fun close() = channel.close()
        }

        fun ofBytes(bytes: ByteArray): SeekableBytes = object : SeekableBytes {
            override val size: Long = bytes.size.toLong()
            override fun readAt(offset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
                if (offset < 0 || offset >= bytes.size || len <= 0) return 0
                val start = offset.toInt()
                val n = minOf(len, bytes.size - start)
                bytes.copyInto(dst, dstOff, start, start + n)
                return n
            }
            override fun close() {}
        }
    }
}

/**
 * Bit-exact extractor for VanMoof S3/X3 external SPI flash dumps (`MX25L51245G`, 64 MiB) and key-free
 * audio-region slices, plus VanMoof S6 `audio.pak` (`PACK`) containers.
 *
 * Security & privacy invariants (`r6_audit` #6):
 *  - On a full dump (`0x4000000` B) or 16 MiB partial dump (`0x1000000` B), the bike's BLE keys live at
 *    `0x05A000` and Find My blobs at `0x07B000..0x07EFFF`. [extractSpiDump] **never seeks below `0x200000`**
 *    when probing the standard dump layout, never copies the dump file, and returns only validated
 *    `VM_SOUND` clips from `0x80000`-aligned slot boundaries (`proccessMusic.go` false-hit guard).
 *  - Also supports key-free audio-only slices created with `dd skip=4 bs=524288` (`0x200000..0x3F80000`),
 *    where slot `n` starts at `0x000000 + n * 0x80000` (or `(n - 1) * 0x80000` if sliced from `0x280000`).
 */
object FlashDump {
    const val AUDIO_REGION_BASE = 0x200000L
    const val SLOT_STRIDE = 0x80000L
    const val MAX_SLOT_INDEX = 0x7A // 122: (0x4000000 - 0x200000) / 0x80000 - 1
    const val FULL_DUMP_BYTES = 0x4000000L
    const val PARTIAL_24BIT_DUMP_BYTES = 0x1000000L

    data class ExtractedClip(
        val dumpSlot: Int,
        val soundId: Int?,
        val name: String,
        val vmSound: ByteArray,
        val info: VmSound.Info,
        val sourceTag: String = "SPI",
    )

    enum class Layout {
        /** Standard SPI flash dump (64 MiB full or >= 2.5 MiB partial): clips at `0x200000 + n * 0x80000`. */
        FULL_OR_PARTIAL_SPI,
        /** Key-free audio-only slice starting at `0x200000` (`dd bs=524288 skip=4`): slot `n` at `n * 0x80000`. */
        AUDIO_SLICE_FROM_SLOT_0,
        /** Key-free audio-only slice starting at `0x280000` (`dd bs=524288 skip=5`): slot `n` at `(n - 1) * 0x80000`. */
        AUDIO_SLICE_FROM_SLOT_1,
    }

    data class ScanReport(
        val layout: Layout?,
        val clips: List<ExtractedClip>,
        val skippedInvalidSlots: List<Int>,
    )

    /**
     * Scans [source] at `0x80000`-aligned slot boundaries only, never reading below `0x200000` on a full/partial
     * SPI dump. [nameForSoundId] resolves the localized or canonical name for a discovered slot (`1..30`).
     */
    fun extractSpiDump(
        source: SeekableBytes,
        nameForSoundId: (Int) -> String = { id -> defaultSlotName(id) },
    ): ScanReport {
        if (source.size < SLOT_STRIDE || source.size % 4096L != 0L && source.size < AUDIO_REGION_BASE + SLOT_STRIDE) {
            // Still check aligned slots if size >= VmSound.MIN_BYTES and multiple of SLOT_STRIDE; a single .vms is handled elsewhere.
            if (source.size < SLOT_STRIDE) return ScanReport(null, emptyList(), emptyList())
        }

        val isRawChipSize = source.size == FULL_DUMP_BYTES || source.size == PARTIAL_24BIT_DUMP_BYTES

        // 1. Raw 64 MiB or 16 MiB SPI flash dump: scan strictly from 0x200000 and never read < 0x200000.
        if (isRawChipSize) {
            val std = scanWithBase(source, baseOffset = AUDIO_REGION_BASE, firstSlotNumber = 0, nameForSoundId)
            return ScanReport(if (std.first.isNotEmpty()) Layout.FULL_OR_PARTIAL_SPI else null, std.first, std.second)
        }

        // 2. Non-chip-sized slice (< 64 MiB): check key-free audio slice bases (`0x000000` / `0x080000`) first,
        //    because `0x200000` is also `4 * 0x80000` inside an audio-only slice (`dd bs=524288 skip=4`).
        if (source.size in SLOT_STRIDE until FULL_DUMP_BYTES) {
            val magic0 = ByteArray(8)
            source.readAt(0L, magic0)
            val magic1 = ByteArray(8)
            if (source.size >= 2 * SLOT_STRIDE) source.readAt(SLOT_STRIDE, magic1)

            if (!VmSound.hasMagic(magic0) && VmSound.hasMagic(magic1)) {
                val s0 = scanWithBase(source, baseOffset = 0L, firstSlotNumber = 0, nameForSoundId)
                if (s0.first.isNotEmpty()) return ScanReport(Layout.AUDIO_SLICE_FROM_SLOT_0, s0.first, s0.second)
            }
            if (VmSound.hasMagic(magic0)) {
                val s1 = scanWithBase(source, baseOffset = 0L, firstSlotNumber = 1, nameForSoundId)
                if (s1.first.isNotEmpty()) return ScanReport(Layout.AUDIO_SLICE_FROM_SLOT_1, s1.first, s1.second)
            }
        }

        // 3. Truncated partial SPI dump starting from 0x000000 (with PACK/firmware below 0x200000, audio at 0x200000).
        if (source.size >= AUDIO_REGION_BASE + SLOT_STRIDE) {
            val std = scanWithBase(source, baseOffset = AUDIO_REGION_BASE, firstSlotNumber = 0, nameForSoundId)
            if (std.first.isNotEmpty()) {
                return ScanReport(Layout.FULL_OR_PARTIAL_SPI, std.first, std.second)
            }
        }

        return ScanReport(null, emptyList(), emptyList())
    }

    /**
     * Sequential stream variant for zipped SPI dumps where no seekable file descriptor exists:
     * skips bytes strictly forward to `0x200000 + n * 0x80000` without buffering or persisting skipped bytes.
     */
    fun extractSpiDumpStream(
        stream: InputStream,
        totalBytesHint: Long = FULL_DUMP_BYTES,
        nameForSoundId: (Int) -> String = { id -> defaultSlotName(id) },
    ): ScanReport {
        var pos = 0L
        fun skipTo(target: Long): Boolean {
            val buf = ByteArray(32 * 1024)
            while (pos < target) {
                val want = minOf(buf.size.toLong(), target - pos).toInt()
                val skipped = stream.skip(want.toLong())
                if (skipped > 0) {
                    pos += skipped
                } else {
                    val r = stream.read(buf, 0, want)
                    if (r < 0) return false
                    pos += r
                }
            }
            return true
        }
        fun readExact(dst: ByteArray): Boolean {
            var off = 0
            while (off < dst.size) {
                val r = stream.read(dst, off, dst.size - off)
                if (r < 0) return false
                off += r
                pos += r
            }
            return true
        }

        val base = if (totalBytesHint >= AUDIO_REGION_BASE + SLOT_STRIDE) AUDIO_REGION_BASE else 0L
        val clips = ArrayList<ExtractedClip>()
        val invalid = ArrayList<Int>()
        val hdr = ByteArray(VmSound.HEADER_BYTES)

        for (slot in 0..MAX_SLOT_INDEX) {
            val slotStart = base + slot * SLOT_STRIDE
            if (pos > slotStart) continue // previous clip was a multi-slot factory clip spanning across this boundary
            if (!skipTo(slotStart)) break
            if (!readExact(hdr)) break
            if (!VmSound.hasMagic(hdr)) continue

            val wavLen = VmSound.u32le(hdr, 24)
            if (wavLen < VmSound.WAV_HEADER_BYTES || VmSound.HEADER_BYTES + wavLen > VmSound.MAX_DUMP_BYTES) {
                invalid += slot
                continue
            }
            val full = ByteArray(VmSound.HEADER_BYTES + wavLen.toInt())
            hdr.copyInto(full, 0)
            val body = ByteArray(wavLen.toInt())
            if (!readExact(body)) break
            body.copyInto(full, VmSound.HEADER_BYTES)

            val info = VmSound.check(full, forUpload = false)
            if (info == null) {
                invalid += slot
            } else {
                val sid = slot.takeIf { it in 1..0x1E }
                clips += ExtractedClip(
                    dumpSlot = slot,
                    soundId = sid,
                    name = nameForSoundId(slot),
                    vmSound = full,
                    info = info,
                    sourceTag = "SPI",
                )
            }
        }
        val layout = if (clips.isEmpty()) null else if (base == AUDIO_REGION_BASE) Layout.FULL_OR_PARTIAL_SPI else Layout.AUDIO_SLICE_FROM_SLOT_0
        return ScanReport(layout, clips, invalid)
    }

    private fun scanWithBase(
        source: SeekableBytes,
        baseOffset: Long,
        firstSlotNumber: Int,
        nameForSoundId: (Int) -> String,
    ): Pair<List<ExtractedClip>, List<Int>> {
        val clips = ArrayList<ExtractedClip>()
        val invalid = ArrayList<Int>()
        val hdr = ByteArray(VmSound.HEADER_BYTES)
        var step = 0
        while (step <= MAX_SLOT_INDEX) {
            val slotOffset = baseOffset + step * SLOT_STRIDE
            if (slotOffset + VmSound.MIN_BYTES > source.size) break
            val slotNum = firstSlotNumber + step
            if (source.readAt(slotOffset, hdr) < VmSound.HEADER_BYTES || !VmSound.hasMagic(hdr)) {
                step++
                continue
            }
            val wavLen = VmSound.u32le(hdr, 24)
            val totalLen = VmSound.HEADER_BYTES + wavLen
            if (wavLen < VmSound.WAV_HEADER_BYTES ||
                totalLen > VmSound.MAX_DUMP_BYTES ||
                slotOffset + totalLen > source.size
            ) {
                invalid += slotNum
                step++
                continue
            }
            val full = ByteArray(totalLen.toInt())
            if (source.readAt(slotOffset, full) < full.size) {
                invalid += slotNum
                break
            }
            val info = VmSound.check(full, forUpload = false)
            if (info == null) {
                invalid += slotNum
            } else {
                val sid = slotNum.takeIf { it in 1..0x1E }
                clips += ExtractedClip(
                    dumpSlot = slotNum,
                    soundId = sid,
                    name = nameForSoundId(slotNum),
                    vmSound = full,
                    info = info,
                    sourceTag = "SPI",
                )
            }
            step++
        }
        return clips to invalid
    }

    fun defaultSlotName(slot: Int): String = when (slot) {
        0x1B -> "Find My · Pair"
        0x1C -> "Find My · Off"
        0x1D -> "Find My · On"
        0x1E -> "Find My · Locate"
        else -> String.format(Locale.ROOT, "Slot 0x%02X", slot)
    }
}

/**
 * Parser and S3 converter for VanMoof S6 `audio.pak` (`PACK` container inside `*-audio-signed.zip`).
 *
 * S6 stores 16-bit mono canonical PCM WAVs clocked at `41,666 Hz` (24 µs) or `22,222 Hz` (45 µs).
 * [extract] resamples each clip cleanly to standard S3 I2S rates (`44,100 Hz`, or `22,050 Hz` when
 * `22,222 Hz` or when `@44.1k` would exceed [VmSound.MAX_UPLOAD_BYTES], e.g. `2_welcome.wav`), wraps it
 * in `VM_SOUND`, and maps it to its closest S3 `soundId`.
 */
object S6AudioPak {
    private const val PACK_HEADER_BYTES = 12
    private const val DIR_ENTRY_BYTES = 64
    private const val MAX_ENTRIES = 512

    fun hasPackMagic(header: ByteArray): Boolean =
        header.size >= 4 &&
            header[0] == 'P'.code.toByte() &&
            header[1] == 'A'.code.toByte() &&
            header[2] == 'C'.code.toByte() &&
            header[3] == 'K'.code.toByte()

    fun extract(source: SeekableBytes): List<FlashDump.ExtractedClip> {
        if (source.size < PACK_HEADER_BYTES) return emptyList()
        val hdr = ByteArray(PACK_HEADER_BYTES)
        if (source.readAt(0L, hdr) < PACK_HEADER_BYTES || !hasPackMagic(hdr)) return emptyList()

        val dirOff = VmSound.u32le(hdr, 4)
        val dirLen = VmSound.u32le(hdr, 8)
        if (dirLen <= 0L || dirLen % DIR_ENTRY_BYTES != 0L) return emptyList()
        val count = (dirLen / DIR_ENTRY_BYTES).toInt()
        if (count !in 1..MAX_ENTRIES || dirOff + dirLen > source.size) return emptyList()

        val dirBytes = ByteArray(dirLen.toInt())
        if (source.readAt(dirOff, dirBytes) < dirBytes.size) return emptyList()

        val out = ArrayList<FlashDump.ExtractedClip>()
        for (i in 0 until count) {
            val base = i * DIR_ENTRY_BYTES
            var nameEnd = base
            while (nameEnd < base + 56 && dirBytes[nameEnd] != 0.toByte()) nameEnd++
            val entryName = String(dirBytes, base, nameEnd - base, Charsets.US_ASCII).trim()
            if (!entryName.endsWith(".wav", ignoreCase = true)) continue
            // Skip partial button press/release fragments when the full bell wave is present.
            if (entryName.endsWith("_push.wav") || entryName.endsWith("_release.wav")) continue

            val fileOff = VmSound.u32le(dirBytes, base + 56)
            val fileLen = VmSound.u32le(dirBytes, base + 60)
            if (fileLen < VmSound.WAV_HEADER_BYTES || fileLen > VmSound.MAX_DUMP_BYTES || fileOff + fileLen > source.size) continue

            val wavBytes = ByteArray(fileLen.toInt())
            if (source.readAt(fileOff, wavBytes) < wavBytes.size) continue
            convertS6WavToS3(entryName, wavBytes)?.let { out += it }
        }
        return out
    }

    internal fun convertS6WavToS3(fileName: String, wavBytes: ByteArray): FlashDump.ExtractedClip? {
        val (pcm, srcRate) = VmSound.decodeCanonicalPcm16Mono(wavBytes) ?: return null
        if (pcm.isEmpty()) return null

        // Target standard S3 CC2642 I2S clocks (44.1 kHz or 22.05 kHz), stepping down to 22.05 kHz if 44.1 kHz > 508 KiB.
        val preferredRate = when {
            srcRate in 20_000..25_000 -> 22_050
            srcRate in 38_000..48_000 -> 44_100
            else -> srcRate
        }
        val estSamplesAtPreferred = (pcm.size.toLong() * preferredRate / srcRate).toInt()
        val targetRate = if (VmSound.MIN_BYTES + estSamplesAtPreferred * 2 > VmSound.MAX_UPLOAD_BYTES) 22_050 else preferredRate
        val resampled = if (targetRate == srcRate) pcm else BellConverter.resample(pcm, srcRate, targetRate)
        if (VmSound.MIN_BYTES + resampled.size * 2 > VmSound.MAX_UPLOAD_BYTES) return null

        val vmBytes = BellConverter.vmSound(BellConverter.wav(resampled, targetRate))
        val info = VmSound.check(vmBytes, forUpload = true) ?: return null
        val (soundId, niceName) = mapS6Name(fileName)
        return FlashDump.ExtractedClip(
            dumpSlot = -1,
            soundId = soundId,
            name = niceName,
            vmSound = vmBytes,
            info = info,
            sourceTag = "S6",
        )
    }

    internal fun mapS6Name(fileName: String): Pair<Int?, String> {
        val stem = fileName.substringAfterLast('/').substringBeforeLast('.')
        val soundId: Int? = when (stem.lowercase(Locale.ROOT)) {
            "100_bell_ping", "102_bell_classic", "103_bell_laser", "104_bell_quack",
            "105_bell_cat", "106_bell_bramm", "107_bell_flash" -> 0x18
            "101_bell_dingdong" -> 0x16
            "23_lock" -> 0x0C
            "20_startup", "2_welcome", "1_boot" -> 0x10
            "24_shutdown", "3_sleep" -> 0x11
            "5_charging" -> 0x12
            "10_positive" -> 0x03
            "11_negative", "13_error", "21_unlock_fail" -> 0x02
            "12_setting" -> 0x01
            "22_code" -> 0x06
            "4_reset" -> 0x07
            "16_locate" -> 0x05
            "30_alarm_warning1" -> 0x0E
            "31_alarm_warning2", "32_alarm" -> 0x0F
            "40_update" -> 0x14
            "41_update_success" -> 0x15
            "42_update_fail" -> 0x19
            "50_findmy_pair" -> 0x08
            "52_findmy_fail" -> 0x09
            else -> null
        }
        val cleanWords = stem
            .replace(Regex("""^\d+_"""), "")
            .split('_')
            .filter { it.isNotBlank() }
            .joinToString(" ") { w -> w.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() } }
        return soundId to "S6 · $cleanWords"
    }
}
