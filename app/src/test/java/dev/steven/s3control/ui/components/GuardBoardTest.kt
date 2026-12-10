package dev.steven.s3control.ui.components

import dev.steven.s3control.R
import dev.steven.s3control.ble.GuardAlarm
import dev.steven.s3control.ble.GuardPhase
import dev.steven.s3control.ble.GuardRules
import dev.steven.s3control.ble.GuardTrigger
import dev.steven.s3control.ble.SirenNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Wache's board (UX 1.2, 5.4): every row of the table for phase × bikeWatch × notifications × battery × "Sirene sofort"
 * × the siren note of the last alarm, the arm sheet's preview, and the rules that hold for every combination.
 */
class GuardBoardTest {

    private val now = 10_000_000L

    private fun alarm(siren: SirenNote, cycle: Int = 2) = GuardAlarm(now - 5_000L, GuardTrigger.WHEEL, siren, cycle, "Das Bike meldet ein drehendes Laufrad.")

    private fun board(
        phase: GuardPhase?,
        bikeWatch: Boolean = true,
        notifications: Boolean = true,
        battery: Boolean = true,
        immediate: Boolean = true,
        lastAlarm: GuardAlarm? = null,
        snooze: Long? = null,
    ) = guardBoard(phase, bikeWatch, notifications, battery, immediate, lastAlarm, snooze, now)

    private fun bike(phase: GuardPhase?, bikeWatch: Boolean = true) = board(phase, bikeWatch)[0]
    private fun phone(phase: GuardPhase?, notifications: Boolean = true, battery: Boolean = true, lastAlarm: GuardAlarm? = null) =
        board(phase, notifications = notifications, battery = battery, lastAlarm = lastAlarm)[1]
    private fun siren(phase: GuardPhase?, immediate: Boolean = true, lastAlarm: GuardAlarm? = null, snooze: Long? = null) =
        board(phase, immediate = immediate, lastAlarm = lastAlarm, snooze = snooze)[2]

    private val phases: List<GuardPhase?> = listOf(null) + GuardPhase.entries

    @Test
    fun threeRowsAlwaysBikePhoneSiren() {
        for (phase in phases) for (watch in listOf(true, false)) for (n in listOf(true, false)) for (b in listOf(true, false)) {
            for (imm in listOf(true, false)) for (note in listOf<SirenNote?>(null) + SirenNote.entries) {
                val rows = board(phase, watch, n, b, imm, note?.let { alarm(it) }, snooze = now + 60_000L)
                assertEquals("$phase", listOf(BoardWho.BIKE, BoardWho.PHONE, BoardWho.SIREN), rows.map { it.who })
            }
        }
    }

    // --- Bike ------------------------------------------------------------------------------------------------------------

    @Test
    fun bikeRowPerPhase() {
        assertEquals(BoardRow(BoardWho.BIKE, BoardDot.PENDING, R.string.guard_board_bike_preview), bike(null))
        assertEquals(BoardRow(BoardWho.BIKE, BoardDot.PENDING, R.string.guard_board_bike_preview), bike(GuardPhase.OFF))
        assertEquals(
            BoardRow(BoardWho.BIKE, BoardDot.PENDING, R.string.guard_board_bike_arming, listOf(GuardRules.ARM_MAX_SECONDS)),
            bike(GuardPhase.ARMING),
        )
        assertEquals(BoardRow(BoardWho.BIKE, BoardDot.HOLDS, R.string.guard_board_bike_watching), bike(GuardPhase.WATCHING, bikeWatch = true))
        assertEquals(
            BoardRow(BoardWho.BIKE, BoardDot.DEGRADED, R.string.guard_board_bike_unconfirmed, action = BoardAction.RETRY_WATCH),
            bike(GuardPhase.WATCHING, bikeWatch = false),
        )
        for (watch in listOf(true, false)) {
            assertEquals(BoardRow(BoardWho.BIKE, BoardDot.ALARM, R.string.guard_board_bike_alarm), bike(GuardPhase.ALARM, watch))
            assertEquals(BoardRow(BoardWho.BIKE, BoardDot.HOLDS, R.string.guard_board_bike_rearming), bike(GuardPhase.REARMING, watch))
            assertEquals(BoardRow(BoardWho.BIKE, BoardDot.PENDING, R.string.guard_board_bike_disarming), bike(GuardPhase.DISARMING, watch))
        }
        // Offline YABA cannot see the bike's watch: probably, so a hollow dot.
        assertEquals(BoardRow(BoardWho.BIKE, BoardDot.PENDING, R.string.guard_board_bike_lost_watch), bike(GuardPhase.LOST, bikeWatch = true))
        assertEquals(BoardRow(BoardWho.BIKE, BoardDot.PENDING, R.string.guard_board_bike_lost), bike(GuardPhase.LOST, bikeWatch = false))
    }

    // --- Handy -----------------------------------------------------------------------------------------------------------

    @Test
    fun phoneHoldsWhenEverythingIsAllowed() {
        for (phase in listOf(GuardPhase.WATCHING, GuardPhase.REARMING)) {
            assertEquals(BoardRow(BoardWho.PHONE, BoardDot.HOLDS, R.string.guard_board_phone_ok), phone(phase))
        }
        // Arming, ending and the preview promise nothing yet.
        for (phase in listOf(null, GuardPhase.OFF, GuardPhase.ARMING, GuardPhase.DISARMING)) {
            assertEquals("$phase", BoardRow(BoardWho.PHONE, BoardDot.PENDING, R.string.guard_board_phone_ok), phone(phase))
        }
    }

    @Test
    fun notificationsOffIsDegradedEverywhereAndOutweighsBattery() {
        val off = BoardRow(BoardWho.PHONE, BoardDot.DEGRADED, R.string.guard_board_phone_notifications_off, action = BoardAction.ALLOW_NOTIFICATIONS)
        for (phase in phases) for (battery in listOf(true, false)) {
            assertEquals("$phase battery=$battery", off, phone(phase, notifications = false, battery = battery, lastAlarm = alarm(SirenNote.YABA)))
        }
    }

    @Test
    fun batteryOptimisationIsDegradedWhileActiveButNotInThePreview() {
        val battery = BoardRow(BoardWho.PHONE, BoardDot.DEGRADED, R.string.guard_board_phone_battery, action = BoardAction.OPEN_BATTERY)
        for (phase in listOf(GuardPhase.ARMING, GuardPhase.WATCHING, GuardPhase.REARMING, GuardPhase.DISARMING)) {
            assertEquals("$phase", battery, phone(phase, battery = false))
        }
        // The arm sheet says it in its bottom bar.
        assertEquals(BoardRow(BoardWho.PHONE, BoardDot.PENDING, R.string.guard_board_phone_ok), phone(null, battery = false))
    }

    @Test
    fun phoneInAlarmAndLost() {
        val a = alarm(SirenNote.YABA)
        assertEquals(
            BoardRow(BoardWho.PHONE, BoardDot.ALARM, R.string.guard_board_phone_alarm, listOf(BoardTime(a.atMillis))),
            phone(GuardPhase.ALARM, lastAlarm = a),
        )
        // The alarm outweighs battery optimisation: the phone did notify.
        assertEquals(BoardDot.ALARM, phone(GuardPhase.ALARM, battery = false, lastAlarm = a).dot)
        for (battery in listOf(true, false)) {
            assertEquals(BoardRow(BoardWho.PHONE, BoardDot.PENDING, R.string.guard_board_phone_lost), phone(GuardPhase.LOST, battery = battery))
        }
    }

    // --- Sirene ----------------------------------------------------------------------------------------------------------

    @Test
    fun sirenFollowsTheSwitch() {
        for (phase in listOf(GuardPhase.WATCHING, GuardPhase.REARMING)) {
            assertEquals(
                BoardRow(BoardWho.SIREN, BoardDot.HOLDS, R.string.guard_board_siren_now, action = BoardAction.SIREN_SWITCH),
                siren(phase, immediate = true),
            )
        }
        for (phase in phases.filter { it != GuardPhase.LOST && it != GuardPhase.ALARM }) {
            assertEquals(
                "$phase",
                BoardRow(BoardWho.SIREN, BoardDot.PENDING, R.string.guard_board_siren_later, action = BoardAction.SIREN_SWITCH),
                siren(phase, immediate = false),
            )
        }
        for (phase in listOf(null, GuardPhase.OFF, GuardPhase.ARMING, GuardPhase.DISARMING)) {
            assertEquals("$phase", BoardDot.PENDING, siren(phase, immediate = true).dot)
            assertEquals("$phase", BoardAction.SIREN_SWITCH, siren(phase, immediate = true).action)
        }
    }

    @Test
    fun sirenInAlarmPerNote() {
        assertEquals(
            BoardRow(BoardWho.SIREN, BoardDot.ALARM, R.string.guard_board_siren_yaba, listOf(2, GuardRules.MAX_SIREN_CYCLES)),
            siren(GuardPhase.ALARM, lastAlarm = alarm(SirenNote.YABA, cycle = 2)),
        )
        for (note in listOf(SirenNote.BIKE, SirenNote.RUNNING)) {
            assertEquals(BoardRow(BoardWho.SIREN, BoardDot.ALARM, R.string.guard_board_siren_bike), siren(GuardPhase.ALARM, lastAlarm = alarm(note)))
        }
        assertEquals(
            BoardRow(BoardWho.SIREN, BoardDot.DEGRADED, R.string.guard_core_siren_cap, listOf(4)),
            siren(GuardPhase.ALARM, lastAlarm = alarm(SirenNote.CAP_REACHED, cycle = 4)),
        )
        assertEquals(
            BoardRow(BoardWho.SIREN, BoardDot.DEGRADED, R.string.guard_core_siren_budget),
            siren(GuardPhase.ALARM, lastAlarm = alarm(SirenNote.BUDGET)),
        )
        val until = now + 90_000L
        assertEquals(
            BoardRow(BoardWho.SIREN, BoardDot.PENDING, R.string.guard_board_siren_snoozed, listOf(BoardTime(until))),
            siren(GuardPhase.ALARM, lastAlarm = alarm(SirenNote.SNOOZED), snooze = until),
        )
        // Off by the setting, or no siren at all for this trigger: the switch's own row.
        assertEquals(R.string.guard_board_siren_later, siren(GuardPhase.ALARM, immediate = false, lastAlarm = alarm(SirenNote.OFF_BY_SETTING)).text)
        assertEquals(R.string.guard_board_siren_now, siren(GuardPhase.ALARM, immediate = true, lastAlarm = alarm(SirenNote.NONE)).text)
    }

    @Test
    fun aSilenceSnoozesTheSirenUntilItsEnd() {
        val until = now + 60_000L
        for (phase in listOf(GuardPhase.WATCHING, GuardPhase.REARMING, GuardPhase.DISARMING)) {
            assertEquals("$phase", BoardRow(BoardWho.SIREN, BoardDot.PENDING, R.string.guard_board_siren_snoozed, listOf(BoardTime(until))), siren(phase, snooze = until))
        }
        // Over: the switch's row comes back.
        assertEquals(R.string.guard_board_siren_now, siren(GuardPhase.WATCHING, snooze = now - 1).text)
        assertEquals(R.string.guard_board_siren_now, siren(GuardPhase.WATCHING, snooze = now).text)
        // The preview knows no snooze.
        assertEquals(R.string.guard_board_siren_now, siren(null, snooze = until).text)
    }

    @Test
    fun sirenWithoutConnection() {
        for (imm in listOf(true, false)) for (snooze in listOf(null, now + 60_000L)) {
            assertEquals(BoardRow(BoardWho.SIREN, BoardDot.PENDING, R.string.guard_board_siren_lost), siren(GuardPhase.LOST, immediate = imm, snooze = snooze))
        }
    }

    // --- Rules for every combination -------------------------------------------------------------------------------------

    @Test
    fun theRulesHoldForEveryCombination() {
        for (phase in phases) for (watch in listOf(true, false)) for (n in listOf(true, false)) for (b in listOf(true, false)) {
            for (imm in listOf(true, false)) for (note in listOf<SirenNote?>(null) + SirenNote.entries) for (snooze in listOf(null, now + 1)) {
                val rows = board(phase, watch, n, b, imm, note?.let { alarm(it) }, snooze)
                val msg = "$phase watch=$watch n=$n b=$b imm=$imm note=$note snooze=$snooze"
                val preview = phase == null || phase == GuardPhase.OFF
                for (row in rows) {
                    // The switch belongs to the siren row only; retry to the bike that did not confirm its watch.
                    if (row.action == BoardAction.SIREN_SWITCH) assertEquals(msg, BoardWho.SIREN, row.who)
                    if (row.action == BoardAction.RETRY_WATCH) {
                        assertEquals(msg, BoardWho.BIKE, row.who)
                        assertEquals(msg, GuardPhase.WATCHING, phase)
                    }
                    // A degraded row always says how to fix it, except the siren's caps (nothing to do but wait).
                    if (row.dot == BoardDot.DEGRADED && row.who != BoardWho.SIREN) assertTrue(msg, row.action != null)
                    // Signal only for the alarm.
                    if (row.dot == BoardDot.ALARM) assertEquals(msg, GuardPhase.ALARM, phase)
                    // The preview promises nothing: every dot hollow unless something must be fixed first.
                    if (preview) assertTrue(msg, row.dot == BoardDot.PENDING || row.dot == BoardDot.DEGRADED)
                }
            }
        }
    }

    @Test
    fun boardLabels() {
        assertEquals(R.string.guard_board_bike, boardLabel(BoardWho.BIKE))
        assertEquals(R.string.guard_board_phone, boardLabel(BoardWho.PHONE))
        assertEquals(R.string.guard_board_siren, boardLabel(BoardWho.SIREN))
    }

    @Test
    fun theArmSheetPreview() {
        val rows = board(null, bikeWatch = false, notifications = true, battery = false, immediate = true)
        assertEquals(listOf(BoardDot.PENDING, BoardDot.PENDING, BoardDot.PENDING), rows.map { it.dot })
        assertNull(rows[0].action)
        assertNull(rows[1].action)
        assertEquals(BoardAction.SIREN_SWITCH, rows[2].action)
    }
}
