package dev.steven.s3control

import android.content.Context
import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.BellConverter
import dev.steven.s3control.audio.BundledS6
import dev.steven.s3control.audio.BundledS6Sound
import dev.steven.s3control.audio.ClipSlot
import dev.steven.s3control.audio.QueueStep
import dev.steven.s3control.audio.SlotChange
import dev.steven.s3control.audio.SoundArchive
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.SoundPlan
import dev.steven.s3control.audio.SoundPlans
import dev.steven.s3control.audio.SoundQueueState
import dev.steven.s3control.audio.SoundSetFamily
import dev.steven.s3control.audio.SoundSource
import dev.steven.s3control.audio.StepState
import dev.steven.s3control.audio.VmSound
import dev.steven.s3control.data.BikeCredentials
import dev.steven.s3control.ui.Destination
import dev.steven.s3control.ui.LinkPaths
import dev.steven.s3control.ui.ShellLink
import java.io.File
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Debug only: the Klang demos of UX 1.2 section 8. Every sound here is synthesised at run time (short sine bursts wrapped
 * by [BellConverter], or YABA's own Klangbilder); no audio file is in the repo. With a pack build (-Pyaba.private=true)
 * the S6 set comes from the pack on the device, never from git.
 *
 * Each mode starts from a clean demo bike: its place record (the demo MAC's slot file, demo data only) is reset and the
 * demo's own synthesised entries are taken out of the archive again (found by their CRC, so nothing else is touched).
 * Then the mode seeds what it shows and returns the link that opens it.
 */
internal object DemoKlang {
    val MODES = setOf(
        "klang_tones", "klang_hub", "klang_mojibake", "klang_bell_sheet", "klang_lock_sheet", "klang_overwrite",
        "klang_s6_plan", "klang_queue", "klang_queue_failed", "klang_sets", "klang_archive", "klang_all",
    )

    private const val RATE = 22_050

    /** „The Hub Chime“: the bundled bell id an older YABA stored, which no longer exists in the code (icon 🔞). */
    private val hub by lazy { burst(660.0, 0.5, overtone = 0.5) }

    /** The other retired bundled bell (icon 💥). */
    private val originalLoud by lazy { burst(523.0, 0.7, overtone = 0.8) }

    /** A stand-in for the S6 bell YABA sent as part of the S6 set (klang_tones). */
    private val s6Bell by lazy { burst(988.0, 0.45, overtone = 0.25) }

    /** The microphone copy of the factory lock tone. */
    private val lockTake by lazy { burst(880.0, 0.4, overtone = 0.2) }

    /** What overwrote the shutdown tone, no copy of the factory tone left. */
    private val shutdownSent by lazy { burst(330.0, 0.55, overtone = 0.4) }

    /** Stand-ins for the S6 sounds of the failed queue (klang_queue_failed): bell, lock, unlock, the broken startup. */
    private val queueTones by lazy {
        listOf(burst(1318.5, 0.35, 0.25), burst(1046.5, 0.25, 0.2), burst(1174.7, 0.25, 0.2), burst(784.0, 0.5, 0.3))
    }

    /** The charging tone whose transfer broke off (the place is probably silent). */
    private val chargingBroken by lazy { burst(392.0, 0.6, overtone = 0.3) }

    /** Imported under a broken name (UTF-8 read as Latin-1). */
    private val mojibakePower by lazy { burst(740.0, 0.3, overtone = 0.2) }
    private val mojibakeFoghorn by lazy { burst(220.0, 1.2, overtone = 0.6) }

    /** YABA's own Klangbild, as the sets page sends it. */
    private val crystal by lazy { SoundSetFamily.CRYSTAL.synthesize("Kristall", "Klingel", slotLabel = { it.name }) }

    private val mojibakePowerName = "S6 Â· Power2"
    private val mojibakeFoghornName = "S3 Original Â· Nebelhorn"

    /** Seeds [mode] and returns the link that opens it. The microphone take carries the place name, as SoundRun stores it. */
    fun seed(context: Context, graph: AppGraph, bike: BikeCredentials, mode: String): ShellLink {
        val archive = graph.soundArchive
        val mac = bike.normalizedMac
        reset(archive, mac, legacy = legacySeeds())
        graph.soundQueue.demo(null)
        val catalog = runCatching { BundledS6.catalog(context) }.getOrDefault(emptyList())
        val lockName = context.getString(R.string.core_sound_lock)
        fun link(path: String) = ShellLink(Destination.SOUND, path)
        return when (mode) {
            "klang_tones" -> {
                tonesBoard(archive, bike, lockName)
                link(LinkPaths.SOUND_TONES)
            }
            "klang_hub" -> {
                hubBell(archive, bike)
                archive.store(originalLoud, "Original (laut)", ArchiveKind.SENT, soundId = ClipSlot.BELL_SOUND_ID, bundledId = "ORIGINAL_LOUD", mac = mac, bikeName = bike.name, sentAtMillis = System.currentTimeMillis() - 40L * 86_400_000L)
                link(LinkPaths.SOUND_BELL)
            }
            "klang_mojibake" -> {
                archive.store(mojibakePower, mojibakePowerName, ArchiveKind.IMPORTED)
                archive.store(mojibakeFoghorn, mojibakeFoghornName, ArchiveKind.IMPORTED, soundId = ClipSlot.BELL_SOUND_ID)
                link(LinkPaths.SOUND_ARCHIVE)
            }
            "klang_bell_sheet" -> {
                tonesBoard(archive, bike, lockName)
                link(LinkPaths.SOUND_SLOT + SoundPlace.BELL.name)
            }
            "klang_lock_sheet" -> {
                tonesBoard(archive, bike, lockName)
                link(LinkPaths.SOUND_SLOT + SoundPlace.LOCK.name + "?pick=" + lockPick(catalog))
            }
            "klang_overwrite" -> {
                // Sperrton still factory and without any copy: the full overwrite step.
                hubBell(archive, bike)
                link(LinkPaths.SOUND_SLOT + SoundPlace.LOCK.name + "?pick=" + lockPick(catalog) + "&step=overwrite")
            }
            "klang_s6_plan" -> {
                // The bell holds „The Hub Chime“, the lock tone has a microphone copy; with the pack the unlock tone has
                // its S3 original. Startton, Abschaltton and Ladeton have no copy: three places the plan warns about.
                hubBell(archive, bike)
                archive.store(lockTake, lockName, ArchiveKind.RECORDED, soundId = ClipSlot.LOCK.soundId, mac = mac, bikeName = bike.name, firmware = "1.9.3")
                link(LinkPaths.SOUND_PLAN + SoundPlan.S6)
            }
            "klang_queue" -> {
                hubBell(archive, bike)
                graph.soundQueue.demo(queueRunning(catalog))
                link(LinkPaths.SOUND_TONES)
            }
            "klang_queue_failed" -> {
                queueFailedBoard(archive, bike, catalog)
                graph.soundQueue.demo(queueFailed(catalog))
                link(LinkPaths.SOUND_TONES)
            }
            "klang_sets" -> {
                setOnBike(context, archive, bike, catalog)
                link(LinkPaths.SOUND_SETS)
            }
            "klang_archive" -> {
                archiveGroups(archive, bike, lockName)
                link(LinkPaths.SOUND_ARCHIVE)
            }
            "klang_all" -> {
                hubBell(archive, bike)
                link(LinkPaths.SOUND_ALL)
            }
            else -> link(LinkPaths.SOUND_TONES)
        }
    }

    /** Every other mode: the queue shows its live state again. */
    fun leave(graph: AppGraph) {
        graph.soundQueue.demo(null)
    }

    // --- The places ----------------------------------------------------------------------------------------------

    /**
     * klang_tones: BELL holds a YABA sound of the S6 set; LOCK factory with a microphone copy; UNLOCK factory (its S3
     * original with the pack, else no copy); STARTUP factory without copy; SHUTDOWN overwritten without copy; CHARGING
     * silent (a transfer broke off after the first block).
     */
    private fun tonesBoard(archive: SoundArchive, bike: BikeCredentials, lockName: String) {
        val mac = bike.normalizedMac
        sendTo(archive, bike, SoundPlace.BELL, s6Bell, "S6 · Bell Ping", sourceTag = "S6", setId = SoundPlan.S6, daysAgo = 3)
        archive.store(lockTake, lockName, ArchiveKind.RECORDED, soundId = ClipSlot.LOCK.soundId, mac = mac, bikeName = bike.name, firmware = "1.9.3")
        sendTo(archive, bike, SoundPlace.SHUTDOWN, shutdownSent, "Glasklang", daysAgo = 12)
        val broken = archive.store(chargingBroken, "Ladeklang", ArchiveKind.SENT, soundId = SoundPlace.CHARGING.soundId, mac = mac, bikeName = bike.name)
        archive.markSlotTouched(mac, SoundPlace.CHARGING.slotKey, broken.id)
        archive.finishSlotTransfer(mac, SoundPlace.CHARGING.slotKey, broken.id, ok = false, touched = true)
    }

    /** BELL holds „The Hub Chime“ (bundled id HUB, retired), sent on 1 November. */
    private fun hubBell(archive: SoundArchive, bike: BikeCredentials) {
        sendTo(archive, bike, SoundPlace.BELL, hub, "The Hub Chime", bundledId = "HUB", daysAgo = 38)
    }

    /** klang_sets: the S6 set on the bike with the pack (badge „Am Bike“), else YABA's Kristall. */
    private fun setOnBike(context: Context, archive: SoundArchive, bike: BikeCredentials, catalog: List<BundledS6Sound>) {
        val plan = SoundPlans.s6(catalog)
        if (plan != null) {
            plan.changes.forEach { change ->
                val sound = (change.source as? SoundSource.S6)?.sound ?: return@forEach
                val bytes = runCatching { BundledS6.readVmSoundBytes(context, sound.id) }.getOrNull() ?: return@forEach
                sendTo(archive, bike, change.place, bytes, sound.name, sourceTag = "S6", setId = SoundPlan.S6, daysAgo = 2)
            }
            return
        }
        val set = crystal
        sendTo(archive, bike, SoundPlace.BELL, set.bell.bytes, "Kristall", setId = SoundSetFamily.CRYSTAL.id, daysAgo = 2)
        set.slots.forEach { (slot, clip) ->
            val place = SoundPlace.entries.first { it.clip == slot }
            sendTo(archive, bike, place, clip.bytes, "Kristall", setId = SoundSetFamily.CRYSTAL.id, daysAgo = 2)
        }
    }

    /**
     * klang_archive, every group: „Am Bike“ (the bell's current sound), „Aufnahmen“ (a microphone take and a flash dump),
     * „Gesendet“ (sent in full earlier, replaced since), „Nicht angekommen“ (written ahead, never finished),
     * „Eingelesen“ (imported).
     */
    private fun archiveGroups(archive: SoundArchive, bike: BikeCredentials, lockName: String) {
        val mac = bike.normalizedMac
        sendTo(archive, bike, SoundPlace.BELL, originalLoud, "Original (laut)", bundledId = "ORIGINAL_LOUD", daysAgo = 60)
        hubBell(archive, bike)
        archive.store(lockTake, lockName, ArchiveKind.RECORDED, soundId = ClipSlot.LOCK.soundId, mac = mac, bikeName = bike.name, firmware = "1.9.3")
        val gen = crystal
        archive.store(
            gen.slots.getValue(ClipSlot.UNLOCK).bytes, "Entsperrton", ArchiveKind.DUMP,
            soundId = ClipSlot.UNLOCK.soundId, dumpSlot = ClipSlot.UNLOCK.soundId,
        )
        archive.store(chargingBroken, "Ladeklang", ArchiveKind.SENT, soundId = SoundPlace.CHARGING.soundId, mac = mac, bikeName = bike.name)
        archive.store(mojibakePower, "S6 · Power2", ArchiveKind.IMPORTED, sourceTag = "S6")
    }

    /** Stores [bytes] and records a finished transfer of it to [place] on the demo bike, [daysAgo] days ago. */
    private fun sendTo(
        archive: SoundArchive,
        bike: BikeCredentials,
        place: SoundPlace,
        bytes: ByteArray,
        name: String,
        bundledId: String? = null,
        sourceTag: String? = null,
        setId: String? = null,
        daysAgo: Int = 1,
    ) {
        val mac = bike.normalizedMac
        val at = System.currentTimeMillis() - daysAgo * 86_400_000L
        val item = archive.store(
            bytes, name, ArchiveKind.SENT, soundId = place.soundId, bundledId = bundledId, mac = mac,
            bikeName = bike.name, firmware = "1.9.3", sourceTag = sourceTag,
        )
        archive.markSlotTouched(mac, place.slotKey, item.id, bundledId = bundledId, setId = setId)
        archive.finishSlotTransfer(mac, place.slotKey, item.id, ok = true, touched = true, bundledId = bundledId, nowMillis = at, setId = setId)
    }

    // --- The queue -----------------------------------------------------------------------------------------------

    /** Six steps, the S6 set's names with the pack, else the German S6 names (only the display differs). */
    private fun demoPlan(catalog: List<BundledS6Sound>): SoundPlan {
        SoundPlans.s6(catalog)?.takeIf { it.changes.size == 6 }?.let { return it }
        val names = listOf("Ping", "Sperren", "Bestätigung", "Start", "Ausschalten", "Laden")
        val changes = SoundPlace.entries.mapIndexed { i, place ->
            SlotChange(place, SoundSource.Synth(SoundSetFamily.CRYSTAL, place), names.getOrElse(i) { place.name })
        }
        return SoundPlan(SoundPlan.S6, changes, setId = SoundPlan.S6)
    }

    /** Running at 2/6: the bell is through, the lock tone is at 34 %. */
    private fun queueRunning(catalog: List<BundledS6Sound>): SoundQueueState {
        val plan = demoPlan(catalog)
        val steps = plan.changes.mapIndexed { i, c ->
            QueueStep(
                c.place, c.name,
                when (i) {
                    0 -> StepState.Done
                    1 -> StepState.Sending(0.34f, touched = true)
                    else -> StepState.Waiting
                },
            )
        }
        return SoundQueueState.Running(plan, steps, index = 1)
    }

    /** Failed at 4/6 after the first block (touched): three are on the bike, the fourth is probably silent. */
    private fun queueFailed(catalog: List<BundledS6Sound>): SoundQueueState {
        val plan = demoPlan(catalog)
        val steps = plan.changes.mapIndexed { i, c ->
            QueueStep(
                c.place, c.name,
                when {
                    i < 3 -> StepState.Done
                    i == 3 -> StepState.Failed(touched = true, detail = "GATT 133")
                    else -> StepState.Waiting
                },
            )
        }
        return SoundQueueState.Failed(plan, steps, index = 3)
    }

    /**
     * The board as the failed queue left it: the first three places hold their new S6 sounds (set "s6"), the fourth
     * (Startton) was erased by the first block and is probably silent. Stand-in bursts, no pack audio.
     */
    private fun queueFailedBoard(archive: SoundArchive, bike: BikeCredentials, catalog: List<BundledS6Sound>) {
        val mac = bike.normalizedMac
        val plan = demoPlan(catalog)
        plan.changes.take(4).forEachIndexed { i, ch ->
            val item = archive.store(
                queueTones[i], ch.name, ArchiveKind.SENT, soundId = ch.place.soundId, mac = mac, bikeName = bike.name, sourceTag = "S6",
            )
            archive.markSlotTouched(mac, ch.place.slotKey, item.id, setId = SoundPlan.S6)
            archive.finishSlotTransfer(mac, ch.place.slotKey, item.id, ok = i < 3, touched = true, setId = SoundPlan.S6)
        }
    }

    /** The S6 "Lock" with the pack, else YABA's first own tone for the lock place. */
    private fun lockPick(catalog: List<BundledS6Sound>): String {
        val s6Lock = catalog.firstOrNull { it.sourceTag == "S6" && it.shortName.equals("Lock", ignoreCase = true) }
        return if (s6Lock != null) "s6:${s6Lock.id}" else "synth:${SoundSetFamily.CRYSTAL.id}"
    }

    // --- Clean slate ---------------------------------------------------------------------------------------------

    /** What DemoActivity's older seeds (mode archive, --ez damagedBell) stored, so a Klang demo starts without them. */
    private fun legacySeeds(): List<ByteArray> {
        val crystalSet = crystal
        val analog = SoundSetFamily.ANALOG.synthesize("VanMoof S6", "Ping", slotLabel = { it.name })
        val gracht = SoundSetFamily.GRACHT.synthesize("Gracht", "Gracht-Glocke", slotLabel = { it.name })
        return buildList {
            VmSound.unwrapWav(crystalSet.slots.getValue(ClipSlot.LOCK).bytes)?.let { add(it) }
            add(crystalSet.slots.getValue(ClipSlot.UNLOCK).bytes)
            add(analog.bell.bytes)
            listOf(ClipSlot.LOCK, ClipSlot.STARTUP, ClipSlot.SHUTDOWN).forEach { add(analog.slots.getValue(it).bytes) }
            add(gracht.bell.bytes)
        }
    }

    /**
     * The demo bike's places back to factory, and the demo's own sounds out of the archive (by CRC; a sound the owner
     * stored is never touched, it cannot have the same bytes).
     */
    private fun reset(archive: SoundArchive, mac: String, legacy: List<ByteArray>) {
        File(archive.root, "slots/${SoundArchive.macKey(mac)}.properties").delete()
        val own = listOf(hub, originalLoud, s6Bell, lockTake, shutdownSent, chargingBroken, mojibakePower, mojibakeFoghorn) + queueTones +
            listOf(crystal.bell.bytes) + crystal.slots.values.map { it.bytes } + legacy
        own.forEach { archive.delete(VmSound.crcId(it)) }
    }

    /** A short bell-like burst: a sine with one overtone, fast attack, exponential decay, as VM_SOUND. */
    private fun burst(freq: Double, seconds: Double, overtone: Double): ByteArray {
        val n = (RATE * seconds).toInt()
        val pcm = ShortArray(n) { i ->
            val t = i.toDouble() / RATE
            val env = exp(-4.0 * t / seconds) * (1.0 - exp(-120.0 * t))
            val v = sin(2.0 * PI * freq * t) + overtone * sin(2.0 * PI * freq * 2.01 * t)
            (v / (1.0 + overtone) * env * 20_000.0).toInt().coerceIn(-32_000, 32_000).toShort()
        }
        return BellConverter.vmSound(BellConverter.wav(pcm, RATE))
    }
}
