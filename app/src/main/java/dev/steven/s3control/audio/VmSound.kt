package dev.steven.s3control.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.CRC32
import kotlin.math.abs
import kotlin.math.max

/**
 * Pure parser, validator and lossless wrapper for the VanMoof S3/X3 `VM_SOUND` audio container.
 *
 * Mirrors every check in `bleware/src/audiotask.c` (`audio_wav_open`, lines 120-186) plus the
 * container's own u32 LE WAV byte-count at `+24` and the OAD upload ceiling:
 *  - bytes `0..7`: `"VM_SOUND"` ASCII magic
 *  - bytes `8..23`: `FF FF FF FF 01 58 58 58 58 00 58 58 58 58 58 58`
 *  - bytes `24..27`: u32 LE WAV payload size (`totalBytes - 28` for standalone files)
 *  - bytes `28..71`: canonical 44-byte RIFF/WAVE PCM header (`fmt ` size 16, format 1, 1..2 ch,
 *    rate != 0, bits in `{8, 16, 24, 32}`, consistent byteRate & blockAlign, `data` tag at `+64`).
 *
 * OAD uploads are capped at [MAX_UPLOAD_BYTES] (`0x80000 - 0x1000` = 508 KiB) because `oad.c`'s
 * sector-erase condition `(cursor + to_write) >> 12 != cursor >> 12` erases one extra 4 KiB sector
 * when a file ends on a 4 KiB boundary — at `0x80000` (512 KiB) that erases the header of `slot + 1`.
 * Factory multi-slot clips extracted from an SPI flash dump may exceed 512 KiB and pass with
 * `forUpload = false` for phone playback and WAV export.
 */
object VmSound {
    const val HEADER_BYTES = 28
    const val WAV_HEADER_BYTES = 44
    const val MIN_BYTES = HEADER_BYTES + WAV_HEADER_BYTES
    const val SLOT_STRIDE = 0x80000
    const val MAX_UPLOAD_BYTES = SLOT_STRIDE - 0x1000 // 520,192 B (508 KiB)
    const val MAX_DUMP_BYTES = 4 * SLOT_STRIDE        // 2 MiB upper guard for multi-slot factory clips

    private val CONTAINER_PREFIX = byteArrayOf(
        'V'.code.toByte(), 'M'.code.toByte(), '_'.code.toByte(), 'S'.code.toByte(),
        'O'.code.toByte(), 'U'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(),
        0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        0x01,
        0x58, 0x58, 0x58, 0x58,
        0x00,
        0x58, 0x58, 0x58, 0x58, 0x58, 0x58,
    )

    enum class Error(val firmwareErr: Int? = null) {
        TOO_SHORT,
        BAD_MAGIC,
        LENGTH_MISMATCH,
        TOO_LARGE_FOR_UPLOAD,
        BAD_RIFF(-1),
        BAD_WAVE(-2),
        BAD_FMT(-3),
        BAD_FMT_SIZE(-4),
        NOT_PCM(-5),
        BAD_CHANNELS(-6),
        ZERO_SAMPLE_RATE(-7),
        BAD_BITS_PER_SAMPLE(-8),
        BAD_BYTE_RATE(-9),
        BAD_BLOCK_ALIGN(-10),
        BAD_DATA_TAG(-11),
        DATA_TRUNCATED,
    }

    class InvalidException(val reason: Error) : IllegalArgumentException("Invalid VM_SOUND: $reason")

    data class Info(
        val wavBytes: Int,
        val channels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val byteRate: Int,
        val blockAlign: Int,
        val dataBytes: Int,
        val totalBytes: Int,
    ) {
        val frames: Int get() = if (blockAlign > 0) dataBytes / blockAlign else 0
        val seconds: Float get() = if (byteRate > 0) dataBytes.toFloat() / byteRate else 0f
        val uploadable: Boolean get() = totalBytes in MIN_BYTES..MAX_UPLOAD_BYTES
    }

    fun hasMagic(bytes: ByteArray, offset: Int = 0): Boolean {
        if (offset < 0 || bytes.size - offset < 8) return false
        for (i in 0 until 8) {
            if (bytes[offset + i] != CONTAINER_PREFIX[i]) return false
        }
        return true
    }

    /** Validates a `VM_SOUND` byte buffer. When [forUpload] is true, enforces [MAX_UPLOAD_BYTES]. */
    fun inspect(bytes: ByteArray, forUpload: Boolean = true): Result<Info> {
        if (bytes.size < MIN_BYTES) return fail(Error.TOO_SHORT)
        if (!hasMagic(bytes)) return fail(Error.BAD_MAGIC)
        val maxAllowed = if (forUpload) MAX_UPLOAD_BYTES else MAX_DUMP_BYTES
        if (bytes.size > maxAllowed) return fail(Error.TOO_LARGE_FOR_UPLOAD)

        val declaredWav = u32le(bytes, 24)
        val actualRemaining = (bytes.size - HEADER_BYTES).toLong()
        if (declaredWav < WAV_HEADER_BYTES || declaredWav != actualRemaining) {
            return fail(Error.LENGTH_MISMATCH)
        }
        return inspectWavAt(bytes, wavOffset = HEADER_BYTES, wavLength = declaredWav.toInt(), totalBytes = bytes.size)
    }

    fun check(bytes: ByteArray, forUpload: Boolean = true): Info? = inspect(bytes, forUpload).getOrNull()

    /** Validates a standalone canonical 44-byte header PCM WAV buffer. */
    fun inspectCanonicalWav(wav: ByteArray, forUpload: Boolean = false): Result<Info> {
        if (wav.size < WAV_HEADER_BYTES) return fail(Error.TOO_SHORT)
        if (forUpload && HEADER_BYTES + wav.size > MAX_UPLOAD_BYTES) return fail(Error.TOO_LARGE_FOR_UPLOAD)
        return inspectWavAt(wav, wavOffset = 0, wavLength = wav.size, totalBytes = HEADER_BYTES + wav.size)
    }

    /**
     * Losslessly wraps a canonical 44-byte PCM WAV in the 28-byte `VM_SOUND` header without touching
     * any sample. Returns null if [wav] is non-canonical (e.g. extra `LIST`/`JUNK` chunks or float/compressed
     * encoding), so the caller can pass it through [BellConverter] instead.
     */
    fun wrapCanonicalWav(wav: ByteArray, forUpload: Boolean = true): ByteArray? {
        if (inspectCanonicalWav(wav, forUpload = forUpload).isFailure) return null
        val out = ByteArray(HEADER_BYTES + wav.size)
        CONTAINER_PREFIX.copyInto(out, 0)
        putU32le(out, 24, wav.size)
        wav.copyInto(out, HEADER_BYTES)
        return out
    }

    /** Strips the 28-byte `VM_SOUND` prefix and returns a standalone playable `.wav` file, or null if invalid. */
    fun unwrapWav(vmSound: ByteArray): ByteArray? {
        val info = check(vmSound, forUpload = false) ?: return null
        return vmSound.copyOfRange(HEADER_BYTES, HEADER_BYTES + info.wavBytes)
    }

    /** Lowercase 8-char hex CRC-32 used as content-addressed archive ID across YABA. */
    fun crcId(bytes: ByteArray): String =
        String.format(Locale.ROOT, "%08x", CRC32().apply { update(bytes) }.value)

    /**
     * Computes 7-row dot-matrix waveform column masks (`0b0001000`..`0b1111111`) for either a `VM_SOUND`
     * or a canonical `.wav` buffer, supporting 8-, 16-, 24- and 32-bit mono or stereo PCM without
     * pulling in Compose types.
     */
    fun waveformColumns(bytes: ByteArray, columns: Int): IntArray {
        require(columns > 0)
        val flat = IntArray(columns) { 0b0001000 }
        val (info, pcmOffset) = when {
            hasMagic(bytes) -> {
                val i = check(bytes, forUpload = false) ?: return flat
                i to (HEADER_BYTES + WAV_HEADER_BYTES)
            }
            bytes.size >= WAV_HEADER_BYTES -> {
                val i = inspectCanonicalWav(bytes, forUpload = false).getOrNull() ?: return flat
                i to WAV_HEADER_BYTES
            }
            else -> return flat
        }
        val frameBytes = info.blockAlign
        val totalFrames = info.frames
        if (frameBytes <= 0 || totalFrames < columns) return flat
        val bps = info.bitsPerSample / 8
        val ch = info.channels

        val peaks = IntArray(columns)
        for (col in 0 until columns) {
            val fStart = (col.toLong() * totalFrames / columns).toInt()
            val fEnd = ((col + 1).toLong() * totalFrames / columns).toInt()
            var peak = 0
            var f = fStart
            while (f < fEnd) {
                val base = pcmOffset + f * frameBytes
                if (base + frameBytes > bytes.size) break
                for (c in 0 until ch) {
                    val sOff = base + c * bps
                    val amp = sampleAbs16(bytes, sOff, bps)
                    if (amp > peak) peak = amp
                }
                f++
            }
            peaks[col] = peak
        }
        val top = max(1, peaks.max()).toFloat()
        return IntArray(columns) { col ->
            val r = peaks[col] / top
            when {
                r < 0.08f -> 0b0001000
                r < 0.35f -> 0b0011100
                r < 0.70f -> 0b0111110
                else -> 0b1111111
            }
        }
    }

    /** Decodes a canonical PCM WAV (8/16/24/32-bit, 1 or 2 ch) to mono 16-bit samples + sample rate. */
    fun decodeCanonicalPcm16Mono(wavOrVmSound: ByteArray): Pair<ShortArray, Int>? {
        val (info, pcmOffset) = if (hasMagic(wavOrVmSound)) {
            val i = check(wavOrVmSound, forUpload = false) ?: return null
            i to (HEADER_BYTES + WAV_HEADER_BYTES)
        } else {
            val i = inspectCanonicalWav(wavOrVmSound, forUpload = false).getOrNull() ?: return null
            i to WAV_HEADER_BYTES
        }
        val frames = info.frames
        val bps = info.bitsPerSample / 8
        val ch = info.channels
        val out = ShortArray(frames)
        for (f in 0 until frames) {
            val base = pcmOffset + f * info.blockAlign
            if (base + info.blockAlign > wavOrVmSound.size) break
            var acc = 0
            for (c in 0 until ch) {
                acc += sampleSigned16(wavOrVmSound, base + c * bps, bps)
            }
            out[f] = (acc / ch).coerceIn(-32768, 32767).toShort()
        }
        return out to info.sampleRate
    }

    private fun sampleSigned16(b: ByteArray, off: Int, bytesPerSample: Int): Int = when (bytesPerSample) {
        1 -> ((b[off].toInt() and 0xFF) - 128) shl 8
        2 -> (b[off].toInt() and 0xFF) or (b[off + 1].toInt() shl 8)
        3 -> (b[off + 1].toInt() and 0xFF) or (b[off + 2].toInt() shl 8) // top 16 bits of 24-bit signed LE
        4 -> (b[off + 2].toInt() and 0xFF) or (b[off + 3].toInt() shl 8) // top 16 bits of 32-bit signed LE
        else -> 0
    }

    private fun sampleAbs16(b: ByteArray, off: Int, bytesPerSample: Int): Int =
        abs(sampleSigned16(b, off, bytesPerSample)).coerceAtMost(32768)

    private fun inspectWavAt(buf: ByteArray, wavOffset: Int, wavLength: Int, totalBytes: Int): Result<Info> {
        if (wavOffset < 0 || wavLength < WAV_HEADER_BYTES || wavOffset + wavLength > buf.size) {
            return fail(Error.TOO_SHORT)
        }
        if (!tagEquals(buf, wavOffset + 0, "RIFF")) return fail(Error.BAD_RIFF)
        if (!tagEquals(buf, wavOffset + 8, "WAVE")) return fail(Error.BAD_WAVE)
        if (!tagEquals(buf, wavOffset + 12, "fmt ")) return fail(Error.BAD_FMT)
        val fmtSize = u32le(buf, wavOffset + 16)
        if (fmtSize != 16L) return fail(Error.BAD_FMT_SIZE)
        val format = u16le(buf, wavOffset + 20)
        if (format != 1) return fail(Error.NOT_PCM)
        val channels = u16le(buf, wavOffset + 22)
        if (channels != 1 && channels != 2) return fail(Error.BAD_CHANNELS)
        val sampleRate = u32le(buf, wavOffset + 24)
        if (sampleRate == 0L || sampleRate > Int.MAX_VALUE) return fail(Error.ZERO_SAMPLE_RATE)
        val byteRate = u32le(buf, wavOffset + 28)
        val blockAlign = u16le(buf, wavOffset + 32)
        val bits = u16le(buf, wavOffset + 34)
        if (bits == 0 || bits > 32 || (bits and 7) != 0) return fail(Error.BAD_BITS_PER_SAMPLE)
        val expectedByteRate = (sampleRate * channels * bits) ushr 3
        if (byteRate != expectedByteRate) return fail(Error.BAD_BYTE_RATE)
        val expectedBlockAlign = (channels * bits) shr 3
        if (blockAlign != expectedBlockAlign) return fail(Error.BAD_BLOCK_ALIGN)
        if (!tagEquals(buf, wavOffset + 36, "data")) return fail(Error.BAD_DATA_TAG)
        val dataBytes = u32le(buf, wavOffset + 40)
        val maxData = (wavLength - WAV_HEADER_BYTES).toLong()
        if (dataBytes > maxData) return fail(Error.DATA_TRUNCATED)

        return Result.success(
            Info(
                wavBytes = wavLength,
                channels = channels,
                sampleRate = sampleRate.toInt(),
                bitsPerSample = bits,
                byteRate = byteRate.toInt(),
                blockAlign = blockAlign,
                dataBytes = dataBytes.toInt(),
                totalBytes = totalBytes,
            ),
        )
    }

    private fun tagEquals(b: ByteArray, off: Int, ascii4: String): Boolean =
        off + 4 <= b.size &&
            b[off] == ascii4[0].code.toByte() &&
            b[off + 1] == ascii4[1].code.toByte() &&
            b[off + 2] == ascii4[2].code.toByte() &&
            b[off + 3] == ascii4[3].code.toByte()

    internal fun u16le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    internal fun u32le(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24)

    internal fun putU32le(b: ByteArray, off: Int, value: Int) {
        ByteBuffer.wrap(b, off, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(value)
    }

    private fun fail(error: Error): Result<Info> = Result.failure(InvalidException(error))
}
