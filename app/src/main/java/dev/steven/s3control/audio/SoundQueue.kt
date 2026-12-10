package dev.steven.s3control.audio

import android.app.Application
import dev.steven.s3control.I18n
import dev.steven.s3control.R
import dev.steven.s3control.ble.BellTone
import dev.steven.s3control.ble.BikeController
import dev.steven.s3control.ble.BikeGuard
import dev.steven.s3control.ble.BikeLab
import dev.steven.s3control.ble.LabProtocol
import dev.steven.s3control.ble.Op
import dev.steven.s3control.ble.SoundRunState
import dev.steven.s3control.ble.SoundRunner
import dev.steven.s3control.ble.SoundSendBlock
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/*
 * The one send engine of Klang (UX 1.2 section 6.13): a plan of one place (Tonwahl) or several (a plan sheet) runs
 * here, process-wide, so closing a sheet, switching tabs or folding the phone never stops it. Order: the recordings
 * asked for first (parked only), then every clip is kept in the archive (write-ahead), then the transfers one by one,
 * the bell first and the clip places in table order. Before every transfer the technical guards run again
 * (LabProtocol.soundSendBlock: connected, standing, no button held, no Wache, no other transfer or recording).
 */

data class QueueStep(val place: SoundPlace, val name: String, val state: StepState)

sealed interface StepState {
    data object Waiting : StepState
    data object Recording : StepState
    data object Converting : StepState

    /** [touched]: the bike took the first data block, so the place's old sound is erased. */
    data class Sending(val fraction: Float, val touched: Boolean) : StepState
    data object Done : StepState
    data object Skipped : StepState

    /**
     * [touched]: the place was erased before the transfer broke off (probably silent now). [fraction]: how far the
     * transfer got, when it started.
     */
    data class Failed(val touched: Boolean, val detail: String?, val fraction: Float? = null) : StepState
}

sealed interface SoundQueueState {
    data object Idle : SoundQueueState
    data class Running(val plan: SoundPlan, val steps: List<QueueStep>, val index: Int) : SoundQueueState
    data class Done(val plan: SoundPlan, val steps: List<QueueStep>, val atMillis: Long) : SoundQueueState
    data class Failed(val plan: SoundPlan, val steps: List<QueueStep>, val index: Int) : SoundQueueState
}

/** The plan this state belongs to, null when idle. */
val SoundQueueState.plan: SoundPlan?
    get() = when (this) {
        SoundQueueState.Idle -> null
        is SoundQueueState.Running -> plan
        is SoundQueueState.Done -> plan
        is SoundQueueState.Failed -> plan
    }

/** The steps of this state, empty when idle. */
val SoundQueueState.steps: List<QueueStep>
    get() = when (this) {
        SoundQueueState.Idle -> emptyList()
        is SoundQueueState.Running -> steps
        is SoundQueueState.Done -> steps
        is SoundQueueState.Failed -> steps
    }

/** Everything the queue does to the world; the app's is [AppSoundQueueOps], the tests bring a fake. */
interface SoundQueueOps {
    /** Why a send may not start now, as the sentence the owner reads; null when it may. */
    fun block(): String?

    /** Records the factory tones of [places] over the microphone (parked only). Returns the places that got a take. */
    suspend fun record(places: List<SoundPlace>): Set<SoundPlace>

    /** Why the recording got no take for [place]; null when unknown. */
    fun recordError(place: SoundPlace): String?

    /** The new sound in the bike's format. Throws when it cannot be read or does not fit the place. */
    suspend fun load(change: SlotChange): Clip

    /** Write-ahead: keeps the clip in the archive before any byte of it goes to the bike. */
    suspend fun store(change: SlotChange, clip: Clip): ArchiveItem

    /** True when the place already holds exactly [item] (nothing to send). */
    fun identical(place: SoundPlace, item: ArchiveItem): Boolean

    /** Sends [clip] to [place]; [onProgress] gets 0..1. True when the bike confirmed the whole file. */
    suspend fun transfer(place: SoundPlace, clip: Clip, onProgress: (Float) -> Unit): Boolean

    /** The bike took the first block: the place's old sound is erased from now on. */
    fun touched(place: SoundPlace, item: ArchiveItem, setId: String?)

    /** The transfer ended; updates the place's record (and keeps the bell audible when a bell transfer broke). */
    fun finished(place: SoundPlace, item: ArchiveItem, ok: Boolean, touched: Boolean, setId: String?)

    /** The bike's or the link's last error for a transfer, as a sentence; null when unknown. */
    fun transferError(): String?

    /** The bell tone the handlebar button plays now; null when not known. */
    fun bellTone(): BellTone?

    /** Makes the handlebar button play the custom bell place ("Nebelhorn"). */
    fun selectFoghorn()

    /** The normalized MAC of the connected bike, for the transfer rate; null when unknown. */
    fun macKey(): String?

    /** Waits (briefly) until the link has finished the previous transfer's bookkeeping. */
    suspend fun settle() {}

    fun now(): Long = System.currentTimeMillis()
}

/**
 * Where "Rest senden" starts after [failed]: the first step that is neither sent nor skipped. A miss while recording
 * or converting at step 4 leaves steps 1 to 3 unsent, so they run again too.
 */
internal fun resumeFrom(failed: SoundQueueState.Failed): Int =
    failed.steps.indexOfFirst { it.state != StepState.Done && it.state != StepState.Skipped }
        .takeIf { it >= 0 } ?: failed.index

/** The one send queue of the app (AppGraph.soundQueue). */
class SoundQueue(private val ops: SoundQueueOps, private val scope: CoroutineScope) {
    private val live = MutableStateFlow<SoundQueueState>(SoundQueueState.Idle)
    private val _state = MutableStateFlow<SoundQueueState>(SoundQueueState.Idle)
    val state: StateFlow<SoundQueueState> = _state.asStateFlow()

    private val _rates = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** Bytes per second of finished transfers, per normalized MAC; the plan sheet's time estimate. */
    val lastRateBytesPerSec: StateFlow<Map<String, Long>> = _rates.asStateFlow()

    @Volatile private var demoState: SoundQueueState? = null
    @Volatile private var job: Job? = null

    /** Converted clips and their archive entries per place, kept for "Rest senden" after a failure. */
    private val prepared = ConcurrentHashMap<SoundPlace, Pair<Clip, ArchiveItem>>()

    /** Places still to record before their send (a resume after a failed recording records them again). */
    @Volatile private var pendingRecord: Set<SoundPlace> = emptySet()

    private val running: Boolean get() = live.value is SoundQueueState.Running

    /** Debug only (DemoActivity): shows [state] instead of the live one; null goes back to the live state. */
    fun demo(state: SoundQueueState?) {
        demoState = state
        publish()
    }

    /**
     * Runs [plan]: records [recordFirst] first, keeps every clip, then sends. Ignored while another plan runs or when
     * the plan is empty.
     */
    fun start(plan: SoundPlan, recordFirst: Set<SoundPlace> = emptySet()) {
        if (job?.isActive == true || running) return
        val ordered = plan.changes.distinctBy { it.place }.sortedBy { it.place.ordinal }
        if (ordered.isEmpty()) return
        val sorted = plan.copy(changes = ordered)
        prepared.clear()
        pendingRecord = recordFirst.filter { p -> ordered.any { it.place == p } }.toSet()
        val steps = ordered.map { QueueStep(it.place, it.name, StepState.Waiting) }
        launchRun(sorted, steps, from = 0)
    }

    /**
     * After a failure: runs again from the first step that has not arrived yet. A recording or a conversion can fail
     * at a later step while the earlier ones were never sent, so the failed index alone is not where to resume.
     * Steps already sent stay as they are.
     */
    fun resume() {
        if (job?.isActive == true) return
        val failed = live.value as? SoundQueueState.Failed ?: return
        val from = resumeFrom(failed)
        val steps = failed.steps.mapIndexed { i, s ->
            if (i >= from && s.state != StepState.Done) s.copy(state = StepState.Waiting) else s
        }
        launchRun(failed.plan, steps, from = from)
    }

    /** Clears a finished or failed plan; a running one is never cancelled. */
    fun dismiss() {
        if (live.value is SoundQueueState.Running) return
        prepared.clear()
        pendingRecord = emptySet()
        setLive(SoundQueueState.Idle)
    }

    private fun publish() {
        _state.value = demoState ?: live.value
    }

    private fun setLive(s: SoundQueueState) {
        live.value = s
        publish()
    }

    private fun launchRun(plan: SoundPlan, initial: List<QueueStep>, from: Int) {
        val steps = initial.toMutableList()
        val lock = Any()
        fun set(i: Int, state: StepState) = synchronized(lock) { steps[i] = steps[i].copy(state = state) }
        fun running(i: Int) = setLive(SoundQueueState.Running(plan, synchronized(lock) { steps.toList() }, i))
        fun fail(i: Int, touched: Boolean, detail: String?, fraction: Float? = null) {
            set(i, StepState.Failed(touched, detail, fraction))
            setLive(SoundQueueState.Failed(plan, synchronized(lock) { steps.toList() }, i))
        }
        setLive(SoundQueueState.Running(plan, steps.toList(), from))
        job = scope.launch {
            var at = from
            var touchedNow = false
            try {
                ops.block()?.let { reason ->
                    fail(from, false, reason)
                    return@launch
                }

                // 1. Recordings first: a factory tone with no copy is kept before anything erases it.
                val toRecord = steps.indices.filter { it >= from && steps[it].place in pendingRecord }
                if (toRecord.isNotEmpty()) {
                    toRecord.forEach { set(it, StepState.Recording) }
                    running(toRecord.first())
                    val got = ops.record(toRecord.map { steps[it].place })
                    toRecord.forEach { set(it, StepState.Waiting) }
                    val missed = toRecord.firstOrNull { steps[it].place !in got }
                    pendingRecord = pendingRecord - got
                    if (missed != null) {
                        fail(missed, false, ops.recordError(steps[missed].place))
                        return@launch
                    }
                }

                // 2. Write-ahead: every clip goes into the archive before the first byte goes to the bike.
                for (i in from until steps.size) {
                    if (steps[i].state == StepState.Done) continue
                    at = i
                    val change = plan.changes[i]
                    set(i, StepState.Converting)
                    running(i)
                    val ready = prepared[change.place] ?: run {
                        val clip = ops.load(change)
                        val item = ops.store(change, clip)
                        (clip to item).also { prepared[change.place] = it }
                    }
                    set(i, if (ops.identical(change.place, ready.second)) StepState.Skipped else StepState.Waiting)
                }

                // 3. The transfers, one at a time.
                for (i in from until steps.size) {
                    if (steps[i].state == StepState.Skipped || steps[i].state == StepState.Done) continue
                    at = i
                    val place = steps[i].place
                    val (clip, item) = prepared.getValue(place)
                    ops.settle()
                    ops.block()?.let { reason ->
                        fail(i, false, reason)
                        return@launch
                    }
                    touchedNow = false
                    var reached = 0f
                    set(i, StepState.Sending(0f, false))
                    running(i)
                    val startedAt = ops.now()
                    val ok = ops.transfer(place, clip) { p ->
                        if (p > 0f && !touchedNow) {
                            touchedNow = true
                            ops.touched(place, item, plan.setId)
                        }
                        reached = maxOf(reached, p.coerceIn(0f, 1f))
                        set(i, StepState.Sending(p.coerceIn(0f, 1f), touchedNow))
                        running(i)
                    }
                    ops.finished(place, item, ok, touchedNow, plan.setId)
                    if (!ok) {
                        fail(i, touchedNow, ops.transferError(), reached.takeIf { touchedNow })
                        selectFoghornIfBellDone(steps)
                        return@launch
                    }
                    val seconds = (ops.now() - startedAt) / 1000.0
                    ops.macKey()?.let { mac ->
                        if (seconds >= 1.0) _rates.value = _rates.value + (mac to (clip.bytes.size / seconds).toLong())
                    }
                    set(i, StepState.Done)
                    running(i)
                }
                prepared.clear()
                setLive(SoundQueueState.Done(plan, synchronized(lock) { steps.toList() }, ops.now()))
                selectFoghornIfBellDone(steps)
            } catch (e: CancellationException) {
                // A cancelled load or recording is no failure: back to idle (UX 1.2 section 6.15, fix 3).
                setLive(SoundQueueState.Idle)
                throw e
            } catch (e: Exception) {
                fail(at, touchedNow, e.message)
            }
        }
    }

    /** After a new bell arrived the handlebar plays it at once: Nebelhorn, when another tone was active. */
    private fun selectFoghornIfBellDone(steps: List<QueueStep>) {
        val bellDone = steps.any { it.place == SoundPlace.BELL && it.state == StepState.Done }
        val tone = ops.bellTone()
        if (bellDone && tone != null && tone != BellTone.FOGHORN) ops.selectFoghorn()
    }
}

/**
 * The new sound of [change] in the bike's format, named [SlotChange.name] (the queue and Tonwahl's facts use the same
 * path). The bell place keeps the bell path (BellConverter: 12 s cap, lead-in kept). Throws when the source cannot be
 * read or does not fit the place.
 */
suspend fun loadSoundSource(context: android.content.Context, archive: SoundArchive, change: SlotChange): Clip =
    withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val clip = when (val source = change.source) {
            is SoundSource.Bundled -> ClipJobs.loadBundled(app, source.bell, change.name)
            is SoundSource.S6 -> BundledS6.loadClip(app, source.sound)
            is SoundSource.Archived -> {
                val item = archive.item(source.id) ?: throw ClipLoadException(I18n.get(R.string.core_bell_cannot_open))
                ClipJobs.loadFromArchive(app, item)
            }
            is SoundSource.Picked -> CandidateClips.get(source.uri.toString()) ?: ClipJobs.loadPicked(app, source.uri, source.name)
            is SoundSource.Synth -> {
                val set = source.family.synthesize(change.name, change.name, slotLabel = { change.name })
                if (source.place == SoundPlace.BELL) set.bell else set.slots[source.place.clip]
                    ?: throw ClipLoadException(I18n.get(R.string.core_bell_cannot_open))
            }
            is SoundSource.Factory -> {
                val copy = source.copy
                when {
                    copy.item != null -> ClipJobs.loadFromArchive(app, copy.item)
                    copy.pack != null -> BundledS6.loadClip(app, copy.pack)
                    else -> throw ClipLoadException(I18n.get(R.string.core_bell_cannot_open))
                }
            }
        }
        if (change.place == SoundPlace.BELL && clip.seconds > BellConverter.MAX_SECONDS + 0.05f) {
            throw ClipLoadException(I18n.get(R.string.klang_unfit_long))
        }
        Clip(clip.bytes, change.name, clip.seconds, clip.sampleRate, clip.trimmed, clip.bundledId, clip.sourceTag)
    }

/** Clips converted while choosing (a picked file), keyed by candidate key, so the queue does not convert twice. */
object CandidateClips {
    private val clips = ConcurrentHashMap<String, Clip>()
    fun put(key: String, clip: Clip) { clips[key] = clip }
    fun get(key: String): Clip? = clips[key]
}

/** Why a recording run left a place without a take. */
internal enum class RecordMiss { DISTURBED, BLOCKED, ERROR, MUTED, SILENT }

/**
 * Why [run] has no take for [place]. A tone the owner muted in the volume tiers is skipped without a take
 * ([SoundRunState.skippedMutedIds]); that is no quiet recording, so it must not send him to move the phone.
 */
internal fun recordMiss(run: SoundRunState, place: SoundPlace): RecordMiss = when {
    run.disturbedStopped -> RecordMiss.DISTURBED
    run.blocked != null -> RecordMiss.BLOCKED
    run.errorDetail != null -> RecordMiss.ERROR
    place.soundId in run.skippedMutedIds -> RecordMiss.MUTED
    else -> RecordMiss.SILENT
}

/** The queue's world in the app: the bike, the lab's clip transfer, the archive, the microphone runner. */
class AppSoundQueueOps(
    private val app: Application,
    private val bike: BikeController,
    private val lab: BikeLab,
    private val guard: BikeGuard,
    private val runner: SoundRunner,
    private val archive: SoundArchive,
) : SoundQueueOps {
    private var lastPlace: SoundPlace? = null

    override fun block(): String? {
        val block = LabProtocol.soundSendBlock(
            state = bike.state.value,
            guardActive = guard.state.value.active,
            recording = runner.state.value.running,
        ) ?: return null
        return I18n.get(
            when (block) {
                SoundSendBlock.NOT_CONNECTED -> R.string.sound_custom_connect_first
                SoundSendBlock.GUARD_ACTIVE -> R.string.guard_core_error_active
                SoundSendBlock.MOVING, SoundSendBlock.BUTTON_HELD -> R.string.sound_send_standstill
                SoundSendBlock.TRANSFER_RUNNING, SoundSendBlock.RECORDING_RUNNING -> R.string.sound_custom_wait_transfer
            },
        )
    }

    override suspend fun record(places: List<SoundPlace>): Set<SoundPlace> {
        val saved = runner.recordAndWait(places.map { it.soundId })
        return places.filter { it.soundId in saved }.toSet()
    }

    override fun recordError(place: SoundPlace): String? {
        val s = runner.state.value
        return when (recordMiss(s, place)) {
            RecordMiss.DISTURBED -> I18n.get(R.string.archive_run_disturbed)
            RecordMiss.BLOCKED -> I18n.get(R.string.klang_record_blocked)
            RecordMiss.ERROR -> s.errorDetail
            RecordMiss.MUTED -> I18n.get(R.string.klang_record_muted)
            RecordMiss.SILENT -> I18n.get(R.string.klang_record_silent)
        }
    }

    override suspend fun load(change: SlotChange): Clip = loadSoundSource(app, archive, change)

    override suspend fun store(change: SlotChange, clip: Clip): ArchiveItem = withContext(Dispatchers.IO) {
        val s = bike.state.value
        archive.store(
            bytes = clip.bytes,
            name = change.name,
            kind = ArchiveKind.SENT,
            soundId = change.place.soundId,
            bundledId = clip.bundledId,
            mac = s.bike?.normalizedMac,
            bikeName = s.bike?.name,
            firmware = s.firmware,
            sourceTag = clip.sourceTag,
        )
    }

    override fun identical(place: SoundPlace, item: ArchiveItem): Boolean {
        val mac = bike.state.value.bike?.normalizedMac ?: return false
        val slot = runCatching { archive.slotState(mac, place.slotKey) }.getOrNull() ?: return false
        if (slot.currentId == item.id && !slot.empty) return true
        if (!slot.isFactory) return false
        val pack = BundledS6.catalog(app)
        return Places.packOriginal(place, pack)?.id == item.id
    }

    override suspend fun transfer(place: SoundPlace, clip: Clip, onProgress: (Float) -> Unit): Boolean {
        lastPlace = place
        return suspendCancellableCoroutine { cont ->
            val done: (Boolean) -> Unit = { ok -> if (cont.isActive) cont.resume(ok) }
            val slot = place.clip
            if (slot == null) {
                bike.uploadBell(file = clip.bytes, onProgress = onProgress, onDone = done)
            } else {
                lab.uploadClip(slot = slot, file = clip.bytes, onProgress = onProgress, onDone = done)
            }
        }
    }

    /**
     * Written before this returns (one small properties file), never in a coroutine of its own: the mark has to be on
     * disk before the next block goes out, and [finished] must find it, not be overtaken and overwritten by it.
     */
    override fun touched(place: SoundPlace, item: ArchiveItem, setId: String?) {
        val mac = bike.state.value.bike?.normalizedMac ?: return
        runCatching { archive.markSlotTouched(mac, place.slotKey, item.id, item.bundledId, setId) }
    }

    override fun finished(place: SoundPlace, item: ArchiveItem, ok: Boolean, touched: Boolean, setId: String?) {
        val mac = bike.state.value.bike?.normalizedMac ?: return
        runCatching {
            archive.finishSlotTransfer(
                mac = mac,
                slotKey = place.slotKey,
                entryId = item.id,
                ok = ok,
                touched = touched,
                bundledId = item.bundledId,
                setId = setId,
            )
        }
        if (place == SoundPlace.BELL && !ok && touched) {
            runCatching { BellSlotStore(app).clear(mac) }
            // The bell place is erased: keep the handlebar bell audible with Ding-Dong until a sound arrives in full.
            if (bike.state.value.isReady && bike.state.value.bell == BellTone.FOGHORN) {
                runCatching { archive.markFallbackBellApplied(mac) }
                bike.setBell(BellTone.BELL)
            }
        }
    }

    override fun transferError(): String? =
        (if (lastPlace?.clip != null) lab.state.value.error else bike.state.value.lastCommandError)
            ?: I18n.get(R.string.core_bell_upload_aborted)

    override fun bellTone(): BellTone? = bike.state.value.bell

    override fun selectFoghorn() {
        if (bike.state.value.isReady) bike.setBell(BellTone.FOGHORN)
    }

    override fun macKey(): String? = bike.state.value.bike?.normalizedMac?.let(SoundArchive::macKey)

    override suspend fun settle() {
        withTimeoutOrNull(6_000) { bike.state.first { Op.UPLOAD !in it.busy } }
    }
}
