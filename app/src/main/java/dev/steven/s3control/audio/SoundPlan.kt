package dev.steven.s3control.audio

import android.net.Uri

/*
 * What a send changes (UX 1.2 sections 6.7, 6.9, 6.13): one place from Tonwahl, or several from a plan sheet
 * ("Alles auf S6 umstellen", a Klangbild, "Werkstöne zurückholen"). Pure: every check happens here, the queue runs it.
 */

/** Where a new sound for a place comes from. */
sealed interface SoundSource {
    data class Bundled(val bell: BundledBell) : SoundSource
    data class S6(val sound: BundledS6Sound) : SoundSource
    data class Archived(val id: String) : SoundSource
    data class Picked(val uri: Uri, val name: String) : SoundSource
    data class Synth(val family: SoundSetFamily, val place: SoundPlace) : SoundSource
    data class Factory(val copy: FactoryCopy) : SoundSource
}

/** One place and its new sound. [name]: the name the clip is stored under (the S6 pack name for S6 sounds). */
data class SlotChange(val place: SoundPlace, val source: SoundSource, val name: String)

/** [id]: "slot:<PLACE>" for a single send from Tonwahl, else the plan id (s6, factory, crystal, analog, gracht). */
data class SoundPlan(val id: String, val changes: List<SlotChange>, val setId: String? = null) {
    companion object {
        const val S6 = "s6"
        const val FACTORY = "factory"
        const val SECURE = "secure"
        fun slotId(place: SoundPlace) = "slot:${place.name}"
    }
}

/** What happens at the moment a sound is about to go to a place. */
enum class SlotCheck {
    /** The place holds exactly this sound already: nothing to send. */
    SAME,
    /** The place holds a sound YABA sent: it stays in the archive, send at once. */
    YABA_SOUND,
    /** The place is probably silent: send at once. */
    SILENT,
    /** Factory tone with an exact copy (flash dump or pack): send at once. */
    FACTORY_EXACT_COPY,
    /** Factory tone with only a microphone copy: the light overwrite step. */
    FACTORY_RECORDED_COPY,
    /** Factory tone without any copy: the full overwrite step, recording offered first. */
    FACTORY_NO_COPY,
}

object SoundPlans {
    /**
     * The check for [change] against what its place holds ([view]). [newCrc]: CRC-32 of the converted new sound, when
     * known; [packOriginalCrc]: CRC-32 of the pack's S3 original for the place. Identical sounds are SAME (also a
     * factory place whose pack original equals the new sound).
     */
    fun check(change: SlotChange, view: PlaceView, newCrc: Long?, packOriginalCrc: Long?): SlotCheck {
        val content = view.content
        if (newCrc != null) {
            val currentCrc = when (content) {
                is PlaceContent.Yaba -> content.item.id.toLongOrNull(16)
                is PlaceContent.Missing -> content.id.toLongOrNull(16)
                else -> null
            }
            if (currentCrc != null && currentCrc == newCrc) return SlotCheck.SAME
            if (content is PlaceContent.Factory && packOriginalCrc != null && packOriginalCrc == newCrc) return SlotCheck.SAME
        }
        return when (content) {
            is PlaceContent.Yaba, is PlaceContent.Missing -> SlotCheck.YABA_SOUND
            is PlaceContent.Silent -> SlotCheck.SILENT
            PlaceContent.Factory -> when (view.copy?.source) {
                CopySource.DUMP, CopySource.PACK -> SlotCheck.FACTORY_EXACT_COPY
                CopySource.RECORDED -> SlotCheck.FACTORY_RECORDED_COPY
                null -> SlotCheck.FACTORY_NO_COPY
            }
        }
    }

    /** True when the check means the factory tone goes without an exact copy (the warning cases). */
    fun losesFactory(check: SlotCheck): Boolean =
        check == SlotCheck.FACTORY_NO_COPY || check == SlotCheck.FACTORY_RECORDED_COPY

    /** "Alles auf S6 umstellen": the pack's bell and five (or four) tones, set id "s6". Null without a pack. */
    fun s6(catalog: List<BundledS6Sound>): SoundPlan? {
        val picks = BundledS6.soundSetPicks(catalog) ?: return null
        val changes = buildList {
            add(SlotChange(SoundPlace.BELL, SoundSource.S6(picks.bell), picks.bell.name))
            picks.slots.forEach { (slot, sound) ->
                val place = SoundPlace.entries.first { it.clip == slot }
                add(SlotChange(place, SoundSource.S6(sound), sound.name))
            }
        }.sortedBy { it.place.ordinal }
        return SoundPlan(SoundPlan.S6, changes, setId = SoundPlan.S6)
    }

    /** A YABA Klangbild: the bell and four tones, the charging tone stays. [name]: what the clips are stored as. */
    fun synth(family: SoundSetFamily, name: String = family.id.replaceFirstChar { it.uppercaseChar() }): SoundPlan {
        val places = listOf(SoundPlace.BELL, SoundPlace.LOCK, SoundPlace.UNLOCK, SoundPlace.STARTUP, SoundPlace.SHUTDOWN)
        return SoundPlan(family.id, places.map { SlotChange(it, SoundSource.Synth(family, it), name) }, setId = family.id)
    }

    /**
     * "Werkstöne zurückholen": every place that does not sound like the factory and has a copy gets it back. Returns
     * the plan and the places without any copy (they stay as they are).
     */
    fun factory(views: List<PlaceView>): Pair<SoundPlan, List<SoundPlace>> {
        val changes = ArrayList<SlotChange>()
        val unavailable = ArrayList<SoundPlace>()
        for (view in views) {
            if (Places.holdsFactory(view)) continue
            val copy = view.copy
            if (copy == null) {
                unavailable += view.place
            } else {
                val name = copy.item?.name ?: copy.pack?.name ?: view.place.name
                changes += SlotChange(view.place, SoundSource.Factory(copy), name)
            }
        }
        // The set id marks the sends as factory tones: a converted microphone copy has a CRC of its own.
        return SoundPlan(SoundPlan.FACTORY, changes.sortedBy { it.place.ordinal }, setId = SoundPlan.FACTORY) to unavailable
    }

    /**
     * True when [view]'s place already holds what [change] would send: it came with the plan's [setId], or it is the
     * very same file (an S6 sound by CRC, also when it was sent without a set id, by YABA 1.1.5 for example).
     */
    fun holds(change: SlotChange, view: PlaceView, setId: String?): Boolean {
        val content = view.content
        val heldSet = when (content) {
            is PlaceContent.Yaba -> content.setId
            is PlaceContent.Missing -> content.setId
            else -> null
        }
        if (setId != null && heldSet == setId) return true
        val crc = (change.source as? SoundSource.S6)?.sound?.crc ?: return false
        val heldId = when (content) {
            is PlaceContent.Yaba -> content.item.id
            is PlaceContent.Missing -> content.id
            else -> null
        } ?: return false
        return heldId.toLongOrNull(16) == crc
    }

    /** How many places of [plan] already hold their sound ([holds]): the „Am Bike“ badge and the hidden S6 button. */
    fun holding(plan: SoundPlan, views: List<PlaceView>): Int = plan.changes.count { ch ->
        views.firstOrNull { it.place == ch.place }?.let { holds(ch, it, plan.setId) } == true
    }

    /** "Werkstöne sichern": the places that still hold their factory tone and have no copy, ready to record. */
    fun secure(views: List<PlaceView>): List<SoundPlace> =
        views.filter { it.content is PlaceContent.Factory && it.copy == null }.map { it.place }

    /** Places in [views] whose factory tone is gone for good (overwritten or silent, no copy). */
    fun lost(views: List<PlaceView>): List<SoundPlace> =
        views.filter { it.status == FactoryStatus.GONE }.map { it.place }
}
