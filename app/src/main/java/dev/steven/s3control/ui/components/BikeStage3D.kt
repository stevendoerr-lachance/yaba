package dev.steven.s3control.ui.components

import android.content.Context
import android.os.PowerManager
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.steven.s3control.R
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.LockState
import dev.steven.s3control.ble.SpeedPlus
import dev.steven.s3control.data.BikeCredentials
import dev.steven.s3control.ui.ShellLink
import dev.steven.s3control.ui.intro.Ease
import dev.steven.s3control.ui.screens.HeroTubeState
import dev.steven.s3control.ui.theme.S3
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor

/*
 * Die Bühne: the bike of the Bike tab, in 3D, after the film's own drawing (ui/intro). The geometry is the film's S3
 * ([Geo], the eleven [Part]s and their pivots), the exploded view is the film's hang ([FilmWorld]) drawn back to three
 * quarters of its spread, the explode is the film's pop ([Ease.pop]: 95 % in 100 ms, 5 % past, settled by 400 ms), and
 * the top tube is the film's capsule extruded into a solid whose two flanks carry the hero's very matrix
 * ([drawMatrixField], 40 columns) in true perspective (a homography per plane, [android.graphics.Matrix.setPolyToPoly]).
 *
 * Flat brand tokens only: no gradient, no glass, no shadow; tubes are flat paint with a rib edge, the capsule is shaded in
 * three flat steps by its facet normals, the light falls in three flat steps ([StageLight]). Glow only in the tube's own dots.
 *
 * Motion (docs/UX_1.2.md 7.4, changed after the review, "Stand nach der Prüfung"): an arrival every time the Bike tab
 * opens (Vorzeichen, the parts fly home rear to front, Stille, the tube boots, the light comes in three cuts), a short
 * Nachlauf, then a slow sway on the turntable like a game's showroom (±[SWAY_DEG] over [SWAY_PERIOD_S] s) for at most
 * [SWAY_MAX_S] s, then stillness: no frame is drawn until a finger turns it, a double tap explodes it or the bike itself
 * changes ([stageLoopNeeded]). Reduced motion, TalkBack and the battery saver keep it still from the start; a touch
 * ends the sway for this visit (the hand on the turntable).
 */

// ---------------------------------------------------------------------------------------------------------
// The composable
// ---------------------------------------------------------------------------------------------------------

/** Measure (BRAND typography): data's condensed cut at 13/16 sp with tabular, slashed-zero figures. */
@Composable
private fun measureStyle(): TextStyle =
    S3.type.data.copy(fontSize = 13.sp, lineHeight = 16.sp, fontFeatureSettings = "tnum, zero")

/**
 * The bike on its stage, [height] high, full width, with the hint and the explode link under it. [tube] is the hero's tube
 * (GUARD: rememberHeroTubeState); the stage never chooses its own frame. [onCallout] opens a callout's door
 * (Navigator.open). [arrival]: play the arrival when it is due (once per visit of the Bike tab, [StageArrival.visit]).
 * [exploded]: a link's or a demo's override.
 */
@Composable
internal fun BikeStage(
    bike: BikeCredentials,
    state: BikeState,
    tube: HeroTubeState,
    height: Dp,
    onCallout: (ShellLink) -> Unit,
    modifier: Modifier = Modifier,
    arrival: Boolean = true,
    exploded: Boolean? = null,
) {
    val c = S3.colors
    val context = LocalContext.current
    val density = LocalDensity.current
    val haptics = rememberHaptics()
    val reducedMotion = rememberReducedMotion()
    val talkBack = remember(context) { touchExploration(context) }
    val powerSave = remember(context) { context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true }
    // Reduced motion, TalkBack or the battery saver: no arrival, no Nachlauf, no fling, explode snaps, wheels still.
    val still = reducedMotion || talkBack || powerSave
    val scope = rememberCoroutineScope()
    val onCalloutState by rememberUpdatedState(onCallout)

    val family = if (state.bike != null) state.family else bike.family
    val model = remember(bike.modelName, family, state.wheelStock) {
        BikeStage3DMath.detectModel(bike, family, state.wheelStock?.wheel)
    }

    // --- explode ---
    var explodedTarget by rememberSaveable { mutableStateOf(StageArrival.explodedAtRest) }
    val explode = remember { Animatable(if (explodedTarget) 1f else 0f) }
    fun setExploded(on: Boolean, withHaptics: Boolean = true) {
        if (on == explodedTarget) return
        explodedTarget = on
        StageArrival.explodedAtRest = on
        scope.launch {
            if (still) {
                explode.snapTo(if (on) 1f else 0f)
            } else if (on) {
                // The call is hard: the film's pop (95 % in 100 ms, 5 % past, settled by 400 ms).
                explode.animateTo(1f, tween(400, easing = PopEasing))
            } else {
                // The return is soft.
                explode.animateTo(0f, tween(520, easing = FastOutSlowInEasing))
            }
        }
        if (withHaptics) if (on) haptics.thud() else haptics.confirm()
    }
    // the caller's word, else a link's (StageArrival.requestExploded) made while this stage is composed: a stage that
    // comes later (after a fold) does not replay an old one
    val linkToken = StageArrival.explodedToken
    val tokenAtStart = remember { StageArrival.explodedToken }
    LaunchedEffect(exploded, linkToken) {
        val want = exploded ?: StageArrival.exploded.takeIf { linkToken != tokenAtStart }
        if (want != null) setExploded(want, withHaptics = false)
    }

    // --- arrival due? (once per visit of the Bike tab, the first time a stage is visible: StageArrival.visit) ---
    val visit = StageArrival.visit
    var visitSeen by remember { mutableIntStateOf(visit) }
    var tokenSeen by remember { mutableIntStateOf(StageArrival.replayToken) }
    val due = arrival && !still && StageArrival.playedVisit != visit

    // --- turntable ---
    var yaw by rememberSaveable {
        mutableFloatStateOf(if (due) StageArrival.YAW_FROM else StageArrival.yawAtRest ?: REST_YAW)
    }
    var fling by remember { mutableFloatStateOf(0f) }
    var windDown by remember { mutableFloatStateOf(0f) }
    // The idle sway: seconds since it began (negative: not begun), its centre, and whether a touch ended it for this visit.
    var swayT by remember { mutableFloatStateOf(-1f) }
    var swayCentre by remember { mutableFloatStateOf(REST_YAW) }
    var swayDone by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var wheelSpin by remember { mutableFloatStateOf(0f) }
    var detent by remember { mutableIntStateOf(floor(REST_YAW / 45f).toInt()) }
    fun checkDetent() {
        val bucket = floor(yaw / 45f).toInt()
        if (bucket != detent) {
            detent = bucket
            haptics.tick()
        }
    }

    // --- visibility ---
    // visible: the app in front, the stage's bounds in the window, and no sheet lying over it
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var onScreen by remember { mutableStateOf(false) }
    val sheetOver = LocalSheetHost.current?.hasSheets == true
    val visible = onScreen && lifecycle.isAtLeast(Lifecycle.State.RESUMED) && !sheetOver

    // --- arrival ---
    var arrivalT by remember { mutableFloatStateOf(if (due) 0f else StageArrival.END) }
    // pending: the Vorzeichen stands until the stage is on screen; running: the clock goes
    var arrivalPending by remember { mutableStateOf(due) }
    var arrivalRunning by remember { mutableStateOf(false) }
    fun finishArrival() {
        if (!arrivalRunning && !arrivalPending) return
        arrivalRunning = false
        arrivalPending = false
        arrivalT = StageArrival.END
        yaw = REST_YAW
        windDown = 0f
    }
    /** A hand on the turntable: the arrival jumps to its end, the Nachlauf and the sway stop for this visit. */
    fun handOn() {
        finishArrival()
        windDown = 0f
        if (swayT >= 0f) yaw = swayCentre + swayOffset(swayT)
        swayT = -1f
        swayDone = true
    }
    val replayToken = StageArrival.replayToken
    LaunchedEffect(visible, replayToken, visit, arrival, still) {
        if (replayToken != tokenSeen || visit != visitSeen) {
            // bike/stage?arrival=1, or a new visit of the tab while this stage stood: once more, sway included
            tokenSeen = replayToken
            visitSeen = visit
            swayDone = false
            swayT = -1f
        }
        val played = StageArrival.playedVisit == visit
        if (!visible || !arrival || still || played) {
            // played on this visit already, or not wanted here: stand still
            if (arrivalPending && (played || still || !arrival)) finishArrival()
            return@LaunchedEffect
        }
        if (explodedTarget) {
            // a link asked for the exploded view (bike/stage?exploded=1): that view, not the arrival
            StageArrival.markPlayed()
            finishArrival()
            return@LaunchedEffect
        }
        StageArrival.markPlayed()
        arrivalT = 0f
        yaw = StageArrival.YAW_FROM
        fling = 0f
        windDown = 0f
        arrivalPending = false
        arrivalRunning = true
    }

    // The stage that follows this one on the same visit (back from a sub page, the other screen of the fold) stands as
    // this one stood: its turn and whether it was exploded. An arrival cut short counts as arrived.
    // Kept current while the stage lives: on a fold the next stage reads the holder in the same composition, before
    // this one is disposed.
    LaunchedEffect(Unit) {
        snapshotFlow { if (arrivalRunning || arrivalPending) REST_YAW else yaw }.collect { StageArrival.yawAtRest = it }
    }
    DisposableEffect(Unit) {
        onDispose {
            StageArrival.yawAtRest = if (arrivalRunning || arrivalPending) REST_YAW else yaw
            StageArrival.explodedAtRest = explodedTarget
        }
    }

    val speed = if (state.isReady && !still) (state.speedKmh ?: 0) else 0
    // visible, speed and still are plain values of this composition: they key the derived state, the rest are states it
    // reads (the sway's clock among them, so a swaying frame does not recompose the stage)
    val loop by remember(visible, speed, still) {
        derivedStateOf {
            // The sway waits for the Nachlauf to settle and never runs exploded, in the still modes or after a touch.
            val swaying = !still && !swayDone && !explodedTarget && swayT >= 0f && swayT < SWAY_MAX_S
            stageLoopNeeded(visible, dragging, fling, explode.isRunning, arrivalRunning, windDown, speed, swaying)
        }
    }
    val speedNow by rememberUpdatedState(speed)
    val wheelInches by rememberUpdatedState(model.wheelInches)
    LaunchedEffect(loop) {
        if (!loop) return@LaunchedEffect
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                val dt = if (last == 0L) 0f else ((now - last) / 1_000_000_000f).coerceAtMost(0.05f)
                last = now
                if (arrivalRunning) {
                    val before = arrivalT
                    arrivalT += dt * 1000f
                    if (before < StageArrival.SEAT && arrivalT >= StageArrival.SEAT) haptics.thud()
                    val booted = StageArrival.BOOT_FROM + StageArrival.BOOT_MS
                    if (before < booted && arrivalT >= booted) haptics.tick()
                    yaw = StageArrival.yawAt(arrivalT)
                    if (arrivalT >= StageArrival.END) {
                        arrivalRunning = false
                        arrivalT = StageArrival.END
                        windDown = WIND_DOWN_START
                        detent = floor(yaw / 45f).toInt()
                    }
                } else if (!dragging) {
                    if (abs(fling) > 1.2f) {
                        yaw += fling * dt
                        fling *= exp(-3.2f * dt)
                        checkDetent()
                    } else if (fling != 0f) {
                        fling = 0f
                    }
                    if (windDown > 0.3f) {
                        yaw += windDown * dt
                        windDown *= exp(-WIND_DOWN_DECAY * dt)
                        if (windDown <= 0.3f) {
                            // The Nachlauf has settled: the showroom sway begins around where it stands, in this very
                            // frame (else the loop would stop first and never come back for it).
                            windDown = 0f
                            if (!still && !swayDone && !explodedTarget) {
                                swayCentre = yaw
                                swayT = 0f
                            }
                        }
                    } else if (windDown != 0f) {
                        windDown = 0f
                    } else if (swayT >= 0f && !swayDone && !explodedTarget) {
                        swayT += dt
                        if (swayT >= SWAY_MAX_S) {
                            yaw = swayCentre
                            swayT = SWAY_MAX_S
                            swayDone = true
                        } else {
                            yaw = swayCentre + swayOffset(swayT)
                        }
                    }
                }
                if (speedNow > 0) {
                    // The real rate: v / r, in degrees per second.
                    val radiusM = wheelInches * 0.0254f / 2f + 0.03f
                    wheelSpin = (wheelSpin + speedNow / 3.6f / radiusM * (180f / PI.toFloat()) * dt) % 360f
                }
            }
        }
    }

    // --- the tube's frame: the hero's, booted by the arrival, swept on change, blinking only for the alarm ---
    val liveFrame = tube.frame
    var shownFrame by remember { mutableStateOf(liveFrame) }
    var previousFrame by remember { mutableStateOf(MatrixFrame.Empty) }
    val sweep = remember { Animatable(1f) }
    LaunchedEffect(liveFrame.columns.contentHashCode()) {
        if (liveFrame.columns.contentEquals(shownFrame.columns)) return@LaunchedEffect
        previousFrame = shownFrame
        shownFrame = liveFrame
        if (still || tube.blink) {
            sweep.snapTo(1f)
        } else {
            sweep.snapTo(0f)
            sweep.animateTo(1f, tween(520, easing = FastOutSlowInEasing))
        }
    }
    var blinkDark by remember { mutableStateOf(false) }
    LaunchedEffect(tube.blink, reducedMotion) {
        blinkDark = false
        if (tube.blink && !reducedMotion) {
            while (true) {
                kotlinx.coroutines.delay(500)
                blinkDark = !blinkDark
            }
        }
    }

    // --- callouts ---
    val shiftLabel = remember(state.shiftMode, state.gear, state.shiftPoints, state.speedLimit, state.isReady, family) {
        // on the stage the short form: the mode, or the gear in Manuell (the full line is Fahren's)
        shiftSummary(state, context.resources)?.let {
            val mode = state.shiftMode
            when {
                mode == null || !state.isReady -> it
                mode == dev.steven.s3control.ble.ShiftMode.MANUAL && state.gear != null ->
                    context.resources.getString(R.string.shift_gear_cd, state.gear)
                else -> context.resources.getString(mode.labelRes)
            }
        }
    }
    val calloutsAssembled = remember(state, family, shiftLabel) { stageCallouts(state, family, exploded = false, shiftOffered = shiftLabel != null) }
    val calloutsExploded = remember(state, family, shiftLabel) { stageCallouts(state, family, exploded = true, shiftOffered = shiftLabel != null) }
    val style = measureStyle()
    val measurer = rememberTextMeasurer()
    val labelsAssembled = calloutsAssembled.map { calloutLabel(it, state, shiftLabel) }
    val labelsExploded = calloutsExploded.map { calloutLabel(it, state, shiftLabel) }
    val layoutsAssembled = remember(labelsAssembled, style, density) { labelsAssembled.map { measurer.measure(it, style) } }
    val layoutsExploded = remember(labelsExploded, style, density) { labelsExploded.map { measurer.measure(it, style) } }
    val wheelLabel = remember(state.wheelStock, bike.modelName, model) { factoryWheelInches(state, bike, model)?.let { "$it″" } }
    val wheelLayout = remember(wheelLabel, style, density) { wheelLabel?.let { measurer.measure(it, style) } }
    val hits = remember { CalloutHits() }
    // every part a fault names: the signal outline (the callouts read the same map in stageCallouts)
    val faultyNow = remember(state.faultCodes, family) { faultyParts(state.faults, family).keys }

    // --- TalkBack: one node, the summary, and the turns, the explode and the doors as actions ---
    val summary = stageSummary(state)
    val cd = stringResource(R.string.bike_stage_cd, bike.name, summary)
    val turnLeft = stringResource(R.string.bike_stage_turn_left)
    val turnRight = stringResource(R.string.bike_stage_turn_right)
    val explodeLabel = stringResource(R.string.bike_stage_explode)
    val assembleLabel = stringResource(R.string.bike_stage_assemble)
    val doors = if (explodedTarget) calloutsExploded.zip(labelsExploded) else calloutsAssembled.zip(labelsAssembled)

    val renderer = remember { StageRenderer() }
    val livePalette = remember(c) { liveInk(c) }
    val ghostPalette = remember(c) { blueprint(c) }

    Column(modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(height)
                .onGloballyPositioned { coords ->
                    val b = coords.boundsInWindow()
                    onScreen = b.width > 0f && b.height > 0f
                }
                .semantics {
                    contentDescription = cd
                    customActions = buildList {
                        add(CustomAccessibilityAction(turnLeft) { yaw -= 45f; true })
                        add(CustomAccessibilityAction(turnRight) { yaw += 45f; true })
                        add(CustomAccessibilityAction(if (explodedTarget) assembleLabel else explodeLabel) { setExploded(!explodedTarget); true })
                        doors.forEach { (spec, label) -> add(CustomAccessibilityAction(label) { onCalloutState(spec.link); true }) }
                    }
                }
                // Any touch ends the arrival and stops the Nachlauf and the sway (the hand on the turntable).
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        handOn()
                    }
                }
                // A tap on a callout opens its door at once (no wait for a second tap); a double tap anywhere else
                // explodes or assembles. A drag or the page's scroll takes the gesture away from both.
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val door = hits.hit(down.position)
                        val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                        if (door != null) {
                            up.consume()
                            haptics.tick()
                            onCalloutState(door)
                            return@awaitEachGesture
                        }
                        val second = withTimeoutOrNull(viewConfiguration.doubleTapTimeoutMillis) {
                            awaitFirstDown()
                        } ?: return@awaitEachGesture
                        if (waitForUpOrCancellation() != null) {
                            second.consume()
                            setExploded(!explodedTarget)
                        }
                    }
                }
                .pointerInput(still) {
                    val tracker = VelocityTracker()
                    // 0.42 degrees per dp of finger travel
                    val perPx = 0.42f / this.density
                    detectHorizontalDragGestures(
                        onDragStart = {
                            dragging = true
                            fling = 0f
                            tracker.resetTracking()
                        },
                        onHorizontalDrag = { change, dx ->
                            change.consume()
                            tracker.addPosition(change.uptimeMillis, change.position)
                            yaw += dx * perPx
                            checkDetent()
                        },
                        onDragEnd = {
                            dragging = false
                            if (!still) fling = (tracker.calculateVelocity().x * perPx).coerceIn(-720f, 720f)
                        },
                        onDragCancel = { dragging = false },
                    )
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val arrivalFrame = if (arrivalRunning || arrivalPending) arrivalAt(arrivalT) else null
                val e = explode.value
                val quiet = !dragging && arrivalFrame == null && abs(fling) <= 1.2f && !explode.isRunning
                val callouts = if (quiet) {
                    if (explodedTarget) calloutsExploded to layoutsExploded else calloutsAssembled to layoutsAssembled
                } else null
                val frame = when {
                    arrivalFrame != null && arrivalFrame.tMs < StageArrival.BOOT_FROM -> MatrixFrame.Empty
                    tube.blink && blinkDark -> MatrixFrame.Empty
                    else -> shownFrame
                }
                val prev = if (arrivalFrame != null) MatrixFrame.Empty else previousFrame
                val sweepNow = arrivalFrame?.let { Ease.fastOutSlowIn(it.tubeSweep) } ?: sweep.value
                renderer.draw(
                    scope = this,
                    c = c,
                    live = livePalette,
                    ghostInk = ghostPalette,
                    model = model,
                    state = state,
                    yawDeg = yaw,
                    explode = e,
                    arrival = arrivalFrame,
                    wheelSpin = wheelSpin,
                    tubeFrame = frame,
                    tubePrevious = prev,
                    tubeSweep = sweepNow,
                    tubeTone = tube.tone,
                    faulty = faultyNow,
                    callouts = callouts,
                    hits = hits,
                    wheelLabel = wheelLayout.takeIf { quiet && e < 0.05f },
                )
            }
        }
        Spacer(Modifier.height(S3.s))
        val toggle: @Composable () -> Unit = {
            UnderlinedAction(
                text = if (explodedTarget) assembleLabel else explodeLabel,
                onClick = { setExploded(!explodedTarget) },
                color = if (explodedTarget) c.led else c.fog,
            )
        }
        if (density.fontScale > 1.15f) {
            // large type: the hint takes the line, the link stands under it at the end
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                Text(stringResource(R.string.bike_stage_hint), style = S3.type.caption, color = c.fog, modifier = Modifier.fillMaxWidth())
                toggle()
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.bike_stage_hint),
                    style = S3.type.caption,
                    color = c.fog,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(S3.s))
                toggle()
            }
        }
    }
}

/** The film's pop as an easing over 400 ms (95 % at 100 ms, about 5 % past at 220 ms, settled at 400 ms). */
private val PopEasing = Easing { f -> Ease.pop(f * 400f) }

private fun touchExploration(context: Context): Boolean =
    context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

/** The physical wheel for the Maßlinie: the factory size YABA knows (bike, model name, owner), else the model's. */
private fun factoryWheelInches(s: BikeState, bike: BikeCredentials, model: BikeModel3D): Int? {
    val stock = s.wheelStock?.wheel?.takeIf { s.wheelStock.source != dev.steven.s3control.ble.WheelStock.Source.NONE }
        ?: SpeedPlus.wheelOfModel(bike.modelName)
    return when (stock) {
        SpeedPlus.WHEEL_24 -> 24
        SpeedPlus.WHEEL_28 -> 28
        // an S2 reports no wheel size; its model name does not name one either
        else -> model.wheelInches.takeIf { model != BikeModel3D.S2 && stock != null }
    }
}

@Composable
private fun calloutLabel(spec: CalloutSpec, s: BikeState, shift: String?): String = when (spec.kind) {
    CalloutKind.FAULT -> stringResource(R.string.bike_stage_callout_fault, spec.fault ?: 0)
    CalloutKind.BATTERY -> stringResource(R.string.bike_stage_callout_battery, s.battery ?: 0)
    CalloutKind.LOCK -> stringResource(
        if (s.lock == LockState.UNLOCKED) R.string.bike_stage_callout_unlocked else R.string.bike_stage_callout_locked,
    )
    CalloutKind.BELL -> s.bell?.let { stringResource(R.string.bike_stage_callout_bell, stringResource(it.labelRes)) }
        ?: stringResource(R.string.bike_stage_part_bell)
    CalloutKind.DISPLAY -> stringResource(R.string.bike_stage_part_display)
    CalloutKind.LIGHT -> s.light?.let { stringResource(R.string.bike_stage_callout_light, stringResource(it.labelRes)) }
        ?: stringResource(R.string.bike_stage_part_light_front)
    CalloutKind.MOTOR -> s.powerLevel?.let { stringResource(R.string.bike_stage_callout_motor, it) }
        ?: stringResource(R.string.bike_stage_part_motor)
    CalloutKind.SHIFT -> shift?.let { stringResource(R.string.bike_stage_callout_shift, it) }
        ?: stringResource(R.string.bike_stage_part_shifter)
    CalloutKind.WHEEL -> when (s.wheelSize) {
        SpeedPlus.WHEEL_24 -> stringResource(R.string.bike_stage_callout_wheel, "24")
        SpeedPlus.WHEEL_28 -> stringResource(R.string.bike_stage_callout_wheel, "28")
        else -> stringResource(R.string.bike_stage_part_wheel)
    }
}

/** TalkBack's summary: the lock, „Akku 87 %“, „Licht Auto“, every fault; „Nicht verbunden“ while it is not. */
@Composable
private fun stageSummary(s: BikeState): String {
    if (!s.isReady) return stringResource(R.string.bike_link_offline)
    val parts = buildList {
        s.lock?.let {
            add(stringResource(if (it == LockState.UNLOCKED) R.string.bike_stage_callout_unlocked else R.string.bike_stage_callout_locked))
        }
        s.battery?.let { add(stringResource(R.string.bike_stage_callout_battery, it)) }
        s.light?.let { add(stringResource(R.string.bike_stage_callout_light, stringResource(it.labelRes))) }
        for (code in s.faults.sorted()) add(stringResource(R.string.bike_stage_callout_fault, code))
    }
    return parts.joinToString(", ")
}
