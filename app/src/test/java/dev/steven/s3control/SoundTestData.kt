package dev.steven.s3control

import dev.steven.s3control.audio.ArchiveItem
import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.BundledS6Sound
import dev.steven.s3control.audio.SlotState
import dev.steven.s3control.audio.SoundPlace
import java.io.File

/** Small builders for the Klang model tests: no audio, only the metadata the pure code reads. */
internal object SoundTestData {
    fun item(
        id: String,
        kind: ArchiveKind,
        soundId: Int? = null,
        name: String = id,
        mac: String? = null,
        dumpSlot: Int? = null,
        sourceTag: String? = null,
        firstSeenAt: Long = 1_000L,
        lastSentAt: Long = 0L,
        bundledId: String? = null,
        seconds: Float = 1f,
    ) = ArchiveItem(
        id = id, name = name, kind = kind, file = File("$id.vms"), isVmSound = true, seconds = seconds, sampleRate = 44_100,
        bytes = 1_000, wave24 = IntArray(24) { 8 }, wave36 = IntArray(36) { 8 }, soundId = soundId, dumpSlot = dumpSlot,
        bundledId = bundledId, mac = mac, sourceTag = sourceTag, firstSeenAt = firstSeenAt, lastSentAt = lastSentAt,
    )

    fun s6(id: String, name: String, soundId: Int?, tag: String = "S6", bell: Boolean = false, seconds: Float = 1f) = BundledS6Sound(
        id = id, name = name, shortName = if (tag == "S3_ORIG") name else name.removePrefix("S6 · "), seconds = seconds, sampleRate = 44_100,
        bytes = 50_000, soundId = soundId, wave24 = IntArray(24) { 8 }, emoji = "🔔", isBell = bell, sourceTag = tag,
    )

    /** A pack like the owner's: the six set picks plus the two S3 originals for 0x18 and the one for 0x0D. */
    val pack = listOf(
        s6("b97aa41f", "S3 Original · Nebelhorn", 0x18, "S3_ORIG", bell = true),
        s6("d5147029", "S3 Original · Ping", 0x18, "S3_ORIG", bell = true),
        s6("1cd52f8e", "S3 Original · Positive", 0x0D, "S3_ORIG"),
        s6("4b382830", "S6 · Bell Ping", 0x18, bell = true),
        s6("4d9895a1", "S6 · Lock", 0x0C),
        s6("b7f454aa", "S6 · Positive", 0x03),
        s6("c969d6a6", "S6 · Startup", 0x10),
        s6("0254be60", "S6 · Shutdown", 0x11),
        s6("a6aeb6bb", "S6 · Charging", 0x12),
    )

    fun factory(place: SoundPlace) = SlotState(place.slotKey, null, null, empty = false, sentAt = 0L)

    fun yaba(place: SoundPlace, item: ArchiveItem, setId: String? = null, sentAt: Long = 5_000L, firstTouchedAt: Long = 0L) =
        SlotState(place.slotKey, item.id, item, empty = false, sentAt = sentAt, heldId = item.id, setId = setId, firstTouchedAt = firstTouchedAt)

    fun silent(place: SoundPlace, interrupted: ArchiveItem?) =
        SlotState(place.slotKey, null, null, empty = true, sentAt = 0L, damagedId = interrupted?.id, damaged = interrupted)

    fun missing(place: SoundPlace, id: String) =
        SlotState(place.slotKey, null, null, empty = false, sentAt = 5_000L, heldId = id)
}
