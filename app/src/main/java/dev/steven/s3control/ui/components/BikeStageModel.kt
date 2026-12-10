package dev.steven.s3control.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.steven.s3control.ble.BikeFamily
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.SpeedPlus
import dev.steven.s3control.data.BikeCredentials
import dev.steven.s3control.ui.Destination
import dev.steven.s3control.ui.LinkPaths
import dev.steven.s3control.ui.ShellLink
import dev.steven.s3control.ui.intro.Ease
import dev.steven.s3control.ui.intro.Geo
import dev.steven.s3control.ui.intro.Part
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/*
 * The stage's part without Compose UI (the composable is in BikeStage3D.kt, the drawing in BikeStageRenderer.kt): the parts a
 * callout or a fault points at, when the stage draws frames at all, the arrival's timeline and its visits, the callouts,
 * the three bikes and the camera. BikeStageTest pins it.
 */

// ---------------------------------------------------------------------------------------------------------
// The parts a callout or a fault points at
// ---------------------------------------------------------------------------------------------------------

/** What a callout or a fault outline points at. Several map onto one rigid film [Part] (the battery is in the down tube). */
enum class StagePart { TUBE, KICK_LOCK, BATTERY, FRONT_HUB, LIGHT_FRONT, LIGHT_REAR, REAR_WHEEL, FRONT_WHEEL, COCKPIT, SADDLE, FORK, FENDERS, SHIFTER }

/**
 * The part a fault code names, where its name names one (values/strings_core.xml, core_fault_N_name; S2: strings_s2.xml);
 * null otherwise: then the tube's matrix alone shows it. Update failures name the part that failed to take the update.
 */
internal fun faultPart(code: Int, family: BikeFamily): StagePart? = if (family == BikeFamily.S2) {
    when (code) {
        // motor stalled, motor too fast (both candidates), motor controller not responding
        1, 4, 5, 27 -> StagePart.FRONT_HUB
        // no battery output
        29 -> StagePart.BATTERY
        else -> null
    }
} else {
    when (code) {
        // the battery's own protections and states, battery not detected, bus error, battery update, no charge level
        in 0..19, 35, 47 -> StagePart.BATTERY
        // motor controller, motor update, motor cable, driver, measurements, heat, critical motor fault
        22, 34, 45, 46, 49, 50, 51, 53 -> StagePart.FRONT_HUB
        // shifter update, gear not engaged, e-shifter not responding
        36, 43, 44 -> StagePart.SHIFTER
        // light sensor
        39 -> StagePart.LIGHT_FRONT
        // bell button stuck, boost button stuck
        40, 41 -> StagePart.COCKPIT
        42 -> StagePart.KICK_LOCK
        else -> null
    }
}

/**
 * Every part a fault names among [faults], each with the lowest code that names it, lowest code first. A code without a
 * part ([faultPart] is null) is left out and hides no other.
 */
internal fun faultyParts(faults: List<Int>, family: BikeFamily): Map<StagePart, Int> {
    val out = LinkedHashMap<StagePart, Int>()
    for (code in faults.sorted()) {
        val part = faultPart(code, family) ?: continue
        if (part !in out) out[part] = code
    }
    return out
}

/** The film part that carries [p] (its pose moves the outline and the callout's dot). */
internal fun StagePart.filmPart(): Part = when (this) {
    StagePart.TUBE, StagePart.LIGHT_FRONT, StagePart.LIGHT_REAR -> Part.Tube
    StagePart.KICK_LOCK -> Part.Lock
    StagePart.BATTERY -> Part.DownTube
    StagePart.FRONT_HUB, StagePart.FRONT_WHEEL -> Part.FrontWheel
    StagePart.REAR_WHEEL, StagePart.SHIFTER -> Part.RearWheel
    StagePart.COCKPIT -> Part.Cockpit
    StagePart.SADDLE -> Part.Saddle
    StagePart.FORK -> Part.Fork
    StagePart.FENDERS -> Part.FrontFender
}

// ---------------------------------------------------------------------------------------------------------
// The frame loop
// ---------------------------------------------------------------------------------------------------------

/**
 * Whether the stage draws frames at all. At rest it does not: the arrival, a finger, a fling, the explode, the Nachlauf
 * and a rolling bike (its wheels turn at the real rate) are the only things that move it.
 */
internal fun stageLoopNeeded(
    visible: Boolean,
    dragging: Boolean,
    flingDegPerSec: Float,
    explodeAnimating: Boolean,
    arrivalRunning: Boolean,
    windDownDegPerSec: Float,
    speedKmh: Int,
    swaying: Boolean = false,
): Boolean =
    visible && (dragging || abs(flingDegPerSec) > 1.2f || explodeAnimating || arrivalRunning ||
        windDownDegPerSec > 0.3f || speedKmh > 0 || swaying)

/** The idle sway after the Nachlauf: ±12° around where the Nachlauf left it, one period in 10 s (about 7,5°/s at most). */
internal const val SWAY_DEG = 12f
internal const val SWAY_PERIOD_S = 10f

/** The sway stops after this long (the battery: a forgotten Bike tab does not draw for ever). */
internal const val SWAY_MAX_S = 60f

/** How far the sway stands from its centre [t] seconds after it began: eases in over 4 s and out over the last 3 s. */
internal fun swayOffset(t: Float): Float {
    if (t <= 0f || t >= SWAY_MAX_S) return 0f
    val envelope = minOf(1f, t / 4f, (SWAY_MAX_S - t) / 3f)
    return SWAY_DEG * envelope * kotlin.math.sin(2f * PI.toFloat() * t / SWAY_PERIOD_S)
}

// ---------------------------------------------------------------------------------------------------------
// The arrival
// ---------------------------------------------------------------------------------------------------------

/**
 * One instant of the arrival. [parts] is each film [Part]'s way home (by ordinal, 0 = exploded, 1 = seated), [yawDeg] the
 * turntable, [tubeSweep] the boot of the matrix (0 = dark, 1 = the live frame stands), [lightSteps] the cuts of the light
 * (0..3). [ghost] is the Vorzeichen: everything in fog lines.
 */
internal class ArrivalFrame(
    val tMs: Float,
    val parts: FloatArray,
    val yawDeg: Float,
    val tubeSweep: Float,
    val lightSteps: Int,
) {
    val ghost: Boolean get() = tMs < StageArrival.FLY_FROM
    val settled: Boolean get() = parts.all { it >= 1f } && tubeSweep >= 1f && lightSteps >= 3
}

/**
 * The arrival, after the film's pattern: Vorzeichen, harter Schnitt, Stille, Auflösung (docs/UX_1.2.md 7.4). Runs on
 * every visit of the Bike tab ([visit]), the first time a stage is visible on that visit, and again on
 * `bike/stage?arrival=1`. A sub page, the garage or a fold builds a new stage but is no new visit.
 */
internal object StageArrival {
    /** 0..300: the parts stand exploded in fog lines, the tube dark. */
    const val FLY_FROM = 300f
    /** 300..1100: home, rear to front, 40 ms apart; the last one seats at 1100 (thud). */
    const val SEAT = 1100f
    const val STAGGER = 40f
    /** 1100..1300 Stille, then the tube boots with the 520 ms sweep (tick when the last column stands). */
    const val BOOT_FROM = 1300f
    const val BOOT_MS = 520f
    /** The light in three hard cuts. */
    val LIGHT_CUTS = floatArrayOf(1820f, 1920f, 2020f)
    const val END = 2020f

    /** The turntable during the flight. The Nachlauf ([WIND_DOWN_DEG]) carries it on from [YAW_TO] to [REST_YAW]. */
    const val YAW_FROM = -60f
    val YAW_TO: Float get() = REST_YAW - WIND_DOWN_DEG

    /** Rear to front: the order the parts fly home in. */
    val order: List<Part> = Part.entries.sortedBy { it.px }

    private val FLIGHT_MS: Float = (SEAT - FLY_FROM) - (order.size - 1) * STAGGER

    /** Hard: 95 % of the way in the first 60 % of the time, the rest settles. */
    fun flight(u: Float): Float = when {
        u <= 0f -> 0f
        u >= 1f -> 1f
        u <= 0.6f -> 0.95f * Ease.outCubic(u / 0.6f)
        else -> 0.95f + 0.05f * Ease.fastOutSlowIn((u - 0.6f) / 0.4f)
    }

    /** The turntable alone at [tMs] (the frame loop needs no more, and no [ArrivalFrame] for it). */
    fun yawAt(tMs: Float): Float = Ease.lerp(YAW_FROM, YAW_TO, Ease.fastOutSlowIn(Ease.ph(tMs, FLY_FROM, SEAT)))

    fun at(tMs: Float): ArrivalFrame {
        val parts = FloatArray(Part.entries.size)
        order.forEachIndexed { i, p ->
            val from = FLY_FROM + i * STAGGER
            parts[p.ordinal] = flight(Ease.ph(tMs, from, from + FLIGHT_MS))
        }
        val yaw = yawAt(tMs)
        val sweep = Ease.ph(tMs, BOOT_FROM, BOOT_FROM + BOOT_MS)
        val lights = LIGHT_CUTS.count { tMs >= it }
        return ArrivalFrame(tMs, parts, yaw, sweep, lights)
    }

    /**
     * The visits of the Bike tab: the shell counts one each time the tab is selected from another one (AppRoot's
     * navigator), not for a sub page, the garage or a fold. [playedVisit] is the visit whose arrival has played, so a
     * stage built later on the same visit (back from a door, the other screen of the fold) stands still.
     */
    var visit by mutableIntStateOf(0)
        private set
    var playedVisit = -1
        private set

    fun newVisit() {
        visit++
    }

    fun markPlayed() {
        playedVisit = visit
    }

    /**
     * How the last stage stood when it left the composition (a sub page covered it, the fold changed the screen): the
     * stage that follows on the same visit takes the turn and the exploded view over. Null: no stage has stood yet.
     */
    var yawAtRest: Float? = null
    var explodedAtRest = false

    /** Bumped by `bike/stage?arrival=1`: every stage on screen plays the arrival again. */
    var replayToken by mutableIntStateOf(0)
        private set

    fun replay() {
        playedVisit = -1
        replayToken++
    }

    /**
     * `bike/stage?exploded=…` for whichever stage is on screen (the cover's page, or the inner screen's left pane, which
     * the right pane's link does not reach otherwise). [explodedToken] counts the requests, so the same one twice counts.
     */
    var exploded by mutableStateOf<Boolean?>(null)
        private set
    var explodedToken by mutableIntStateOf(0)
        private set

    fun requestExploded(on: Boolean) {
        exploded = on
        // a stage that is built only after the request (the link closed a sub page) starts in the view it asked for
        explodedAtRest = on
        explodedToken++
    }
}

/** The pose the stage rests in: three quarters from the front. */
internal const val REST_YAW = -28f

/** The Nachlauf: 10 degrees per second at 2020 ms, decaying exp(-0.5 t): about 20 degrees in about 6 seconds. */
internal const val WIND_DOWN_START = 10f
internal const val WIND_DOWN_DECAY = 0.5f
internal const val WIND_DOWN_DEG = WIND_DOWN_START / WIND_DOWN_DECAY * 0.97f

/** arrivalAt(t): see [StageArrival.at]. */
internal fun arrivalAt(tMs: Float): ArrivalFrame = StageArrival.at(tMs)

// ---------------------------------------------------------------------------------------------------------
// Callouts (Bezugszeichen)
// ---------------------------------------------------------------------------------------------------------

internal enum class CalloutKind { FAULT, BATTERY, LOCK, BELL, DISPLAY, LIGHT, MOTOR, SHIFT, WHEEL }

/** One callout: the part its dot sits on, what its label says (resolved in composition) and the door it opens. */
internal class CalloutSpec(val part: StagePart, val kind: CalloutKind, val link: ShellLink, val fault: Int? = null)

private val TO_RIDE = ShellLink(Destination.RIDE, "ride")

/**
 * The callouts for [s]. Assembled: at most three (a faulty part, the battery, the Kick-Lock). Exploded: every part with
 * its value. Only values YABA reads from the bike; nothing while the bike is not connected.
 *
 * Every fault that names a part counts ([faultyParts]), not only the lowest code. Assembled, the first callout is the
 * lowest code that names a part; the battery and the Kick-Lock say their own fault in place of their value when they
 * have one (so fault 42 is never hidden by a second fault). Exploded, each faulty part's callout says its fault.
 */
internal fun stageCallouts(s: BikeState, family: BikeFamily, exploded: Boolean, shiftOffered: Boolean): List<CalloutSpec> {
    if (!s.isReady) return emptyList()
    val faulty = faultyParts(s.faults, family)
    fun fault(part: StagePart): CalloutSpec? = faulty[part]?.let {
        CalloutSpec(part, CalloutKind.FAULT, ShellLink(Destination.DIAGNOSIS, LinkPaths.DIAG_FAULT), it)
    }
    val battery = if (s.battery != null) CalloutSpec(StagePart.BATTERY, CalloutKind.BATTERY, ShellLink(Destination.DIAGNOSIS, LinkPaths.DIAG_LIVE)) else null
    val lock = if (s.lock != null) CalloutSpec(StagePart.KICK_LOCK, CalloutKind.LOCK, TO_RIDE) else null
    if (!exploded) {
        val first = faulty.keys.firstOrNull()?.let { fault(it) }
        return listOfNotNull(
            first,
            (fault(StagePart.BATTERY) ?: battery).takeIf { first?.part != StagePart.BATTERY },
            (fault(StagePart.KICK_LOCK) ?: lock).takeIf { first?.part != StagePart.KICK_LOCK },
        )
    }
    val all = listOfNotNull(
        // The S2 has no Klang tab: its bell button is no door.
        CalloutSpec(StagePart.COCKPIT, CalloutKind.BELL, ShellLink(Destination.SOUND, LinkPaths.SOUND_BELL)).takeIf { family != BikeFamily.S2 },
        CalloutSpec(StagePart.TUBE, CalloutKind.DISPLAY, TO_RIDE),
        battery,
        lock,
        CalloutSpec(StagePart.LIGHT_FRONT, CalloutKind.LIGHT, ShellLink(Destination.RIDE, LinkPaths.RIDE_LIGHT)),
        CalloutSpec(StagePart.FRONT_HUB, CalloutKind.MOTOR, ShellLink(Destination.RIDE, LinkPaths.RIDE_ASSIST)),
        CalloutSpec(StagePart.SHIFTER, CalloutKind.SHIFT, ShellLink(Destination.RIDE, LinkPaths.RIDE_SHIFT)).takeIf { shiftOffered },
        CalloutSpec(StagePart.REAR_WHEEL, CalloutKind.WHEEL, ShellLink(Destination.BIKE, LinkPaths.BIKE_EXPERIMENTS)).takeIf { family != BikeFamily.S2 },
    )
    if (faulty.isEmpty()) return all
    // A faulty part's callout says the fault and leads to Diagnose; a part without a callout of its own gets one.
    val replaced = all.map { fault(it.part) ?: it }
    return replaced + faulty.keys.filter { part -> all.none { it.part == part } }.mapNotNull { fault(it) }
}

// ---------------------------------------------------------------------------------------------------------
// Model and camera
// ---------------------------------------------------------------------------------------------------------

/** The three bikes the stage builds: wheel size, tyre radius (u) and axle distance from the middle (u). */
internal enum class BikeModel3D(val tag: String, val wheelInches: Int, val wheelR: Float, val axleX: Float) {
    S3("S3", 28, Geo.WHEEL_R, Geo.AXLE_X),
    X3("X3", 24, 31.5f, 51.5f),
    S2("S2", 28, Geo.WHEEL_R, Geo.AXLE_X),
}

internal object BikeStage3DMath {
    const val FOCAL_U = 430f
    const val PIVOT_Y = -58f
    const val PITCH_DEG = 12f

    fun detectModel(bike: BikeCredentials?, family: BikeFamily, stockWheel: Int?): BikeModel3D {
        if (family == BikeFamily.S2) return BikeModel3D.S2
        val name = bike?.modelName.orEmpty()
        if (Regex("\\bX3\\b", RegexOption.IGNORE_CASE).containsMatchIn(name)) return BikeModel3D.X3
        if (Regex("\\bS2\\b", RegexOption.IGNORE_CASE).containsMatchIn(name)) return BikeModel3D.S2
        if (stockWheel == SpeedPlus.WHEEL_24 && !Regex("\\bS3\\b", RegexOption.IGNORE_CASE).containsMatchIn(name)) {
            return BikeModel3D.X3
        }
        return BikeModel3D.S3
    }

    fun normalizeDeg(deg: Float): Float {
        var d = deg % 360f
        if (d < 0f) d += 360f
        return d
    }

    /** [deg] in -180..180. */
    fun signedDeg(deg: Float): Float {
        val d = normalizeDeg(deg)
        return if (d > 180f) d - 360f else d
    }

    /** A perspective camera on a turntable: yaw about the vertical axis, a fixed downward pitch. Bike units in, px out. */
    class Cam3D(yawDeg: Float, pitchDeg: Float, val centerX: Float, val centerY: Float, val scale: Float) {
        private val yawRad = Math.toRadians(yawDeg.toDouble())
        private val pitchRad = Math.toRadians(pitchDeg.toDouble())
        val cosY = cos(yawRad).toFloat()
        val sinY = sin(yawRad).toFloat()
        val cosP = cos(pitchRad).toFloat()
        val sinP = sin(pitchRad).toFloat()

        fun projectX(x: Float, y: Float, z: Float): Float {
            val x1 = x * cosY + z * sinY
            return centerX + scale * x1 * persp(x, y, z)
        }

        fun projectY(x: Float, y: Float, z: Float): Float {
            val z1 = -x * sinY + z * cosY
            val y1 = y - PIVOT_Y
            val y2 = y1 * cosP - z1 * sinP
            return centerY + scale * y2 * persp(x, y, z)
        }

        /** Distance along the view axis: larger is further away. */
        fun depth(x: Float, y: Float, z: Float): Float {
            val z1 = -x * sinY + z * cosY
            val y1 = y - PIVOT_Y
            return y1 * sinP + z1 * cosP
        }

        fun persp(x: Float, y: Float, z: Float): Float = FOCAL_U / (FOCAL_U + depth(x, y, z)).coerceAtLeast(60f)
    }
}
