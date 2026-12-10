package dev.steven.s3control.ui.components

import dev.steven.s3control.ble.BikeFamily
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.Link
import dev.steven.s3control.ble.LockState
import dev.steven.s3control.ble.SpeedPlus
import dev.steven.s3control.data.BikeCredentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The stage of the Bike tab (BikeStage3D.kt, its pure part in BikeStageModel.kt, its drawing in BikeStageRenderer.kt;
 * docs/UX_1.2.md 7.2 to 7.5): when it draws frames at all, which parts the faults name, which bike it builds, the
 * arrival's timeline, and which callouts stand on the assembled and the exploded bike.
 */
class BikeStageTest {

    // --- the frame loop: zero frames at rest ---

    private fun loop(
        visible: Boolean = true,
        dragging: Boolean = false,
        fling: Float = 0f,
        explode: Boolean = false,
        arrival: Boolean = false,
        windDown: Float = 0f,
        speed: Int = 0,
    ) = stageLoopNeeded(visible, dragging, fling, explode, arrival, windDown, speed)

    @Test
    fun loopRestsWhenNothingMoves() {
        assertFalse(loop())
        // a fling that has died down and a Nachlauf at its end are rest too
        assertFalse(loop(fling = 1.2f, windDown = 0.3f))
        assertFalse(loop(fling = -1.0f))
    }

    @Test
    fun loopNeverRunsOffScreen() {
        assertFalse(loop(visible = false, dragging = true, fling = 300f, explode = true, arrival = true, windDown = 10f, speed = 25))
    }

    @Test
    fun loopRunsForEveryCauseOfMotion() {
        assertTrue(loop(dragging = true))
        assertTrue(loop(fling = 90f))
        assertTrue(loop(fling = -90f))
        assertTrue(loop(explode = true))
        assertTrue(loop(arrival = true))
        assertTrue(loop(windDown = 0.31f))
        assertTrue(loop(windDown = 10f))
        assertTrue(loop(speed = 1))
    }

    // --- faults on parts ---

    @Test
    fun fault42IsTheKickLock() {
        assertEquals(StagePart.KICK_LOCK, faultPart(42, BikeFamily.S3))
        assertEquals(StagePart.KICK_LOCK, faultPart(42, BikeFamily.UNKNOWN))
    }

    @Test
    fun faultNamesPinTheirParts() {
        for (code in 0..19) assertEquals("fault $code", StagePart.BATTERY, faultPart(code, BikeFamily.S3))
        assertEquals(StagePart.BATTERY, faultPart(47, BikeFamily.S3))
        assertEquals(StagePart.FRONT_HUB, faultPart(22, BikeFamily.S3))
        assertEquals(StagePart.FRONT_HUB, faultPart(46, BikeFamily.S3))
        assertEquals(StagePart.SHIFTER, faultPart(43, BikeFamily.S3))
        assertEquals(StagePart.SHIFTER, faultPart(44, BikeFamily.S3))
        assertEquals(StagePart.COCKPIT, faultPart(40, BikeFamily.S3))
        assertEquals(StagePart.COCKPIT, faultPart(41, BikeFamily.S3))
        assertEquals(StagePart.LIGHT_FRONT, faultPart(39, BikeFamily.S3))
        // names without a part: the tube's matrix alone shows them
        for (code in listOf(20, 21, 23, 24, 25, 38, 48, 52, 54, 55, 58, 60)) assertNull("fault $code", faultPart(code, BikeFamily.S3))
    }

    @Test
    fun s2CodesReadTheirOwnTable() {
        // 42 means nothing on an S2; its motor and battery codes do
        assertNull(faultPart(42, BikeFamily.S2))
        assertEquals(StagePart.FRONT_HUB, faultPart(1, BikeFamily.S2))
        assertEquals(StagePart.FRONT_HUB, faultPart(27, BikeFamily.S2))
        assertEquals(StagePart.BATTERY, faultPart(29, BikeFamily.S2))
        assertNull(faultPart(2, BikeFamily.S2))
    }

    // --- the model ---

    private fun bike(model: String?) = BikeCredentials(
        id = 1L, name = "My S3", ownerName = null, mac = "AA:BB:CC:DD:EE:FF", encryptionKey = "00", userKeyId = 1, modelName = model,
    )

    @Test
    fun detectModelCases() {
        assertEquals(BikeModel3D.S3, BikeStage3DMath.detectModel(bike("VanMoof S3"), BikeFamily.S3, null))
        assertEquals(BikeModel3D.S3, BikeStage3DMath.detectModel(bike("S3 2022"), BikeFamily.S3, SpeedPlus.WHEEL_28))
        assertEquals(BikeModel3D.X3, BikeStage3DMath.detectModel(bike("VanMoof X3"), BikeFamily.S3, null))
        assertEquals(BikeModel3D.S2, BikeStage3DMath.detectModel(bike("VanMoof S3"), BikeFamily.S2, null))
        assertEquals(BikeModel3D.S2, BikeStage3DMath.detectModel(bike("Electrified S2"), BikeFamily.UNKNOWN, null))
        // a SKU and a 24" factory wheel: the X3
        assertEquals(BikeModel3D.X3, BikeStage3DMath.detectModel(bike("VM01-203-EU"), BikeFamily.S3, SpeedPlus.WHEEL_24))
        // an S3 by name stays an S3 even when the bike reads 24" (Speed++)
        assertEquals(BikeModel3D.S3, BikeStage3DMath.detectModel(bike("VanMoof S3"), BikeFamily.S3, SpeedPlus.WHEEL_24))
        assertEquals(BikeModel3D.S3, BikeStage3DMath.detectModel(null, BikeFamily.UNKNOWN, null))
        assertEquals(28, BikeModel3D.S3.wheelInches)
        assertEquals(24, BikeModel3D.X3.wheelInches)
    }

    // --- the arrival ---

    @Test
    fun arrivalIsMonotonicAndSettledBy2020() {
        var prev = arrivalAt(0f)
        assertTrue(prev.ghost)
        assertEquals(StageArrival.YAW_FROM, prev.yawDeg, 0.001f)
        assertTrue(prev.parts.all { it == 0f })
        assertEquals(0f, prev.tubeSweep, 0f)
        assertEquals(0, prev.lightSteps)
        var t = 5f
        while (t <= 2600f) {
            val now = arrivalAt(t)
            for (i in now.parts.indices) assertTrue("part $i at $t", now.parts[i] >= prev.parts[i] - 1e-6f)
            assertTrue("yaw at $t", now.yawDeg >= prev.yawDeg - 1e-4f)
            assertTrue("sweep at $t", now.tubeSweep >= prev.tubeSweep)
            assertTrue("lights at $t", now.lightSteps >= prev.lightSteps)
            prev = now
            t += 5f
        }
        val end = arrivalAt(2020f)
        assertTrue(end.settled)
        assertEquals(StageArrival.YAW_TO, end.yawDeg, 0.001f)
        assertFalse(arrivalAt(2019f).settled)
    }

    @Test
    fun arrivalBeatsFallWhereTheDesignPutsThem() {
        // Vorzeichen: nothing moves before 300 ms
        assertTrue(arrivalAt(299f).parts.all { it == 0f })
        // the last part seats at 1100 ms, the tube is dark until 1300 ms and stands at 1820 ms
        assertTrue(arrivalAt(1100f).parts.all { it >= 1f })
        assertFalse(arrivalAt(1099f).parts.all { it >= 1f })
        assertEquals(0f, arrivalAt(1300f).tubeSweep, 0f)
        assertEquals(1f, arrivalAt(1820f).tubeSweep, 0f)
        // the light in three hard cuts
        assertEquals(0, arrivalAt(1819f).lightSteps)
        assertEquals(1, arrivalAt(1820f).lightSteps)
        assertEquals(2, arrivalAt(1920f).lightSteps)
        assertEquals(3, arrivalAt(2020f).lightSteps)
        // hard: 95 % of the way in the first 60 % of a part's flight
        assertEquals(0.95f, StageArrival.flight(0.6f), 1e-4f)
        assertEquals(1f, StageArrival.flight(1f), 0f)
    }

    @Test
    fun theNachlaufEndsAtTheRestPose() {
        // 10 degrees per second, decaying exp(-0.5 t): integrate until the loop would stop (0.3 degrees per second)
        var yaw = StageArrival.YAW_TO
        var v = WIND_DOWN_START
        val dt = 1f / 120f
        var seconds = 0f
        while (v > 0.3f) {
            yaw += v * dt
            v *= kotlin.math.exp(-WIND_DOWN_DECAY * dt)
            seconds += dt
        }
        assertEquals(REST_YAW, yaw, 0.6f)
        assertTrue("about 6 to 7 seconds, was $seconds", seconds in 5.5f..7.5f)
    }

    // --- callouts ---

    private fun ready(faults: List<Int> = emptyList(), battery: Int? = 87, lock: LockState? = LockState.LOCKED) = BikeState(
        link = Link.READY,
        battery = battery,
        lock = lock,
        faultCodes = faults,
    )

    @Test
    fun atMostThreeCalloutsWhileAssembled() {
        val cases = listOf(ready(), ready(listOf(42)), ready(listOf(3)), ready(listOf(43)), ready(listOf(20)), ready(listOf(42, 43, 3)))
        for (s in cases) {
            val callouts = stageCallouts(s, BikeFamily.S3, exploded = false, shiftOffered = true)
            assertTrue("${callouts.size} callouts", callouts.size <= 3)
        }
        // a fault on the Kick-Lock replaces its state callout and leads to Diagnose
        val k = stageCallouts(ready(listOf(42)), BikeFamily.S3, exploded = false, shiftOffered = false)
        assertEquals(listOf(CalloutKind.FAULT, CalloutKind.BATTERY), k.map { it.kind })
        assertEquals(StagePart.KICK_LOCK, k.first().part)
        assertEquals("diagnosis/fault", k.first().link.path)
    }

    @Test
    fun everyFaultThatNamesAPartCounts() {
        // lowest code per part, lowest code first; a code without a part is left out
        assertEquals(mapOf(StagePart.BATTERY to 3, StagePart.KICK_LOCK to 42), faultyParts(listOf(42, 7, 3), BikeFamily.S3))
        assertEquals(mapOf(StagePart.KICK_LOCK to 42), faultyParts(listOf(20, 42, 21), BikeFamily.S3))
        assertEquals(mapOf(StagePart.KICK_LOCK to 42, StagePart.SHIFTER to 43), faultyParts(listOf(44, 43, 42), BikeFamily.S3))
        assertTrue(faultyParts(listOf(20, 21), BikeFamily.S3).isEmpty())
        assertTrue(faultyParts(emptyList(), BikeFamily.S3).isEmpty())
    }

    private fun faultsShown(faults: List<Int>, exploded: Boolean) =
        stageCallouts(ready(faults), BikeFamily.S3, exploded = exploded, shiftOffered = true)
            .filter { it.kind == CalloutKind.FAULT }.map { it.part to it.fault }

    @Test
    fun fault42StaysOnTheBikeBesideASecondFault() {
        // battery protection and the Kick-Lock coil: the Kick-Lock's fault comes first, the battery says its own
        val both = stageCallouts(ready(listOf(3, 42)), BikeFamily.S3, exploded = false, shiftOffered = true)
        assertEquals(listOf(StagePart.BATTERY to 3, StagePart.KICK_LOCK to 42), both.map { it.part to it.fault })
        // a fault on a third part keeps its callout beside 42: the lowest code first, the Kick-Lock in its own slot
        val hub = stageCallouts(ready(listOf(22, 42)), BikeFamily.S3, exploded = false, shiftOffered = true)
        assertEquals(22, hub.first().fault)
        assertEquals(42, hub.first { it.part == StagePart.KICK_LOCK }.fault)
        assertTrue(both.all { it.kind == CalloutKind.FAULT && it.link.path == "diagnosis/fault" })
        assertEquals(listOf(StagePart.BATTERY to 3, StagePart.KICK_LOCK to 42), faultsShown(listOf(3, 42), exploded = true))

        // a code that names no part (20) hides nothing
        val partless = stageCallouts(ready(listOf(20, 42)), BikeFamily.S3, exploded = false, shiftOffered = true)
        assertEquals(listOf(CalloutKind.FAULT, CalloutKind.BATTERY), partless.map { it.kind })
        assertEquals(StagePart.KICK_LOCK to 42, partless.first().let { it.part to it.fault })
        assertEquals(listOf(StagePart.KICK_LOCK to 42), faultsShown(listOf(20, 42), exploded = true))

        // Kick-Lock and e-shifter: assembled the Kick-Lock's fault, the battery's value, no third callout (the shifter
        // has none while assembled); exploded both parts say their fault
        val shifter = stageCallouts(ready(listOf(42, 44)), BikeFamily.S3, exploded = false, shiftOffered = true)
        assertEquals(listOf(StagePart.KICK_LOCK to CalloutKind.FAULT, StagePart.BATTERY to CalloutKind.BATTERY), shifter.map { it.part to it.kind })
        assertEquals(setOf(StagePart.KICK_LOCK to 42, StagePart.SHIFTER to 44), faultsShown(listOf(42, 44), exploded = true).toSet())

        // without a Kick-Lock or battery fault the lowest code that names a part leads
        val rest = stageCallouts(ready(listOf(44, 22)), BikeFamily.S3, exploded = false, shiftOffered = true)
        assertEquals(listOf(CalloutKind.FAULT, CalloutKind.BATTERY, CalloutKind.LOCK), rest.map { it.kind })
        assertEquals(StagePart.FRONT_HUB to 22, rest.first().let { it.part to it.fault })
    }

    @Test
    fun explodedKeepsOneCalloutPerPartWithFaults() {
        for (faults in listOf(listOf(3, 42), listOf(20, 42), listOf(42, 44), listOf(42, 43, 3, 40, 22, 39))) {
            for (shift in listOf(true, false)) {
                val all = stageCallouts(ready(faults), BikeFamily.S3, exploded = true, shiftOffered = shift)
                assertEquals("$faults", all.size, all.map { it.part }.toSet().size)
                val assembled = stageCallouts(ready(faults), BikeFamily.S3, exploded = false, shiftOffered = shift)
                assertTrue("$faults", assembled.size <= 3)
                assertEquals("$faults", assembled.size, assembled.map { it.part }.toSet().size)
            }
        }
    }

    @Test
    fun explodedShowsEveryPartOnce() {
        val all = stageCallouts(ready(), BikeFamily.S3, exploded = true, shiftOffered = true)
        assertEquals(all.size, all.map { it.part }.toSet().size)
        assertTrue(all.size >= 7)
        // the S2 has no Klang tab and no wheel size: no bell door, no wheel door
        val s2 = stageCallouts(ready(), BikeFamily.S2, exploded = true, shiftOffered = false)
        assertTrue(s2.none { it.kind == CalloutKind.BELL || it.kind == CalloutKind.WHEEL || it.kind == CalloutKind.SHIFT })
    }

    @Test
    fun nothingIsCalledOutWhileNotConnected() {
        val offline = BikeState(link = Link.OFFLINE, battery = 87, lock = LockState.LOCKED, faultCodes = listOf(42))
        assertTrue(stageCallouts(offline, BikeFamily.S3, exploded = false, shiftOffered = true).isEmpty())
        assertTrue(stageCallouts(offline, BikeFamily.S3, exploded = true, shiftOffered = true).isEmpty())
    }

    // --- the source ---

    @Test
    fun theStageTakesTheHeroFrameAndNotItsOwn() {
        // the composable, the pure part and the renderer (which draws the tube): all three files of the stage
        val dir = listOf(
            File("src/main/java/dev/steven/s3control/ui/components"),
            File("app/src/main/java/dev/steven/s3control/ui/components"),
        ).first { it.exists() }
        val source = listOf("BikeStage3D.kt", "BikeStageModel.kt", "BikeStageRenderer.kt").joinToString("\n") { File(dir, it).readText() }
        assertTrue(source.contains("fun BikeStage(") && source.contains("class StageRenderer"))
        assertFalse(source.contains("TRIGGERED"))
        assertFalse(source.contains("topTubeMatrix"))
    }

    @Test
    fun theIdleSwayIsGentleAndEnds() {
        // Eases in from rest, never past ±SWAY_DEG, at most about 7,5° per second, and back to rest by SWAY_MAX_S.
        assertEquals(0f, swayOffset(0f), 0.001f)
        assertEquals(0f, swayOffset(SWAY_MAX_S), 0.001f)
        var last = 0f
        var t = 0f
        while (t < SWAY_MAX_S) {
            val o = swayOffset(t)
            assertTrue("t=$t", kotlin.math.abs(o) <= SWAY_DEG + 0.001f)
            assertTrue("too fast at t=$t", kotlin.math.abs(o - last) / 0.05f <= 8f)
            last = o
            t += 0.05f
        }
        assertTrue(stageLoopNeeded(true, false, 0f, false, false, 0f, 0, swaying = true))
        assertFalse(stageLoopNeeded(false, false, 0f, false, false, 0f, 0, swaying = true))
    }
}
