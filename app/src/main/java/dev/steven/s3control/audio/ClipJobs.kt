package dev.steven.s3control.audio

import android.content.Context
import android.net.Uri
import dev.steven.s3control.R
import dev.steven.s3control.ui.components.MatrixFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

class ClipLoadException(message: String) : Exception(message)

/** A clip in the bike's format (`VM_SOUND`, canonical WAV), ready to go into a slot. */
class Clip(
    val bytes: ByteArray,
    val name: String,
    val seconds: Float,
    val sampleRate: Int,
    val trimmed: Boolean,
    val bundledId: String? = null,
    val sourceTag: String? = null,
) {
    val wave36: IntArray by lazy { VmSound.waveformColumns(bytes, 36) }
    val wave: MatrixFrame by lazy { MatrixFrame(wave36) }
}

/** Loads a sound from any source as a send-ready [Clip]. Sending is the queue's job ([SoundQueue]). */
object ClipJobs {
    suspend fun loadPicked(context: Context, uri: Uri, name: String): Clip {
        val raw = withContext(Dispatchers.IO) { readVmSoundPrefix(context, uri) }
        if (raw != null) return vmClip(context, raw, name)

        // Canonical WAV at a standard S3 rate within 508 KiB goes into VM_SOUND losslessly.
        val lossless = withContext(Dispatchers.IO) { readLosslessCanonicalWav(context, uri) }
        if (lossless != null) return vmClip(context, lossless, name)

        val result = BellConverter.convert(context, uri)
        return Clip(result.file, name, result.seconds, result.sampleRate, result.trimmed)
    }

    suspend fun loadBundled(context: Context, bell: BundledBell, name: String): Clip {
        val result = BellConverter.convert(context, bell.uri(context), bell.keepLevel)
        return Clip(result.file, name, result.seconds, result.sampleRate, result.trimmed, bundledId = bell.name)
    }

    /**
     * Loads any [ArchiveItem] as a send-ready [Clip]:
     *  - An upload-ready `.vms` (`<= 508 KiB`) is sent byte-for-byte unchanged!
     *  - A `.wav` recording (or oversized multi-slot dump clip) is converted cleanly through [BellConverter]
     *    (silence trim, normalise, amplifier wake lead-in, 508 KiB rate fit).
     */
    suspend fun loadFromArchive(context: Context, item: ArchiveItem): Clip {
        if (item.isVmSound && item.fitsUploadSlot) {
            val bytes = withContext(Dispatchers.IO) { item.file.readBytes() }
            return vmClip(context, bytes, item.name, bundledId = item.bundledId, sourceTag = item.sourceTag)
        }
        val uri = if (item.isVmSound) {
            // Unwrap oversized multi-slot factory dump clip to a temp WAV so MediaExtractor can convert & fit it.
            val tmp = withContext(Dispatchers.IO) {
                val wav = VmSound.unwrapWav(item.file.readBytes())
                    ?: throw ClipLoadException(context.getString(R.string.soundlab_clip_not_wav))
                val f = java.io.File(context.cacheDir, "conv_${item.id}.wav")
                f.writeBytes(wav)
                f
            }
            try {
                val res = BellConverter.convert(context, Uri.fromFile(tmp))
                return Clip(res.file, item.name, res.seconds, res.sampleRate, res.trimmed, bundledId = item.bundledId, sourceTag = item.sourceTag)
            } finally {
                runCatching { tmp.delete() }
            }
        } else {
            Uri.fromFile(item.file)
        }
        val result = BellConverter.convert(context, uri)
        return Clip(result.file, item.name, result.seconds, result.sampleRate, result.trimmed, bundledId = item.bundledId, sourceTag = item.sourceTag)
    }

    fun vmClip(
        context: Context,
        bytes: ByteArray,
        name: String,
        bundledId: String? = null,
        sourceTag: String? = null,
    ): Clip {
        if (bytes.size > ClipSlot.MAX_CLIP_BYTES) {
            throw ClipLoadException(context.getString(R.string.soundlab_clip_too_big, ClipSlot.MAX_CLIP_BYTES / 1000))
        }
        val info = VmSound.check(bytes, forUpload = true)
            ?: throw ClipLoadException(context.getString(R.string.soundlab_clip_not_wav))
        return Clip(bytes, name, info.seconds, info.sampleRate, trimmed = false, bundledId = bundledId, sourceTag = sourceTag)
    }

    private fun readVmSoundPrefix(context: Context, uri: Uri): ByteArray? {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw ClipLoadException(context.getString(R.string.soundlab_clip_read_failed))
        return input.use { s ->
            val magic = ByteArray(8)
            var n = 0
            while (n < magic.size) {
                val r = s.read(magic, n, magic.size - n)
                if (r < 0) break
                n += r
            }
            if (n < magic.size || !VmSound.hasMagic(magic)) return@use null
            val out = ByteArrayOutputStream()
            out.write(magic)
            val buf = ByteArray(16 * 1024)
            while (out.size() <= ClipSlot.MAX_CLIP_BYTES + 1) {
                val r = s.read(buf)
                if (r < 0) break
                out.write(buf, 0, r)
            }
            out.toByteArray()
        }
    }

    private fun readLosslessCanonicalWav(context: Context, uri: Uri): ByteArray? {
        val input = context.contentResolver.openInputStream(uri) ?: return null
        val bytes = input.use { s ->
            val head = ByteArray(12)
            var n = 0
            while (n < head.size) {
                val r = s.read(head, n, head.size - n)
                if (r < 0) break
                n += r
            }
            if (n < 12 ||
                String(head, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(head, 8, 4, Charsets.US_ASCII) != "WAVE"
            ) return@use null
            val out = ByteArrayOutputStream()
            out.write(head)
            val buf = ByteArray(16 * 1024)
            val cap = ClipSlot.MAX_CLIP_BYTES - VmSound.HEADER_BYTES
            while (out.size() <= cap + 1) {
                val r = s.read(buf)
                if (r < 0) break
                out.write(buf, 0, r)
            }
            out.toByteArray().takeIf { it.size <= cap }
        } ?: return null
        val info = VmSound.inspectCanonicalWav(bytes, forUpload = true).getOrNull() ?: return null
        if (info.sampleRate !in setOf(44_100, 22_050, 16_000, 11_025, 8_000, 6_000)) return null
        return VmSound.wrapCanonicalWav(bytes, forUpload = true)
    }
}
