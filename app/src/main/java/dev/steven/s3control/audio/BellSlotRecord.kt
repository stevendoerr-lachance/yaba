package dev.steven.s3control.audio

import android.content.Context
import java.io.File
import java.util.Locale
import java.util.Properties

/**
 * What the bike's custom bell slot (the one "Nebelhorn" plays) holds, as far as YABA sent it: the bike cannot
 * read a sound back, so this is the only record of it. Kept per bike (by MAC), replaced by every complete upload
 * and dropped when a transfer broke off after the bike had erased the slot.
 */
class BellSlotRecord(
    /** The name the owner saw when sending: the file name or the bundled bell's name. */
    val name: String,
    /** [BundledBell] enum name when a bundled bell was sent, else null. */
    val bundledId: String?,
    val seconds: Float,
    /** Waveform columns (7-bit masks, top row = bit 0), as the matrix draws them; null if unknown. */
    val wave: IntArray?,
    /** When the transfer completed (epoch ms). */
    val sentAt: Long,
    /** The id of the copy of the file on this phone (the archive entry; `bellslot/kept/<id>.vms` up to 1.1.5), or null. */
    val keptId: String? = null,
    /** "S6", "S3_ORIG", "CC0" or null: where the sound came from, for its emoji and display name. */
    val sourceTag: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        other is BellSlotRecord && name == other.name && bundledId == other.bundledId && seconds == other.seconds &&
            (wave?.contentEquals(other.wave) ?: (other.wave == null)) && sentAt == other.sentAt && keptId == other.keptId

    override fun hashCode(): Int =
        listOf(name, bundledId, seconds, wave?.contentHashCode(), sentAt, keptId).hashCode()

    companion object {
        /** Null when the properties do not describe a record (missing name or date). */
        fun fromProperties(p: Properties): BellSlotRecord? {
            val name = p.getProperty("name")?.takeIf { it.isNotBlank() }?.let(::repairMojibake) ?: return null
            val sentAt = p.getProperty("sentAt")?.toLongOrNull() ?: return null
            val wave = p.getProperty("wave")?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
                ?.takeIf { it.isNotEmpty() }?.toIntArray()
            return BellSlotRecord(
                name = name,
                bundledId = p.getProperty("bundled")?.takeIf { it.isNotBlank() },
                seconds = p.getProperty("seconds")?.toFloatOrNull() ?: 0f,
                wave = wave,
                sentAt = sentAt,
                keptId = p.getProperty("kept")?.takeIf { it.isNotBlank() },
            )
        }
    }
}

/**
 * The custom-bell store of YABA up to 1.1.5, read-only since 1.2: `files/bellslot/bikes/<mac>.properties` holds each
 * bike's [BellSlotRecord], `files/bellslot/kept/<crc>.vms` (plus a properties file) the bell files that arrived in
 * full. [SoundArchive.adoptLegacyIfNeeded] takes both over once; the app still reads a bike's record ([load]) as a
 * fallback and drops it when a bell transfer broke off after the erase ([clear]). Nothing writes here any more.
 */
class BellSlotStore(private val root: File) {
    constructor(context: Context) : this(File(context.filesDir, "bellslot"))

    private val bikes get() = File(root, "bikes")

    private fun bikeFile(mac: String) = File(bikes, macKey(mac) + ".properties")

    fun load(mac: String): BellSlotRecord? = BellSlotRecord.fromProperties(loadPropertiesLenient(bikeFile(mac)))

    /** The slot no longer holds what the record says (a transfer broke off after the erase). */
    fun clear(mac: String) {
        bikeFile(mac).delete()
    }

    companion object {
        /** "F8:8A:5E:01:02:03" and "f88a5e010203" name the same file. */
        fun macKey(mac: String): String = mac.filter { it.isLetterOrDigit() }.lowercase(Locale.ROOT)
    }
}
