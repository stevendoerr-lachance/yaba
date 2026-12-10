package dev.steven.s3control.audio

/*
 * The six places in the bike YABA can fill (UX 1.2 section 6.3): the custom bell 0x18 and the five clip slots. One
 * name per place everywhere in Klang. Pure: what a place holds, whether its factory tone can come back, and the board
 * row that says so.
 */

/** A place in the bike that YABA can fill, in the board's order (the queue sends in this order too). */
enum class SoundPlace(val soundId: Int, val clip: ClipSlot?, val slotKey: String) {
    BELL(ClipSlot.BELL_SOUND_ID, null, SoundArchive.BELL_SLOT_KEY),
    LOCK(0x0C, ClipSlot.LOCK, "lock"),
    UNLOCK(0x0D, ClipSlot.UNLOCK, "unlock"),
    STARTUP(0x10, ClipSlot.STARTUP, "startup"),
    SHUTDOWN(0x11, ClipSlot.SHUTDOWN, "shutdown"),
    CHARGING(0x12, ClipSlot.CHARGING, "charging"),
    ;

    companion object {
        fun forSoundId(soundId: Int?): SoundPlace? = entries.firstOrNull { it.soundId == soundId }
    }
}

/** What a place holds now, as far as YABA knows (the bike cannot read a sound back). */
sealed interface PlaceContent {
    /** The sound it left the factory with. */
    data object Factory : PlaceContent

    /** A sound YABA sent in full. [setId]: the Klangbild it came with. */
    data class Yaba(val item: ArchiveItem, val sentAt: Long, val setId: String?) : PlaceContent

    /** A transfer broke off after the bike erased the place: probably silent ([SlotState.empty]). */
    data class Silent(val interrupted: ArchiveItem?) : PlaceContent

    /** A sound YABA sent in full whose file was deleted from the archive since. Not factory any more. */
    data class Missing(val id: String, val sentAt: Long, val setId: String?) : PlaceContent
}

/** Where a copy of a factory tone comes from; this is also the priority. */
enum class CopySource { DUMP, PACK, RECORDED }

/** A copy of a place's factory tone on this phone: an archive item or a pack entry. */
data class FactoryCopy(val source: CopySource, val item: ArchiveItem?, val pack: BundledS6Sound?, val atMillis: Long)

/** Whether a place's factory tone can come back: ● gesichert, ◇ ungesichert, ○ nicht mehr da. */
enum class FactoryStatus { SECURED, UNSECURED, GONE }

data class PlaceView(
    val place: SoundPlace,
    val content: PlaceContent,
    val copy: FactoryCopy?,
    val status: FactoryStatus,
    /** The place's step while a queue runs or waits after a failure; null otherwise. */
    val step: QueueStep?,
    /**
     * When YABA first wrote to the place (null while it is factory). A microphone copy made after this holds YABA's
     * sound, not the factory tone; every later question about the copy (the delete dialog) asks with this same time.
     */
    val overwrittenSince: Long? = null,
    /**
     * The id of the pack's S3 original for this place, also when a flash dump outranks it as [copy] (then
     * [FactoryCopy.pack] is null); null without the pack or for a place the pack has no original for.
     */
    val packOriginalId: String? = null,
)

object Places {
    fun content(slot: SlotState): PlaceContent {
        val current = slot.current
        val held = slot.heldId
        return when {
            slot.empty -> PlaceContent.Silent(slot.damaged)
            current != null -> PlaceContent.Yaba(current, slot.sentAt, slot.setId)
            held != null -> PlaceContent.Missing(held, slot.sentAt, slot.setId)
            else -> PlaceContent.Factory
        }
    }

    /**
     * The best copy of [place]'s factory tone: an exact one from a flash dump, else the S3 original in the pack
     * (sourceTag S3_ORIG and the place's sound id; for the bell the one named Nebelhorn), else a microphone recording
     * of this bike (or of no particular bike). [overwrittenSince]: when YABA first wrote to the place; a recording made
     * after that holds YABA's sound, not the factory tone, and does not count.
     *
     * A dump clip belongs to the place it was cut from ([ArchiveItem.dumpSlot]), not to the place it was last sent to:
     * see [isDumpOf].
     */
    fun factoryCopy(
        place: SoundPlace,
        items: List<ArchiveItem>,
        mac: String?,
        pack: List<BundledS6Sound>,
        overwrittenSince: Long? = null,
    ): FactoryCopy? {
        items.filter { isDumpOf(it, place) }
            .maxByOrNull { it.firstSeenAt }
            ?.let { return FactoryCopy(CopySource.DUMP, it, null, it.firstSeenAt) }
        packOriginal(place, pack)?.let { return FactoryCopy(CopySource.PACK, null, it, 0L) }
        val wantMac = mac?.takeIf { it.isNotBlank() }?.let(SoundArchive::macKey)
        items.filter { item ->
            item.kind == ArchiveKind.RECORDED && item.soundId == place.soundId &&
                (wantMac == null || item.mac == null || SoundArchive.macKey(item.mac) == wantMac) &&
                (overwrittenSince == null || overwrittenSince <= 0L || item.firstSeenAt < overwrittenSince)
        }.maxByOrNull { it.firstSeenAt }
            ?.let { return FactoryCopy(CopySource.RECORDED, it, null, it.firstSeenAt) }
        return null
    }

    /**
     * True when [item] is the flash-dump clip of [place]: by the slot it was cut from. Its sound id says only where it
     * was last sent, so it counts only for an older entry without a dump slot.
     */
    fun isDumpOf(item: ArchiveItem, place: SoundPlace): Boolean =
        item.kind == ArchiveKind.DUMP &&
            (item.dumpSlot == place.soundId || (item.dumpSlot == null && item.soundId == place.soundId))

    /** The pack's original S3 sound for [place] (BELL: "S3 Original · Nebelhorn", not "Ping"), or null. */
    fun packOriginal(place: SoundPlace, pack: List<BundledS6Sound>): BundledS6Sound? =
        pack.firstOrNull { s ->
            s.s3Original && s.soundId == place.soundId &&
                (place != SoundPlace.BELL || s6ShortName(s.name).equals("Nebelhorn", ignoreCase = true))
        }

    /** A copy exists: SECURED. Factory without a copy: UNSECURED. Anything else without a copy: GONE. */
    fun status(content: PlaceContent, copy: FactoryCopy?): FactoryStatus = when {
        copy != null -> FactoryStatus.SECURED
        content is PlaceContent.Factory -> FactoryStatus.UNSECURED
        else -> FactoryStatus.GONE
    }

    /**
     * True when [view]'s place sounds like the factory: untouched, or its factory copy was sent back ("Werkstöne
     * zurückholen" stores its sends with the set id "factory": a microphone copy goes to the bike converted, under a new
     * CRC, so only the set id still says where it came from). Otherwise the sound counts by where it comes from, never
     * by the sound id of its archive entry: that id follows the last place the entry was sent to, so an S3 original or a
     * dump clip of another place sent here is not this place's factory tone.
     */
    fun holdsFactory(view: PlaceView): Boolean {
        val content = view.content
        if (content is PlaceContent.Factory) return true
        if (content !is PlaceContent.Yaba) return false
        if (content.setId == SoundPlan.FACTORY) return true
        val item = content.item
        if (view.copy?.item?.id == item.id) return true
        if (view.copy?.pack?.id == item.id) return true
        if (view.packOriginalId != null && view.packOriginalId == item.id) return true
        return isDumpOf(item, view.place)
    }

    /** The queue's step for [place] while a queue runs or waits after a failure. */
    fun step(queue: SoundQueueState, place: SoundPlace): QueueStep? = when (queue) {
        is SoundQueueState.Running -> queue.steps.firstOrNull { it.place == place }
        is SoundQueueState.Failed -> queue.steps.firstOrNull { it.place == place }
        else -> null
    }

    fun views(
        slots: Map<SoundPlace, SlotState>,
        items: List<ArchiveItem>,
        mac: String?,
        pack: List<BundledS6Sound>,
        queue: SoundQueueState,
    ): List<PlaceView> = SoundPlace.entries.map { place ->
        val slot = slots[place] ?: SlotState(place.slotKey, null, null, empty = false, sentAt = 0L)
        val content = content(slot)
        val since = when {
            content is PlaceContent.Factory -> null
            slot.firstTouchedAt > 0L -> slot.firstTouchedAt
            slot.sentAt > 0L -> slot.sentAt
            else -> null
        }
        val copy = factoryCopy(place, items, mac, pack, since)
        PlaceView(place, content, copy, status(content, copy), step(queue, place), since, packOriginal(place, pack)?.id)
    }

    /** [views] with the queue steps of [queue] laid over views computed earlier (no disk access). */
    fun withQueue(views: List<PlaceView>, queue: SoundQueueState): List<PlaceView> =
        views.map { it.copy(step = step(queue, it.place)) }
}
