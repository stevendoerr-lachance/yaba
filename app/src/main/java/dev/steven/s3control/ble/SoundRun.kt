package dev.steven.s3control.ble

import dev.steven.s3control.audio.ArchiveItem
import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.BellConverter
import dev.steven.s3control.audio.SoundArchive
import dev.steven.s3control.audio.SoundMic
import dev.steven.s3control.audio.TakeTrim
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Pure policy, state and cancellable sequencer for recording bike sounds over the phone microphone.
 *
 * Firmware safety invariants (`r6_audit` #1 & Apple FindMy `bleware 2.4.01` / `mainware 1.09.03`):
 *  - Ids `0x05`, `0x1B`, `0x1C`, `0x1D` force mainware state `0x3D` (`FIND_MY_PLAY`) for 1.65–5.0 s, and
 *    `0x1E` triggers Apple Find My's 3× loud locate chirp (`0x1A` fallback). None of them may ever be played
 *    in an automatic run.
 *  - Ids `0x0E`, `0x0F`, `0x1A` are the alarm sirens and loud noise tones — also excluded from automatic runs.
 */
object SoundRunPolicy {
    /** Sound IDs that force mainware into `0x3D FIND_MY_PLAY` or Apple FMNA locate mode. */
    val FIND_MY_IDS: Set<Int> = setOf(0x05, 0x1B, 0x1C, 0x1D, 0x1E)

    /** Alarm siren / loud alert IDs never played automatically. */
    val ALARM_IDS: Set<Int> = setOf(0x0E, 0x0F, 0x1A)

    /** Complete set of sound IDs permanently excluded from any automatic recording run. */
    val NEVER_AUTO: Set<Int> = FIND_MY_IDS + ALARM_IDS

    /** The 16 medium-tier everyday signals & system tones recorded by default. */
    val DEFAULT_MEDIUM_IDS: List<Int> = listOf(
        0x01, 0x02, 0x03, 0x04, 0x06, 0x07, 0x08, 0x09,
        0x0C, 0x0D, 0x10, 0x11, 0x12, 0x13, 0x14, 0x15,
    )

    /** Optional 6 loud but harmless horns/bells (`includeLoud = true`). */
    val LOUD_HARMLESS_IDS: List<Int> = listOf(0x0A, 0x0B, 0x16, 0x17, 0x18, 0x19)

    /** Planned automatic run IDs, guaranteed free of [NEVER_AUTO]. */
    fun plannedIds(includeLoud: Boolean): List<Int> {
        val base = if (includeLoud) DEFAULT_MEDIUM_IDS + LOUD_HARMLESS_IDS else DEFAULT_MEDIUM_IDS
        return base.filter { it !in NEVER_AUTO }
    }
}

enum class SoundRunBlock {
    NOT_CONNECTED,
    NOT_S3,
    NOT_PARKED,
    GUARD_ACTIVE,
    TRANSFER_BUSY,
}

interface SoundRunOps {
    fun blocked(): SoundRunBlock?
    fun isDisturbed(initialLock: LockState?): Boolean
    fun currentLock(): LockState?
    fun tierOf(soundId: Int): SoundTiers.Tier?
    fun bikeInfo(): Triple<String?, String?, String?> // mac, bikeName, firmware
    fun soundLabel(soundId: Int): String
    suspend fun playNow(soundId: Int)
    suspend fun pause(ms: Long)
    fun onRunActive(active: Boolean) {}
}

data class SoundRunState(
    val running: Boolean = false,
    val singleTake: Boolean = false,
    val includeLoud: Boolean = false,
    val plannedIds: List<Int> = emptyList(),
    val savedIds: Set<Int> = emptySet(),
    val silentIds: Set<Int> = emptySet(),
    val skippedMutedIds: Set<Int> = emptySet(),
    val currentId: Int? = null,
    val currentIndex: Int = 0,
    /** Rolling 24-column 7-row dot-matrix level strip during an active take. */
    val liveMatrix: IntArray = IntArray(LIVE_COLUMNS) { 0b0001000 },
    val blocked: SoundRunBlock? = null,
    val errorDetail: String? = null,
    val disturbedStopped: Boolean = false,
    val finishedAtMillis: Long = 0L,
) {
    val totalPlanned: Int get() = plannedIds.size
    val doneCount: Int get() = savedIds.size + silentIds.size + skippedMutedIds.size
    val fraction: Float
        get() = if (totalPlanned <= 0) 0f else (doneCount.toFloat() / totalPlanned).coerceIn(0f, 1f)

    override fun equals(other: Any?): Boolean =
        other is SoundRunState && running == other.running && singleTake == other.singleTake &&
            includeLoud == other.includeLoud && plannedIds == other.plannedIds &&
            savedIds == other.savedIds && silentIds == other.silentIds &&
            skippedMutedIds == other.skippedMutedIds && currentId == other.currentId &&
            currentIndex == other.currentIndex && liveMatrix.contentEquals(other.liveMatrix) &&
            blocked == other.blocked && errorDetail == other.errorDetail &&
            disturbedStopped == other.disturbedStopped && finishedAtMillis == other.finishedAtMillis

    override fun hashCode(): Int =
        listOf(running, singleTake, plannedIds, savedIds, silentIds, skippedMutedIds, currentId, currentIndex, liveMatrix.contentHashCode(), blocked, errorDetail, finishedAtMillis).hashCode()

    companion object {
        const val LIVE_COLUMNS = 24
    }
}

/**
 * Process-wide sound recording coordinator held in `AppGraph`, surviving foldable cover/inner switches.
 * Runs cleanly against [SoundRunOps] + [SoundMic] in JVM unit tests and emulator demo mode.
 */
class SoundRunner(
    private val archive: SoundArchive,
    private val defaultOps: SoundRunOps,
    private val defaultMic: SoundMic,
    private val scope: CoroutineScope,
    private val gapBetweenTakesMs: Long = 450L,
) {
    @Volatile private var demoOps: SoundRunOps? = null
    @Volatile private var demoMic: SoundMic? = null

    private val ops: SoundRunOps get() = demoOps ?: defaultOps
    private val mic: SoundMic get() = demoMic ?: defaultMic

    private val _state = MutableStateFlow(SoundRunState())
    val state: StateFlow<SoundRunState> = _state.asStateFlow()

    private var job: Job? = null

    fun setDemoStandIn(ops: SoundRunOps?, mic: SoundMic?) {
        demoOps = ops
        demoMic = mic
    }

    /** Starts an automatic multi-sound recording run (never plays [SoundRunPolicy.NEVER_AUTO]). */
    fun startRun(includeLoud: Boolean) {
        if (_state.value.running) return
        val ids = SoundRunPolicy.plannedIds(includeLoud)
        launchSequence(ids = ids, singleTake = false, includeLoud = includeLoud, onSingleDone = null)
    }

    /**
     * Records one specific [soundId] (used for manual takes of excluded sounds while parked AND for the
     * pre-overwrite "Erst aufnehmen" step before replacing a factory slot). Invokes [onDone] with the
     * saved [ArchiveItem], or null if silent/cancelled/blocked.
     */
    fun recordSingle(soundId: Int, onDone: ((ArchiveItem?) -> Unit)? = null) {
        if (_state.value.running) {
            onDone?.invoke(null)
            return
        }
        launchSequence(ids = listOf(soundId), singleTake = true, includeLoud = false, onSingleDone = onDone)
    }

    /**
     * Records a specific list of safe sound IDs (used by "Erst aufnehmen" before sending a multi-slot Sound Set),
     * then invokes [onComplete] if the takes finished undisturbed.
     */
    fun recordSpecific(ids: List<Int>, onComplete: (() -> Unit)? = null) {
        val safe = ids.filter { it !in SoundRunPolicy.NEVER_AUTO }.distinct()
        if (safe.isEmpty()) {
            onComplete?.invoke()
            return
        }
        if (_state.value.running) return
        launchSequence(
            ids = safe,
            singleTake = false,
            includeLoud = true,
            onSingleDone = {
                if (!_state.value.disturbedStopped && _state.value.blocked == null) {
                    onComplete?.invoke()
                }
            },
        )
    }

    /** Cancels an active run immediately (e.g. Cancel tap or `ON_STOP` when the app leaves the foreground). */
    fun stop() {
        val active = job
        job = null
        active?.cancel()
        if (_state.value.running) {
            ops.onRunActive(false)
            _state.update {
                it.copy(
                    running = false,
                    currentId = null,
                    finishedAtMillis = System.currentTimeMillis(),
                )
            }
        }
    }

    fun clearNotice() {
        if (!_state.value.running) {
            _state.update { it.copy(blocked = null, errorDetail = null, disturbedStopped = false) }
        }
    }

    /** Direct suspend entry point for deterministic JVM unit tests (`SoundRunTest`). */
    internal suspend fun executeBlocking(ids: List<Int>, singleTake: Boolean = false): Pair<SoundRunState, ArchiveItem?> {
        if (!singleTake) {
            require(ids.none { it in SoundRunPolicy.NEVER_AUTO }) {
                "Automatic sound run must never include NEVER_AUTO ids: ${ids.intersect(SoundRunPolicy.NEVER_AUTO)}"
            }
        }
        var lastSaved: ArchiveItem? = null
        runSequenceInternal(ids, singleTake, includeLoud = false) { lastSaved = it }
        return _state.value to lastSaved
    }

    private fun launchSequence(
        ids: List<Int>,
        singleTake: Boolean,
        includeLoud: Boolean,
        onSingleDone: ((ArchiveItem?) -> Unit)?,
    ) {
        val block = ops.blocked()
        if (block != null) {
            _state.value = SoundRunState(blocked = block)
            onSingleDone?.invoke(null)
            return
        }
        var singleItem: ArchiveItem? = null
        var notified = false
        job = scope.launch {
            try {
                runSequenceInternal(ids, singleTake, includeLoud) { saved -> singleItem = saved }
                notified = true
                onSingleDone?.invoke(singleItem)
            } catch (e: CancellationException) {
                if (!notified) onSingleDone?.invoke(null)
                throw e
            }
        }
    }

    private suspend fun runSequenceInternal(
        ids: List<Int>,
        singleTake: Boolean,
        includeLoud: Boolean,
        onSavedEach: (ArchiveItem) -> Unit,
    ) {
        val o = ops
        val m = mic
        val block = o.blocked()
        if (block != null) {
            _state.value = SoundRunState(blocked = block)
            return
        }

        val rolling = IntArray(SoundRunState.LIVE_COLUMNS) { 0b0001000 }
        var ringWrite = 0
        fun pushMask(mask: Int) {
            if (ringWrite < rolling.size) {
                rolling[ringWrite++] = mask
            } else {
                System.arraycopy(rolling, 1, rolling, 0, rolling.size - 1)
                rolling[rolling.size - 1] = mask
            }
            _state.update { it.copy(liveMatrix = rolling.copyOf()) }
        }

        _state.value = SoundRunState(
            running = true,
            singleTake = singleTake,
            includeLoud = includeLoud,
            plannedIds = ids,
        )
        o.onRunActive(true)

        try {
            for ((index, id) in ids.withIndex()) {
                val preBlock = o.blocked()
                if (preBlock != null) {
                    _state.update { it.copy(running = false, currentId = null, blocked = preBlock, finishedAtMillis = System.currentTimeMillis()) }
                    return
                }

                // Skip sounds muted in 5572 SoundTiers rather than recording 3 s of guaranteed silence.
                val tier = o.tierOf(id)
                if (!singleTake && tier == SoundTiers.Tier.SILENT) {
                    _state.update { it.copy(skippedMutedIds = it.skippedMutedIds + id) }
                    continue
                }

                _state.update { it.copy(currentId = id, currentIndex = index) }
                val outcome = captureWithOneRetry(o, m, id, ::pushMask)
                when (outcome) {
                    is TakeTrim.Outcome.Saved -> {
                        val (mac, bikeName, fw) = o.bikeInfo()
                        val wavBytes = BellConverter.wav(outcome.samples, outcome.sampleRate)
                        val saved = archive.store(
                            bytes = wavBytes,
                            name = o.soundLabel(id),
                            kind = ArchiveKind.RECORDED,
                            soundId = id,
                            mac = mac,
                            bikeName = bikeName,
                            firmware = fw,
                            tier = tier?.name,
                        )
                        onSavedEach(saved)
                        _state.update { it.copy(savedIds = it.savedIds + id) }
                    }
                    is TakeTrim.Outcome.Silent -> {
                        _state.update { it.copy(silentIds = it.silentIds + id) }
                    }
                    TakeTrim.Outcome.Disturbed -> {
                        _state.update {
                            it.copy(
                                running = false,
                                currentId = null,
                                disturbedStopped = true,
                                blocked = o.blocked(),
                                finishedAtMillis = System.currentTimeMillis(),
                            )
                        }
                        return
                    }
                }
                if (index + 1 < ids.size && gapBetweenTakesMs > 0L) {
                    o.pause(gapBetweenTakesMs)
                }
            }
            _state.update {
                it.copy(
                    running = false,
                    currentId = null,
                    finishedAtMillis = System.currentTimeMillis(),
                )
            }
        } catch (e: CancellationException) {
            _state.update { it.copy(running = false, currentId = null, finishedAtMillis = System.currentTimeMillis()) }
            throw e
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    running = false,
                    currentId = null,
                    errorDetail = e.message,
                    finishedAtMillis = System.currentTimeMillis(),
                )
            }
        } finally {
            o.onRunActive(false)
        }
    }

    private suspend fun captureWithOneRetry(
        o: SoundRunOps,
        m: SoundMic,
        soundId: Int,
        onLevelMask: (Int) -> Unit,
    ): TakeTrim.Outcome {
        repeat(2) { attempt ->
            val initialLock = o.currentLock()
            var triggerError: Exception? = null
            val res = m.recordTake(
                onReadyToTrigger = {
                    try {
                        o.playNow(soundId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        triggerError = e
                    }
                },
                isDisturbed = { triggerError != null || o.isDisturbed(initialLock) },
                onLevelMask = onLevelMask,
            )
            triggerError?.let { throw it }
            if (res != TakeTrim.Outcome.Disturbed) return res
            // If disturbed by a transient button tap while still parked, pause briefly and retry once.
            if (attempt == 0 && o.blocked() == null) {
                delay(600L)
            } else {
                return TakeTrim.Outcome.Disturbed
            }
        }
        return TakeTrim.Outcome.Disturbed
    }
}
