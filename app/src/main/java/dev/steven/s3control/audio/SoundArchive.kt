package dev.steven.s3control.audio

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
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
    /** The entry whose interrupted upload damaged this slot, when it is still in the archive. */
    val damaged: ArchiveItem? = null,
    /**
     * The entry YABA last sent here in full, also when its file was deleted from the archive since ([current] is null
     * then). The place is not factory any more either way.
     */
    val heldId: String? = null,
    /** The Klangbild the current sound came with ("s6", "crystal", "analog", "gracht"), null for a single send. */
    val setId: String? = null,
    /** When YABA first wrote to this slot (epoch ms); 0 when unknown (records from before 1.2). */
    val firstTouchedAt: Long = 0L,
) {
    /** True when the bike still holds its untouched factory sound (as far as YABA knows). */
    val isFactory: Boolean get() = currentId == null && heldId == null && !empty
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
        val existingKind = existing.getProperty("kind")?.let { runCatching { ArchiveKind.valueOf(it) }.getOrNull() }
        val mergedKind = mergeKind(existingKind, kind)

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
            // A dump clip or a microphone take keeps the sound id it was made for: sending it to another place must
            // not make it look like that place's factory tone (Places.factoryCopy matches recordings by this id).
            val knownSoundId = existing.getProperty("soundId")?.toIntOrNull()
            val keepsSoundId = existingKind == ArchiveKind.DUMP || existingKind == ArchiveKind.RECORDED
            (if (keepsSoundId) knownSoundId ?: soundId else soundId ?: knownSoundId)?.let { setProperty("soundId", it.toString()) }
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
    fun markSlotTouched(
        mac: String,
        slotKey: String,
        entryId: String,
        bundledId: String? = null,
        setId: String? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        val f = slotFile(mac)
        if (!slotsDir.isDirectory && !slotsDir.mkdirs()) error("cannot create ${slotsDir.path}")
        val p = readProps(f)
        p.setProperty("$slotKey.pending", entryId)
        if (bundledId != null) p.setProperty("$slotKey.pendingBundled", bundledId) else p.remove("$slotKey.pendingBundled")
        if (setId != null) p.setProperty("$slotKey.pendingSet", setId) else p.remove("$slotKey.pendingSet")
        if (p.getProperty("$slotKey.firstTouchedAt") == null) {
            // A record from before 1.2 has no first-write time. When YABA wrote to the place before, the last send is
            // the earliest time still known (1 when even that is missing): stamping "now" would let a later recording
            // of YABA's own sound pass as a copy of the factory tone.
            val writtenBefore = p.getProperty("$slotKey.current") != null || p.getProperty("$slotKey.damaged") != null ||
                p.getProperty("$slotKey.empty") == "true"
            val first = when {
                !writtenBefore -> nowMillis
                else -> p.getProperty("$slotKey.sentAt")?.toLongOrNull()?.takeIf { it > 0L } ?: 1L
            }
            p.setProperty("$slotKey.firstTouchedAt", first.toString())
        }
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
        setId: String? = null,
    ) {
        val f = slotFile(mac)
        if (!slotsDir.isDirectory && !slotsDir.mkdirs()) error("cannot create ${slotsDir.path}")
        val p = readProps(f)
        val pendingBundled = p.getProperty("$slotKey.pendingBundled")
        val pendingSet = p.getProperty("$slotKey.pendingSet")
        p.remove("$slotKey.pending")
        p.remove("$slotKey.pendingBundled")
        p.remove("$slotKey.pendingSet")
        if (ok) {
            val effSet = setId ?: pendingSet
            if (!effSet.isNullOrBlank()) p.setProperty("$slotKey.set", effSet) else p.remove("$slotKey.set")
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
            p.remove("$slotKey.set")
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
            sourceTag = item.sourceTag,
        )
    }

    /** The bell place and the five clip places of [mac], keyed by the place's slot key ("bell", "lock", ...). */
    @Synchronized
    fun slotStates(mac: String?): Map<String, SlotState> {
        val p = if (mac.isNullOrBlank()) Properties() else readProps(slotFile(mac))
        return (listOf(BELL_SLOT_KEY) + ClipSlot.entries.map(::slotKeyOf)).associateWith { parseSlotState(p, it) }
    }

    /**
     * One-time repair of names stored broken by earlier versions ("S6 Â· Power2" becomes "S6 · Power2", see
     * [repairMojibake]) in `entries/<id>.properties`, so a ZIP export carries clean names. Rewrites only entries whose
     * name changes; marked done by `names.v2`. Safe to call any number of times.
     */
    @Synchronized
    fun migrateNamesIfNeeded(): Int {
        val marker = File(root, NAMES_MARKER)
        if (marker.isFile) return 0
        var repaired = 0
        entriesDir.listFiles { f -> f.isFile && f.name.endsWith(".properties") }.orEmpty().forEach { meta ->
            runCatching {
                val p = readProps(meta)
                val name = p.getProperty("name") ?: return@runCatching
                val fixed = repairMojibake(name)
                if (fixed != name) {
                    p.setProperty("name", fixed)
                    writeProps(meta, p)
                    repaired++
                }
            }
        }
        if (root.isDirectory || root.mkdirs()) runCatching { writeAtomically(marker, "2".toByteArray(Charsets.US_ASCII)) }
        if (repaired > 0) bump()
        return repaired
    }

    /**
     * One-time repair for Klangbilder sent by YABA 1.1.5, which stored no set id: a slot whose current clip is named
     * after a family ("Kristall · Sperrton", any shipped language, see [legacySetFamily]) gets that family's id, and
     * S6 clips get "s6" when they fill at least three places of the bike (half of the S6 set; a single S6 bell is no
     * Klangbild). Without it the board shows such a place as a single sound and offers the set again. Only slots without
     * a set id and with a complete transfer are touched; marked done by `sets.v1`. Safe to call any number of times.
     */
    @Synchronized
    fun migrateSetIdsIfNeeded(): Int {
        val marker = File(root, SETS_MARKER)
        if (marker.isFile) return 0
        var changed = 0
        val keys = listOf(BELL_SLOT_KEY) + ClipSlot.entries.map(::slotKeyOf)
        slotsDir.listFiles { f -> f.isFile && f.name.endsWith(".properties") }.orEmpty().forEach { f ->
            runCatching {
                val p = readProps(f)
                val found = LinkedHashMap<String, String>()
                for (k in keys) {
                    if (!p.getProperty("$k.set").isNullOrBlank()) continue
                    if (p.getProperty("$k.empty") == "true" || p.getProperty("$k.pending") != null) continue
                    val current = p.getProperty("$k.current")?.takeIf { it.isNotBlank() } ?: continue
                    val meta = readProps(File(entriesDir, "$current.properties"))
                    val name = meta.getProperty("name") ?: continue
                    val family = legacySetFamily(name)
                    when {
                        family != null -> found[k] = family
                        nameOrigin(name, meta.getProperty("sourceTag")) == NameOrigin.S6 -> found[k] = S6_SET_ID
                    }
                }
                val s6 = found.values.count { it == S6_SET_ID }
                val keep = found.filter { (_, id) -> id != S6_SET_ID || s6 >= 3 }
                if (keep.isNotEmpty()) {
                    keep.forEach { (k, id) -> p.setProperty("$k.set", id) }
                    writeProps(f, p)
                    changed += keep.size
                }
            }
        }
        if (root.isDirectory || root.mkdirs()) runCatching { writeAtomically(marker, "1".toByteArray(Charsets.US_ASCII)) }
        if (changed > 0) bump()
        return changed
    }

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
     * Returns the number of restored/merged audio entries, or -1 if [input] is not a YABA archive ZIP. Nothing is
     * stored before the whole ZIP was read. [names]: the charset of the entry names; a name it cannot decode throws
     * [ZipNameException] (see [readZipWithNameFallback]).
     */
    @Synchronized
    fun importArchiveZip(input: InputStream, names: Charset = Charsets.UTF_8): Int {
        val payloads = LinkedHashMap<String, Pair<String, ByteArray>>()
        val metas = HashMap<String, Properties>()
        var hasManifest = false

        ZipInputStream(input.buffered(), names).use { zip ->
            var ze = zip.nextEntryOrBadName()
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
                            val bytes = readBoundedOrNull(zip, VmSound.MAX_DUMP_BYTES)
                            if (bytes != null) payloads[id] = ext to bytes
                        }
                        name.startsWith("entries/") && name.endsWith(".properties") -> {
                            val id = name.substringAfter("entries/").removeSuffix(".properties")
                            val propBytes = readBoundedOrNull(zip, 64 * 1024)
                            // Lenient: a ZIP from another tool may carry UTF-8 names, YABA's own are escaped ASCII.
                            if (propBytes != null) metas[id] = loadPropertiesLenient(propBytes)
                        }
                    }
                }
                zip.closeEntry()
                ze = zip.nextEntryOrBadName()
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
                    name = m.getProperty("name")?.let(::repairMojibake) ?: id,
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
        val damagedItem = damaged?.let(::item)
        return SlotState(
            slotKey = slotKey,
            currentId = if (current != null) currentId else null,
            current = current,
            empty = empty,
            sentAt = sentAt,
            damagedId = damaged?.takeIf { damagedItem != null },
            bundledId = bundled,
            fallbackBellApplied = fallbackApplied,
            damaged = damagedItem,
            heldId = if (empty) null else currentId,
            setId = if (pending != null || empty) null else p.getProperty("$slotKey.set")?.takeIf { it.isNotBlank() },
            firstTouchedAt = p.getProperty("$slotKey.firstTouchedAt")?.toLongOrNull() ?: 0L,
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
            name = p.getProperty("name")?.takeIf { it.isNotBlank() }?.let(::repairMojibake) ?: id,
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

    /** YABA writes these with `Properties.store` (escaped ASCII); the lenient reader gives the same result. */
    private fun readProps(f: File): Properties = loadPropertiesLenient(f)

    private fun safeSlug(name: String): String =
        name.lowercase(Locale.ROOT)
            .replace(Regex("""[^a-z0-9äöüß_-]+"""), "_")
            .trim('_')
            .take(40)
            .ifBlank { "sound" }

    companion object {
        const val BELL_SLOT_KEY = "bell"
        const val ZIP_MANIFEST = "yaba-soundarchive.properties"
        const val NAMES_MARKER = "names.v2"
        const val SETS_MARKER = "sets.v1"

        /** The set id of "Alles auf S6 umstellen" (SoundPlan.S6). */
        private const val S6_SET_ID = "s6"

        fun slotKeyOf(slot: ClipSlot): String = slot.name.lowercase(Locale.ROOT)

        /** "F8:8A:5E:01:02:03" and "f88a5e010203" name the same bike. */
        fun macKey(mac: String): String = BellSlotStore.macKey(mac)
    }
}
