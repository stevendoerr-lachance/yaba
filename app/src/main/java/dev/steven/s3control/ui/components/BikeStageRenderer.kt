package dev.steven.s3control.ui.components

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.LightMode
import dev.steven.s3control.ble.LockState
import dev.steven.s3control.ui.ShellLink
import dev.steven.s3control.ui.intro.Ease
import dev.steven.s3control.ui.intro.FilmWorld
import dev.steven.s3control.ui.intro.Geo
import dev.steven.s3control.ui.intro.Part
import dev.steven.s3control.ui.intro.StageLight
import dev.steven.s3control.ui.screens.RideTubeTone
import dev.steven.s3control.ui.theme.S3Palette
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * The stage's drawing (the composable is in BikeStage3D.kt, the pure part in BikeStageModel.kt): the callouts' tap targets
 * as drawn, the inks, the pooled primitives with their depth sort, and the renderer.
 */

/** The callouts' tap targets as last drawn (px), each at least 48 dp. Written in draw, read by the tap handler. */
internal class CalloutHits {
    val rects = ArrayList<Rect>(12)
    val links = ArrayList<ShellLink>(12)
    fun clear() {
        rects.clear()
        links.clear()
    }

    fun hit(at: Offset): ShellLink? {
        for (i in rects.indices.reversed()) if (rects[i].contains(at)) return links[i]
        return null
    }
}

// ---------------------------------------------------------------------------------------------------------
// Inks
// ---------------------------------------------------------------------------------------------------------

/** The colours one part is drawn in: live, or as fog lines (the Vorzeichen, and the bike while it is not connected). */
internal class Ink(
    val paint: Color,
    val farPaint: Color,
    val edge: Color,
    val tyre: Color,
    val metal: Color,
    val dark: Color,
    val capsule: Color,
    val capsuleLit: Color,
    val capsuleShade: Color,
    val capsuleEdge: Color,
    val ghost: Boolean,
)

internal fun liveInk(c: S3Palette): Ink = Ink(
    paint = c.paint,
    farPaint = lerp(c.paint, c.fog, 0.36f),
    edge = if (c.isDark) lerp(c.asphalt, c.rib, 0.45f) else lerp(c.fog, c.paint, 0.25f),
    tyre = if (c.isDark) lerp(c.asphalt, Color.Black, 0.55f) else c.paint,
    metal = c.fog,
    dark = c.rib,
    capsule = c.frame,
    capsuleLit = if (c.isDark) lerp(c.frame, c.rib, 0.55f) else lerp(c.frame, c.asphalt, 0.15f),
    capsuleShade = if (c.isDark) lerp(c.frame, c.asphalt, 0.65f) else lerp(c.frame, c.rib, 0.55f),
    capsuleEdge = c.rib,
    ghost = false,
)

/** Fog lines: every fill is the ground, every edge fog. */
internal fun blueprint(c: S3Palette): Ink = Ink(
    paint = c.asphalt,
    farPaint = c.asphalt,
    edge = c.fog,
    tyre = c.asphalt,
    metal = c.fog,
    dark = c.asphalt,
    capsule = c.asphalt,
    capsuleLit = c.asphalt,
    capsuleShade = c.asphalt,
    capsuleEdge = c.fog,
    ghost = true,
)

// ---------------------------------------------------------------------------------------------------------
// Primitives and the depth sort
// ---------------------------------------------------------------------------------------------------------

private const val KIND_SEG = 0
private const val KIND_DASH = 1
private const val KIND_POLY = 2
private const val KIND_DOT = 3
private const val KIND_PLANE = 4

private const val PLANE_SIDE = 0
private const val PLANE_LOCK = 1
private const val PLANE_GUARD = 2

internal class Prim {
    var kind = KIND_SEG
    var depth = 0f
    var x0 = 0f
    var y0 = 0f
    var x1 = 0f
    var y1 = 0f
    var widthPx = 1f
    var edgePx = 1f
    var fill: Color = Color.Unspecified
    var edge: Color = Color.Transparent
    var glow: Color = Color.Transparent
    var roundStart = true
    var roundEnd = true
    val polyX = FloatArray(12)
    val polyY = FloatArray(12)
    var polyCount = 0

    // planes
    var plane = PLANE_SIDE
    val matrix = android.graphics.Matrix()
    var mirrored = false
    var facing = true
    var ink: Ink? = null
    var accent: Color = Color.Transparent
}

/**
 * Builds the picture into a pool of primitives (the primitives are pooled; a frame still makes a few small objects, the
 * camera and the callouts' boxes among them), sorts them back to front and draws them. Planes (the capsule's flanks, the lock, the chain guard) are drawn in their own bike coordinates under a
 * perspective matrix, exactly as the film draws them flat.
 */
internal class StageRenderer {
    private val storage = ArrayList<Prim>(720)
    private val active = ArrayList<Prim>(720)
    private var cursor = 0
    private val path = Path()
    private val src = FloatArray(8)
    private val dst = FloatArray(8)
    private val pts = FloatArray(36)

    // the part transform: about the part's pivot, rotated in x-y, moved
    private var pvx = 0f
    private var pvy = 0f
    private var rc = 1f
    private var rs = 0f
    private var ox = 0f
    private var oy = 0f
    private var oz = 0f
    private var tx = 0f
    private var ty = 0f
    private var tz = 0f

    private lateinit var cam: BikeStage3DMath.Cam3D
    private var d = 1f
    private var k = 1f
    private lateinit var c: S3Palette
    private lateinit var ink: Ink
    private var accent: Color = Color.Transparent

    // the backdrop's paths, per size and camera
    private var backdropKey = 0L
    private val shafts = Array(3) { Path() }
    private val ellipses = Array(3) { Path() }
    private val bands = Array(2) { Path() }

    private val world: FilmWorld by lazy { FilmWorld.forStretch(1f) }

    private var dashEffect: PathEffect? = null
    private var dashDensity = 0f

    // the callouts' boxes of this frame, and the head light's cone
    private val placed = ArrayList<Rect>(12)
    private val beamX = FloatArray(4)
    private val beamY = FloatArray(4)
    private val beamZ = FloatArray(4)

    private fun obtain(kind: Int): Prim {
        val p = if (cursor < storage.size) storage[cursor] else Prim().also { storage.add(it) }
        cursor++
        p.kind = kind
        p.edge = Color.Transparent
        p.glow = Color.Transparent
        p.roundStart = true
        p.roundEnd = true
        active.add(p)
        return p
    }

    // --- the part transform ---

    private fun setPart(p: Part, explode: Float, arrivalHome: Float?, model: BikeModel3D) {
        // The exploded pose is the film's hang, drawn back to three quarters of its spread, with the side parts stepping out.
        val e = if (arrivalHome != null) 1f - arrivalHome else explode
        val frameDy = Geo.WHEEL_R - model.wheelR
        val px = pivotX(p, model)
        val py = if (p.isWheel) -model.wheelR else p.py + frameDy
        pvx = px
        pvy = py
        val hx = world.hangX(p) * HANG_SPREAD + px * (1f - HANG_SPREAD)
        val hy = world.hangY(p) * HANG_SPREAD + py * (1f - HANG_SPREAD) + HANG_DROP
        ox = (hx - px) * e
        oy = (hy - py) * e
        oz = sideStep(p) * e
        val rot = Math.toRadians((p.explodedRot * e).toDouble())
        rc = cos(rot).toFloat()
        rs = sin(rot).toFloat()
    }

    private fun pivotX(p: Part, model: BikeModel3D): Float = when (p) {
        Part.RearWheel -> -model.axleX
        Part.FrontWheel -> model.axleX
        else -> p.px
    }

    private fun t(x: Float, y: Float, z: Float) {
        val dx = x - pvx
        val dy = y - pvy
        tx = pvx + dx * rc - dy * rs + ox
        ty = pvy + dx * rs + dy * rc + oy
        tz = z + oz
    }

    // --- adders (bike coordinates, through the part transform) ---

    fun seg(
        ax: Float, ay: Float, az: Float,
        bx: Float, by: Float, bz: Float,
        widthU: Float,
        fill: Color,
        edge: Color = ink.edge,
        roundStart: Boolean = true,
        roundEnd: Boolean = true,
        bias: Float = 0f,
    ) {
        val p = obtain(KIND_SEG)
        t(ax, ay, az)
        val sx = tx; val sy = ty; val sz = tz
        t(bx, by, bz)
        val mx = (sx + tx) * 0.5f
        val my = (sy + ty) * 0.5f
        val mz = (sz + tz) * 0.5f
        p.depth = cam.depth(mx, my, mz) + bias
        p.x0 = cam.projectX(sx, sy, sz)
        p.y0 = cam.projectY(sx, sy, sz)
        p.x1 = cam.projectX(tx, ty, tz)
        p.y1 = cam.projectY(tx, ty, tz)
        p.widthPx = (widthU * cam.scale * cam.persp(mx, my, mz)).coerceAtLeast(0.8f * d)
        p.fill = fill
        val e = if (accent != Color.Transparent && edge != Color.Transparent) accent else edge
        p.edge = e
        p.edgePx = if (e == accent && accent != Color.Transparent) d else 0.75f * d
        p.roundStart = roundStart
        p.roundEnd = roundEnd
    }

    fun dot(x: Float, y: Float, z: Float, radiusU: Float, color: Color, glow: Color = Color.Transparent, bias: Float = 0f) {
        val p = obtain(KIND_DOT)
        t(x, y, z)
        p.depth = cam.depth(tx, ty, tz) + bias
        p.x0 = cam.projectX(tx, ty, tz)
        p.y0 = cam.projectY(tx, ty, tz)
        p.widthPx = (radiusU * cam.scale * cam.persp(tx, ty, tz)).coerceAtLeast(0.7f * d)
        p.fill = color
        p.glow = glow
    }

    /**
     * A flat polygon; [cull]: drawn only when it faces the camera. The capsule's faces are listed so that a face turned
     * to the camera runs with a negative signed area on screen (y down).
     */
    fun poly(n: Int, fill: Color, edge: Color = Color.Transparent, edgePx: Float = d, bias: Float = 0f, cull: Boolean = false, depthAt: FloatArray? = null): Boolean {
        var sx = 0f; var sy = 0f; var sz = 0f
        for (i in 0 until n) {
            t(pts[3 * i], pts[3 * i + 1], pts[3 * i + 2])
            pts[3 * i] = tx; pts[3 * i + 1] = ty; pts[3 * i + 2] = tz
            sx += tx; sy += ty; sz += tz
        }
        val p = obtain(KIND_POLY)
        for (i in 0 until n) {
            p.polyX[i] = cam.projectX(pts[3 * i], pts[3 * i + 1], pts[3 * i + 2])
            p.polyY[i] = cam.projectY(pts[3 * i], pts[3 * i + 1], pts[3 * i + 2])
        }
        if (cull && signedArea(p.polyX, p.polyY, n) >= 0f) {
            active.removeAt(active.size - 1)
            cursor--
            return false
        }
        p.polyCount = n
        p.depth = if (depthAt != null) cam.depth(depthAt[0], depthAt[1], depthAt[2]) + bias else cam.depth(sx / n, sy / n, sz / n) + bias
        p.fill = fill
        p.edge = edge
        p.edgePx = edgePx
        return true
    }

    /**
     * A plane at bike-z [z] spanning [x0]..[x1] × [y0]..[y1] (bike coordinates, through the part transform). The drawing
     * happens in those bike coordinates; [mirror] flips x so that what is drawn reads left to right from the other side.
     */
    fun plane(kind: Int, x0: Float, y0: Float, x1: Float, y1: Float, z: Float, mirror: Boolean, bias: Float = 0f, depthAt: FloatArray? = null): Prim {
        val p = obtain(KIND_PLANE)
        p.plane = kind
        p.mirrored = mirror
        p.ink = ink
        p.accent = accent
        src[0] = x0; src[1] = y0; src[2] = x1; src[3] = y0; src[4] = x1; src[5] = y1; src[6] = x0; src[7] = y1
        var cx = 0f; var cy = 0f; var cz = 0f
        for (i in 0 until 4) {
            val lx = if ((i == 1 || i == 2) != mirror) x1 else x0
            val ly = if (i < 2) y0 else y1
            t(lx, ly, z)
            dst[2 * i] = cam.projectX(tx, ty, tz)
            dst[2 * i + 1] = cam.projectY(tx, ty, tz)
            cx += tx; cy += ty; cz += tz
        }
        val area = signedArea(dst)
        // an edge-on plane has no picture (and no matrix to map it with)
        p.facing = area > 24f * d * d && p.matrix.setPolyToPoly(src, 0, dst, 0, 4)
        p.depth = if (depthAt != null) cam.depth(depthAt[0], depthAt[1], depthAt[2]) + bias else cam.depth(cx / 4f, cy / 4f, cz / 4f) + bias
        return p
    }

    fun dash(ax: Float, ay: Float, az: Float, bx: Float, by: Float, bz: Float, color: Color) {
        val p = obtain(KIND_DASH)
        p.x0 = cam.projectX(ax, ay, az)
        p.y0 = cam.projectY(ax, ay, az)
        p.x1 = cam.projectX(bx, by, bz)
        p.y1 = cam.projectY(bx, by, bz)
        p.depth = cam.depth((ax + bx) / 2f, (ay + by) / 2f, (az + bz) / 2f) + 30f
        p.fill = color
        p.widthPx = d
    }

    private fun signedArea(xs: FloatArray, ys: FloatArray, n: Int): Float {
        var a = 0f
        for (i in 0 until n) {
            val j = (i + 1) % n
            a += xs[i] * ys[j] - xs[j] * ys[i]
        }
        return a
    }

    private fun signedArea(q: FloatArray): Float {
        var a = 0f
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            a += q[2 * i] * q[2 * j + 1] - q[2 * j] * q[2 * i + 1]
        }
        return a
    }

    // -------------------------------------------------------------------------------------------------
    // The picture
    // -------------------------------------------------------------------------------------------------

    fun draw(
        scope: DrawScope,
        c: S3Palette,
        live: Ink,
        ghostInk: Ink,
        model: BikeModel3D,
        state: BikeState,
        yawDeg: Float,
        explode: Float,
        arrival: ArrivalFrame?,
        wheelSpin: Float,
        tubeFrame: MatrixFrame,
        tubePrevious: MatrixFrame,
        tubeSweep: Float,
        tubeTone: RideTubeTone,
        faulty: Set<StagePart>,
        callouts: Pair<List<CalloutSpec>, List<TextLayoutResult>>?,
        hits: CalloutHits,
        wheelLabel: TextLayoutResult?,
    ) = with(scope) {
        this@StageRenderer.c = c
        d = density
        val w = size.width
        val h = size.height
        // The camera pulls back for the exploded view, as the film's does (its exploded view needs the room).
        val spread = explode.coerceIn(0f, 1.1f)
        val kAssembled = min(w / (if (h > w * 0.9f) 206f else 224f), h / 176f)
        k = kAssembled * Ease.lerp(1f, 0.74f, spread.coerceAtMost(1f))
        val centerY = h * Ease.lerp(0.53f, 0.66f, spread.coerceAtMost(1f))
        cam = BikeStage3DMath.Cam3D(yawDeg, BikeStage3DMath.PITCH_DEG, w * 0.5f, centerY, k)
        val connected = state.isReady
        val lightSteps = arrival?.lightSteps ?: 3
        val lightsOn = connected && state.light == LightMode.ON

        clipRect(0f, 0f, w, h) {
            drawBackdrop(c, w, h, lightSteps)
            if (lightsOn) drawBeam(model, live, lightSteps, explode)
            buildBike(model, state, faulty, live, ghostInk, explode, arrival, wheelSpin, tubeFrame, tubePrevious, tubeSweep, tubeTone)
            render()
            if (wheelLabel != null && abs(BikeStage3DMath.signedDeg(yawDeg)) <= 40f) drawDimensionLine(model, wheelLabel)
            hits.clear()
            if (callouts != null) drawCallouts(model, explode, callouts.first, callouts.second, hits, w, h)
        }
    }

    // --- the backdrop: the film's light shafts in three flat steps, their pools on the ground, the road line ---

    private fun DrawScope.drawBackdrop(c: S3Palette, w: Float, h: Float, steps: Int) {
        val groundY = cam.projectY(0f, 0f, 0f)
        val key = (w.toLong() shl 40) xor (h.toLong() shl 20) xor (k * 1000f).toLong() xor (cam.centerY * 7f).toLong()
        if (key != backdropKey) {
            backdropKey = key
            for (i in 0 until 3) {
                val r = SHAFT_R[i]
                val rx = abs(cam.projectX(r, 0f, 0f) - cam.centerX)
                val near = cam.projectY(0f, 0f, -r)
                val far = cam.projectY(0f, 0f, r)
                val ry = (near - far) / 2f
                val ey = (near + far) / 2f
                val top = StageLight.SHAFT_TOP_HALF / 150f * rx
                shafts[i].reset()
                shafts[i].moveTo(cam.centerX - top, 0f)
                shafts[i].lineTo(cam.centerX + top, 0f)
                shafts[i].lineTo(cam.centerX + rx, ey)
                shafts[i].lineTo(cam.centerX - rx, ey)
                shafts[i].close()
                ellipses[i].reset()
                ellipses[i].addOval(Rect(cam.centerX - rx, ey - ry, cam.centerX + rx, ey + ry))
                if (i == 2) {
                    StageLight.TOP_BANDS.forEachIndexed { b, (band, _) ->
                        val w0 = Ease.lerp(top, rx, band.first)
                        val w1 = Ease.lerp(top, rx, band.second)
                        val y0 = ey * band.first
                        val y1 = ey * band.second
                        bands[b].reset()
                        bands[b].moveTo(cam.centerX - w0, y0)
                        bands[b].lineTo(cam.centerX + w0, y0)
                        bands[b].lineTo(cam.centerX + w1, y1)
                        bands[b].lineTo(cam.centerX - w1, y1)
                        bands[b].close()
                    }
                }
            }
        }
        // The light is a night thing: in the light theme only the first, lightest step stands, with its pool's rim.
        val shown = if (c.isDark) steps else min(steps, 1)
        for (i in 0 until shown) {
            val color = when (i) {
                0 -> c.frame
                1 -> c.rib
                else -> lerp(c.rib, c.led, StageLight.LED_STEP_MIX)
            }
            drawPath(shafts[i], color)
            drawPath(ellipses[i], color)
            if (i == 2) StageLight.TOP_BANDS.forEachIndexed { b, (_, alpha) -> drawPath(bands[b], c.led.copy(alpha = alpha)) }
        }
        if (!c.isDark && steps > 0) drawPath(ellipses[0], c.rib, style = Stroke(width = d))
        // the road: one flat rib line across the whole stage
        drawLine(c.rib, Offset(0f, groundY), Offset(w, groundY), strokeWidth = d)
    }

    /** The head light: three flat stepped cones of paint from the front of the tube to the road (film exception 5). */
    private fun DrawScope.drawBeam(model: BikeModel3D, live: Ink, steps: Int, explode: Float) {
        if (explode > 0.02f) return
        val frameDy = Geo.WHEEL_R - model.wheelR
        val lampX = Geo.TUBE_L + Geo.TUBE_W - 1f
        val lampY = Geo.TUBE_CY + frameDy
        for (i in (0 until min(steps, 3)).reversed()) {
            val reach = BEAM_REACH[i]
            val spread = BEAM_SPREAD[i]
            val xs = beamX; val ys = beamY; val zs = beamZ
            xs[0] = lampX; xs[1] = lampX; xs[2] = lampX + reach; xs[3] = lampX + reach
            ys[0] = lampY - 2f; ys[1] = lampY + 2f; ys[2] = 0f; ys[3] = 0f
            zs[0] = -2.5f; zs[1] = 2.5f; zs[2] = spread; zs[3] = -spread
            path.reset()
            for (v in 0 until 4) {
                val px = cam.projectX(xs[v], ys[v], zs[v])
                val py = cam.projectY(xs[v], ys[v], zs[v])
                if (v == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            path.close()
            drawPath(path, live.paint.copy(alpha = 0.08f))
        }
    }

    // --- the bike ---

    private fun buildBike(
        model: BikeModel3D,
        s: BikeState,
        faultyParts: Set<StagePart>,
        live: Ink,
        ghostInk: Ink,
        explode: Float,
        arrival: ArrivalFrame?,
        wheelSpin: Float,
        tubeFrame: MatrixFrame,
        tubePrevious: MatrixFrame,
        tubeSweep: Float,
        tubeTone: RideTubeTone,
    ) {
        cursor = 0
        active.clear()
        val connected = s.isReady
        // every part a fault names (BikeStage: faultyParts over all codes); nothing is outlined while not connected
        val faulty = if (connected) faultyParts else emptySet()
        val frameDy = Geo.WHEEL_R - model.wheelR
        val R = model.wheelR
        val ax = model.axleX
        val moving = connected && s.moving

        fun begin(p: Part, a: StagePart? = null, b: StagePart? = null, c3: StagePart? = null) {
            val home = arrival?.parts?.get(p.ordinal)
            setPart(p, explode, home, model)
            ink = if (!connected || (arrival != null && (arrival.ghost || home == 0f))) ghostInk else live
            val hit = (a != null && a in faulty) || (b != null && b in faulty) || (c3 != null && c3 in faulty)
            accent = if (hit && !ink.ghost) c.signal else Color.Transparent
        }

        // The construction axes of the exploded view: dash-dot, fog, from where a part sits to where it hangs.
        if (explode > 0.04f && arrival == null) {
            val axis = c.fog.copy(alpha = (explode * 0.9f).coerceIn(0f, 0.9f))
            for (p in Part.entries) {
                setPart(p, explode, null, model)
                val fromX = pvx; val fromY = pvy
                t(pvx, pvy, 0f)
                dash(fromX, fromY, 0f, tx, ty, tz, axis)
            }
        }

        // A. the wheels (rear: the e-shifter hub; front: the motor)
        begin(Part.RearWheel, StagePart.REAR_WHEEL, StagePart.SHIFTER)
        wheel(-ax, -R, R, wheelSpin, motor = false, hubAccent = accent, faultyRim = StagePart.REAR_WHEEL in faulty)
        begin(Part.FrontWheel, StagePart.FRONT_WHEEL, StagePart.FRONT_HUB)
        wheel(ax, -R, R, wheelSpin, motor = true, hubAccent = accent, faultyRim = StagePart.FRONT_WHEEL in faulty)

        // B. the fenders, two rows so that they have a width from the front
        begin(Part.RearFender, StagePart.FENDERS)
        fender(-ax, -R, R + 1.9f, Geo.REAR_FENDER_FROM, Geo.REAR_FENDER_TO)
        begin(Part.FrontFender, StagePart.FENDERS)
        fender(ax, -R, R + 1.9f, Geo.FRONT_FENDER_FROM, Geo.FRONT_FENDER_TO)

        // C. the rear triangle: stays left and right, the seat tube (from under the capsule), the bottom bracket, the chain
        // guard and its chainring cover on the near flank, crank, pedals, kickstand
        begin(Part.RearTri)
        val bbX = -9.5f
        val bbY = -36f + frameDy
        val capsuleBottom = Geo.TUBE_T + Geo.TUBE_H + frameDy
        seg(bbX, bbY, -4.4f, bbX, bbY, 4.4f, 9.6f, ink.paint, roundStart = false, roundEnd = false)
        val seatTop = clipToY(-24f, -80f + frameDy, bbX, -36.5f + frameDy, capsuleBottom)
        seg(seatTop, capsuleBottom, 0f, bbX, -36.5f + frameDy, 0f, 4.6f, ink.paint, roundStart = false)
        for (side in SIDES) {
            val fill = if (side < 0) ink.paint else ink.farPaint
            seg(-ax, -R, 4.6f * side, bbX, -35.5f + frameDy, 2.6f * side, 4.0f, fill)
            val stayTop = clipToY(-27f, -78f + frameDy, -ax, -R, capsuleBottom)
            seg(stayTop, capsuleBottom, 2.4f * side, -ax, -R, 4.6f * side, 3.6f, fill, roundStart = false)
        }
        guardPlanes(frameDy)
        // crank and pedals: a hub-motor bike, they stand still
        seg(-24.7f, -29.6f + frameDy, -6.4f, 10f, -23.6f + frameDy, 6.4f, 1.6f, ink.metal, Color.Transparent)
        seg(-27.5f, -30.2f + frameDy, -6.6f, -27.5f, -30.2f + frameDy, -12f, 1.8f, ink.metal, Color.Transparent)
        seg(12.5f, -23.8f + frameDy, 6.6f, 12.5f, -23.8f + frameDy, 12f, 1.8f, ink.metal, Color.Transparent)
        if (!moving) {
            seg(-10.1f, -20.5f + frameDy, -5.2f, -7.9f, 0f, -10.5f, 1.8f, ink.metal, Color.Transparent)
        }

        // D. the down tube, the battery in it: ten dots on the flank that faces the camera
        begin(Part.DownTube, StagePart.BATTERY)
        val dtTop = clipToY(37f, -78f + frameDy, -9.5f, -36.5f + frameDy, capsuleBottom)
        seg(dtTop, capsuleBottom, 0f, -9.5f, -36.5f + frameDy, 0f, 8.2f, ink.paint, roundStart = false)
        batteryDots(dtTop, capsuleBottom, -9.5f, -36.5f + frameDy, s)

        // E. the Kick-Lock: the film's plate on the near flank, its knob in signal (locked), led (open) or fog (unknown)
        begin(Part.Lock, StagePart.KICK_LOCK)
        val lockZ = -7.2f
        val lockDx = Geo.AXLE_X - ax
        val lp = plane(PLANE_LOCK, -62f + lockDx, -43f + frameDy, -38f + lockDx, -30f + frameDy, lockZ, mirror = false, bias = -0.6f)
        lp.fill = when {
            ink.ghost -> c.fog
            s.lock == null -> c.fog
            s.lock == LockState.UNLOCKED -> c.led
            else -> c.signal
        }
        lp.x0 = if (s.lock == LockState.UNLOCKED || s.lock == null) 0f else 1f
        lp.x1 = lockDx
        lp.y0 = frameDy

        // F. the fork: two blades from under the capsule to the axle
        begin(Part.Fork, StagePart.FORK)
        for (side in SIDES) {
            val fill = if (side < 0) ink.paint else ink.farPaint
            seg(38.3f, capsuleBottom, 3.6f * side, ax - 1f, -R, 3.9f * side, 4.6f, fill, roundStart = false)
        }
        seg(38.3f, capsuleBottom + 1.6f, -3.6f, 38.3f, capsuleBottom + 1.6f, 3.6f, 4.0f, ink.paint)

        // G. the saddle and its post (from the top of the capsule)
        begin(Part.Saddle, StagePart.SADDLE)
        val capsuleTop = Geo.TUBE_T + frameDy
        seg(-27f, capsuleTop, 0f, -27.6f, -100f + frameDy, 0f, 3.4f, ink.dark, ink.metal, roundStart = false)
        seg(-39f, -104.5f + frameDy, 0f, -15.5f, -103.6f + frameDy, 0f, 3.6f, ink.dark, ink.metal)
        seg(-36.5f, -104.8f + frameDy, -4.6f, -36.5f, -104.8f + frameDy, 4.6f, 3.6f, ink.dark, ink.metal)
        seg(-29f, -105.2f + frameDy, -3.6f, -29f, -105.2f + frameDy, 3.6f, 3.4f, ink.dark, ink.metal)

        // H. the cockpit: stem, the swept bar both ways, grips, the bell button (left) and boost (right)
        begin(Part.Cockpit, StagePart.COCKPIT)
        val stemTopY = -110f + frameDy
        seg(37.6f, capsuleTop, 0f, 36.2f, stemTopY, 0f, 3.8f, ink.paint, roundStart = false)
        for (side in SIDES) {
            val fill = if (side < 0) ink.paint else ink.farPaint
            seg(36.2f, stemTopY, 0f, 31.5f, -113.5f + frameDy, 9f * side, 3.2f, fill)
            seg(31.5f, -113.5f + frameDy, 9f * side, 27.5f, -115.5f + frameDy, 14f * side, 3.0f, fill)
            seg(27.5f, -115.5f + frameDy, 14f * side, 23f, -116.5f + frameDy, 21f * side, 4.4f, ink.dark, ink.metal)
        }
        val horn = !ink.ghost && s.buttons?.horn == true
        val boost = !ink.ghost && s.buttons?.boost == true
        dot(28.6f, -117.6f + frameDy, -13.6f, 1.05f, if (horn) c.led else ink.metal, if (horn) c.ledGlow else Color.Transparent, bias = -0.5f)
        dot(28.6f, -117.6f + frameDy, 13.6f, 1.05f, if (boost) c.led else ink.metal, if (boost) c.ledGlow else Color.Transparent, bias = -0.5f)
        if (model == BikeModel3D.X3) {
            // the X3's front carrier
            for (side in SIDES) seg(44f, capsuleTop - 1f, 9f * side, 60f, capsuleTop - 1f, 9f * side, 1.8f, ink.dark, ink.metal)
            seg(60f, capsuleTop - 1f, -9f, 60f, capsuleTop - 1f, 9f, 1.8f, ink.dark, ink.metal)
        }

        // I. the top tube: the film's capsule as a solid, the matrix on both flanks, the lights at its ends
        begin(Part.Tube, StagePart.TUBE, StagePart.LIGHT_FRONT, StagePart.LIGHT_REAR)
        capsule(frameDy, s, tubeFrame, tubePrevious, tubeSweep, tubeTone, faulty, arrival?.lightSteps ?: 3)
    }

    /** The x at which the line a..b crosses y = [y] (a's x for a level line). */
    private fun clipToY(ax: Float, ay: Float, bx: Float, by: Float, y: Float): Float {
        if (by == ay) return ax
        val f = ((y - ay) / (by - ay)).coerceIn(0f, 1f)
        return ax + (bx - ax) * f
    }

    private fun wheel(cx: Float, cy: Float, R: Float, spin: Float, motor: Boolean, hubAccent: Color, faultyRim: Boolean) {
        val tyreMid = R - Geo.TYRE_T / 2f
        val rim = R - (Geo.WHEEL_R - Geo.RIM_R)
        val keep = accent
        accent = if (faultyRim) c.signal else Color.Transparent
        // the balloon tyre as a solid band: a ring of thick strokes with square ends, each reaching a little into its
        // neighbours, so the band is smooth and still sorts piece by piece against the stays and the fork
        arcBand(cx, cy, tyreMid, 0f, 0f, 360f, WHEEL_SEGS, Geo.TYRE_T + 0.6f, ink.tyre, c.fog, closed = true)
        accent = Color.Transparent
        for (i in 0 until WHEEL_SEGS step 2) {
            seg(cx + COS[i] * rim, cy + SIN[i] * rim, 0f, cx + COS[i + 2] * rim, cy + SIN[i + 2] * rim, 0f, 0.9f, ink.metal, Color.Transparent, bias = -0.3f)
        }
        // twelve spokes, laced to both flanges
        val r0 = if (motor) 8.2f else 3.6f
        for (i in 0 until 12) {
            val a = Math.toRadians((30.0 * i) + spin)
            val ca = cos(a).toFloat()
            val sa = sin(a).toFloat()
            val flange = if (i % 2 == 0) -2.8f else 2.8f
            seg(cx + ca * r0, cy + sa * r0, flange, cx + ca * (rim - 0.4f), cy + sa * (rim - 0.4f), 0f, 0.55f, ink.metal, Color.Transparent)
        }
        // the hub: the motor's drum and its rotor, or the e-shifter's hub
        accent = hubAccent
        val hubW = if (motor) 12.6f else 7.6f
        seg(cx, cy, -3.4f, cx, cy, 3.4f, hubW, ink.dark, c.fog, roundStart = false, roundEnd = false)
        dot(cx, cy, -3.9f, if (motor) 2.2f else 1.3f, ink.paint, bias = -0.2f)
        dot(cx, cy, 3.9f, if (motor) 2.2f else 1.3f, ink.paint, bias = -0.2f)
        if (motor) {
            for (i in 0 until 6) {
                val a = Math.toRadians(60.0 * i + 15.0 + spin)
                val ca = cos(a).toFloat()
                val sa = sin(a).toFloat()
                seg(cx + ca * 3.4f, cy + sa * 3.4f, -4.2f, cx + ca * 7.6f, cy + sa * 7.6f, -4.2f, 0.6f, ink.metal, Color.Transparent, bias = -0.4f)
            }
        }
        accent = keep
    }

    private fun fender(cx: Float, cy: Float, r: Float, a0: Float, a1: Float) {
        for (side in SIDES) arcBand(cx, cy, r, 2.3f * side, a0, a1, 16, Geo.FENDER_W, ink.dark, c.fog, closed = false)
    }

    /**
     * A band along the arc about ([cx], [cy]) at bike-z [z], from [a0] to [a1] degrees, in [n] pieces with square ends that
     * overlap by a quarter of a piece; an open arc keeps round ends at its two extremes.
     */
    private fun arcBand(cx: Float, cy: Float, r: Float, z: Float, a0: Float, a1: Float, n: Int, widthU: Float, fill: Color, edge: Color, closed: Boolean) {
        val step = (a1 - a0) / n
        val over = step * 0.25f
        for (i in 0 until n) {
            val from = a0 + step * i - if (closed || i > 0) over else 0f
            val to = a0 + step * (i + 1) + if (closed || i < n - 1) over else 0f
            val ra = Math.toRadians(from.toDouble())
            val rb = Math.toRadians(to.toDouble())
            seg(
                cx + cos(ra).toFloat() * r, cy + sin(ra).toFloat() * r, z,
                cx + cos(rb).toFloat() * r, cy + sin(rb).toFloat() * r, z,
                widthU, fill, edge,
                roundStart = !closed && i == 0,
                roundEnd = !closed && i == n - 1,
            )
        }
    }

    private fun guardPlanes(frameDy: Float) {
        // The closed chain guard and the chainring cover: flat on the near flank, drawn as the film draws them.
        val g = plane(PLANE_GUARD, -64f, -44f + frameDy, -0.5f, -19.5f + frameDy, -5.4f, mirror = false, bias = 0.4f)
        g.y0 = frameDy
    }

    private fun batteryDots(ax: Float, ay: Float, bx: Float, by: Float, s: BikeState) {
        // the flank that faces the camera
        val near = if (cam.depth(10f, -55f, -5f) < cam.depth(10f, -55f, 5f)) -1f else 1f
        val lit = s.battery?.let { ceil(it / 10f).toInt().coerceIn(0, 10) } ?: 0
        // the window the dots sit in: the tube's own frame tone, so that the dots read on a white or a black frame
        val w0 = 0.86f
        val w1 = 0.86f - 9 * 0.072f
        seg(
            ax + (bx - ax) * (w0 + 0.03f), ay + (by - ay) * (w0 + 0.03f), 4.15f * near,
            ax + (bx - ax) * (w1 - 0.05f), ay + (by - ay) * (w1 - 0.05f), 4.15f * near,
            2.3f, if (ink.ghost) c.asphalt else c.frame, if (ink.ghost) c.fog else c.rib, bias = -1.2f,
        )
        val warm = s.charging == true || (s.battery ?: 100) <= 15
        val on = if (warm) c.lamp else c.led
        val glow = if (warm) Color.Transparent else c.ledGlow
        for (i in 0 until 10) {
            // along the tube from its foot (1 = empty end) to its top
            val f = 0.84f - i * 0.072f
            val x = ax + (bx - ax) * f
            val y = ay + (by - ay) * f
            val isLit = !ink.ghost && i < lit
            dot(x, y, 4.3f * near, if (isLit) 0.6f else 0.4f, if (isLit) on else c.ledOff, if (isLit) glow else Color.Transparent, bias = -1.5f)
        }
    }

    /**
     * The capsule: the film's 84 × 21.8 u top tube, 11 u deep. A convex solid: its back faces are culled, its visible faces
     * are shaded in three flat steps by their normals, and both flanks carry the matrix (each reads left to right from its
     * own side). The interior parts end at its skin, so it sorts as one body.
     */
    private fun capsule(
        frameDy: Float,
        s: BikeState,
        frame: MatrixFrame,
        previous: MatrixFrame,
        sweep: Float,
        tone: RideTubeTone,
        faulty: Set<StagePart>,
        lightSteps: Int,
    ) {
        val L = Geo.TUBE_L
        val T = Geo.TUBE_T + frameDy
        val W = Geo.TUBE_W
        val H = Geo.TUBE_H
        val r = H / 2f
        val cy = T + r
        val hz = CAPSULE_HALF_DEPTH
        // the centre in camera depth: the faces sort as one body
        t(Geo.TUBE_CX, cy, 0f)
        val center = capsuleCenter
        center[0] = tx; center[1] = ty; center[2] = tz

        val edge = if (accent != Color.Transparent) accent else ink.capsuleEdge
        // the two flat runs, top and bottom (their silhouette reads by the flat step against the ground)
        quad(L + r, T, -hz, L + W - r, T, -hz, L + W - r, T, hz, L + r, T, hz, ink.capsuleLit, Color.Transparent, center)
        quad(L + r, T + H, hz, L + W - r, T + H, hz, L + W - r, T + H, -hz, L + r, T + H, -hz, ink.capsuleShade, Color.Transparent, center)
        // the two rounded ends, in facets
        for (end in 0..1) {
            val ex = if (end == 0) L + W - r else L + r
            for (i in 0 until CAP_FACETS) {
                // front end: from the top (-90) over the front (0) to the bottom (90); rear end: from the bottom over the back
                val a0 = if (end == 0) -90f + 180f * i / CAP_FACETS else 90f + 180f * i / CAP_FACETS
                val a1 = if (end == 0) -90f + 180f * (i + 1) / CAP_FACETS else 90f + 180f * (i + 1) / CAP_FACETS
                val r0 = Math.toRadians(a0.toDouble())
                val r1 = Math.toRadians(a1.toDouble())
                val x0 = ex + r * cos(r0).toFloat()
                val y0 = cy + r * sin(r0).toFloat()
                val x1 = ex + r * cos(r1).toFloat()
                val y1 = cy + r * sin(r1).toFloat()
                val mid = (a0 + a1) / 2f
                val ny = sin(Math.toRadians(mid.toDouble())).toFloat()
                val fill = when {
                    ny < -0.45f -> ink.capsuleLit
                    ny > 0.45f -> ink.capsuleShade
                    else -> ink.capsule
                }
                quad(x0, y0, -hz, x1, y1, -hz, x1, y1, hz, x0, y0, hz, fill, Color.Transparent, center)
            }
        }
        // the flanks: the near one with the live matrix; each is a plane drawn in its own coordinates
        for (side in SIDES) {
            val p = plane(PLANE_SIDE, L, T, L + W, T + H, hz * side, mirror = side > 0, bias = -0.01f, depthAt = center)
            // the flank at -z faces the camera when its corners run clockwise; the +z flank is mirrored, so the same test holds
            if (!p.facing) {
                active.removeAt(active.size - 1)
                cursor--
                continue
            }
            p.x0 = sweep
            p.y0 = frameDy
            p.fill = when {
                ink.ghost && s.isReady -> c.fog
                tone == RideTubeTone.SIGNAL -> c.signal
                tone == RideTubeTone.DIM -> c.fog
                else -> c.led
            }
            p.glow = when {
                ink.ghost -> Color.Transparent
                tone == RideTubeTone.SIGNAL -> if (c.isDark) c.signal.copy(alpha = 0.33f) else Color.Transparent
                tone == RideTubeTone.DIM -> Color.Transparent
                else -> c.ledGlow
            }
            p.edge = edge
            frames[0] = frame
            frames[1] = previous
            // a flank has no polygon: polyCount carries the faulty lamps as bits (1 the head lamp, 2 the rear lamp)
            p.polyCount = (if (StagePart.LIGHT_FRONT in faulty) 1 else 0) or (if (StagePart.LIGHT_REAR in faulty) 2 else 0)
            // the light comes on with the cuts: the head lamp with the first, the rear lamp with the last
            p.x1 = if (s.isReady && s.light == LightMode.ON && !ink.ghost) lightSteps.toFloat() else 0f
        }
    }

    private val frames = arrayOf(MatrixFrame.Empty, MatrixFrame.Empty)
    private val capsuleCenter = FloatArray(3)

    private fun quad(
        x0: Float, y0: Float, z0: Float, x1: Float, y1: Float, z1: Float,
        x2: Float, y2: Float, z2: Float, x3: Float, y3: Float, z3: Float,
        fill: Color, edge: Color, depthAt: FloatArray,
    ) {
        pts[0] = x0; pts[1] = y0; pts[2] = z0
        pts[3] = x1; pts[4] = y1; pts[5] = z1
        pts[6] = x2; pts[7] = y2; pts[8] = z2
        pts[9] = x3; pts[10] = y3; pts[11] = z3
        poly(4, fill, edge, d, bias = 0f, cull = true, depthAt = depthAt)
    }

    // -------------------------------------------------------------------------------------------------
    // Rasterising
    // -------------------------------------------------------------------------------------------------

    private fun DrawScope.render() {
        // back to front; equal depths keep their order (the capsule's faces)
        active.sortWith { a, b -> b.depth.compareTo(a.depth) }
        for (i in 0 until active.size) {
            val p = active[i]
            when (p.kind) {
                KIND_SEG -> drawSeg(p)
                KIND_DASH -> drawLine(p.fill, Offset(p.x0, p.y0), Offset(p.x1, p.y1), strokeWidth = p.widthPx, pathEffect = dashes())
                KIND_POLY -> {
                    path.reset()
                    path.moveTo(p.polyX[0], p.polyY[0])
                    for (v in 1 until p.polyCount) path.lineTo(p.polyX[v], p.polyY[v])
                    path.close()
                    drawPath(path, p.fill)
                    if (p.edge != Color.Transparent) drawPath(path, p.edge, style = Stroke(width = p.edgePx, join = StrokeJoin.Round))
                }
                KIND_DOT -> {
                    val at = Offset(p.x0, p.y0)
                    if (p.glow.alpha > 0f) drawLedDot(at, p.widthPx, p.fill, p.glow) else drawCircle(p.fill, p.widthPx, at)
                }
                // a plane seen from behind (or edge-on) has no matrix of this frame: its back is hidden behind the wheel
                KIND_PLANE -> if (p.facing) drawPlane(p)
            }
        }
    }

    /** The construction axes' dash-dot, built when the first dash is drawn and kept for this density. */
    private fun dashes(): PathEffect {
        val kept = dashEffect
        if (kept != null && dashDensity == d) return kept
        return PathEffect.dashPathEffect(floatArrayOf(6f * d, 2.5f * d, 1f * d, 2.5f * d)).also {
            dashEffect = it
            dashDensity = d
        }
    }

    private fun DrawScope.drawSeg(p: Prim) {
        val a = Offset(p.x0, p.y0)
        val b = Offset(p.x1, p.y1)
        val both = p.roundStart && p.roundEnd
        val cap = if (both) StrokeCap.Round else StrokeCap.Butt
        if (p.edge != Color.Transparent) {
            val we = p.widthPx + 2f * p.edgePx
            // A square end of the edge stops a little short, so that the neighbour's fill (they overlap) covers the seam and
            // no antialiased edge line shows across a band of pieces (the tyres, the fenders).
            var ea = a
            var eb = b
            if (!p.roundStart || !p.roundEnd) {
                val dx = b.x - a.x
                val dy = b.y - a.y
                val len = sqrt(dx * dx + dy * dy)
                if (len > 0.001f) {
                    val pull = min(1.5f * d, len * 0.12f) / len
                    if (!p.roundStart) ea = Offset(a.x + dx * pull, a.y + dy * pull)
                    if (!p.roundEnd) eb = Offset(b.x - dx * pull, b.y - dy * pull)
                }
            }
            drawLine(p.edge, ea, eb, strokeWidth = we, cap = cap)
            if (!both) {
                if (p.roundStart) drawCircle(p.edge, we / 2f, a)
                if (p.roundEnd) drawCircle(p.edge, we / 2f, b)
            }
        }
        drawLine(p.fill, a, b, strokeWidth = p.widthPx, cap = cap)
        if (!both) {
            if (p.roundStart) drawCircle(p.fill, p.widthPx / 2f, a)
            if (p.roundEnd) drawCircle(p.fill, p.widthPx / 2f, b)
        }
    }

    private fun DrawScope.drawPlane(p: Prim) {
        val pink = p.ink ?: return
        drawIntoCanvas { canvas ->
            canvas.save()
            canvas.nativeCanvas.concat(p.matrix)
            // 1 dp in bike units on this plane (near enough: the plane's own scale at its middle)
            val u = d / k
            when (p.plane) {
                PLANE_SIDE -> drawFlank(p, pink, u)
                PLANE_LOCK -> drawLockPlate(p, pink, u)
                PLANE_GUARD -> drawGuard(p, pink, u)
            }
            canvas.restore()
        }
    }

    /** A flank of the capsule in bike coordinates (mirrored for the +z flank), with the matrix and the lamps. */
    private fun DrawScope.drawFlank(p: Prim, pink: Ink, u: Float) {
        val frameDy = p.y0
        val rect = Rect(Geo.TUBE_L, Geo.TUBE_T + frameDy, Geo.TUBE_L + Geo.TUBE_W, Geo.TUBE_T + Geo.TUBE_H + frameDy)
        val r = rect.height / 2f
        drawRoundRect(pink.capsule, rect.topLeft, rect.size, CornerRadius(r, r))
        drawRoundRect(p.edge, rect.topLeft, rect.size, CornerRadius(r, r), style = Stroke(width = u))
        // which end is the front on this flank: the mirrored flank has the front on its left
        // the lamps sit in the capsule's round ends, clear of the matrix's outer columns
        val frontX = if (p.mirrored) rect.left + r * 0.4f else rect.right - r * 0.4f
        val rearX = if (p.mirrored) rect.right - r * 0.4f else rect.left + r * 0.4f
        val lights = p.x1 >= 1f
        val rearLight = p.x1 >= 3f
        val barH = rect.height * 0.42f
        val barW = TubeDefaults.BarWidth.value * u
        val midY = rect.top + r
        // the head lamp: paint (white on the night palette) while the light is on
        val head = when {
            pink.ghost -> c.fog
            lights -> if (c.isDark) Color.White else c.paint
            else -> c.rib
        }
        drawRoundRect(head, Offset(frontX - barW / 2f, midY - barH / 2f), Size(barW, barH), CornerRadius(barW, barW))
        // the rear lamp: a cluster of signal dots while the light is on (the real state), ghost dots while it is off
        val rearOn = rearLight && !pink.ghost
        for (row in 0 until 4) for (col in 0 until 2) {
            val at = Offset(rearX + (col - 0.5f) * 1.5f, midY + (row - 1.5f) * 1.5f)
            if (rearOn) drawLedDot(at, 0.55f, c.signal, if (c.isDark) c.signal.copy(alpha = 0.33f) else Color.Transparent)
            else drawCircle(c.ledOff, 0.4f, at)
        }
        if (p.polyCount and 1 != 0) drawRoundRect(c.signal, Offset(frontX - barW / 2f - u, midY - barH / 2f - u), Size(barW + 2 * u, barH + 2 * u), CornerRadius(barW, barW), style = Stroke(width = u))
        if (p.polyCount and 2 != 0) drawCircle(c.signal, 3.4f, Offset(rearX, midY), style = Stroke(width = u))
        // the matrix: the hero's frame, its 40 columns, the same dots as the hero tube
        val fieldW = MATRIX_COLUMNS * MATRIX_PITCH
        val origin = Offset(rect.left + (rect.width - fieldW) / 2f, rect.top + (rect.height - 7 * MATRIX_PITCH) / 2f)
        drawMatrixField(
            shown = frames[0],
            previous = frames[1],
            sweepCol = p.x0 * (MATRIX_COLUMNS + 2),
            sweeping = p.x0 < 1f,
            columns = MATRIX_COLUMNS,
            origin = origin,
            pitch = MATRIX_PITCH,
            lit = p.fill,
            unlit = c.ledOff,
            glow = p.glow,
        )
    }

    /** The film's Kick-Lock: block, slot, the knob at the open end (led) or the closed end (signal), the lever. */
    private fun DrawScope.drawLockPlate(p: Prim, pink: Ink, u: Float) {
        val dy = p.y0
        val dx = p.x1
        val closed = p.x0 > 0.5f
        val block = if (pink.ghost) c.asphalt else c.rib
        val stroke = if (p.accent != Color.Transparent) p.accent else c.fog
        drawRoundRect(block, Offset(-61f + dx, -42f + dy), Size(13f, 9f), CornerRadius(2f, 2f))
        drawRoundRect(stroke, Offset(-61f + dx, -42f + dy), Size(13f, 9f), CornerRadius(2f, 2f), style = Stroke(width = if (p.accent != Color.Transparent) u * 1.4f else 0.7f))
        drawRoundRect(c.asphalt, Offset(-59.5f + dx, -39.4f + dy), Size(9f, 2.4f), CornerRadius(1.2f, 1.2f))
        drawRoundRect(c.rib, Offset(-59.5f + dx, -39.4f + dy), Size(9f, 2.4f), CornerRadius(1.2f, 1.2f), style = Stroke(width = 0.4f))
        val knob = Offset((if (closed) -52.4f else -57.6f) + dx, -38.2f + dy)
        val knobGlow = when {
            pink.ghost || !c.isDark -> Color.Transparent
            p.fill == c.led -> c.ledGlow
            p.fill == c.signal -> c.signal.copy(alpha = 0.33f)
            else -> Color.Transparent
        }
        drawLedDot(knob, 1.25f, p.fill, knobGlow)
        // the lever, turned 14 degrees about its root while the lock is closed (as the film turns it)
        val a = if (closed) Math.toRadians(14.0) else 0.0
        val ca = cos(a).toFloat()
        val sa = sin(a).toFloat()
        val root = Offset(-48f + dx, -34.5f + dy)
        drawLine(c.fog, root, Offset(root.x + 8f * ca - 2.7f * sa, root.y + 8f * sa + 2.7f * ca), strokeWidth = 2f, cap = StrokeCap.Round)
    }

    /** The film's closed chain guard along the chainstay and the chainring cover with its five bolts. */
    private fun DrawScope.drawGuard(p: Prim, pink: Ink, u: Float) {
        val dy = p.y0
        path.reset()
        path.moveTo(-61.5f, -42.4f + dy); path.lineTo(-14f, -37.6f + dy); path.lineTo(-15.8f, -20.2f + dy)
        path.lineTo(-55.5f, -27f + dy); path.lineTo(-62.5f, -29.5f + dy); path.close()
        drawPath(path, if (pink.ghost) c.asphalt else c.rib)
        drawPath(path, c.fog, style = Stroke(width = 0.8f, join = StrokeJoin.Round))
        val ring = Offset(-9.1f, -28.1f + dy)
        drawCircle(c.fog, 8.4f, ring)
        drawCircle(if (pink.ghost) c.asphalt else c.rib, 7.6f, ring)
        for (i in 0 until 5) {
            val a = Math.toRadians(72.0 * i)
            drawCircle(c.fog, 0.6f, Offset(ring.x + cos(a).toFloat() * 5f, ring.y + sin(a).toFloat() * 5f))
        }
        drawCircle(c.fog, 2.2f, ring)
    }

    // -------------------------------------------------------------------------------------------------
    // The Maßlinie and the callouts (screen space)
    // -------------------------------------------------------------------------------------------------

    /** The front wheel's diameter as a Maßlinie under it: 1 dp fog, 45° end strokes, the value above the line in measure. */
    private fun DrawScope.drawDimensionLine(model: BikeModel3D, label: TextLayoutResult) {
        val R = model.wheelR
        val ax = model.axleX
        val ax0 = cam.projectX(ax - R, 0f, 0f)
        val ax1 = cam.projectX(ax + R, 0f, 0f)
        val ay0 = cam.projectY(ax - R, 0f, 0f)
        val ay1 = cam.projectY(ax + R, 0f, 0f)
        val lineY = max(ay0, ay1) + 14f * d
        val left = min(ax0, ax1)
        val right = max(ax0, ax1)
        if (right - left < 40f * d || lineY > size.height - 2f * d) return
        val fog = c.fog
        // the extension lines: from 2 dp under the tyre's extreme points to 3 dp past the line
        val leftY = if (ax0 < ax1) ay0 else ay1
        val rightY = if (ax0 < ax1) ay1 else ay0
        drawLine(fog, Offset(left, leftY + 2f * d), Offset(left, lineY + 3f * d), strokeWidth = d)
        drawLine(fog, Offset(right, rightY + 2f * d), Offset(right, lineY + 3f * d), strokeWidth = d)
        drawLine(fog, Offset(left, lineY), Offset(right, lineY), strokeWidth = d)
        val tick = 3f * d
        drawLine(fog, Offset(left - tick, lineY + tick), Offset(left + tick, lineY - tick), strokeWidth = d)
        drawLine(fog, Offset(right - tick, lineY + tick), Offset(right + tick, lineY - tick), strokeWidth = d)
        val tx = (left + right) / 2f - label.size.width / 2f
        val ty = lineY - label.size.height - 1f * d
        drawRect(c.asphalt, Offset(tx - 3f * d, ty), Size(label.size.width + 6f * d, label.size.height.toFloat()))
        drawText(label, color = fog, topLeft = Offset(tx, ty))
    }

    /** The anchor of a callout on its part, in bike coordinates before the part's transform. */
    private fun anchorOf(part: StagePart, model: BikeModel3D): Triple<Float, Float, Float> {
        val dy = Geo.WHEEL_R - model.wheelR
        val near = if (cam.depth(0f, -50f, -5f) < cam.depth(0f, -50f, 5f)) -1f else 1f
        return when (part) {
            StagePart.TUBE -> Triple(Geo.TUBE_CX, Geo.TUBE_T + dy, 0f)
            StagePart.LIGHT_FRONT -> Triple(Geo.TUBE_L + Geo.TUBE_W, Geo.TUBE_CY + dy, 0f)
            StagePart.LIGHT_REAR -> Triple(Geo.TUBE_L, Geo.TUBE_CY + dy, 0f)
            StagePart.KICK_LOCK -> Triple(-54.5f + Geo.AXLE_X - model.axleX, -38.2f + dy, -7.2f)
            StagePart.BATTERY -> Triple(16f, -59f + dy, 4.3f * near)
            StagePart.FRONT_HUB -> Triple(model.axleX, -model.wheelR, 6.3f * near)
            StagePart.FRONT_WHEEL -> Triple(model.axleX + model.wheelR * 0.71f, -model.wheelR * 0.29f, 0f)
            StagePart.SHIFTER -> Triple(-model.axleX, -model.wheelR, 3.8f * near)
            StagePart.REAR_WHEEL -> Triple(-model.axleX - model.wheelR * 0.71f, -model.wheelR * 0.29f, 0f)
            StagePart.COCKPIT -> Triple(28.6f, -117.6f + dy, -13.6f)
            StagePart.SADDLE -> Triple(-27f, -105f + dy, 0f)
            StagePart.FORK -> Triple(47f, -55f + dy, -3.8f)
            StagePart.FENDERS -> Triple(model.axleX, -model.wheelR - model.wheelR - 1.9f, 0f)
        }
    }

    /**
     * Bezugszeichen: a 3 dp dot on the part, a 1 dp fog leader, the label in measure on a knock-out of the ground. Each
     * label tries its part's own directions and takes the first place inside the stage that no other label holds.
     */
    private fun DrawScope.drawCallouts(
        model: BikeModel3D,
        explode: Float,
        specs: List<CalloutSpec>,
        layouts: List<TextLayoutResult>,
        hits: CalloutHits,
        w: Float,
        h: Float,
    ) {
        placed.clear()
        val pad = 3f * d
        val baseLead = (if (explode > 0.5f) 20f else 30f) * d
        for (i in specs.indices) {
            val spec = specs[i]
            val text = layouts.getOrNull(i) ?: continue
            val (bx, by, bz) = anchorOf(spec.part, model)
            setPart(spec.part.filmPart(), explode, null, model)
            t(bx, by, bz)
            val anchor = Offset(cam.projectX(tx, ty, tz), cam.projectY(tx, ty, tz))
            val tw = text.size.width + 2 * pad
            val th = text.size.height + 2 * pad
            var best: Rect? = null
            var bestEnd = anchor
            var bestCost = Float.MAX_VALUE
            val dirs = directionsFor(spec.part)
            search@ for (reach in LEADS) for (dir in dirs) {
                val lead = baseLead * reach
                val end = Offset(anchor.x + DIRS_X[dir] * lead, anchor.y + DIRS_Y[dir] * lead)
                val left = when {
                    DIRS_X[dir] > 0.3f -> end.x
                    DIRS_X[dir] < -0.3f -> end.x - tw
                    else -> end.x - tw / 2f
                }
                val top = when {
                    DIRS_Y[dir] > 0.3f -> end.y
                    DIRS_Y[dir] < -0.3f -> end.y - th
                    else -> end.y - th / 2f
                }
                // kept inside the stage; what it still covers of the labels already placed is its cost
                val cl = left.coerceIn(0f, max(0f, w - tw))
                val ct = top.coerceIn(0f, max(0f, h - th))
                val r = Rect(cl, ct, cl + tw, ct + th)
                var cost = 0f
                for (o in placed) cost += overlapArea(o, r)
                // a label that had to be pushed back inside reads worse than one where it was meant to be
                cost += (abs(cl - left) + abs(ct - top)) * 0.5f
                if (cost < bestCost) {
                    bestCost = cost
                    best = r
                    bestEnd = end
                }
                if (cost == 0f) break@search
            }
            val r = best ?: continue
            placed.add(r)
            val labelColor = if (spec.kind == CalloutKind.FAULT) c.signal else c.paint
            val dotColor = if (spec.kind == CalloutKind.FAULT) c.signal else c.fog
            // the leader runs to the nearest point of the label's box
            val to = Offset(bestEnd.x.coerceIn(r.left, r.right), bestEnd.y.coerceIn(r.top, r.bottom))
            drawLine(c.fog, anchor, to, strokeWidth = d)
            drawCircle(dotColor, 1.5f * d, anchor)
            drawRect(c.asphalt, r.topLeft, r.size)
            drawText(text, color = labelColor, topLeft = Offset(r.left + pad, r.top + pad))
            // 48 dp to touch, centred on the label
            val minT = 48f * d
            val hit = Rect(
                r.center.x - max(r.width, minT) / 2f, r.center.y - max(r.height, minT) / 2f,
                r.center.x + max(r.width, minT) / 2f, r.center.y + max(r.height, minT) / 2f,
            )
            hits.rects.add(hit)
            hits.links.add(spec.link)
        }
    }

    private fun directionsFor(part: StagePart): IntArray = when (part) {
        StagePart.BATTERY -> TRY_BATTERY
        StagePart.KICK_LOCK -> TRY_LOCK
        StagePart.SHIFTER, StagePart.REAR_WHEEL -> TRY_REAR
        StagePart.FRONT_HUB, StagePart.FRONT_WHEEL, StagePart.FORK, StagePart.FENDERS -> TRY_FRONT
        StagePart.LIGHT_FRONT -> TRY_LIGHT_FRONT
        StagePart.LIGHT_REAR -> TRY_LIGHT_REAR
        StagePart.COCKPIT -> TRY_COCKPIT
        StagePart.TUBE -> TRY_TUBE
        StagePart.SADDLE -> TRY_SADDLE
    }

    private companion object {
        val SIDES = floatArrayOf(-1f, 1f)
        /** The leader's length steps a callout tries, as a share of its base length. */
        val LEADS = floatArrayOf(1f, 1.7f, 2.6f)
        const val WHEEL_SEGS = 40
        val COS = FloatArray(WHEEL_SEGS + 1) { cos(2.0 * PI * it / WHEEL_SEGS).toFloat() }
        val SIN = FloatArray(WHEEL_SEGS + 1) { sin(2.0 * PI * it / WHEEL_SEGS).toFloat() }
        const val CAPSULE_HALF_DEPTH = 5.6f
        const val CAP_FACETS = 6
        const val MATRIX_COLUMNS = 40
        /** 40 columns in the film's capsule: 67.2 u of field, 8.4 u at each end for the lamps. */
        const val MATRIX_PITCH = 1.68f

        /** The exploded view: the film's hang at this share of its spread, lowered so that it stays on the stage. */
        const val HANG_SPREAD = 0.75f
        const val HANG_DROP = 18f
        val SHAFT_R = floatArrayOf(112f, 82f, 54f)
        val BEAM_REACH = floatArrayOf(84f, 64f, 44f)
        val BEAM_SPREAD = floatArrayOf(26f, 18f, 11f)

        const val DIR_U = 0
        const val DIR_UR = 1
        const val DIR_R = 2
        const val DIR_DR = 3
        const val DIR_D = 4
        const val DIR_DL = 5
        const val DIR_L = 6
        const val DIR_UL = 7
        private val S = 0.7071f
        val DIRS_X = floatArrayOf(0f, S, 1f, S, 0f, -S, -1f, -S)
        val DIRS_Y = floatArrayOf(-1f, -S, 0f, S, 1f, S, 0f, -S)

        /** The directions a part's label tries, in order. */
        val TRY_BATTERY = intArrayOf(DIR_D, DIR_DL, DIR_UR, DIR_DR, DIR_UL)
        val TRY_LOCK = intArrayOf(DIR_UL, DIR_DL, DIR_U, DIR_L, DIR_D)
        val TRY_REAR = intArrayOf(DIR_DL, DIR_L, DIR_UL, DIR_D, DIR_U)
        val TRY_FRONT = intArrayOf(DIR_DR, DIR_R, DIR_UR, DIR_D, DIR_U)
        val TRY_LIGHT_FRONT = intArrayOf(DIR_R, DIR_UR, DIR_DR, DIR_U)
        val TRY_LIGHT_REAR = intArrayOf(DIR_L, DIR_UL, DIR_DL, DIR_U)
        val TRY_COCKPIT = intArrayOf(DIR_UR, DIR_U, DIR_R, DIR_UL)
        val TRY_TUBE = intArrayOf(DIR_U, DIR_UL, DIR_UR, DIR_D)
        val TRY_SADDLE = intArrayOf(DIR_UL, DIR_U, DIR_L)
    }
}

/** The side a part steps out to in the exploded view (u along z): the lock and the chain guard leave the near flank. */
private fun sideStep(p: Part): Float = when (p) {
    Part.Lock -> -22f
    Part.RearTri -> -6f
    Part.Cockpit -> 0f
    else -> 0f
}

private fun overlapArea(a: Rect, b: Rect): Float {
    val w = min(a.right, b.right) - max(a.left, b.left)
    val h = min(a.bottom, b.bottom) - max(a.top, b.top)
    return if (w > 0f && h > 0f) w * h else 0f
}
