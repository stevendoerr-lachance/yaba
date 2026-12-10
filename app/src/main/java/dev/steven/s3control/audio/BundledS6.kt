package dev.steven.s3control.audio

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipInputStream

data class BundledS6Sound(
    val id: String,
    val name: String,
    val shortName: String,
    val seconds: Float,
    val sampleRate: Int,
    val bytes: Int,
    val soundId: Int?,
    val wave24: IntArray,
    val emoji: String,
    val isBell: Boolean,
    /** "S6" or "S3_ORIG" (the four original S3 sounds in the pack). */
    val sourceTag: String = "S6",
) {
    /** One of the four original S3 sounds in the pack ("S3 Original · Nebelhorn"), not an S6 sound. */
    val s3Original: Boolean get() = sourceTag == "S3_ORIG"

    /** CRC-32 of the VM_SOUND file: the pack names each entry by it, as the archive does. */
    val crc: Long? get() = id.toLongOrNull(16)

    override fun equals(other: Any?): Boolean =
        other is BundledS6Sound && id == other.id && name == other.name

    override fun hashCode(): Int = id.hashCode()
}

/**
 * Optional built-in VanMoof S6 sound pack (`assets/s6_sounds.zip`, populated at build time from
 * `dist/s6-pack/assets/`). When present in the APK, every S6 bell and system tone is available directly
 * inside the bell/clip choosers, as an instant 1-tap `VanMoof S6` Sound Set, and as a browsable catalog
 * in Klang-Archiv — without checking proprietary firmware audio into Git.
 */
object BundledS6 {
    private const val ASSET_NAME = "s6_sounds.zip"

    private val BELL_ORDER = listOf(
        "S3 Original · Nebelhorn",
        "S3 Original · Ping",
        "Bell Ping",
        "Bell Classic",
        "Bell Dingdong",
        "Bell Bramm",
        "Bell Laser",
        "Bell Flash",
        "Bell Cat",
        "Bell Quack",
    )

    @Volatile
    private var cachedCatalog: List<BundledS6Sound>? = null

    fun catalog(context: Context): List<BundledS6Sound> {
        cachedCatalog?.let { return it }
        synchronized(this) {
            cachedCatalog?.let { return it }
            val loaded = runCatching { loadCatalogFromAssets(context.applicationContext) }.getOrDefault(emptyList())
            cachedCatalog = loaded
            return loaded
        }
    }

    /**Splits [all] into `(featured, remaining)` tailored to [targetSoundId] (bell or one of the 5 [ClipSlot]s). */
    fun splitForTarget(
        all: List<BundledS6Sound>,
        targetSoundId: Int?,
    ): Pair<List<BundledS6Sound>, List<BundledS6Sound>> {
        if (all.isEmpty()) return emptyList<BundledS6Sound>() to emptyList()
        val bells = all.filter { it.isBell }
            .sortedBy { s -> BELL_ORDER.indexOfFirst { s.shortName.equals(it, ignoreCase = true) }.let { if (it < 0) 99 else it } }

        val slotMatches: List<BundledS6Sound> = when (targetSoundId) {
            null, ClipSlot.BELL_SOUND_ID -> emptyList()
            // A lock tone is short: after "Lock" the short control sounds, never a bell.
            ClipSlot.LOCK.soundId -> all.filter {
                it.soundId == ClipSlot.LOCK.soundId || it.shortName.lowercase(Locale.ROOT) in LOCK_FILL
            }.sortedBy { s ->
                LOCK_FILL.indexOf(s.shortName.lowercase(Locale.ROOT)).let { if (it < 0) 99 else it }
            }
            ClipSlot.UNLOCK.soundId -> all.filter {
                it.shortName.equals("Positive", ignoreCase = true) ||
                    it.shortName.equals("Findmy Success", ignoreCase = true) ||
                    it.shortName.equals("Lock", ignoreCase = true) ||
                    it.shortName.equals("Unlock Fail", ignoreCase = true)
            }
            ClipSlot.STARTUP.soundId -> all.filter {
                it.soundId == ClipSlot.STARTUP.soundId ||
                    it.shortName.equals("Startup", ignoreCase = true) ||
                    it.shortName.equals("Welcome", ignoreCase = true) ||
                    it.shortName.equals("Boot", ignoreCase = true)
            }.sortedBy {
                when (it.shortName.lowercase(Locale.ROOT)) {
                    "startup" -> 0
                    "welcome" -> 1
                    "boot" -> 2
                    else -> 3
                }
            }
            ClipSlot.SHUTDOWN.soundId -> all.filter {
                it.soundId == ClipSlot.SHUTDOWN.soundId ||
                    it.shortName.equals("Shutdown", ignoreCase = true) ||
                    it.shortName.equals("Sleep", ignoreCase = true)
            }
            ClipSlot.CHARGING.soundId -> all.filter {
                it.soundId == ClipSlot.CHARGING.soundId ||
                    it.shortName.equals("Charging", ignoreCase = true) ||
                    it.shortName.equals("Boost", ignoreCase = true)
            }
            else -> all.filter { it.soundId == targetSoundId }
        }

        // Bells fill the suggestions only where a bell fits (the bell place, the charging tone); a lock tone of 3 s is odd.
        val featured = (if (targetSoundId == ClipSlot.LOCK.soundId) slotMatches else slotMatches + bells).distinctBy { it.id }
        val featuredIds = featured.mapTo(HashSet()) { it.id }
        val remaining = all.filterNot { it.id in featuredIds }
        return featured to remaining
    }

    /** The lock place's suggestions after "Lock", in this order. */
    private val LOCK_FILL = listOf("lock", "code", "positive", "setting")

    data class S6SetPicks(
        val bell: BundledS6Sound,
        val slots: List<Pair<ClipSlot, BundledS6Sound>>,
    )

    /** Resolves the built-in 5/6-slot VanMoof S6 sound set (`Bell Ping` + `Lock` + `Positive` + `Startup` + `Shutdown` + `Charging`). */
    fun soundSetPicks(all: List<BundledS6Sound>): S6SetPicks? {
        if (all.isEmpty()) return null
        fun findShort(name: String) = all.firstOrNull { it.shortName.equals(name, ignoreCase = true) }
        val bell = findShort("Bell Ping") ?: all.firstOrNull { it.isBell } ?: return null
        val lock = findShort("Lock") ?: all.firstOrNull { it.soundId == ClipSlot.LOCK.soundId } ?: return null
        val unlock = findShort("Positive") ?: findShort("Findmy Success") ?: lock
        val startup = findShort("Startup") ?: all.firstOrNull { it.soundId == ClipSlot.STARTUP.soundId } ?: return null
        val shutdown = findShort("Shutdown") ?: all.firstOrNull { it.soundId == ClipSlot.SHUTDOWN.soundId } ?: return null
        val charging = findShort("Charging") ?: all.firstOrNull { it.soundId == ClipSlot.CHARGING.soundId }
        val slots = buildList {
            add(ClipSlot.LOCK to lock)
            add(ClipSlot.UNLOCK to unlock)
            add(ClipSlot.STARTUP to startup)
            add(ClipSlot.SHUTDOWN to shutdown)
            if (charging != null) add(ClipSlot.CHARGING to charging)
        }
        return S6SetPicks(bell = bell, slots = slots)
    }

    /** Extracts `entries/<id>.vms` into `cacheDir/s6_bundled/` on demand for instant `MediaPlayer` phone preview. */
    fun previewFile(context: Context, id: String): File? = runCatching {
        val clean = id.trim().lowercase(Locale.ROOT)
        val dir = File(context.applicationContext.cacheDir, "s6_bundled").apply { mkdirs() }
        val target = File(dir, "$clean.vms")
        if (target.isFile && target.length() > VmSound.HEADER_BYTES) return target
        val bytes = readEntryFromAssetZip(context.applicationContext, "entries/$clean.vms") ?: return null
        val tmp = File(dir, "$clean.vms.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
        target.takeIf { it.isFile }
    }.getOrNull()

    fun readVmSoundBytes(context: Context, id: String): ByteArray {
        val clean = id.trim().lowercase(Locale.ROOT)
        val cached = File(File(context.applicationContext.cacheDir, "s6_bundled"), "$clean.vms")
        if (cached.isFile && cached.length() > VmSound.HEADER_BYTES) return cached.readBytes()
        return readEntryFromAssetZip(context.applicationContext, "entries/$clean.vms")
            ?: error("Missing S6 sound $clean")
    }

    fun loadClip(context: Context, item: BundledS6Sound): Clip {
        val bytes = readVmSoundBytes(context, item.id)
        return ClipJobs.vmClip(context, bytes, item.name, sourceTag = item.sourceTag)
    }

    private fun loadCatalogFromAssets(context: Context): List<BundledS6Sound> =
        context.assets.open(ASSET_NAME).use { raw -> parseCatalog(raw) }

    /**
     * The catalog from the pack ZIP: every `entries/<id>.properties`, read as UTF-8 ([loadPropertiesLenient]; the
     * pack writes "S3 Original · Nebelhorn" in UTF-8, and reading it as Latin-1 showed "S3 Original Â· Nebelhorn").
     * Audio entries are skipped unread. Testable without a Context.
     */
    internal fun parseCatalog(zip: InputStream): List<BundledS6Sound> {
        val propsById = LinkedHashMap<String, Properties>()
        ZipInputStream(zip.buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (!entry.isDirectory && name.startsWith("entries/") && name.endsWith(".properties")) {
                    val id = name.substringAfterLast('/').removeSuffix(".properties").lowercase(Locale.ROOT)
                    readBoundedOrNull(zis, 64 * 1024)?.let { propsById[id] = loadPropertiesLenient(it) }
                }
                zis.closeEntry()
            }
        }
        return propsById.map { (id, p) ->
            val fullName = repairMojibake(p.getProperty("name")?.trim()?.ifEmpty { null } ?: "S6 · $id")
            val isS3Orig = fullName.startsWith("S3 Original", ignoreCase = true) || p.getProperty("sourceTag") == "S3_ORIG"
            val short = if (isS3Orig) fullName else fullName.removePrefix("S6 · ").removePrefix("S6 - ").trim()
            val seconds = p.getProperty("seconds")?.toFloatOrNull() ?: 0f
            val rate = p.getProperty("sampleRate")?.toIntOrNull() ?: 44_100
            val bytes = p.getProperty("bytes")?.toIntOrNull() ?: 0
            val soundId = p.getProperty("soundId")?.toIntOrNull()
            val wave = parseWave(p.getProperty("wave24"), 24)
            val isBell = short.startsWith("Bell ", ignoreCase = true) || (isS3Orig && soundId == ClipSlot.BELL_SOUND_ID)
            BundledS6Sound(
                id = id,
                name = fullName,
                shortName = short,
                seconds = seconds,
                sampleRate = rate,
                bytes = bytes,
                soundId = soundId,
                wave24 = wave,
                emoji = emojiFor(short, soundId),
                isBell = isBell,
                sourceTag = if (isS3Orig) "S3_ORIG" else "S6",
            )
        }.sortedWith(
            compareByDescending<BundledS6Sound> { it.isBell }
                .thenBy { s ->
                    if (s.isBell) {
                        BELL_ORDER.indexOfFirst { s.shortName.equals(it, ignoreCase = true) }.let { if (it < 0) 99 else it }
                    } else {
                        s.soundId ?: 999
                    }
                }
                .thenBy { it.shortName.lowercase(Locale.ROOT) },
        )
    }

    private fun readEntryFromAssetZip(context: Context, wantPath: String): ByteArray? {
        context.assets.open(ASSET_NAME).use { raw ->
            ZipInputStream(raw.buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory && entry.name == wantPath) {
                        return zis.readBytes()
                    }
                    zis.closeEntry()
                }
            }
        }
        return null
    }

    private fun parseWave(csv: String?, cols: Int): IntArray {
        if (csv.isNullOrBlank()) return IntArray(cols) { 0b0001000 }
        val parts = csv.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (parts.size == cols) return parts.toIntArray()
        return IntArray(cols) { idx -> parts.getOrElse(idx) { 0b0001000 } }
    }

    /** The emoji of a pack sound by its short name ("Bell Cat", "Lock", "Nebelhorn"). */
    internal fun emojiFor(shortName: String, soundId: Int?): String {
        val low = shortName.lowercase(Locale.ROOT)
        return when {
            "nebelhorn" in low || "ship" in low -> "🚢"
            "cat" in low -> "🐱"
            "quack" in low -> "🦆"
            "ping" in low -> "🛎️"
            "bramm" in low -> "📯"
            "laser" in low || "flash" in low -> "⚡"
            "bell" in low -> "🔔"
            "welcome" in low -> "👋"
            "lock" in low && "unlock" !in low -> "🔒"
            "unlock" in low || "positive" in low -> "🔓"
            "startup" in low || "boot" in low || "charging" in low || "boost" in low -> "⚡"
            "shutdown" in low || "sleep" in low -> "💤"
            "findmy" in low || "locate" in low -> "📍"
            "alarm" in low || "crash" in low -> "🚨"
            "nav " in low -> "🧭"
            soundId == 0x0C -> "🔒"
            soundId == 0x0D -> "🔓"
            soundId == 0x11 -> "💤"
            else -> "🎛️"
        }
    }
}
