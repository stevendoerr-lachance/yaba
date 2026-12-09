package dev.steven.s3control.audio

import android.content.Context
import android.net.Uri
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.ble.LabProtocol
import dev.steven.s3control.ble.SoundSendBlock
import dev.steven.s3control.ui.components.MatrixFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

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

enum class ClipFailReason { READ, STORE, UPLOAD, BLOCKED }

/** Process-wide state of the single clip / sound-set job so transfers outlive tab or fold changes. */
sealed interface ClipJob {
    val slot: ClipSlot?

    data object Idle : ClipJob {
        override val slot: ClipSlot? get() = null
    }

    class Choosing(override val slot: ClipSlot) : ClipJob
    class Converting(override val slot: ClipSlot, val name: String) : ClipJob
    class Ready(override val slot: ClipSlot, val clip: Clip) : ClipJob

    /** [touched]: the bike took at least the first data block, so the slot's old contents are erased. */
    class Sending(override val slot: ClipSlot, val clip: Clip, val progress: Float, val touched: Boolean) : ClipJob
    class Sent(override val slot: ClipSlot, val clip: Clip) : ClipJob

    class Failed(
        override val slot: ClipSlot,
        val clip: Clip?,
        val reason: ClipFailReason,
        val progress: Float?,
        val detail: String?,
    ) : ClipJob
}

/** State of a queued multi-slot sound-set upload (bell + lock + unlock + startup + shutdown). */
sealed interface SoundSetJob {
    data object Idle : SoundSetJob
    data class Running(
        val setTitle: String,
        val stepIndex: Int,
        val totalSteps: Int,
        val stepLabel: String,
        val stepProgress: Float,
    ) : SoundSetJob
    data class Done(val setTitle: String, val count: Int) : SoundSetJob
    data class Failed(val setTitle: String, val completed: Int, val total: Int, val detail: String?) : SoundSetJob
}

object ClipJobs {
    val job = MutableStateFlow<ClipJob>(ClipJob.Idle)
    val setJob = MutableStateFlow<SoundSetJob>(SoundSetJob.Idle)

    val isSending: Boolean
        get() = job.value is ClipJob.Sending || setJob.value is SoundSetJob.Running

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

    /**
     * Stores [ready]'s clip in [SoundArchive] upfront (without setting `pending`), checks [LabProtocol.soundSendBlock],
     * streams to the bike, marks `pending` ONLY once the first `5512` block goes out, and updates the per-MAC slot record.
     */
    fun startUpload(vm: AppViewModel, ready: ClipJob.Ready, scope: CoroutineScope) {
        val slot = ready.slot
        val clip = ready.clip
        val state = vm.bikeState.value
        val guardOn = vm.guardState.value.active
        val bellUploading = state.upload != null && !isSending
        val block = LabProtocol.soundSendBlock(
            state = state,
            guardActive = guardOn,
            otherTransfer = bellUploading || setJob.value is SoundSetJob.Running,
            recording = vm.soundRunState.value.running,
        )
        if (block != null) {
            job.value = ClipJob.Failed(slot, clip, ClipFailReason.BLOCKED, null, blockMessage(vm, block))
            return
        }

        val archive = vm.soundArchive
        val mac = state.bike?.normalizedMac
        val bikeName = state.bike?.name
        val fw = state.firmware
        val slotKey = SoundArchive.slotKeyOf(slot)

        job.value = ClipJob.Sending(slot, clip, 0f, touched = false)
        scope.launch {
            val stored = try {
                withContext(Dispatchers.IO) {
                    archive.store(
                        bytes = clip.bytes,
                        name = clip.name,
                        kind = ArchiveKind.SENT,
                        soundId = slot.soundId,
                        bundledId = clip.bundledId,
                        mac = mac,
                        bikeName = bikeName,
                        firmware = fw,
                        sourceTag = clip.sourceTag,
                    )
                }
            } catch (e: CancellationException) {
                job.value = ready
                throw e
            } catch (_: Exception) {
                null
            }
            if (stored == null) {
                job.value = ClipJob.Failed(slot, clip, ClipFailReason.STORE, null, null)
                return@launch
            }

            var markedTouched = false
            vm.lab.uploadClip(
                slot = slot,
                file = clip.bytes,
                onProgress = { p ->
                    if (p > 0f && !markedTouched) {
                        markedTouched = true
                        if (mac != null) {
                            scope.launch(Dispatchers.IO) {
                                runCatching { archive.markSlotTouched(mac, slotKey, stored.id, clip.bundledId) }
                            }
                        }
                    }
                    job.update { j ->
                        if (j is ClipJob.Sending && j.slot == slot) ClipJob.Sending(slot, clip, p, markedTouched) else j
                    }
                },
                onDone = { ok ->
                    if (mac != null) {
                        scope.launch(Dispatchers.IO) {
                            runCatching {
                                archive.finishSlotTransfer(
                                    mac = mac,
                                    slotKey = slotKey,
                                    entryId = stored.id,
                                    ok = ok,
                                    touched = markedTouched,
                                    bundledId = clip.bundledId,
                                )
                            }
                        }
                    }
                    val last = job.value as? ClipJob.Sending
                    job.value = if (ok) {
                        ClipJob.Sent(slot, clip)
                    } else {
                        ClipJob.Failed(
                            slot = slot,
                            clip = clip,
                            reason = ClipFailReason.UPLOAD,
                            progress = last?.progress?.takeIf { markedTouched },
                            detail = vm.labState.value.error,
                        )
                    }
                },
            )
        }
    }

    /**
     * Queued sequential transfer of a complete sound family (bell `0x18` + up to 5 [ClipSlot]s).
     * Every clip is saved to [SoundArchive] upfront before any BLE write starts.
     */
    fun startSoundSet(
        vm: AppViewModel,
        setTitle: String,
        bellClip: Pair<String, Clip>?,
        slotClips: List<Triple<ClipSlot, String, Clip>>,
    ) {
        if (isSending) return
        val state = vm.bikeState.value
        val block = LabProtocol.soundSendBlock(
            state = state,
            guardActive = vm.guardState.value.active,
            otherTransfer = state.upload != null,
            recording = vm.soundRunState.value.running,
        )
        val total = (if (bellClip != null) 1 else 0) + slotClips.size
        if (total == 0) return
        if (block != null) {
            setJob.value = SoundSetJob.Failed(setTitle, 0, total, blockMessage(vm, block))
            return
        }

        val archive = vm.soundArchive
        val mac = state.bike?.normalizedMac
        val bikeName = state.bike?.name
        val fw = state.firmware

        vm.appScope.launch {
            var completed = 0
            try {
                // 1. Write-ahead: persist every clip in the family to SoundArchive before touching BLE.
                val storedBell = bellClip?.let { (_, c) ->
                    withContext(Dispatchers.IO) {
                        archive.store(
                            bytes = c.bytes,
                            name = c.name,
                            kind = ArchiveKind.SENT,
                            soundId = ClipSlot.BELL_SOUND_ID,
                            bundledId = c.bundledId,
                            mac = mac,
                            bikeName = bikeName,
                            firmware = fw,
                            sourceTag = c.sourceTag,
                        )
                    }
                }
                val storedSlots = slotClips.map { (slot, label, c) ->
                    val item = withContext(Dispatchers.IO) {
                        archive.store(
                            bytes = c.bytes,
                            name = c.name,
                            kind = ArchiveKind.SENT,
                            soundId = slot.soundId,
                            bundledId = c.bundledId,
                            mac = mac,
                            bikeName = bikeName,
                            firmware = fw,
                            sourceTag = c.sourceTag,
                        )
                    }
                    Triple(slot, label, c to item)
                }

                // 2. Bell slot (`0x18` Foghorn), if part of the set.
                if (bellClip != null && storedBell != null) {
                    val (label, clip) = bellClip
                    setJob.value = SoundSetJob.Running(setTitle, 0, total, label, 0f)
                    val ok = awaitBellUpload(vm, archive, mac, storedBell, clip) { p ->
                        setJob.value = SoundSetJob.Running(setTitle, 0, total, label, p)
                    }
                    if (!ok) {
                        setJob.value = SoundSetJob.Failed(setTitle, completed, total, vm.bikeState.value.lastCommandError)
                        return@launch
                    }
                    completed++
                }

                // 3. Each ClipSlot in sequence.
                for ((slot, label, pair) in storedSlots) {
                    val (clip, stored) = pair
                    val stepIdx = completed
                    val curBlock = LabProtocol.soundSendBlock(
                        state = vm.bikeState.value,
                        guardActive = vm.guardState.value.active,
                        otherTransfer = false,
                        recording = vm.soundRunState.value.running,
                    )
                    if (curBlock != null) {
                        setJob.value = SoundSetJob.Failed(setTitle, completed, total, blockMessage(vm, curBlock))
                        return@launch
                    }
                    setJob.value = SoundSetJob.Running(setTitle, stepIdx, total, label, 0f)
                    val ok = awaitClipUpload(vm, archive, mac, slot, stored, clip) { p ->
                        setJob.value = SoundSetJob.Running(setTitle, stepIdx, total, label, p)
                    }
                    if (!ok) {
                        setJob.value = SoundSetJob.Failed(setTitle, completed, total, vm.labState.value.error)
                        return@launch
                    }
                    completed++
                }
                setJob.value = SoundSetJob.Done(setTitle, completed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setJob.value = SoundSetJob.Failed(setTitle, completed, total, e.message)
            }
        }
    }

    private suspend fun awaitBellUpload(
        vm: AppViewModel,
        archive: SoundArchive,
        mac: String?,
        stored: ArchiveItem,
        clip: Clip,
        onProgress: (Float) -> Unit,
    ): Boolean = suspendCancellableCoroutine { cont ->
        var touched = false
        vm.bike.uploadBell(
            file = clip.bytes,
            onProgress = { p ->
                if (p > 0f && !touched) {
                    touched = true
                    if (mac != null) {
                        vm.appScope.launch(Dispatchers.IO) {
                            runCatching { archive.markSlotTouched(mac, SoundArchive.BELL_SLOT_KEY, stored.id, clip.bundledId) }
                        }
                    }
                }
                onProgress(p)
            },
            onDone = { ok ->
                if (mac != null) {
                    vm.appScope.launch(Dispatchers.IO) {
                        runCatching {
                            archive.finishSlotTransfer(mac, SoundArchive.BELL_SLOT_KEY, stored.id, ok, touched, clip.bundledId)
                        }
                    }
                }
                if (cont.isActive) cont.resume(ok)
            },
        )
    }

    private suspend fun awaitClipUpload(
        vm: AppViewModel,
        archive: SoundArchive,
        mac: String?,
        slot: ClipSlot,
        stored: ArchiveItem,
        clip: Clip,
        onProgress: (Float) -> Unit,
    ): Boolean = suspendCancellableCoroutine { cont ->
        val slotKey = SoundArchive.slotKeyOf(slot)
        var touched = false
        vm.lab.uploadClip(
            slot = slot,
            file = clip.bytes,
            onProgress = { p ->
                if (p > 0f && !touched) {
                    touched = true
                    if (mac != null) {
                        vm.appScope.launch(Dispatchers.IO) {
                            runCatching { archive.markSlotTouched(mac, slotKey, stored.id, clip.bundledId) }
                        }
                    }
                }
                onProgress(p)
            },
            onDone = { ok ->
                if (mac != null) {
                    vm.appScope.launch(Dispatchers.IO) {
                        runCatching { archive.finishSlotTransfer(mac, slotKey, stored.id, ok, touched, clip.bundledId) }
                    }
                }
                if (cont.isActive) cont.resume(ok)
            },
        )
    }

    private fun blockMessage(vm: AppViewModel, block: SoundSendBlock): String =
        vm.getApplication<android.app.Application>().getString(
            when (block) {
                SoundSendBlock.NOT_CONNECTED -> R.string.sound_custom_connect_first
                SoundSendBlock.MOVING, SoundSendBlock.BUTTON_HELD -> R.string.sound_send_standstill
                SoundSendBlock.GUARD_ACTIVE -> R.string.guard_core_error_active
                SoundSendBlock.TRANSFER_RUNNING, SoundSendBlock.RECORDING_RUNNING -> R.string.sound_custom_wait_transfer
            },
        )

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
