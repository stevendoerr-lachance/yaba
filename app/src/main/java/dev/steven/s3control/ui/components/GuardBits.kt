package dev.steven.s3control.ui.components

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.GuardEvent
import dev.steven.s3control.ble.GuardEventKind
import dev.steven.s3control.ble.GuardIssue
import dev.steven.s3control.ble.GuardPhase
import dev.steven.s3control.ble.GuardRules
import dev.steven.s3control.ble.GuardState
import dev.steven.s3control.ui.BlePermissions
import dev.steven.s3control.ui.Destination
import dev.steven.s3control.ui.FamilyGate
import dev.steven.s3control.ui.LinkPaths
import dev.steven.s3control.ui.LocalNavigator
import dev.steven.s3control.ui.ShellLink
import dev.steven.s3control.ui.theme.S3
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/*
 * The Wache in the app (UX 1.2, section 5; docs/WACHE.md section 7): the arm sheet, the Wachposten that stands under the
 * tube while the Wache is active, its history, the alarm bar on the other tabs, what it needs from Android (notifications,
 * battery optimisation) and the arm tap that asks for notifications first. The tube, the header and the parking bar live
 * in RideScreen, the board in GuardBoardBits. Theft is a serious moment: no call on the tube, plain sentences, signal only
 * for the alarm.
 */

/** How many human lines the history sheet lists (the Wache keeps 40 lines in all). */
private const val HistoryShown = 40

/**
 * Which of the Wache's sheets is open. Process-level (UX 1.2 keeps Settings unchanged), so an open sheet survives a fold:
 * the hero that composes it moves from Fahren on the cover screen to the left pane of the inner screen.
 */
object GuardSheets {
    var arm by mutableStateOf(false)
    var history by mutableStateOf(false)
}

// --- The Wachposten ------------------------------------------------------------------------------------------------------

/**
 * What stands under the tube while the Wache is active (UX 1.2, 5.5), in every phase and, on the inner screen, on every
 * tab: the status line with its absolute time, the one primary button (ALARM „Sirene aus“, LOST „Jetzt erneut suchen“),
 * the board, the last line with the history (not in ALARM, which has to fit the first screen), and the lever, the one
 * way to end the Wache. The riding controls stay hidden meanwhile (RideScreen).
 */
@Composable
fun GuardPost(vm: AppViewModel, s: BikeState, guard: GuardState, modifier: Modifier = Modifier) {
    val c = S3.colors
    val context = LocalContext.current
    val ready = s.isReady
    val phase = guard.phase
    val notifications = rememberNotificationAccess()
    val batteryExempt = rememberBatteryUnrestricted()
    val now = rememberSnoozeClock(guard.snoozeUntilMillis)
    val allowed = notifications.allowed
    val rows = remember(phase, guard.bikeWatch, allowed, batteryExempt, guard.sirenImmediate, guard.lastAlarm, guard.snoozeUntilMillis, now) {
        guardBoard(phase, guard.bikeWatch, allowed, batteryExempt, guard.sirenImmediate, guard.lastAlarm, guard.snoozeUntilMillis, now)
    }
    Column(modifier.fillMaxWidth()) {
        GuardStatus(guard)
        when (phase) {
            GuardPhase.ALARM -> {
                guard.lastAlarm?.let {
                    Spacer(Modifier.height(S3.s))
                    Text(it.text, style = S3.type.body, color = c.paint)
                }
                Spacer(Modifier.height(S3.m))
                BigButton(stringResource(R.string.guard_silence), onClick = { vm.guard.silence() }, color = c.signal, onColor = c.onSignal)
                Spacer(Modifier.height(S3.s))
                Hint(stringResource(R.string.guard_silence_caption))
            }
            GuardPhase.LOST -> {
                Spacer(Modifier.height(S3.m))
                BigButton(stringResource(R.string.shell_hero_search_again), onClick = { vm.bike.retryNow() })
            }
            GuardPhase.DISARMING -> if (!ready) {
                Spacer(Modifier.height(S3.s))
                Hint(
                    stringResource(R.string.guard_status_disarming_offline, (GuardRules.DISARM_LINK_WAIT_MS / 1000).toInt()),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            else -> Unit
        }
        GuardActiveIssue(vm, guard)
        Spacer(Modifier.height(S3.m))
        GuardBoard(
            rows = rows,
            sirenImmediate = guard.sirenImmediate,
            onAction = { a ->
                when (a) {
                    BoardAction.RETRY_WATCH -> vm.guard.retryWatch()
                    BoardAction.ALLOW_NOTIFICATIONS -> notifications.ask()
                    BoardAction.OPEN_BATTERY -> openBatterySettings(context)
                    BoardAction.SIREN_SWITCH -> Unit
                }
            },
            onSirenImmediate = { vm.guard.setSirenImmediate(it) },
            retryEnabled = phase == GuardPhase.WATCHING,
            // The NOT_LOCKED line above already carries „Erneut versuchen“ (the same re-arm).
            retryShown = guard.issue != GuardIssue.NOT_LOCKED,
        )
        // ALARM and LOST must fit one screen with the slider: the last line waits in "Verlauf" (Fahren, the history).
        if (phase != GuardPhase.ALARM && phase != GuardPhase.LOST) GuardLastLine(guard)
        Spacer(Modifier.height(S3.l))
        GuardLever(vm, guard, ready)
    }
}

/** The status line in `section`: since when, in the absolute time that is certain. ALARM in signal and assertive, LOST in lamp. */
@Composable
private fun GuardStatus(guard: GuardState) {
    val c = S3.colors
    val phase = guard.phase
    val text = when (phase) {
        GuardPhase.OFF -> return
        GuardPhase.ARMING -> stringResource(R.string.guard_status_arming)
        GuardPhase.WATCHING, GuardPhase.REARMING -> guard.armedAtMillis?.let { stringResource(R.string.guard_status_active, rememberShortTime(it)) }
            ?: stringResource(R.string.guard_tube_armed_nobattery_cd)
        GuardPhase.ALARM -> guard.lastAlarm?.let { stringResource(R.string.guard_status_alarm, rememberShortTime(it.atMillis)) }
            ?: stringResource(R.string.guard_tube_alarm_cd)
        GuardPhase.LOST -> guard.lostSinceMillis?.let { stringResource(R.string.guard_status_lost, rememberShortTime(it)) }
            ?: stringResource(R.string.guard_event_lost)
        GuardPhase.DISARMING -> stringResource(R.string.guard_status_disarming)
    }
    val color = when (phase) {
        GuardPhase.ALARM -> c.signal
        GuardPhase.LOST -> c.lamp
        else -> c.paint
    }
    val live = if (phase == GuardPhase.ALARM) LiveRegionMode.Assertive else LiveRegionMode.Polite
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = live },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = S3.type.section, color = color, modifier = Modifier.weight(1f).semantics { heading() })
        if (phase == GuardPhase.REARMING) ShellSending(stringResource(R.string.guard_rearming_sending))
    }
}

/**
 * What went wrong while the Wache is active, under the status (UX 1.2, 5.5): the bike is not locked, with „Erneut
 * versuchen“, which locks it and restores the Wache. Anything else the Wache reports meanwhile can be dismissed.
 */
@Composable
private fun GuardActiveIssue(vm: AppViewModel, guard: GuardState) {
    val text = issueText(guard) ?: return
    Spacer(Modifier.height(S3.m))
    GuardLampLine(text)
    if (guard.issue == GuardIssue.NOT_LOCKED) {
        GuardLink(
            stringResource(R.string.guard_watch_retry),
            modifier = Modifier.padding(start = GuardLineIndent),
            enabled = guard.phase == GuardPhase.WATCHING,
            fix = true,
        ) { vm.guard.retryWatch() }
    } else {
        GuardLink(stringResource(R.string.guard_issue_dismiss), modifier = Modifier.padding(start = GuardLineIndent)) { vm.guard.clearIssue() }
    }
}

/** „Zuletzt: 22:14 Uhr, Wache eingeschaltet.“ and „Verlauf (3)“ at its end; nothing while the Wache has no human line. */
@Composable
private fun GuardLastLine(guard: GuardState) {
    val c = S3.colors
    val lines = remember(guard.events) { humanEvents(guard.events, HistoryShown) }
    val last = lines.firstOrNull() ?: return
    val time = rememberShortTime(last.atMillis)
    val text = humanEventText(last)
    val line = if (humanEventRes(last.kind) != null) {
        stringResource(R.string.guard_last_line, time, text)
    } else {
        // A trigger or an issue is a sentence of its own: it stands after a colon, without a second full stop.
        stringResource(R.string.guard_last_line_sentence, time, text)
    }
    Spacer(Modifier.height(S3.s))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(line, style = S3.type.caption, color = c.fog, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(S3.m))
        GuardLink(stringResource(R.string.guard_history_link, lines.size)) { GuardSheets.history = true }
    }
}

/**
 * The lever while the Wache is active (UX 1.2, 5.5; WACHE 7.4): „Zum Beenden ziehen“ ends the Wache and unlocks the bike,
 * in every phase (during arming it cancels). TalkBack's action is „Wache beenden“. Busy while the end runs over a live
 * link; while that end waits for a link that is down the lever says so and rests.
 */
@Composable
private fun GuardLever(vm: AppViewModel, guard: GuardState, ready: Boolean) {
    val ending = guard.phase == GuardPhase.DISARMING
    UnlockSlider(
        locked = true,
        busy = ending && ready,
        onUnlock = { vm.guard.disarm() },
        onLock = null,
        enabled = !(ending && !ready),
        trackText = stringResource(R.string.guard_lever_track),
        unlockActionLabel = stringResource(R.string.guard_end),
    )
    Spacer(Modifier.height(S3.s))
    Hint(
        if (guard.phase == GuardPhase.LOST || !ready) {
            stringResource(R.string.guard_lever_hint_offline, (GuardRules.DISARM_LINK_WAIT_MS / 1000).toInt())
        } else {
            stringResource(R.string.guard_lever_hint_end)
        },
    )
}

/** The board's clock: the time once, and again when a snooze ends, so the siren row changes back by itself. */
@Composable
private fun rememberSnoozeClock(snoozeUntil: Long?): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(snoozeUntil) {
        now = System.currentTimeMillis()
        if (snoozeUntil != null && snoozeUntil > now) {
            delay(snoozeUntil - now + 50)
            now = System.currentTimeMillis()
        }
    }
    return now
}

// --- The arm sheet -------------------------------------------------------------------------------------------------------

/**
 * „Wache“ (UX 1.2, 5.3): what the Wache will do, as the board's preview, the siren switch, how it ends, and „Wache scharf
 * schalten“ at the bottom. The tap asks for notifications first on Android 13+ and arms whatever the answer; the sheet
 * closes as soon as the Wache has taken over, and the Wachposten stands under the tube. A refusal from the Wache itself
 * (the service) stays in the sheet's bottom bar.
 */
@Composable
fun GuardArmSheet(vm: AppViewModel, s: BikeState, guard: GuardState, onDismiss: () -> Unit) {
    val c = S3.colors
    val context = LocalContext.current
    val blocker = GuardRules.armBlocker(s)
    val armer = rememberGuardArmer(vm)
    val notifications = rememberNotificationAccess()
    val batteryExempt = rememberBatteryUnrestricted()
    var tapped by remember { mutableStateOf(false) }
    val dismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(guard.active) { if (guard.active) dismiss() }
    val rows = guardBoard(null, false, notifications.allowed, batteryExempt, guard.sirenImmediate, null, null, 0L)
    // Only what this tap brought back; a blocker is said live under the button anyway.
    val refusal = issueText(guard).takeIf { tapped && guard.issue !in Blockers }
    val blockerLine = blockerText(blocker)
    val armLabel = stringResource(R.string.guard_arm)
    val batteryHint = stringResource(R.string.guard_battery_hint)
    val batteryOpen = stringResource(R.string.guard_battery_open)
    val endText = stringResource(R.string.guard_arm_sheet_end)

    YabaSheet(
        title = stringResource(R.string.guard_arm_sheet_title),
        onDismiss = onDismiss,
        lead = stringResource(R.string.guard_arm_sheet_lead),
        bottomBar = {
            if (!batteryExempt) {
                GuardLampLine(batteryHint)
                GuardLink(batteryOpen, modifier = Modifier.padding(start = GuardLineIndent), fix = true) { openBatterySettings(context) }
            }
            refusal?.let { ShellSignalLine(it) }
            BigButton(armLabel, onClick = { tapped = true; armer.arm() }, enabled = blocker == null)
            blockerLine?.let { Hint(it) }
        },
    ) {
        item(key = "guard-arm-board") {
            GuardBoard(
                rows = rows,
                sirenImmediate = guard.sirenImmediate,
                onAction = { a -> if (a == BoardAction.ALLOW_NOTIFICATIONS) notifications.ask() },
                onSirenImmediate = { vm.guard.setSirenImmediate(it) },
            )
        }
        item(key = "guard-arm-end") {
            Text(endText, style = S3.type.caption, color = c.fog, modifier = Modifier.padding(top = S3.m))
        }
    }
}

private val Blockers = setOf(GuardIssue.NOT_CONNECTED, GuardIssue.NOT_PARKED, GuardIssue.BIKE_STATE, GuardIssue.BIKE_BUSY)

// --- History -------------------------------------------------------------------------------------------------------------

/**
 * „Verlauf der Wache“ (UX 1.2, 5.5): the human lines, newest first, the time in the data cut; a trigger carries a signal
 * dot. The raw protocol lines stay in Diagnose („Alle Messwerte unter Diagnose“) and in the shared journal.
 */
@Composable
fun GuardHistorySheet(vm: AppViewModel, guard: GuardState, onDismiss: () -> Unit) {
    val nav = LocalNavigator.current
    val context = LocalContext.current
    val lines = remember(guard.events) { humanEvents(guard.events, HistoryShown) }
    val texts = lines.map { humanEventText(it) }
    val times = rememberEventTimes(lines)
    val timeWidth = rememberTimeWidth(times)
    val journal = remember(guard.events.size, guard.events.firstOrNull()?.atMillis) { vm.guard.journalShareIntent() != null }
    val allLabel = stringResource(R.string.guard_history_all)
    val shareLabel = stringResource(R.string.guard_share_journal)
    val empty = stringResource(R.string.guard_history_empty)
    YabaSheet(
        title = stringResource(R.string.guard_history_title),
        onDismiss = onDismiss,
        bottomBar = {
            GuardLink(allLabel) {
                onDismiss()
                nav.open(ShellLink(Destination.DIAGNOSIS, LinkPaths.DIAG_EVENTS))
            }
            if (journal) {
                GuardLink(shareLabel) {
                    vm.guard.journalShareIntent()?.let { send -> runCatching { context.startActivity(Intent.createChooser(send, null)) } }
                }
            }
        },
    ) {
        if (lines.isEmpty()) {
            item(key = "guard-history-empty") { Hint(empty) }
        }
        items(lines.indices.toList(), key = { i -> "${lines[i].atMillis}-$i" }) { i ->
            GuardEventRow(lines[i], texts[i], times[i], timeWidth)
        }
    }
}

/**
 * The inner screen's Fahren pane while the Wache is active (UX 1.2, 5.7): the newest [max] human lines in place, without a
 * sheet, and the way to every reading under Diagnose.
 */
@Composable
fun GuardHistoryList(guard: GuardState, modifier: Modifier = Modifier, max: Int = 12) {
    val nav = LocalNavigator.current
    val lines = remember(guard.events, max) { humanEvents(guard.events, max) }
    val texts = lines.map { humanEventText(it) }
    val times = rememberEventTimes(lines)
    val timeWidth = rememberTimeWidth(times)
    Column(modifier.fillMaxWidth()) {
        SectionTitle(stringResource(R.string.guard_history_title))
        Spacer(Modifier.height(S3.s))
        if (lines.isEmpty()) Hint(stringResource(R.string.guard_history_empty))
        lines.forEachIndexed { i, e -> GuardEventRow(e, texts[i], times[i], timeWidth) }
        GuardLink(stringResource(R.string.guard_history_all)) {
            nav.open(ShellLink(Destination.DIAGNOSIS, LinkPaths.DIAG_EVENTS))
        }
    }
}

@Composable
private fun rememberEventTimes(lines: List<GuardEvent>): List<String> {
    val locale = appLocale()
    val timeF = remember(locale) {
        DateTimeFormatter.ofLocalizedTime(FormatStyle.MEDIUM).withLocale(locale).withZone(ZoneId.systemDefault())
    }
    return remember(lines, timeF) { lines.map { timeF.format(Instant.ofEpochMilli(it.atMillis)) } }
}

/** One column for every time, as wide as the widest of them, so the lines start at the same place. */
@Composable
private fun rememberTimeWidth(times: List<String>): Dp {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val style = S3.type.data
    return remember(times, style, density) {
        if (times.isEmpty()) 0.dp else with(density) { times.maxOf { measurer.measure(it, style).size.width }.toDp() }
    }
}

/** Time in the data cut (fog), the line in the Hand; a trigger with a signal dot. Below 360 dp or a large font: stacked. */
@Composable
private fun GuardEventRow(e: GuardEvent, text: String, time: String, timeWidth: Dp) {
    val c = S3.colors
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = density.fontScale > 1.15f || maxWidth < 360.dp || maxWidth - timeWidth < 200.dp
        val line: @Composable (Modifier) -> Unit = { m ->
            val body = S3.type.body
            val dot = 6.dp
            val dotTop = with(LocalDensity.current) { ((body.lineHeight.toDp() - dot) / 2).coerceAtLeast(0.dp) }
            Row(m, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (e.alert || e.kind == GuardEventKind.TRIGGER) {
                    Box(Modifier.padding(top = dotTop).size(dot).clip(CircleShape).background(c.signal))
                }
                Text(text, style = body, color = c.paint, modifier = Modifier.weight(1f))
            }
        }
        if (stacked) {
            Column(Modifier.fillMaxWidth().padding(vertical = S3.xs).semantics(mergeDescendants = true) {}) {
                Text(time, style = S3.type.data, color = c.fog)
                line(Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(vertical = S3.xs).semantics(mergeDescendants = true) {}) {
                Text(time, style = S3.type.data, color = c.fog, modifier = Modifier.width(timeWidth).alignByBaseline())
                Spacer(Modifier.width(S3.m))
                line(Modifier.weight(1f).alignByBaseline())
            }
        }
    }
}

// --- After the Wache -----------------------------------------------------------------------------------------------------

/**
 * What the last Wache left behind, as one line under the parking bar (UX 1.2, 5.2): signal where the bike may still be
 * alarming, lamp otherwise, with „Ausblenden“. Nothing for a blocker (the arm sheet says that one live).
 */
@Composable
fun GuardIssueLine(vm: AppViewModel, guard: GuardState, modifier: Modifier = Modifier) {
    if (guard.issue in Blockers) return
    val text = issueText(guard) ?: return
    Column(modifier.fillMaxWidth()) {
        if (guard.issue == GuardIssue.DISARM_UNCONFIRMED) ShellSignalLine(text) else GuardLampLine(text)
        GuardLink(stringResource(R.string.guard_issue_dismiss), modifier = Modifier.padding(start = GuardLineIndent)) { vm.guard.clearIssue() }
    }
}

// --- The alarm bar on the other tabs -------------------------------------------------------------------------------------

/**
 * Cover only, above every tab but Fahren while the Wache is in ALARM (S3 only; UX 1.2, 5.9): one signal line „Alarm am
 * Bike um 23:01 Uhr“ that leads to Fahren, and „Sirene aus“ beside it (under it below 360 dp). Renders nothing otherwise.
 * TalkBack hears it at once (assertive).
 */
@Composable
fun GuardAlarmBar(vm: AppViewModel, modifier: Modifier = Modifier) {
    val s by vm.bikeState.collectAsStateWithLifecycle()
    val vault by vm.vault.collectAsStateWithLifecycle()
    val s2TestMode by vm.bike.s2Prefs.testMode.collectAsStateWithLifecycle()
    val guard by vm.guardState.collectAsStateWithLifecycle()
    val preferred = remember(vault) { vm.preferredBike() }
    val gate = FamilyGate.beforeConnect(s, preferred, s2TestMode)
    if (!guard.alarming || !FamilyGate.guard(gate)) return
    val nav = LocalNavigator.current
    val c = S3.colors
    val at = guard.lastAlarm?.atMillis?.let { rememberShortTime(it) }
    val line = if (at != null) stringResource(R.string.guard_alarm_bar, at) else stringResource(R.string.guard_tube_alarm_cd)
    val toRide = stringResource(R.string.ride_tube_to_ride_cd)
    val silence = stringResource(R.string.guard_silence)
    Column(modifier.fillMaxWidth().background(c.asphalt)) {
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .semantics { liveRegion = LiveRegionMode.Assertive },
        ) {
            // The screen's width decides (UX 1.2, 5.9: stacked under 360 dp), not what the gutters leave.
            val stacked = maxWidth < 360.dp
            val inset = Modifier.padding(horizontal = S3.gutter, vertical = 2.dp)
            val text: @Composable (Modifier) -> Unit = { m ->
                Row(
                    m
                        .heightIn(min = 48.dp)
                        .clickable(onClickLabel = toRide, role = Role.Button) { nav.go(Destination.RIDE) }
                        .semantics(mergeDescendants = true) {},
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(S3.xs),
                ) {
                    ShellLed(lit = true, color = c.signal, glow = if (c.isDark) c.signal.copy(alpha = 0.33f) else Color.Transparent)
                    Text(line, style = S3.type.bodyStrong, color = c.signal, modifier = Modifier.weight(1f))
                }
            }
            if (stacked) {
                Column(inset.fillMaxWidth()) {
                    text(Modifier.fillMaxWidth())
                    BigButton(silence, onClick = { vm.guard.silence() }, color = c.signal, onColor = c.onSignal)
                }
            } else {
                Row(inset.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(S3.m)) {
                    text(Modifier.weight(1f))
                    BigButton(
                        silence,
                        onClick = { vm.guard.silence() },
                        modifier = Modifier.widthIn(max = 168.dp),
                        color = c.signal,
                        onColor = c.onSignal,
                    )
                }
            }
        }
        Hairline()
    }
}

// --- Lines and links -----------------------------------------------------------------------------------------------------

/** Where the sentence of a [GuardLampLine] starts: an action under it lines up with the sentence, not the dot. */
internal val GuardLineIndent = 22.dp

/** A lamp dot and a sentence in paint: a state worth knowing that is not an alarm (as the hero's Bluetooth line). */
@Composable
private fun GuardLampLine(text: String, modifier: Modifier = Modifier) {
    val c = S3.colors
    Row(
        modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(S3.xs),
    ) {
        ShellLed(lit = true, color = c.lamp, glow = Color.Transparent, modifier = Modifier.padding(top = 3.dp))
        Text(text, style = S3.type.body, color = c.paint, modifier = Modifier.weight(1f))
    }
}

/**
 * A way that must be there but must not compete with the screen's one button: one underlined line in the label cut,
 * left-aligned where it stands, 48 dp to touch (the onboarding's TextLink is centred over the whole width). In fog; [fix]
 * (the one thing that repairs a lamp line, as the board's own actions) in paint.
 */
@Composable
private fun GuardLink(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, fix: Boolean = false, onClick: () -> Unit) {
    val c = S3.colors
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text,
            style = S3.type.label,
            color = when {
                !enabled -> c.rib
                fix -> c.paint
                else -> c.fog
            },
            textDecoration = TextDecoration.Underline,
        )
    }
}

@Composable
private fun rememberShortTime(atMillis: Long): String {
    val locale = appLocale()
    return remember(atMillis, locale) { guardTime(atMillis, locale) }
}

/** The sentence for why arming is not offered; null when it is (or for an S2, which never sees the Wache). */
@Composable
private fun blockerText(blocker: GuardIssue?): String? = when (blocker) {
    GuardIssue.NOT_CONNECTED -> stringResource(R.string.guard_blocker_not_connected)
    GuardIssue.NOT_PARKED -> stringResource(R.string.guard_blocker_not_parked)
    GuardIssue.BIKE_STATE -> stringResource(R.string.guard_blocker_bike_state)
    GuardIssue.BIKE_BUSY -> stringResource(R.string.guard_blocker_busy)
    else -> null
}

/** [GuardState.issue] as one sentence with the exact value it names; null when there is none to show. */
@Composable
private fun issueText(g: GuardState): String? {
    val value = g.issueValue?.toString() ?: "?"
    return when (g.issue) {
        null, GuardIssue.NOT_S3 -> null
        GuardIssue.NOT_CONNECTED, GuardIssue.NOT_PARKED, GuardIssue.BIKE_STATE, GuardIssue.BIKE_BUSY -> blockerText(g.issue)
        GuardIssue.SERVICE -> stringResource(R.string.guard_issue_service)
        GuardIssue.ARM_FAILED -> g.issueDetail?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.guard_issue_arm_failed, it) }
            ?: stringResource(R.string.guard_issue_arm_failed_unknown)
        GuardIssue.ARM_FAILED_PARTLY -> stringResource(R.string.guard_issue_arm_failed_partly, g.issueDetail?.takeIf { it.isNotBlank() } ?: "?")
        GuardIssue.ARM_ALARM_DURING -> stringResource(R.string.guard_issue_alarm_during)
        GuardIssue.ARM_ALARM_MODE -> stringResource(R.string.guard_issue_alarm_mode, value)
        GuardIssue.ARM_LOCK -> stringResource(R.string.guard_issue_lock, value)
        GuardIssue.DISARM_UNCONFIRMED -> stringResource(R.string.guard_issue_disarm_unconfirmed, value)
        GuardIssue.DISARM_LOCKED -> stringResource(R.string.guard_issue_disarm_locked, value)
        GuardIssue.ENDED_OFFLINE -> stringResource(R.string.guard_issue_ended_offline)
        GuardIssue.ENDED_PARTLY -> stringResource(R.string.guard_issue_ended_partly)
        GuardIssue.BIKE_GONE -> stringResource(R.string.guard_issue_bike_gone)
        GuardIssue.NOT_LOCKED -> g.issueValue?.let { stringResource(R.string.guard_issue_not_locked, it.toString()) }
            ?: stringResource(R.string.guard_issue_not_locked_unknown)
    }
}

// --- What the Wache needs from Android -----------------------------------------------------------------------------------

/** Notification requests in this process, the arm tap's included: after two, Android shows no prompt any more. */
private object GuardAsks {
    var notifications by mutableIntStateOf(0)
}

/** Whether YABA may post notifications (Android 13+), checked again on every resume, and the one way to fix it. */
@Stable
private class NotificationAccess(allowed: Boolean) {
    var allowed by mutableStateOf(allowed)
    var ask: () -> Unit = {}
}

@Composable
private fun rememberNotificationAccess(): NotificationAccess {
    val context = LocalContext.current
    fun check() = BlePermissions.notificationsGranted(context)
    val access = remember { NotificationAccess(check()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        access.allowed = granted || check()
    }
    access.ask = {
        if (Build.VERSION.SDK_INT >= 33) {
            if (GuardAsks.notifications >= 2) {
                openNotificationSettings(context)
            } else {
                GuardAsks.notifications++
                runCatching { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }.onFailure { openNotificationSettings(context) }
            }
        }
    }
    LifecycleResumeEffect(Unit) {
        access.allowed = check()
        onPauseOrDispose { }
    }
    return access
}

private fun openNotificationSettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
        )
    } catch (_: ActivityNotFoundException) {
        openAppSettings(context)
    }
}

// --- Arming --------------------------------------------------------------------------------------------------------------

/** The arm tap: on Android 13+ it first asks for notifications, while the phone is in the hand, then arms either way. */
class GuardArmer internal constructor(private val launch: () -> Unit) {
    fun arm() = launch()
}

/**
 * „Wache scharf schalten“ as a tap (pattern of rememberRideLoggerStarter): without the notification permission Android 13+
 * asks first and the Wache arms whatever the answer (the siren works without it; the board then says what is missing).
 * [dev.steven.s3control.ble.BikeGuard.arm] checks the blocker again itself.
 */
@Composable
private fun rememberGuardArmer(vm: AppViewModel): GuardArmer {
    val context = LocalContext.current
    val latestVm by rememberUpdatedState(vm)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { latestVm.guard.arm() }
    return remember(launcher, context) {
        GuardArmer {
            val ask = Build.VERSION.SDK_INT >= 33 && !BlePermissions.notificationsGranted(context) && GuardAsks.notifications < 2
            if (ask) {
                GuardAsks.notifications++
                runCatching { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }.onFailure { latestVm.guard.arm() }
            } else {
                latestVm.guard.arm()
            }
        }
    }
}
