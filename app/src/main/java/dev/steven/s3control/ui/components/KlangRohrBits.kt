package dev.steven.s3control.ui.components

import android.content.res.Resources
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.audio.BundledS6Sound
import dev.steven.s3control.audio.PlaceContent
import dev.steven.s3control.audio.PlaceView
import dev.steven.s3control.audio.Places
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.SoundQueueState
import dev.steven.s3control.audio.StepState
import dev.steven.s3control.audio.soundDisplayName
import dev.steven.s3control.ble.BellTone
import dev.steven.s3control.ble.BikeFamily
import dev.steven.s3control.ble.SoundRunState
import dev.steven.s3control.ui.theme.S3
import kotlin.math.ceil
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

/*
 * The Klangrohr (UX 1.2 section 6.2): a top tube for sound, the one loud element of the Klang page. It shows the bell
 * wave, what plays on the phone, a Klangbild running through its places, a recording and the send queue. Recording and
 * the queue own the hero tube on every tab (ownsHero); the rest shows only on Klang.
 */

sealed interface KlangRohrState {
    /** [bellWave]: the sound the handlebar plays now, null when unknown. [name]: its name, for TalkBack. */
    data class Idle(val bellWave: IntArray?, val name: String? = null) : KlangRohrState
    data class Preview(val wave: IntArray, val startedAtMillis: Long, val durationMs: Int, val name: String) : KlangRohrState

    /** Six places in table order: [waves] null for a place the set leaves alone; [lit] the one playing. */
    data class SetPreview(val setName: String, val waves: List<IntArray?>, val lit: Int?) : KlangRohrState

    /** [fraction]: how far the run is (0..1). */
    data class Recording(val live: IntArray, val name: String, val fraction: Float = 0f) : KlangRohrState
    data class Queue(val step: Int, val total: Int, val fraction: Float, val name: String) : KlangRohrState
    data class QueueDone(val atMillis: Long) : KlangRohrState
    data class QueueFailed(val step: Int, val total: Int) : KlangRohrState
}

/** Recording and the queue states own the hero tube on every tab; the others only on Klang. */
val KlangRohrState.ownsHero: Boolean
    get() = this is KlangRohrState.Recording || this is KlangRohrState.Queue ||
        this is KlangRohrState.QueueDone || this is KlangRohrState.QueueFailed

/** What plays on the phone right now, for the tube; the Klang screens' previews fill it. One per process. */
object KlangPreview {
    val single = MutableStateFlow<KlangRohrState.Preview?>(null)
    val set = MutableStateFlow<KlangRohrState.SetPreview?>(null)
}

/** How long "Alle Töne sind am Bike" stays on the tube before it goes back to idle. */
internal const val QUEUE_DONE_SHOW_MS = 6_000L

/**
 * The tube's state from what runs (pure): a recording first, then the queue (running, failed and waiting, done within
 * [QUEUE_DONE_SHOW_MS]), then a Klangbild or a single sound playing on the phone, else the bell idle.
 */
internal fun klangRohrState(
    queue: SoundQueueState,
    run: SoundRunState,
    single: KlangRohrState.Preview?,
    set: KlangRohrState.SetPreview?,
    idle: KlangRohrState.Idle,
    recordingName: String,
    nowMillis: Long,
    /** A stored name as the owner reads it ("S6 · Lock" is „Sperren“, never a middle dot); the composable passes soundDisplayName. */
    displayName: (String) -> String = { it },
): KlangRohrState {
    if (run.running) return KlangRohrState.Recording(run.liveMatrix, recordingName, run.fraction)
    when (queue) {
        is SoundQueueState.Running -> {
            val step = queue.steps.getOrNull(queue.index)
            val fraction = (step?.state as? StepState.Sending)?.fraction ?: 0f
            return KlangRohrState.Queue(queue.index + 1, queue.steps.size, fraction, step?.name?.let(displayName).orEmpty())
        }
        is SoundQueueState.Failed -> return KlangRohrState.QueueFailed(queue.index + 1, queue.steps.size)
        is SoundQueueState.Done -> if (nowMillis - queue.atMillis in 0 until QUEUE_DONE_SHOW_MS) return KlangRohrState.QueueDone(queue.atMillis)
        SoundQueueState.Idle -> Unit
    }
    if (set != null) return set
    if (single != null && nowMillis <= single.startedAtMillis + single.durationMs + 600) return single
    return idle
}

/** The bell's wave for the idle tube: the custom place's sound while Nebelhorn is chosen, the pack's Nebelhorn if it is factory. */
internal fun idleBellWave(bell: BellTone?, bellPlace: PlaceView?, pack: List<BundledS6Sound>): IntArray? {
    if (bell != BellTone.FOGHORN || bellPlace == null) return null
    return when (val content = bellPlace.content) {
        is PlaceContent.Yaba -> content.item.wave36
        PlaceContent.Factory -> Places.packOriginal(SoundPlace.BELL, pack)?.wave24
        else -> null
    }
}

/** null: nothing sound-related runs or plays and the bike has no Klang (an S2). Reads the queue, the recording and the previews. */
@Composable
fun rememberKlangRohrState(vm: AppViewModel): KlangRohrState? {
    val res = LocalContext.current.resources
    val queue by vm.soundQueue.collectAsStateWithLifecycle()
    val run by vm.soundRunState.collectAsStateWithLifecycle()
    val single by KlangPreview.single.collectAsStateWithLifecycle()
    val set by KlangPreview.set.collectAsStateWithLifecycle()
    val places by vm.places.collectAsStateWithLifecycle()
    val pack by vm.s6Catalog.collectAsStateWithLifecycle()
    val bike by vm.bikeState.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // Re-evaluate when a "done" or a phone preview runs out.
    LaunchedEffect(queue, single) {
        now = System.currentTimeMillis()
        val until = listOfNotNull(
            (queue as? SoundQueueState.Done)?.atMillis?.plus(QUEUE_DONE_SHOW_MS),
            single?.let { it.startedAtMillis + it.durationMs + 600 },
        ).maxOrNull() ?: return@LaunchedEffect
        val wait = until - now
        if (wait > 0) {
            delay(wait + 50)
            now = System.currentTimeMillis()
        }
    }
    val bellPlace = places.firstOrNull { it.place == SoundPlace.BELL }
    val bellName = when (val content = bellPlace?.content) {
        is PlaceContent.Yaba -> if (bike.bell == BellTone.FOGHORN) soundDisplayName(content.item, res) else bike.bell?.label
        else -> bike.bell?.label
    }
    val idle = KlangRohrState.Idle(idleBellWave(bike.bell, bellPlace, pack), bellName)
    val recordingName = run.currentId?.let { id ->
        dev.steven.s3control.ble.SOUNDS.firstOrNull { it.id == id }?.label
    } ?: stringResource(R.string.klang_place_bell)
    val state = klangRohrState(queue, run, single, set, idle, recordingName, now) { soundDisplayName(it, null, res) }
    if (bike.family == BikeFamily.S2 && !state.ownsHero && state is KlangRohrState.Idle) return null
    return state
}

/** Columns of a wave stretched or squeezed to [columns] (nearest column). */
internal fun resampleWave(wave: IntArray, columns: Int): IntArray {
    if (columns <= 0) return IntArray(0)
    if (wave.isEmpty()) return IntArray(columns) { BASELINE }
    return IntArray(columns) { i -> wave[(i.toLong() * wave.size / columns).toInt().coerceIn(0, wave.lastIndex)] }
}

/** One dot in the middle row: a place that is quiet now. */
private const val BASELINE = 0b0001000
private const val SEGMENT = 5

/**
 * The tube's frame for [state] at [nowMillis] (pure). Never wider than [columns]; [newWord] is the locale's NEU word
 * (NEU, NEW, NIEUW, NEUF, NUOVO, NOVO; Russian NEW).
 */
fun klangRohrFrame(state: KlangRohrState, nowMillis: Long, newWord: String, columns: Int = 40): MatrixFrame {
    val bell = MatrixFrame.text(MatrixFont.BELL.toString())
    val frame = when (state) {
        is KlangRohrState.Idle -> {
            val wave = state.bellWave
            if (wave == null || wave.isEmpty()) bell else bell + MatrixFrame.gap(2) + MatrixFrame(resampleWave(wave, columns - bell.width - 2))
        }
        is KlangRohrState.Preview -> {
            val wave = resampleWave(state.wave, columns)
            val lit = previewLitColumns(state, nowMillis, columns)
            MatrixFrame(IntArray(columns) { i -> if (i < lit) wave[i] else 0 })
        }
        is KlangRohrState.SetPreview -> {
            var f = MatrixFrame.Empty
            for (i in 0 until 6) {
                if (i > 0) f += MatrixFrame.gap(1)
                val wave = state.waves.getOrNull(i)
                f += when {
                    wave == null -> MatrixFrame.gap(SEGMENT)
                    state.lit == i -> MatrixFrame(resampleWave(wave, SEGMENT))
                    else -> MatrixFrame(IntArray(SEGMENT) { BASELINE })
                }
            }
            f
        }
        is KlangRohrState.Recording -> {
            val live = MatrixFrame(state.live)
            val barWidth = (columns - bell.width - 2 - live.width - 2).coerceAtLeast(0)
            var f = bell + MatrixFrame.gap(2) + live
            if (barWidth >= 3) f = f + MatrixFrame.gap(2) + MatrixFrame.bar(state.fraction, barWidth)
            f
        }
        is KlangRohrState.Queue -> {
            val label = if (state.total <= 1) {
                "${(state.fraction * 100).toInt().coerceIn(0, 99)}%"
            } else {
                "${state.step}/${state.total}"
            }
            val fill = if (state.total <= 1) state.fraction else state.fraction
            bell + MatrixFrame.gap(2) + MatrixFrame.text(label) + MatrixFrame.gap(2) + MatrixFrame.bar(fill, 14)
        }
        is KlangRohrState.QueueDone -> bell + MatrixFrame.gap(2) + MatrixFrame.text(newWord)
        is KlangRohrState.QueueFailed -> bell + MatrixFrame.gap(2) + MatrixFrame.text("${state.step}/${state.total}")
    }
    return if (frame.width > columns) MatrixFrame(frame.columns.copyOf(columns)) else frame
}

/** How many of [columns] a phone preview has lit at [nowMillis]: the playhead moves a whole column at a time. */
internal fun previewLitColumns(state: KlangRohrState.Preview, nowMillis: Long, columns: Int): Int {
    if (nowMillis < state.startedAtMillis) return 0
    val progress = if (state.durationMs <= 0) 1f else ((nowMillis - state.startedAtMillis).toFloat() / state.durationMs).coerceIn(0f, 1f)
    return ceil(progress * columns).toInt().coerceIn(0, columns)
}

/** What TalkBack reads for the tube. */
fun klangRohrDescription(state: KlangRohrState, res: Resources): String = when (state) {
    is KlangRohrState.Idle -> res.getString(R.string.klang_rohr_cd_idle, state.name ?: res.getString(R.string.klang_place_bell))
    is KlangRohrState.Preview -> res.getString(R.string.klang_rohr_cd_preview, state.name)
    is KlangRohrState.SetPreview -> {
        val place = state.lit?.let { SoundPlace.entries.getOrNull(it) }
        res.getString(R.string.klang_rohr_cd_set, state.setName, place?.let { placeName(it, res) } ?: "")
    }
    is KlangRohrState.Recording -> res.getString(R.string.klang_rohr_cd_recording, state.name)
    is KlangRohrState.Queue -> res.getString(
        R.string.klang_rohr_cd_queue, state.step, state.total, state.name, (state.fraction * 100).toInt().coerceIn(0, 99),
    )
    is KlangRohrState.QueueDone -> res.getString(R.string.klang_rohr_cd_done)
    is KlangRohrState.QueueFailed -> res.getString(R.string.klang_rohr_cd_failed, state.step, state.total)
}

/** The fixed name of a place (UX 1.2 section 6.3): „Eigener Klingelton“, „Sperrton“, … */
fun placeName(place: SoundPlace, res: Resources): String = res.getString(placeNameRes(place))

fun placeNameRes(place: SoundPlace): Int = when (place) {
    SoundPlace.BELL -> R.string.klang_place_bell
    SoundPlace.LOCK -> R.string.core_sound_lock
    SoundPlace.UNLOCK -> R.string.core_sound_unlock
    SoundPlace.STARTUP -> R.string.core_sound_startup
    SoundPlace.SHUTDOWN -> R.string.core_sound_shutdown
    SoundPlace.CHARGING -> R.string.core_sound_charging
}

/** The last frame the tube showed, so a page change or a fresh composition does not replay the sweep. */
private object KlangRohrMemory {
    @Volatile var lastHash: Int? = null
}

/** Space between the tube ends and the dot field (the light bars stand there). */
private val RohrPadX = 28.dp
private val RohrPadY = 7.dp

/**
 * The Klangrohr: a tube capsule [height] high with the [state]'s frame in [columns] dots. It sweeps only when its frame
 * changes; a preview, the queue and a recording redraw with hard cuts (they move column by column).
 */
@Composable
fun KlangRohr(state: KlangRohrState, modifier: Modifier = Modifier, columns: Int = 40, height: Dp = 60.dp) {
    val c = S3.colors
    val res = LocalContext.current.resources
    val newWord = stringResource(R.string.klang_matrix_new)
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    if (state is KlangRohrState.Preview) {
        // The frame changes only when the playhead reaches the next column: `now` is written then, not every frame,
        // so the tube recomposes at most [columns] times per preview.
        LaunchedEffect(state, columns) {
            val end = state.startedAtMillis + state.durationMs + 100
            var shown = -1
            while (true) {
                withFrameMillis { }
                val t = System.currentTimeMillis()
                val lit = previewLitColumns(state, t, columns)
                if (lit != shown) {
                    shown = lit
                    now = t
                }
                if (t > end) break
            }
        }
    }
    val frame = klangRohrFrame(state, now, newWord, columns)
    val hash = frame.columns.contentHashCode()
    var first by remember { mutableStateOf(true) }
    val moving = state is KlangRohrState.Preview || state is KlangRohrState.Queue ||
        state is KlangRohrState.Recording || state is KlangRohrState.SetPreview
    val sweep = when {
        first && hash == KlangRohrMemory.lastHash -> 0
        moving -> 0
        else -> 520
    }
    SideEffect { KlangRohrMemory.lastHash = hash }
    LaunchedEffect(Unit) { first = false }
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .height(height)
            .drawBehind { drawTubeBody(c, Rect(0f, 0f, size.width, size.height), 0f, TubeDefaults.BarWidth.toPx(), 1.dp.toPx()) },
        contentAlignment = Alignment.Center,
    ) {
        val pitchByWidth = (maxWidth - RohrPadX * 2) / columns
        val pitchByHeight = (height - RohrPadY * 2) / 7
        val pitch = if (pitchByWidth < pitchByHeight) pitchByWidth else pitchByHeight
        Box(Modifier.width(pitch * columns)) {
            MatrixDisplay(
                frame = frame,
                columns = columns,
                description = klangRohrDescription(state, res),
                sweepMillis = sweep,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 40-column inner-screen top-tube frame during an active microphone recording run: BELL (5) + gap(2) + liveMic(24) + gap(2) + bar(7). */
internal fun soundRunTubeFrame(run: SoundRunState): MatrixFrame =
    MatrixFrame.text(MatrixFont.BELL.toString()) +
        MatrixFrame.gap(2) +
        MatrixFrame(run.liveMatrix) +
        MatrixFrame.gap(2) +
        MatrixFrame.bar(run.fraction, 7)
