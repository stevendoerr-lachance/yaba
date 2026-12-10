package dev.steven.s3control.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.ble.AlarmStage
import dev.steven.s3control.ble.BikeFamily
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.GuardState
import dev.steven.s3control.ble.Op
import dev.steven.s3control.ui.FamilyGate
import dev.steven.s3control.ui.components.AlarmStopRow
import dev.steven.s3control.ui.components.ChoiceBar
import dev.steven.s3control.ui.components.GuardIssueLine
import dev.steven.s3control.ui.components.GuardSheets
import dev.steven.s3control.ui.components.Hint
import dev.steven.s3control.ui.components.LocalShellCommands
import dev.steven.s3control.ui.components.ShellCommandError
import dev.steven.s3control.ui.components.ShellSending
import dev.steven.s3control.ui.components.ShellSignalLine
import dev.steven.s3control.ui.theme.S3

// „Beim Parken“ under the hero's lever (UX 1.2, 5.2): the pure answer and the bar. Split from RideScreen.kt.

/** What a locked bike does (UX 1.2, 5.2). GUARD is offered where the Wache is ([FamilyGate.guard]). */
internal enum class Parking { OFF, ALARM, GUARD }

/**
 * The parking bar as a pure answer: the bike's alarm control ([FamilyGate.alarmControl]), the options an S3 bar offers,
 * the one it shows selected (null while the alarm mode is unknown), whether it is read-only (the Wache holds the alarm),
 * and whether the bike's own alarm is going off without a Wache (5523 = 3 or 4; 2 is the watch a locked, armed bike
 * keeps by itself and no alarm). An S2 keeps its own control and offers no [Parking] options.
 *
 * The app never shows the Wache-on answer (selected GUARD, read-only): while the Wache is active the Wachposten stands in
 * the section's place and [ParkingSection] is not composed. The answer stays defined for that state all the same.
 */
internal data class ParkingChoice(
    val control: FamilyGate.AlarmControl,
    val offered: List<Parking>,
    val selected: Parking?,
    val readOnly: Boolean,
    val alarmRunning: Boolean,
)

internal fun parkingChoice(s: BikeState, guard: GuardState, gate: BikeState): ParkingChoice {
    val control = FamilyGate.alarmControl(gate)
    val guardOffered = FamilyGate.guard(gate)
    val guardOn = guardOffered && guard.active
    val running = !guardOn && (s.defence?.code ?: 0) >= 3
    return when (control) {
        FamilyGate.AlarmControl.ON_OFF -> ParkingChoice(
            control = control,
            offered = if (guardOffered) listOf(Parking.OFF, Parking.ALARM, Parking.GUARD) else listOf(Parking.OFF, Parking.ALARM),
            selected = when {
                guardOn -> Parking.GUARD
                s.alarmArmed == true -> Parking.ALARM
                s.alarmArmed == false -> Parking.OFF
                else -> null
            },
            readOnly = guardOn,
            alarmRunning = running,
        )
        FamilyGate.AlarmControl.THREE_WAY -> ParkingChoice(control, emptyList(), null, readOnly = false, alarmRunning = running)
        FamilyGate.AlarmControl.READ_ONLY -> ParkingChoice(control, emptyList(), null, readOnly = true, alarmRunning = running)
    }
}

/**
 * „Beim Parken: Aus | Alarm | Wache“ under the lever. Aus and Alarm write the bike's alarm mode as before; Wache writes
 * nothing and opens the arm sheet (the bar keeps its old selection until the Wache is armed, then the Wachposten takes
 * the whole place). Under the bar the selected option's caption, or the bike's own running alarm with its stop, or what
 * the last Wache left behind. An S2 keeps its own control and hints.
 */
@Composable
internal fun ParkingSection(vm: AppViewModel, s: BikeState, gate: BikeState, guard: GuardState) {
    val c = S3.colors
    val tracker = LocalShellCommands.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val choice = parkingChoice(s, guard, gate)
    val ready = s.isReady
    fun send(action: () -> Unit) {
        tracker.mark(Op.ALARM)
        vm.bike.clearCommandError()
        action()
    }
    val armedDot = if (s.alarmArmed == true) c.signal else null
    // Riding: a parking control has nothing to do, and Unterstützung must stay on screen 1. One line says what the bike
    // will do when parked; the bar comes back at the stop. A running alarm and an error keep their full block.
    if (s.moving && !choice.alarmRunning && !(s.lastCommandError != null && tracker.op == Op.ALARM)) {
        val now = when (choice.control) {
            FamilyGate.AlarmControl.ON_OFF -> when (choice.selected) {
                Parking.OFF -> stringResource(R.string.ride_parking_off)
                Parking.ALARM -> stringResource(R.string.ride_parking_alarm)
                Parking.GUARD -> stringResource(R.string.ride_parking_guard)
                null -> null
            }
            else -> s2AlarmStages().firstOrNull { it.first == s.alarmStage }?.second
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 24.dp).semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.ride_parking_title), style = S3.type.label, color = c.fog, modifier = Modifier.weight(1f))
            if (now != null) Text(now, style = S3.type.label, color = c.paint)
        }
        return
    }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.ride_parking_title),
                style = S3.type.label,
                color = c.paint,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            if (Op.ALARM in s.busy) ShellSending()
        }
        Spacer(Modifier.height(S3.s))
        when (choice.control) {
            FamilyGate.AlarmControl.ON_OFF -> {
                val labels = mapOf(
                    Parking.OFF to stringResource(R.string.ride_parking_off),
                    Parking.ALARM to stringResource(R.string.ride_parking_alarm),
                    Parking.GUARD to stringResource(R.string.ride_parking_guard),
                )
                ChoiceBar(
                    options = choice.offered.map { it to labels.getValue(it) },
                    selected = choice.selected,
                    onSelect = { p ->
                        when (p) {
                            Parking.OFF -> if (choice.selected != Parking.OFF) send { vm.bike.setAlarm(false) }
                            Parking.ALARM -> if (choice.selected != Parking.ALARM) send { vm.bike.setAlarm(true) }
                            // Writes nothing: the arm sheet says what the Wache does, its button arms it.
                            Parking.GUARD -> GuardSheets.arm = true
                        }
                    },
                    enabled = ready,
                    accent = c.led,
                    onAccent = c.onLed,
                    selectedDot = if (choice.selected == Parking.ALARM) c.signal else null,
                    readOnly = choice.readOnly,
                    // No setting: TalkBack hears a button, not a radio button that never becomes selected.
                    doors = setOf(Parking.GUARD),
                )
            }
            // S2 in test mode: off, manual, automatic (the bike's own three stages).
            FamilyGate.AlarmControl.THREE_WAY -> ChoiceBar(
                options = s2AlarmStages(),
                selected = s.alarmStage,
                onSelect = { stage -> if (stage != s.alarmStage) send { vm.bike.setAlarmStage(stage) } },
                enabled = ready,
                accent = c.led,
                onAccent = c.onLed,
                selectedDot = armedDot,
            )
            // S2 outside test mode: the bike's stage, shown and not changeable, with the reason.
            FamilyGate.AlarmControl.READ_ONLY -> {
                ChoiceBar(
                    options = s2AlarmStages(),
                    selected = s.alarmStage,
                    onSelect = {},
                    enabled = ready,
                    accent = c.led,
                    onAccent = c.onLed,
                    selectedDot = armedDot,
                    readOnly = true,
                )
                if (gate.family == BikeFamily.S2) {
                    Spacer(Modifier.height(S3.s))
                    Hint(stringResource(R.string.s2ui_alarm_read_only))
                }
            }
        }
        when {
            // The bike's own alarm sounds without a Wache: the line and its stop take the caption's place.
            choice.alarmRunning -> {
                Spacer(Modifier.height(S3.s))
                ShellSignalLine(stringResource(R.string.ride_parking_alarm_running))
                // Stop the running alarm from here (5523 = 0; standstill only, it cuts assist). S3 only.
                if (FamilyGate.alarmStop(gate)) {
                    Spacer(Modifier.height(S3.s))
                    AlarmStopRow(vm, s)
                }
            }
            choice.control == FamilyGate.AlarmControl.ON_OFF -> {
                val caption = when (choice.selected) {
                    Parking.OFF -> stringResource(R.string.ride_parking_off_caption)
                    Parking.ALARM -> stringResource(R.string.ride_parking_alarm_caption)
                    else -> null
                }
                val teaser = if (Parking.GUARD in choice.offered) stringResource(R.string.ride_parking_guard_teaser) else null
                val text = listOfNotNull(caption, teaser).joinToString(" ")
                if (text.isNotEmpty()) {
                    Spacer(Modifier.height(S3.s))
                    Hint(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        }
        s.lastCommandError?.takeIf { tracker.op == Op.ALARM }?.let {
            Spacer(Modifier.height(S3.s))
            ShellCommandError(it, onExpire = { vm.bike.clearCommandError(); tracker.clear() })
        }
        if (FamilyGate.guard(gate) && guard.issue != null) {
            Spacer(Modifier.height(S3.s))
            GuardIssueLine(vm, guard)
        }
        // Bell or boost unlocks a locked bike while the phone is connected (bypassed while the Wache is active).
        if (settings.touchUnlock && FamilyGate.touchUnlock(gate)) {
            Spacer(Modifier.height(S3.s))
            Hint(stringResource(R.string.shell_touch_unlock_hint))
        }
    }
}

@Composable
private fun s2AlarmStages(): List<Pair<AlarmStage, String>> = listOf(
    AlarmStage.DISARMED to stringResource(R.string.shell_alarm_off),
    AlarmStage.ARMED to stringResource(R.string.s2ui_alarm_manual),
    AlarmStage.AUTOMATIC to stringResource(R.string.core_alarm_stage_automatic),
)
