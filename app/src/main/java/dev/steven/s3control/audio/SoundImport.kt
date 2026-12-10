package dev.steven.s3control.audio

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.steven.s3control.ble.SOUNDS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Unified importer for Klang-Archiv:
 *  - YABA archive backup `.zip` (`yaba-soundarchive.properties`)
 *  - VanMoof S6 audio bundle `*-audio-signed.zip` or `audio.pak` (`PACK` container)
 *  - VanMoof S3/X3 SPI flash dump (`.rom` / `.bin`, 64 MiB, 16 MiB partial, or key-free audio slice —
 *    scanned in place via seekable `FileChannel`, never copied or retained)
 *  - Multi-file `.zip` containing `.vms` or `.wav` files
 *  - Single `VM_SOUND` (`.vms` / `.bin`), canonical `.wav` (lossless wrap when S3-compatible), or any
 *    audio file (MP3/M4A/OGG/WAV via [BellConverter]).
 */
object SoundImport {

    enum class SourceKind {
        ARCHIVE_ZIP,
        SPI_DUMP,
        S6_PAK,
        VM_SOUND,
        WAV_LOSSLESS,
        AUDIO_CONVERTED,
    }

    data class Report(
        val imported: Int,
        val sourceKind: SourceKind,
        val skippedInvalid: Int = 0,
    )

    class ImportException(val code: Code, message: String? = null) : Exception(message ?: code.name) {
        enum class Code { CANNOT_OPEN, EMPTY_OR_UNRECOGNIZED, INVALID_VM_SOUND }
    }

    private val STANDARD_S3_RATES = setOf(44_100, 22_050, 16_000, 11_025, 8_000, 6_000)

    suspend fun importUri(
        context: Context,
        archive: SoundArchive,
        uri: Uri,
        mac: String? = null,
        bikeName: String? = null,
        firmware: String? = null,
    ): Report = withContext(Dispatchers.IO) {
        val rawDisplay = queryDisplayName(context, uri)
        val cleanStem = rawDisplay?.substringBeforeLast('.')?.ifBlank { null } ?: "Sound"
        val lowerName = rawDisplay?.lowercase(Locale.ROOT).orEmpty()

        // Peek the first 16 bytes to identify magic headers without buffering large files.
        val head = ByteArray(16)
        val headLen = context.contentResolver.openInputStream(uri)?.use { readUpTo(it, head) }
            ?: throw ImportException(ImportException.Code.CANNOT_OPEN)
        if (headLen <= 0) throw ImportException(ImportException.Code.EMPTY_OR_UNRECOGNIZED)

        // 1. ZIP container: YABA backup ZIP, S6 *-audio-signed.zip (contains audio.pak), zipped SPI dump, or WAV/VMS bundle.
        if (isZipMagic(head, headLen) || lowerName.endsWith(".zip")) {
            return@withContext importZipUri(context, archive, uri, mac, bikeName, firmware)
        }

        // 2. VanMoof S6 `audio.pak` (`PACK` magic).
        if (S6AudioPak.hasPackMagic(head)) {
            return@withContext importS6PakUri(context, archive, uri)
        }

        // 3. Standalone `VM_SOUND` clip (starts with "VM_SOUND" at byte 0 and size <= MAX_DUMP_BYTES).
        val declaredSize = querySize(context, uri)
        if (headLen >= 8 && VmSound.hasMagic(head) && (declaredSize == null || declaredSize <= VmSound.MAX_DUMP_BYTES)) {
            val bytes = context.contentResolver.openInputStream(uri)?.use {
                readBounded(it, VmSound.MAX_DUMP_BYTES + 1)
            } ?: throw ImportException(ImportException.Code.CANNOT_OPEN)
            if (bytes.size <= VmSound.MAX_DUMP_BYTES) {
                val info = VmSound.inspect(bytes, forUpload = false).getOrElse {
                    throw ImportException(ImportException.Code.INVALID_VM_SOUND, it.message)
                }
                archive.store(
                    bytes = bytes,
                    name = cleanStem,
                    kind = ArchiveKind.IMPORTED,
                    mac = mac,
                    bikeName = bikeName,
                    firmware = firmware,
                )
                return@withContext Report(imported = 1, sourceKind = SourceKind.VM_SOUND)
            }
        }

        // 4. SPI flash dump (full 64 MiB, 16 MiB partial, or >= 512 KiB key-free audio slice):
        //    seek in place via ParcelFileDescriptor so the dump is never copied and < 0x200000 is never touched.
        if ((declaredSize != null && declaredSize >= FlashDump.SLOT_STRIDE && !isRiffWave(head, headLen)) ||
            lowerName.endsWith(".rom") || lowerName.endsWith(".bin") || lowerName.endsWith(".dump")
        ) {
            val dumpReport = scanDumpUriInPlace(context, uri, declaredSize)
            if (dumpReport != null && dumpReport.clips.isNotEmpty()) {
                for (clip in dumpReport.clips) {
                    archive.store(
                        bytes = clip.vmSound,
                        name = clip.name,
                        kind = ArchiveKind.DUMP,
                        soundId = clip.soundId,
                        dumpSlot = clip.dumpSlot,
                        mac = mac,
                        bikeName = bikeName,
                        firmware = firmware,
                        sourceTag = clip.sourceTag,
                    )
                }
                return@withContext Report(
                    imported = dumpReport.clips.size,
                    sourceKind = SourceKind.SPI_DUMP,
                    skippedInvalid = dumpReport.skippedInvalidSlots.size,
                )
            }
        }

        // 5. Canonical WAV: wrap losslessly when already S3-ready (standard rate, <= 508 KiB), preserving bit-exact PCM!
        if (isRiffWave(head, headLen)) {
            val wavBytes = context.contentResolver.openInputStream(uri)?.use {
                readBounded(it, VmSound.MAX_UPLOAD_BYTES)
            }
            if (wavBytes != null && wavBytes.size <= VmSound.MAX_UPLOAD_BYTES - VmSound.HEADER_BYTES) {
                val wavInfo = VmSound.inspectCanonicalWav(wavBytes, forUpload = true).getOrNull()
                if (wavInfo != null && wavInfo.sampleRate in STANDARD_S3_RATES) {
                    val wrapped = VmSound.wrapCanonicalWav(wavBytes, forUpload = true)
                    if (wrapped != null) {
                        archive.store(
                            bytes = wrapped,
                            name = cleanStem,
                            kind = ArchiveKind.IMPORTED,
                            mac = mac,
                            bikeName = bikeName,
                            firmware = firmware,
                        )
                        return@withContext Report(imported = 1, sourceKind = SourceKind.WAV_LOSSLESS)
                    }
                }
            }
        }

        // 6. General audio file (MP3, M4A, OGG, non-canonical or high-rate WAV): convert via BellConverter.
        val converted = BellConverter.convert(context, uri)
        archive.store(
            bytes = converted.file,
            name = cleanStem,
            kind = ArchiveKind.IMPORTED,
            mac = mac,
            bikeName = bikeName,
            firmware = firmware,
        )
        Report(imported = 1, sourceKind = SourceKind.AUDIO_CONVERTED)
    }

    private fun scanDumpUriInPlace(context: Context, uri: Uri, declaredSize: Long?): FlashDump.ScanReport? {
        val resolver = context.contentResolver
        val pfd = runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull()
        if (pfd != null) {
            return pfd.use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use { channel ->
                    if (channel.size() < FlashDump.SLOT_STRIDE) null
                    else FlashDump.extractSpiDump(SeekableBytes.ofChannel(channel), ::resolveSoundName)
                }
            }
        }
        return resolver.openInputStream(uri)?.use { stream ->
            FlashDump.extractSpiDumpStream(stream, declaredSize ?: FlashDump.FULL_DUMP_BYTES, ::resolveSoundName)
        }
    }

    private fun importS6PakUri(context: Context, archive: SoundArchive, uri: Uri): Report {
        val resolver = context.contentResolver
        val clips = runCatching {
            resolver.openFileDescriptor(uri, "r")?.use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use { ch ->
                    S6AudioPak.extract(SeekableBytes.ofChannel(ch))
                }
            }
        }.getOrNull() ?: run {
            // Stream fallback into a deleted temp file in cacheDir (S6 audio.pak contains zero bike keys).
            val tmp = File.createTempFile("s6pak_", ".tmp", context.cacheDir)
            try {
                resolver.openInputStream(uri)?.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
                    ?: throw ImportException(ImportException.Code.CANNOT_OPEN)
                SeekableBytes.ofFile(tmp).use { S6AudioPak.extract(it) }
            } finally {
                tmp.delete()
            }
        }
        if (clips.isEmpty()) throw ImportException(ImportException.Code.EMPTY_OR_UNRECOGNIZED)
        for (clip in clips) {
            archive.store(
                bytes = clip.vmSound,
                name = clip.name,
                kind = ArchiveKind.IMPORTED,
                soundId = clip.soundId,
                sourceTag = clip.sourceTag,
            )
        }
        return Report(imported = clips.size, sourceKind = SourceKind.S6_PAK)
    }

    private fun importZipUri(
        context: Context,
        archive: SoundArchive,
        uri: Uri,
        mac: String?,
        bikeName: String?,
        firmware: String?,
    ): Report {
        val resolver = context.contentResolver
        // First pass: check if it is a YABA SoundArchive backup ZIP.
        // Entry names that are not UTF-8 (an older Windows ZIP) are read again with the ZIP format's own code page.
        val restored = readZipWithNameFallback { names ->
            resolver.openInputStream(uri)?.use { archive.importArchiveZip(it, names) }
                ?: throw ImportException(ImportException.Code.CANNOT_OPEN)
        }
        if (restored >= 0) {
            if (restored == 0) throw ImportException(ImportException.Code.EMPTY_OR_UNRECOGNIZED)
            return Report(imported = restored, sourceKind = SourceKind.ARCHIVE_ZIP)
        }

        // Second pass: inspect ZIP entries for S6 `audio.pak`, zipped SPI dumps, or individual `.vms`/`.wav` clips.
        // A pass that stops at a name that is not UTF-8 starts again from the first entry; what it stored before is
        // stored again under the same id (the archive is content-addressed), and its counts are dropped.
        return readZipWithNameFallback { names ->
            var count = 0
            var kind = SourceKind.ARCHIVE_ZIP
            var skipped = 0

            resolver.openInputStream(uri)?.use { raw ->
                ZipInputStream(raw.buffered(), names).use { zip ->
                    var ze = zip.nextEntryOrBadName()
                    while (ze != null) {
                        val entryName = ze.name
                        val baseName = entryName.substringAfterLast('/')
                        val lower = baseName.lowercase(Locale.ROOT)
                        if (!ze.isDirectory && !baseName.startsWith(".")) {
                            when {
                                lower == "audio.pak" || lower.endsWith("-audio.pak") -> {
                                    // S6 audio.pak contains only S6 WAV clips (no bike secrets); stage briefly in cacheDir to parse PACK directory.
                                    val tmp = File.createTempFile("s6pak_", ".tmp", context.cacheDir)
                                    try {
                                        tmp.outputStream().use { out -> copyBounded(zip, out, 32L * 1024 * 1024) }
                                        val s6Clips = SeekableBytes.ofFile(tmp).use { S6AudioPak.extract(it) }
                                        for (c in s6Clips) {
                                            archive.store(
                                                bytes = c.vmSound,
                                                name = c.name,
                                                kind = ArchiveKind.IMPORTED,
                                                soundId = c.soundId,
                                                sourceTag = c.sourceTag,
                                            )
                                            count++
                                        }
                                        if (s6Clips.isNotEmpty()) kind = SourceKind.S6_PAK
                                    } finally {
                                        tmp.delete()
                                    }
                                }
                                lower.endsWith(".rom") || (ze.size >= FlashDump.AUDIO_REGION_BASE + FlashDump.SLOT_STRIDE && (lower.endsWith(".bin") || lower.endsWith(".dump"))) -> {
                                    // Stream directly without writing the SPI dump to disk!
                                    val hint = if (ze.size > 0) ze.size else FlashDump.FULL_DUMP_BYTES
                                    val rep = FlashDump.extractSpiDumpStream(zip, hint, ::resolveSoundName)
                                    for (c in rep.clips) {
                                        archive.store(
                                            bytes = c.vmSound,
                                            name = c.name,
                                            kind = ArchiveKind.DUMP,
                                            soundId = c.soundId,
                                            dumpSlot = c.dumpSlot,
                                            mac = mac,
                                            bikeName = bikeName,
                                            firmware = firmware,
                                            sourceTag = c.sourceTag,
                                        )
                                        count++
                                    }
                                    skipped += rep.skippedInvalidSlots.size
                                    if (rep.clips.isNotEmpty()) kind = SourceKind.SPI_DUMP
                                }
                                lower.endsWith(".vms") -> {
                                    val bytes = readBounded(zip, VmSound.MAX_DUMP_BYTES)
                                    if (bytes.size <= VmSound.MAX_DUMP_BYTES && VmSound.check(bytes, forUpload = false) != null) {
                                        archive.store(
                                            bytes = bytes,
                                            name = baseName.substringBeforeLast('.'),
                                            kind = ArchiveKind.IMPORTED,
                                            mac = mac,
                                            bikeName = bikeName,
                                            firmware = firmware,
                                        )
                                        count++
                                        kind = SourceKind.VM_SOUND
                                    } else skipped++
                                }
                                lower.endsWith(".wav") -> {
                                    val bytes = readBounded(zip, VmSound.MAX_UPLOAD_BYTES)
                                    val wrapped = tryWrapOrResampleWav(bytes)
                                    if (wrapped != null) {
                                        archive.store(
                                            bytes = wrapped,
                                            name = baseName.substringBeforeLast('.'),
                                            kind = ArchiveKind.IMPORTED,
                                            mac = mac,
                                            bikeName = bikeName,
                                            firmware = firmware,
                                        )
                                        count++
                                        kind = SourceKind.WAV_LOSSLESS
                                    } else skipped++
                                }
                            }
                        }
                        zip.closeEntry()
                        ze = zip.nextEntryOrBadName()
                    }
                }
            } ?: throw ImportException(ImportException.Code.CANNOT_OPEN)

            if (count == 0) throw ImportException(ImportException.Code.EMPTY_OR_UNRECOGNIZED)
            Report(imported = count, sourceKind = kind, skippedInvalid = skipped)
        }
    }

    internal fun tryWrapOrResampleWav(wavBytes: ByteArray): ByteArray? {
        val info = VmSound.inspectCanonicalWav(wavBytes, forUpload = false).getOrNull() ?: return null
        if (info.sampleRate in STANDARD_S3_RATES && wavBytes.size + VmSound.HEADER_BYTES <= VmSound.MAX_UPLOAD_BYTES) {
            return VmSound.wrapCanonicalWav(wavBytes, forUpload = true)
        }
        val (pcm, srcRate) = VmSound.decodeCanonicalPcm16Mono(wavBytes) ?: return null
        if (pcm.isEmpty()) return null
        val seconds = pcm.size / srcRate.toFloat()
        val targetRate = BellConverter.bestSampleRate(seconds, if (srcRate in STANDARD_S3_RATES) srcRate else 44_100)
        val outPcm = if (targetRate == srcRate) pcm else BellConverter.resample(pcm, srcRate, targetRate)
        val candidate = BellConverter.vmSound(BellConverter.wav(outPcm, targetRate))
        return candidate.takeIf { it.size <= VmSound.MAX_UPLOAD_BYTES }
    }

    fun resolveSoundName(soundId: Int): String =
        SOUNDS.firstOrNull { it.id == soundId }?.let { runCatching { it.label }.getOrNull() }
            ?: FlashDump.defaultSlotName(soundId)

    fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/')

    private fun querySize(context: Context, uri: Uri): Long? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }
    }.getOrNull()?.takeIf { it > 0L }

    private fun isZipMagic(b: ByteArray, len: Int): Boolean =
        len >= 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() && b[2] == 0x03.toByte() && b[3] == 0x04.toByte()

    private fun isRiffWave(b: ByteArray, len: Int): Boolean =
        len >= 12 &&
            b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'A'.code.toByte() && b[10] == 'V'.code.toByte() && b[11] == 'E'.code.toByte()

    private fun readUpTo(s: InputStream, dst: ByteArray): Int {
        var total = 0
        while (total < dst.size) {
            val r = s.read(dst, total, dst.size - total)
            if (r < 0) break
            total += r
        }
        return total
    }

    private fun readBounded(s: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (out.size() <= maxBytes) {
            val r = s.read(buf)
            if (r < 0) break
            val take = minOf(r, (maxBytes + 1) - out.size())
            out.write(buf, 0, take)
            if (out.size() > maxBytes) break
        }
        return out.toByteArray()
    }

    private fun copyBounded(s: InputStream, out: java.io.OutputStream, maxBytes: Long) {
        val buf = ByteArray(32 * 1024)
        var written = 0L
        while (written < maxBytes) {
            val r = s.read(buf)
            if (r < 0) break
            out.write(buf, 0, r)
            written += r
        }
    }
}
