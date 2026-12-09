package dev.steven.s3control.audio

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

enum class ArchiveKind {
    /** A clip YABA converted/wrapped and sent (or staged to send) to a slot. */
    SENT,
    /** Imported from a `.vms`, `.wav`, or S6 audio pack. */
    IMPORTED,
    /** Extracted bit-exactly from an S3/X3 BLE module SPI flash dump. */
    DUMP,
    /** Recorded from the bike speaker via the phone microphone (`SoundRun`). */
    RECORDED,
}

data class ArchiveItem(
    val id: String,
    val name: String,
    val kind: ArchiveKind,
    val file: File,
    val isVmSound: Boolean,
    val seconds: Float,
    val sampleRate: Int,
    val bytes: Int,
    val wave24: IntArray,
    val wave36: IntArray,
    val soundId: Int? = null,
    val dumpSlot: Int? = null,
    val bundledId: String? = null,
    val mac: String? = null,
    val bikeName: String? = null,
    val firmware: String? = null,
    val tier: String? = null,
    val sourceTag: String? = null,
    val firstSeenAt: Long = 0L,
    val lastSentAt: Long = 0L,
) {
    /** True if this file fits directly into a 508 KiB OAD slot (or can be converted if WAV). */
    val fitsUploadSlot: Boolean get() = !isVmSound || bytes <= VmSound.MAX_UPLOAD_BYTES

    override fun equals(other: Any?): Boolean =
        other is ArchiveItem && id == other.id && name == other.name && kind == other.kind &&
            isVmSound == other.isVmSound && seconds == other.seconds && sampleRate == other.sampleRate &&
            bytes == other.bytes && soundId == other.soundId && dumpSlot == other.dumpSlot &&
            bundledId == other.bundledId && mac == other.mac && bikeName == other.bikeName &&
            firmware == other.firmware && tier == other.tier && sourceTag == other.sourceTag &&
            firstSeenAt == other.firstSeenAt && lastSentAt == other.lastSentAt

    override fun hashCode(): Int =
        listOf(id, name, kind, isVmSound, seconds, sampleRate, bytes, soundId, dumpSlot, bundledId, mac, firstSeenAt, lastSentAt).hashCode()
}

data class SlotState(
    val slotKey: String,
    val currentId: String?,
    val current: ArchiveItem?,
    /** True when an earlier upload erased at least one 4 KiB sector and did not finish. */
    val empty: Boolean,
    val sentAt: Long,
    /** The entry whose interrupted upload damaged this slot, ready for self-healing resend. */
    val damagedId: String? = null,
    val bundledId: String? = null,
    /** True once YABA switched the handlebar bell to Ding-Dong after a broken Foghorn upload. */
    val fallbackBellApplied: Boolean = false,
) {
    /** True when the bike still holds its untouched factory sound (as far as YABA knows). */
    val isFactory: Boolean get() = currentId == null && !empty
}

/**
 * Durable, pure-JVM phone-side sound archive (`files/soundarchive/`):
 *  - `entries/<crc32>.vms|.wav` + `<crc32>.properties` (content-addressed, cached 24- & 36-col waveforms, never auto-pruned)
 *  - `slots/<macKey>.properties` (per-bike slot records for `bell` + the 5 [ClipSlot]s, with write-ahead & self-healing state)
 *  - one-time adoption of `files/bellslot/` and `files/soundlab/`
 *  - lossless ZIP backup/export (including standalone playable `wav/` copies) and ZIP restore.
 */
class SoundArchive(val root: File) {
    constructor(context: Context) : this(File(context.filesDir, "soundarchive"))

    private val entriesDir get() = File(root, "entries")
    private val slotsDir get() = File(root, "slots")
    private val adoptedMarker get() = File(root, "adopted.v1")

    /** Bumped on every archive or slot mutation so UI flows reload atomically. */
    val revision = MutableStateFlow(0)

    private fun bump() {
        revision.update { it + 1 }
    }

    @Synchronized
    fun items(): List<ArchiveItem> {
        val files = entriesDir.listFiles { f ->
            f.isFile && (f.name.endsWith(".vms") || f.name.endsWith(".wav"))
        }.orEmpty()
        return files.mapNotNull { loadItemFile(it) }
            .sortedWith(
                compareByDescending<ArchiveItem> { maxOf(it.lastSentAt, it.firstSeenAt) }
                    .thenBy { it.soundId ?: Int.MAX_VALUE }
                    .thenBy { it.name.lowercase(Locale.ROOT) },
            )
    }

    @Synchronized
    fun item(id: String): ArchiveItem? {
        val clean = id.trim().lowercase(Locale.ROOT)
        val f = File(entriesDir, "$clean.vms").takeIf { it.isFile }
            ?: File(entriesDir, "$clean.wav").takeIf { it.isFile }
            ?: return null
        return loadItemFile(f)
    }

    @Synchronized
    fun totalBytes(): Long =
        entriesDir.listFiles { f -> f.isFile && (f.name.endsWith(".vms") || f.name.endsWith(".wav")) }
            ?.sumOf { it.length() } ?: 0L

    /**
     * Stores [bytes] (either a `VM_SOUND` container or a canonical `.wav`) in `entries/` by CRC-32.
     * Safe to call BEFORE starting any BLE transfer: touches no slot record and sets no `pending` flag.
     */
    @Synchronized
    fun store(
        bytes: ByteArray,
        name: String,
        kind: ArchiveKind,
        soundId: Int? = null,
        dumpSlot: Int? = null,
        bundledId: String? = null,
        mac: String? = null,
        bikeName: String? = null,
        firmware: String? = null,
        tier: String? = null,
        sourceTag: String? = null,
        nowMillis: Long = System.currentTimeMillis(),
        sentAtMillis: Long = 0L,
    ): ArchiveItem {
        require(bytes.isNotEmpty()) { "empty sound payload" }
        val isVms = VmSound.hasMagic(bytes)
        val info = if (isVms) {
            VmSound.inspect(bytes, forUpload = false).getOrElse { throw it }
        } else {
            VmSound.inspectCanonicalWav(bytes, forUpload = false).getOrElse { throw it }
        }
        if (!entriesDir.isDirectory && !entriesDir.mkdirs()) error("cannot create ${entriesDir.path}")

        val id = VmSound.crcId(bytes)
        val ext = if (isVms) "vms" else "wav"
        val audioFile = File(entriesDir, "$id.$ext")
        if (!audioFile.isFile || audioFile.length() != bytes.size.toLong()) {
            writeAtomically(audioFile, bytes)
        }

        val metaFile = File(entriesDir, "$id.properties")
        val existing = readProps(metaFile)
        val firstSeen = existing.getProperty("firstSeenAt")?.toLongOrNull() ?: nowMillis
        val prevSent = existing.getProperty("lastSentAt")?.toLongOrNull() ?: 0L
        val mergedKind = mergeKind(existing.getProperty("kind")?.let { runCatching { ArchiveKind.valueOf(it) }.getOrNull() }, kind)

        val w24 = parseWave(existing.getProperty("wave24"), 24) ?: VmSound.waveformColumns(bytes, 24)
        val w36 = parseWave(existing.getProperty("wave36"), 36) ?: VmSound.waveformColumns(bytes, 36)

        val p = Properties().apply {
            setProperty("name", name.ifBlank { existing.getProperty("name") ?: id })
            setProperty("kind", mergedKind.name)
            setProperty("seconds", info.seconds.toString())
            setProperty("sampleRate", info.sampleRate.toString())
            setProperty("bytes", bytes.size.toString())
            setProperty("wave24", w24.joinToString(","))
            setProperty("wave36", w36.joinToString(","))
            setProperty("firstSeenAt", firstSeen.toString())
            val bestSent = maxOf(prevSent, sentAtMillis)
            if (bestSent > 0L) setProperty("lastSentAt", bestSent.toString())
            (soundId ?: existing.getProperty("soundId")?.toIntOrNull())?.let { setProperty("soundId", it.toString()) }
            (dumpSlot ?: existing.getProperty("dumpSlot")?.toIntOrNull())?.let { setProperty("dumpSlot", it.toString()) }
            (bundledId ?: existing.getProperty("bundledId"))?.takeIf { it.isNotBlank() }?.let { setProperty("bundledId", it) }
            (mac ?: existing.getProperty("mac"))?.takeIf { it.isNotBlank() }?.let { setProperty("mac", it) }
            (bikeName ?: existing.getProperty("bikeName"))?.takeIf { it.isNotBlank() }?.let { setProperty("bikeName", it) }
            (firmware ?: existing.getProperty("firmware"))?.takeIf { it.isNotBlank() }?.let { setProperty("firmware", it) }
            (tier ?: existing.getProperty("tier"))?.takeIf { it.isNotBlank() }?.let { setProperty("tier", it) }
            (sourceTag ?: existing.getProperty("sourceTag"))?.takeIf { it.isNotBlank() }?.let { setProperty("sourceTag", it) }
        }
        writeProps(metaFile, p)
        bump()
        return loadItemFile(audioFile) ?: error("failed to reload stored entry $id")
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val clean = id.trim().lowercase(Locale.ROOT)
        var removed = false
        for (ext in listOf("vms", "wav", "properties")) {
            val f = File(entriesDir, "$clean.$ext")
            if (f.exists() && f.delete()) removed = true
        }
        if (removed) bump()
        return removed
    }

    // --- Per-bike slot bookkeeping (bell + 5 ClipSlots) ---------------------------------------

    /**
     * Called ONLY after the first `5512` data block was sent on the wire (`oad.c` erases the first 4 KiB
     * sector on block 1, not on `5511` metadata). Persists `pending` so an app kill mid-transfer leaves
     * an honest `empty = true` + `damagedId = entryId` on next launch.
     */
    @Synchronized
    fun markSlotTouched(mac: String, slotKey: String, entryId: String, bundledId: String? = null) {
        val f = slotFile(mac)
        if (!slotsDir.isDirectory && !slotsDir.mkdirs()) error("cannot create ${slotsDir.path}")
        val p = readProps(f)
        p.setProperty("$slotKey.pending", entryId)
        if (bundledId != null) p.setProperty("$slotKey.pendingBundled", bundledId) else p.remove("$slotKey.pendingBundled")
        writeProps(f, p)
        bump()
    }

    @Synchronized
    fun finishSlotTransfer(
        mac: String,
        slotKey: String,
        entryId: String,
        ok: Boolean,
        touched: Boolean,
        bundledId: String? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        val f = slotFile(mac)
        if (!slotsDir.isDirectory && !slotsDir.mkdirs()) error("cannot create ${slotsDir.path}")
        val p = readProps(f)
        val pendingBundled = p.getProperty("$slotKey.pendingBundled")
        p.remove("$slotKey.pending")
        p.remove("$slotKey.pendingBundled")
        if (ok) {
            p.setProperty("$slotKey.current", entryId)
            p.setProperty("$slotKey.empty", "false")
            p.setProperty("$slotKey.sentAt", nowMillis.toString())
            p.remove("$slotKey.damaged")
            p.remove("$slotKey.fallbackBell")
            val effBundled = bundledId ?: pendingBundled
            if (!effBundled.isNullOrBlank()) p.setProperty("$slotKey.bundled", effBundled) else p.remove("$slotKey.bundled")

            // Update the entry's lastSentAt timestamp as well.
            val metaFile = File(entriesDir, "$entryId.properties")
            if (metaFile.isFile) {
                val mp = readProps(metaFile)
                val prev = mp.getProperty("lastSentAt")?.toLongOrNull() ?: 0L
                if (nowMillis > prev) {
                    mp.setProperty("lastSentAt", nowMillis.toString())
                    writeProps(metaFile, mp)
                }
            }
        } else if (touched) {
            p.remove("$slotKey.current")
            p.remove("$slotKey.bundled")
            p.setProperty("$slotKey.empty", "true")
            p.setProperty("$slotKey.damaged", entryId)
            p.remove("$slotKey.fallbackBell")
        }
        writeProps(f, p)
        bump()
    }

    /** Marks that YABA switched the bike's active bell to Ding-Dong while Foghorn (`0x18`) is damaged. */
    @Synchronized
    fun markFallbackBellApplied(mac: String) {
        val f = slotFile(mac)
        if (!f.isFile) return
        val p = readProps(f)
        p.setProperty("$BELL_SLOT_KEY.fallbackBell", "true")
        writeProps(f, p)
        bump()
    }

    @Synchronized
    fun slotState(mac: String?, slotKey: String): SlotState {
        if (mac.isNullOrBlank()) return SlotState(slotKey, null, null, empty = false, sentAt = 0L)
        val p = readProps(slotFile(mac))
        return parseSlotState(p, slotKey)
    }

    @Synchronized
    fun clipSlots(mac: String?): Map<ClipSlot, SlotState> {
        val p = if (mac.isNullOrBlank()) Properties() else readProps(slotFile(mac))
        return ClipSlot.entries.associateWith { slot -> parseSlotState(p, slotKeyOf(slot)) }
    }

    /** Compatibility bridge for `SoundScreen`'s custom bell tile & caption (`0x18` Foghorn). */
    @Synchronized
    fun bellSlotRecord(mac: String?): BellSlotRecord? {
        val st = slotState(mac, BELL_SLOT_KEY)
        val item = st.current ?: return null
        return BellSlotRecord(
            name = item.name,
            bundledId = st.bundledId ?: item.bundledId,
            seconds = item.seconds,
            wave = item.wave24,
            sentAt = st.sentAt.takeIf { it > 0L } ?: item.lastSentAt.takeIf { it > 0L } ?: item.firstSeenAt,
            keptId = item.id,
        )
    }

    /**
     * True when YABA already holds a copy of the original sound for [soundId] (from a flash dump or a
     * microphone recording), OR when the slot on [mac] was already overwritten earlier. When false, the UI
     * offers "Erst aufnehmen" right before replacing the untouched factory slot.
     */
    @Synchronized
    fun hasOriginalBackup(mac: String?, soundId: Int): Boolean {
        val slotKey = if (soundId == ClipSlot.BELL_SOUND_ID) BELL_SLOT_KEY else ClipSlot.forSoundId(soundId)?.let(::slotKeyOf)
        if (slotKey != null && !mac.isNullOrBlank()) {
            val st = slotState(mac, slotKey)
            if (!st.isFactory) return true
        }
        val wantMacKey = mac?.takeIf { it.isNotBlank() }?.let(::macKey)
        return items().any { it ->
            val matchesSound = it.soundId == soundId || it.dumpSlot == soundId
            if (!matchesSound) return@any false
            when (it.kind) {
                ArchiveKind.DUMP -> true
                ArchiveKind.RECORDED -> wantMacKey == null || it.mac == null || macKey(it.mac) == wantMacKey
                else -> false
            }
        }
    }

    /** Playable WAV bytes for any archived entry (`.wav` verbatim or `.vms` unwrapped via [VmSound.unwrapWav]). */
    fun readWavBytes(item: ArchiveItem): ByteArray? = runCatching {
        val raw = item.file.readBytes()
        if (item.isVmSound) VmSound.unwrapWav(raw) else raw
    }.getOrNull()

    // --- One-time adoption of legacy `bellslot/` & `soundlab/` --------------------------------

    @Synchronized
    fun adoptLegacyIfNeeded(filesDir: File, singleS3Mac: String? = null) {
        if (adoptedMarker.isFile) return
        if (!root.isDirectory) root.mkdirs()

        // 1. Legacy bellslot/kept/*.vms + bellslot/bikes/*.properties
        val bellRoot = File(filesDir, "bellslot")
        val bellKept = File(bellRoot, "kept")
        val adoptedBellIds = HashMap<String, String>()
        bellKept.listFiles { f -> f.isFile && f.name.endsWith(".vms") }.orEmpty().forEach { vms ->
            runCatching {
                val bytes = vms.readBytes()
                val oldId = vms.nameWithoutExtension
                val meta = readProps(File(bellKept, "$oldId.properties"))
                val name = meta.getProperty("name") ?: oldId
                val sentAt = meta.getProperty("sentAt")?.toLongOrNull() ?: vms.lastModified()
                val bundled = meta.getProperty("bundled")?.takeIf { it.isNotBlank() }
                val stored = store(
                    bytes = bytes,
                    name = name,
                    kind = ArchiveKind.SENT,
                    soundId = ClipSlot.BELL_SOUND_ID,
                    bundledId = bundled,
                    nowMillis = sentAt,
                    sentAtMillis = sentAt,
                )
                adoptedBellIds[oldId] = stored.id
            }
        }
        File(bellRoot, "bikes").listFiles { f -> f.isFile && f.name.endsWith(".properties") }.orEmpty().forEach { bf ->
            val mKey = bf.nameWithoutExtension
            val rec = BellSlotRecord.fromProperties(readProps(bf)) ?: return@forEach
            val entryId = rec.keptId?.let { adoptedBellIds[it] ?: it }?.takeIf { item(it) != null } ?: return@forEach
            val target = File(slotsDir, "$mKey.properties")
            if (!slotsDir.isDirectory) slotsDir.mkdirs()
            val sp = readProps(target)
            if (sp.getProperty("$BELL_SLOT_KEY.current") == null) {
                sp.setProperty("$BELL_SLOT_KEY.current", entryId)
                sp.setProperty("$BELL_SLOT_KEY.empty", "false")
                sp.setProperty("$BELL_SLOT_KEY.sentAt", rec.sentAt.toString())
                rec.bundledId?.let { sp.setProperty("$BELL_SLOT_KEY.bundled", it) }
                writeProps(target, sp)
            }
        }

        // 2. Legacy soundlab/<slot>/*.vms + slot.properties
        val labRoot = File(filesDir, "soundlab")
        for (slot in ClipSlot.entries) {
            val slotDir = File(labRoot, slot.name.lowercase(Locale.ROOT))
            if (!slotDir.isDirectory) continue
            val adoptedSlotIds = HashMap<String, String>()
            slotDir.listFiles { f -> f.isFile && f.name.endsWith(".vms") }.orEmpty().forEach { vms ->
                runCatching {
                    val bytes = vms.readBytes()
                    val oldId = vms.nameWithoutExtension
                    val meta = readProps(File(slotDir, "$oldId.properties"))
                    val name = meta.getProperty("name") ?: oldId
                    val sentAt = meta.getProperty("sentAt")?.toLongOrNull() ?: 0L
                    val seenAt = if (sentAt > 0L) sentAt else vms.lastModified()
                    val stored = store(
                        bytes = bytes,
                        name = name,
                        kind = ArchiveKind.SENT,
                        soundId = slot.soundId,
                        mac = singleS3Mac,
                        nowMillis = seenAt,
                        sentAtMillis = sentAt,
                    )
                    adoptedSlotIds[oldId] = stored.id
                }
            }
            // Assign old non-MAC slot.properties ONLY when the garage holds a single S3 (r6_audit #3).
            if (!singleS3Mac.isNullOrBlank()) {
                val oldSlotProps = readProps(File(slotDir, "slot.properties"))
                val sk = slotKeyOf(slot)
                val target = slotFile(singleS3Mac)
                if (!slotsDir.isDirectory) slotsDir.mkdirs()
                val sp = readProps(target)
                if (sp.getProperty("$sk.current") == null && sp.getProperty("$sk.empty") == null) {
                    val pending = oldSlotProps.getProperty("pending")?.takeIf { it.isNotBlank() }
                    val current = oldSlotProps.getProperty("current")?.let { adoptedSlotIds[it] ?: it }
                    val empty = !pending.isNullOrEmpty() || oldSlotProps.getProperty("empty") == "true"
                    if (empty) {
                        sp.setProperty("$sk.empty", "true")
                        pending?.let { adoptedSlotIds[it] ?: it }?.let { sp.setProperty("$sk.damaged", it) }
                    } else if (current != null && item(current) != null) {
                        sp.setProperty("$sk.current", current)
                        sp.setProperty("$sk.empty", "false")
                        val sentAt = item(current)?.lastSentAt ?: System.currentTimeMillis()
                        sp.setProperty("$sk.sentAt", sentAt.toString())
                    }
                    writeProps(target, sp)
                }
            }
        }

        runCatching { writeAtomically(adoptedMarker, "1".toByteArray(Charsets.US_ASCII)) }
        bump()
    }

    // --- ZIP Export & Import ------------------------------------------------------------------

    /**
     * Writes the complete archive to [out] as a ZIP containing:
     *  - `yaba-soundarchive.properties`
     *  - `entries/<id>.vms|.wav` + `entries/<id>.properties` (lossless round-trip restore)
     *  - `wav/<slug>_<id>.wav` (directly playable WAV files on any computer or phone).
     */
    @Synchronized
    fun exportZip(out: OutputStream): Int {
        val list = items()
        ZipOutputStream(out.buffered()).use { zip ->
            val manifest = Properties().apply {
                setProperty("format", "1")
                setProperty("count", list.size.toString())
                setProperty("exportedAt", System.currentTimeMillis().toString())
            }
            zip.putNextEntry(ZipEntry(ZIP_MANIFEST))
            manifest.store(zip, "YABA Klang-Archiv")
            zip.closeEntry()

            val usedSlugs = HashSet<String>()
            for (entry in list) {
                if (!entry.file.isFile) continue
                val raw = entry.file.readBytes()
                val ext = if (entry.isVmSound) "vms" else "wav"
                zip.putNextEntry(ZipEntry("entries/${entry.id}.$ext"))
                zip.write(raw)
                zip.closeEntry()

                val metaFile = File(entriesDir, "${entry.id}.properties")
                if (metaFile.isFile) {
                    zip.putNextEntry(ZipEntry("entries/${entry.id}.properties"))
                    zip.write(metaFile.readBytes())
                    zip.closeEntry()
                }

                val wav = if (entry.isVmSound) VmSound.unwrapWav(raw) else raw
                if (wav != null) {
                    val prefix = entry.soundId?.let { String.format(Locale.ROOT, "%02x_", it) }.orEmpty()
                    var slug = prefix + safeSlug(entry.name) + "_" + entry.id
                    while (!usedSlugs.add(slug)) slug += "_"
                    zip.putNextEntry(ZipEntry("wav/$slug.wav"))
                    zip.write(wav)
                    zip.closeEntry()
                }
            }
        }
        return list.size
    }

    /**
     * Restores entries from a YABA archive ZIP (`entries/<id>.vms|.wav` + `.properties`).
     * Returns the number of restored/merged audio entries, or -1 if [input] is not a YABA archive ZIP.
     */
    @Synchronized
    fun importArchiveZip(input: InputStream): Int {
        val payloads = LinkedHashMap<String, Pair<String, ByteArray>>()
        val metas = HashMap<String, Properties>()
        var hasManifest = false

        ZipInputStream(input.buffered()).use { zip ->
            var ze = zip.nextEntry
            while (ze != null) {
                val name = ze.name
                if (!ze.isDirectory && !name.contains("..")) {
                    when {
                        name == ZIP_MANIFEST -> {
                            hasManifest = true
                        }
                        name.startsWith("entries/") && (name.endsWith(".vms") || name.endsWith(".wav")) -> {
                            val base = name.substringAfter("entries/")
                            val id = base.substringBeforeLast('.')
                            val ext = base.substringAfterLast('.')
                            val bytes = readBounded(zip, VmSound.MAX_DUMP_BYTES)
                            if (bytes != null) payloads[id] = ext to bytes
                        }
                        name.startsWith("entries/") && name.endsWith(".properties") -> {
                            val id = name.substringAfter("entries/").removeSuffix(".properties")
                            val propBytes = readBounded(zip, 64 * 1024)
                            if (propBytes != null) {
                                val p = Properties()
                                runCatching { p.load(propBytes.inputStream()) }
                                metas[id] = p
                            }
                        }
                    }
                }
                zip.closeEntry()
                ze = zip.nextEntry
            }
        }
        if (!hasManifest && payloads.isEmpty()) return -1

        var imported = 0
        for ((id, pair) in payloads) {
            val (_, bytes) = pair
            val m = metas[id] ?: Properties()
            val ok = runCatching {
                store(
                    bytes = bytes,
                    name = m.getProperty("name") ?: id,
                    kind = m.getProperty("kind")?.let { runCatching { ArchiveKind.valueOf(it) }.getOrNull() } ?: ArchiveKind.IMPORTED,
                    soundId = m.getProperty("soundId")?.toIntOrNull(),
                    dumpSlot = m.getProperty("dumpSlot")?.toIntOrNull(),
                    bundledId = m.getProperty("bundledId"),
                    mac = m.getProperty("mac"),
                    bikeName = m.getProperty("bikeName"),
                    firmware = m.getProperty("firmware"),
                    tier = m.getProperty("tier"),
                    sourceTag = m.getProperty("sourceTag"),
                    nowMillis = m.getProperty("firstSeenAt")?.toLongOrNull() ?: System.currentTimeMillis(),
                    sentAtMillis = m.getProperty("lastSentAt")?.toLongOrNull() ?: 0L,
                )
            }.isSuccess
            if (ok) imported++
        }
        return imported
    }

    // --- Internals ----------------------------------------------------------------------------

    private fun parseSlotState(p: Properties, slotKey: String): SlotState {
        val pending = p.getProperty("$slotKey.pending")?.takeIf { it.isNotBlank() }
        val currentId = if (pending != null) null else p.getProperty("$slotKey.current")?.takeIf { it.isNotBlank() }
        val current = currentId?.let(::item)
        val empty = pending != null || p.getProperty("$slotKey.empty") == "true"
        val damaged = pending ?: p.getProperty("$slotKey.damaged")?.takeIf { it.isNotBlank() }
        val sentAt = p.getProperty("$slotKey.sentAt")?.toLongOrNull() ?: 0L
        val bundled = if (pending != null) null else p.getProperty("$slotKey.bundled")?.takeIf { it.isNotBlank() }
        val fallbackApplied = p.getProperty("$slotKey.fallbackBell") == "true"
        return SlotState(
            slotKey = slotKey,
            currentId = if (current != null) currentId else null,
            current = current,
            empty = empty,
            sentAt = sentAt,
            damagedId = damaged?.takeIf { item(it) != null },
            bundledId = bundled,
            fallbackBellApplied = fallbackApplied,
        )
    }

    private fun loadItemFile(audioFile: File): ArchiveItem? {
        val id = audioFile.nameWithoutExtension
        val isVms = audioFile.extension.equals("vms", ignoreCase = true)
        val metaFile = File(entriesDir, "$id.properties")
        val p = readProps(metaFile)

        var seconds = p.getProperty("seconds")?.toFloatOrNull()
        var rate = p.getProperty("sampleRate")?.toIntOrNull()
        var byteLen = p.getProperty("bytes")?.toIntOrNull()
        var w24 = parseWave(p.getProperty("wave24"), 24)
        var w36 = parseWave(p.getProperty("wave36"), 36)

        if (seconds == null || rate == null || byteLen == null || w24 == null || w36 == null) {
            val raw = runCatching { audioFile.readBytes() }.getOrNull() ?: return null
            val info = (if (isVms) VmSound.check(raw, forUpload = false) else VmSound.inspectCanonicalWav(raw, forUpload = false).getOrNull())
                ?: return null
            seconds = info.seconds
            rate = info.sampleRate
            byteLen = raw.size
            w24 = w24 ?: VmSound.waveformColumns(raw, 24)
            w36 = w36 ?: VmSound.waveformColumns(raw, 36)
            p.setProperty("seconds", seconds.toString())
            p.setProperty("sampleRate", rate.toString())
            p.setProperty("bytes", byteLen.toString())
            p.setProperty("wave24", w24.joinToString(","))
            p.setProperty("wave36", w36.joinToString(","))
            runCatching { writeProps(metaFile, p) }
        }

        val kind = p.getProperty("kind")?.let { runCatching { ArchiveKind.valueOf(it) }.getOrNull() } ?: ArchiveKind.IMPORTED
        return ArchiveItem(
            id = id,
            name = p.getProperty("name")?.takeIf { it.isNotBlank() } ?: id,
            kind = kind,
            file = audioFile,
            isVmSound = isVms,
            seconds = seconds,
            sampleRate = rate,
            bytes = byteLen,
            wave24 = w24,
            wave36 = w36,
            soundId = p.getProperty("soundId")?.toIntOrNull(),
            dumpSlot = p.getProperty("dumpSlot")?.toIntOrNull(),
            bundledId = p.getProperty("bundledId")?.takeIf { it.isNotBlank() },
            mac = p.getProperty("mac")?.takeIf { it.isNotBlank() },
            bikeName = p.getProperty("bikeName")?.takeIf { it.isNotBlank() },
            firmware = p.getProperty("firmware")?.takeIf { it.isNotBlank() },
            tier = p.getProperty("tier")?.takeIf { it.isNotBlank() },
            sourceTag = p.getProperty("sourceTag")?.takeIf { it.isNotBlank() },
            firstSeenAt = p.getProperty("firstSeenAt")?.toLongOrNull() ?: audioFile.lastModified(),
            lastSentAt = p.getProperty("lastSentAt")?.toLongOrNull() ?: 0L,
        )
    }

    private fun mergeKind(existing: ArchiveKind?, incoming: ArchiveKind): ArchiveKind {
        if (existing == null) return incoming
        // Preserve higher-provenance kinds (DUMP > RECORDED > IMPORTED > SENT).
        fun rank(k: ArchiveKind) = when (k) {
            ArchiveKind.DUMP -> 4
            ArchiveKind.RECORDED -> 3
            ArchiveKind.IMPORTED -> 2
            ArchiveKind.SENT -> 1
        }
        return if (rank(incoming) >= rank(existing)) incoming else existing
    }

    private fun slotFile(mac: String): File = File(slotsDir, macKey(mac) + ".properties")

    private fun parseWave(raw: String?, expectedCols: Int): IntArray? =
        raw?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
            ?.takeIf { it.size == expectedCols }?.toIntArray()

    private fun readBounded(s: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val r = s.read(buf)
            if (r < 0) break
            if (out.size() + r > maxBytes) return null
            out.write(buf, 0, r)
        }
        return out.toByteArray()
    }

    private fun readProps(f: File): Properties = Properties().apply {
        if (f.isFile) runCatching { f.inputStream().use { load(it) } }
    }

    private fun writeProps(f: File, p: Properties) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.outputStream().use { p.store(it, null) }
        if (!tmp.renameTo(f)) {
            f.delete()
            if (!tmp.renameTo(f)) error("cannot write ${f.path}")
        }
    }

    private fun writeAtomically(f: File, bytes: ByteArray) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) {
            f.delete()
            if (!tmp.renameTo(f)) error("cannot write ${f.path}")
        }
    }

    private fun safeSlug(name: String): String =
        name.lowercase(Locale.ROOT)
            .replace(Regex("""[^a-z0-9äöüß_-]+"""), "_")
            .trim('_')
            .take(40)
            .ifBlank { "sound" }

    companion object {
        const val BELL_SLOT_KEY = "bell"
        const val ZIP_MANIFEST = "yaba-soundarchive.properties"

        fun slotKeyOf(slot: ClipSlot): String = slot.name.lowercase(Locale.ROOT)

        fun macKey(mac: String): String = BellSlotStore.macKey(mac)
    }
}
