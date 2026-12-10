package dev.steven.s3control.audio

import dev.steven.s3control.ble.SOUNDS

/*
 * One emoji per sound, everywhere in Klang (UX 1.2 section 6.14; the owner asked for them, BRAND Don't 8 names the
 * exception). The fix for "The Hub Chime" showing a generic speaker: archive entries adopted from older versions carry
 * bundled ids that the public code no longer has. They are only strings here; no audio for them is in the repo.
 */

/** Bundled bells that older versions shipped and that are gone now, with the emoji they had. */
internal val RETIRED_BELL_EMOJI: Map<String, String> = mapOf("HUB" to "🔞", "ORIGINAL_LOUD" to "💥")

/** The retired bundled bell a file of the owner's is, by its name ("The Hub Chime"), so it keeps its emoji. */
internal fun retiredBellId(name: String): String? = when (name.trim().lowercase()) {
    "the hub chime", "hub chime" -> "HUB"
    else -> null
}

/** The fallback when nothing else is known about a sound. */
internal const val GENERIC_SOUND_EMOJI = "🔊"

/**
 * The emoji of a stored sound, first match wins: a [BundledBell] by id, a retired bundled bell by id, the S6 or
 * S3-original catalog emoji (source tag "S6" or "S3_ORIG", or a repaired name starting "S6 · " / "S3 Original"), the
 * bike's own sound by [soundId], else a speaker.
 */
fun soundEmoji(bundledId: String?, soundId: Int?, kind: ArchiveKind?, sourceTag: String?, name: String): String {
    if (bundledId != null) {
        BundledBell.entries.firstOrNull { it.name == bundledId }?.let { return it.emoji }
        RETIRED_BELL_EMOJI[bundledId]?.let { return it }
    }
    if (bundledId == null) retiredBellId(name)?.let { id -> RETIRED_BELL_EMOJI[id]?.let { return it } }
    if (nameOrigin(name, sourceTag) != NameOrigin.OTHER) {
        return BundledS6.emojiFor(s6ShortName(name), soundId)
    }
    if (soundId != null) SOUNDS.firstOrNull { it.id == soundId }?.emoji?.let { return it }
    return GENERIC_SOUND_EMOJI
}

/** [soundEmoji] of an archived sound. */
fun soundEmoji(item: ArchiveItem): String =
    soundEmoji(item.bundledId, item.soundId ?: item.dumpSlot, item.kind, item.sourceTag, item.name)

/** The emoji of a place's factory tone: the bike's own sound for that id. */
fun factoryEmoji(place: SoundPlace): String =
    SOUNDS.firstOrNull { it.id == place.soundId }?.emoji ?: GENERIC_SOUND_EMOJI
