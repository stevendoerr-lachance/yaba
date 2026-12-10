package dev.steven.s3control.ui.screens

import dev.steven.s3control.ble.AlarmStage
import dev.steven.s3control.ble.BikeFamily
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.DefenceState
import dev.steven.s3control.ble.GuardPhase
import dev.steven.s3control.ble.GuardState
import dev.steven.s3control.ble.Link
import dev.steven.s3control.ble.featuresFor
import dev.steven.s3control.ui.FamilyGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * „Beim Parken“ (UX 1.2, 5.2) as a pure answer: which options the bar offers, which one it shows selected, whether it is
 * read-only, and whether the bike's own alarm is going off.
 */
class ParkingChoiceTest {

    private fun state(
        family: BikeFamily = BikeFamily.S3,
        testMode: Boolean = false,
        stage: AlarmStage? = AlarmStage.DISARMED,
        defence: DefenceState? = null,
    ) = BikeState(family = family, features = featuresFor(family, testMode), link = Link.READY, alarmStage = stage, defence = defence)

    private val off = GuardState()

    @Test
    fun anS3OffersOffAlarmAndWache() {
        val s = state()
        val c = parkingChoice(s, off, s)
        assertEquals(FamilyGate.AlarmControl.ON_OFF, c.control)
        assertEquals(listOf(Parking.OFF, Parking.ALARM, Parking.GUARD), c.offered)
        assertFalse(c.readOnly)
        assertFalse(c.alarmRunning)
    }

    @Test
    fun theSelectionIsTheBikesAlarmModeNeverTheWacheBeforeItIsArmed() {
        assertEquals(Parking.OFF, parkingChoice(state(stage = AlarmStage.DISARMED), off, state()).selected)
        assertEquals(Parking.ALARM, parkingChoice(state(stage = AlarmStage.ARMED), off, state()).selected)
        // Unknown (not read yet): nothing is claimed.
        assertNull(parkingChoice(state(stage = null), off, state()).selected)
        // Tapping "Wache" writes nothing; until the Wache is armed the bar keeps the bike's mode.
        for (phase in listOf(GuardPhase.OFF)) {
            assertEquals(Parking.ALARM, parkingChoice(state(stage = AlarmStage.ARMED), GuardState(phase = phase), state()).selected)
        }
    }

    @Test
    fun whileTheWacheIsActiveTheBarHoldsWacheReadOnly() {
        for (phase in GuardPhase.entries.filter { it != GuardPhase.OFF }) {
            val s = state(stage = AlarmStage.ARMED, defence = DefenceState.ALARM_TWO)
            val c = parkingChoice(s, GuardState(phase = phase), s)
            assertEquals("$phase", Parking.GUARD, c.selected)
            assertTrue("$phase", c.readOnly)
            // The Wache owns the alarm: its own board says it, not the parking bar.
            assertFalse("$phase", c.alarmRunning)
        }
    }

    @Test
    fun theBikesOwnAlarmRunsAtThreeAndFourNotAtItsWatch() {
        // 5523 = 2 is the watch a locked bike with its alarm on keeps by itself: no alarm.
        assertFalse(parkingChoice(state(stage = AlarmStage.ARMED, defence = DefenceState.ALARM_ONE), off, state()).alarmRunning)
        assertTrue(parkingChoice(state(stage = AlarmStage.ARMED, defence = DefenceState.ALARM_TWO), off, state()).alarmRunning)
        assertTrue(parkingChoice(state(stage = AlarmStage.ARMED, defence = DefenceState.TRACKING), off, state()).alarmRunning)
        assertFalse(parkingChoice(state(defence = DefenceState.LOCKED), off, state()).alarmRunning)
        assertFalse(parkingChoice(state(defence = null), off, state()).alarmRunning)
    }

    @Test
    fun anS2KeepsItsOwnControlWithoutTheWache() {
        val s2 = state(family = BikeFamily.S2)
        val c = parkingChoice(s2, off, s2)
        assertEquals(FamilyGate.AlarmControl.READ_ONLY, c.control)
        assertTrue(c.offered.isEmpty())
        assertNull(c.selected)
        assertTrue(c.readOnly)

        val test = state(family = BikeFamily.S2, testMode = true)
        val t = parkingChoice(test, off, test)
        assertEquals(FamilyGate.AlarmControl.THREE_WAY, t.control)
        assertTrue(t.offered.isEmpty())
        assertFalse(t.readOnly)
        // An armed Wache state from elsewhere never makes an S2 read-only or "Wache".
        assertFalse(parkingChoice(test, GuardState(phase = GuardPhase.WATCHING), test).readOnly)
    }

    @Test
    fun theStoredBikesFamilyDecidesBeforeTheFirstConnect() {
        // Live state without a bike yet (UNKNOWN behaves as an S3), the stored bike an S2: the gate is the S2's.
        val live = BikeState(link = Link.OFFLINE)
        val gate = BikeState(family = BikeFamily.S2, features = featuresFor(BikeFamily.S2, false))
        val c = parkingChoice(live, off, gate)
        assertEquals(FamilyGate.AlarmControl.READ_ONLY, c.control)
        assertFalse(Parking.GUARD in c.offered)
    }
}
