package dev.steven.s3control.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import dev.steven.s3control.R
import dev.steven.s3control.ble.GuardAlarm
import dev.steven.s3control.ble.GuardEvent
import dev.steven.s3control.ble.GuardEventKind
import dev.steven.s3control.ble.GuardPhase
import dev.steven.s3control.ble.GuardRules
import dev.steven.s3control.ble.SirenNote
import dev.steven.s3control.ui.theme.S3
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/*
 * The Wache's board (UX 1.2, 5.4): three rows, always Bike, Handy, Sirene, each a dot, the word and one status line that
 * says what that part does right now. It answers "is it on, what happens on movement, what is missing" without a
 * paragraph. The rows are a pure function of the Wache's state ([guardBoard], GuardBoardTest); [GuardBoard] draws them.
 * Also here: the human lines of the Wache's log (UX 1.2, 5.8) for "Zuletzt" and the history.
 */

/** HOLDS led filled (holds now), ALARM signal filled, DEGRADED lamp filled (with its action), PENDING fog hollow. */
enum class BoardDot { HOLDS, ALARM, DEGRADED, PENDING }

enum class BoardAction { RETRY_WATCH, ALLOW_NOTIFICATIONS, OPEN_BATTERY, SIREN_SWITCH }

enum class BoardWho { BIKE, PHONE, SIREN }

/** A clock time inside [BoardRow.args]: the board formats it in the locale's short time ("22:14"). */
data class BoardTime(val millis: Long)

data class BoardRow(
    val who: BoardWho,
    val dot: BoardDot,
    @StringRes val text: Int,
    val args: List<Any> = emptyList(),
    val action: BoardAction? = null,
)

/**
 * The board's three rows for the Wache's state. [phase] null (or OFF): the arm sheet's preview, every dot hollow, the
 * battery hint left to the sheet's bottom bar. Notifications off outweighs battery optimisation (it breaks the Wache
 * harder). ARMING and DISARMING promise nothing yet: their dots stay hollow unless something is missing. Pure.
 */
fun guardBoard(
    phase: GuardPhase?,
    bikeWatch: Boolean,
    notificationsAllowed: Boolean,
    batteryExempt: Boolean,
    sirenImmediate: Boolean,
    lastAlarm: GuardAlarm?,
    snoozeUntilMillis: Long?,
    nowMillis: Long,
): List<BoardRow> {
    val preview = phase == null || phase == GuardPhase.OFF
    val waiting = preview || phase == GuardPhase.ARMING || phase == GuardPhase.DISARMING
    val holds = if (waiting) BoardDot.PENDING else BoardDot.HOLDS

    val bike = when (phase) {
        null, GuardPhase.OFF -> BoardRow(BoardWho.BIKE, BoardDot.PENDING, R.string.guard_board_bike_preview)
        GuardPhase.ARMING -> BoardRow(BoardWho.BIKE, BoardDot.PENDING, R.string.guard_board_bike_arming, listOf(GuardRules.ARM_MAX_SECONDS))
        GuardPhase.WATCHING ->
            if (bikeWatch) BoardRow(BoardWho.BIKE, BoardDot.HOLDS, R.string.guard_board_bike_watching)
            else BoardRow(BoardWho.BIKE, BoardDot.DEGRADED, R.string.guard_board_bike_unconfirmed, action = BoardAction.RETRY_WATCH)
        GuardPhase.ALARM -> BoardRow(BoardWho.BIKE, BoardDot.ALARM, R.string.guard_board_bike_alarm)
        GuardPhase.REARMING -> BoardRow(BoardWho.BIKE, BoardDot.HOLDS, R.string.guard_board_bike_rearming)
        // Offline YABA cannot see it: the bike's own watch probably holds (hollow dot, "wahrscheinlich" in the line).
        GuardPhase.LOST ->
            if (bikeWatch) BoardRow(BoardWho.BIKE, BoardDot.PENDING, R.string.guard_board_bike_lost_watch)
            else BoardRow(BoardWho.BIKE, BoardDot.PENDING, R.string.guard_board_bike_lost)
        GuardPhase.DISARMING -> BoardRow(BoardWho.BIKE, BoardDot.PENDING, R.string.guard_board_bike_disarming)
    }

    val phone = when {
        !notificationsAllowed ->
            BoardRow(BoardWho.PHONE, BoardDot.DEGRADED, R.string.guard_board_phone_notifications_off, action = BoardAction.ALLOW_NOTIFICATIONS)
        phase == GuardPhase.ALARM && lastAlarm != null ->
            BoardRow(BoardWho.PHONE, BoardDot.ALARM, R.string.guard_board_phone_alarm, listOf(BoardTime(lastAlarm.atMillis)))
        phase == GuardPhase.LOST -> BoardRow(BoardWho.PHONE, BoardDot.PENDING, R.string.guard_board_phone_lost)
        !batteryExempt && !preview ->
            BoardRow(BoardWho.PHONE, BoardDot.DEGRADED, R.string.guard_board_phone_battery, action = BoardAction.OPEN_BATTERY)
        else -> BoardRow(BoardWho.PHONE, holds, R.string.guard_board_phone_ok)
    }

    val note = lastAlarm?.siren.takeIf { phase == GuardPhase.ALARM }
    val snoozeUntil = snoozeUntilMillis?.takeIf { !preview && it > nowMillis }
    val siren = when {
        phase == GuardPhase.LOST -> BoardRow(BoardWho.SIREN, BoardDot.PENDING, R.string.guard_board_siren_lost)
        note == SirenNote.YABA ->
            BoardRow(BoardWho.SIREN, BoardDot.ALARM, R.string.guard_board_siren_yaba, listOf(lastAlarm!!.cycle, GuardRules.MAX_SIREN_CYCLES))
        note == SirenNote.BIKE || note == SirenNote.RUNNING -> BoardRow(BoardWho.SIREN, BoardDot.ALARM, R.string.guard_board_siren_bike)
        note == SirenNote.CAP_REACHED ->
            BoardRow(BoardWho.SIREN, BoardDot.DEGRADED, R.string.guard_core_siren_cap, listOf(lastAlarm!!.cycle))
        note == SirenNote.BUDGET -> BoardRow(BoardWho.SIREN, BoardDot.DEGRADED, R.string.guard_core_siren_budget)
        snoozeUntil != null -> BoardRow(BoardWho.SIREN, BoardDot.PENDING, R.string.guard_board_siren_snoozed, listOf(BoardTime(snoozeUntil)))
        sirenImmediate -> BoardRow(BoardWho.SIREN, holds, R.string.guard_board_siren_now, action = BoardAction.SIREN_SWITCH)
        else -> BoardRow(BoardWho.SIREN, BoardDot.PENDING, R.string.guard_board_siren_later, action = BoardAction.SIREN_SWITCH)
    }
    return listOf(bike, phone, siren)
}

@StringRes
internal fun boardLabel(who: BoardWho): Int = when (who) {
    BoardWho.BIKE -> R.string.guard_board_bike
    BoardWho.PHONE -> R.string.guard_board_phone
    BoardWho.SIREN -> R.string.guard_board_siren
}

/**
 * The board. The words stand in one column as wide as the longest of the three in this language, so every status line
 * starts at the same place; when that column would take more than a third of the width (Russian at a large font), the
 * word stands above its line. The siren switch ("Sofort") stands at the end of the siren row. [retryEnabled] false
 * while a re-arm runs; [retryShown] false where the same action already stands above the board (the bike is not locked).
 * TalkBack reads each row as "Bike: …"; the switch and the actions are their own stops.
 */
@Composable
fun GuardBoard(
    rows: List<BoardRow>,
    sirenImmediate: Boolean,
    onAction: (BoardAction) -> Unit,
    onSirenImmediate: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    retryEnabled: Boolean = true,
    retryShown: Boolean = true,
) {
    val labels = rows.map { stringResource(boardLabel(it.who)) }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val labelStyle = S3.type.bodyStrong
    val labelWidth = remember(labels, labelStyle, density) {
        with(density) { labels.maxOf { measurer.measure(it, labelStyle).size.width }.toDp() }
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val stacked = labelWidth + BoardLabelGap > maxWidth * 0.34f
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(S3.s)) {
            rows.forEachIndexed { i, row ->
                BoardRowView(
                    row = row,
                    label = labels[i],
                    labelWidth = labelWidth,
                    stacked = stacked,
                    sirenImmediate = sirenImmediate,
                    onAction = onAction,
                    onSirenImmediate = onSirenImmediate,
                    retryEnabled = retryEnabled,
                    retryShown = retryShown,
                )
            }
        }
    }
}

private val BoardDotSize = 6.dp
private val BoardDotGap = 10.dp
private val BoardLabelGap = 12.dp

@Composable
private fun BoardRowView(
    row: BoardRow,
    label: String,
    labelWidth: Dp,
    stacked: Boolean,
    sirenImmediate: Boolean,
    onAction: (BoardAction) -> Unit,
    onSirenImmediate: (Boolean) -> Unit,
    retryEnabled: Boolean,
    retryShown: Boolean,
) {
    val c = S3.colors
    val text = boardText(row)
    val spoken = stringResource(R.string.guard_board_row_cd, label, text)
    val body = S3.type.body
    val dotTop = with(LocalDensity.current) { ((body.lineHeight.toDp() - BoardDotSize) / 2).coerceAtLeast(0.dp) }
    val textColor = c.paint
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        BoardDotView(row.dot, Modifier.padding(top = dotTop))
        Spacer(Modifier.width(BoardDotGap))
        if (!stacked) {
            Text(
                label,
                style = S3.type.bodyStrong,
                color = c.paint,
                maxLines = 1,
                modifier = Modifier.width(labelWidth).clearAndSetSemantics {},
            )
            Spacer(Modifier.width(BoardLabelGap))
        }
        Column(Modifier.weight(1f)) {
            if (stacked) Text(label, style = S3.type.bodyStrong, color = c.paint, modifier = Modifier.clearAndSetSemantics {})
            Text(text, style = body, color = textColor, modifier = Modifier.clearAndSetSemantics { contentDescription = spoken })
            when (row.action) {
                null, BoardAction.SIREN_SWITCH -> Unit
                BoardAction.RETRY_WATCH -> if (retryShown) {
                    BoardLink(stringResource(R.string.guard_watch_retry), retryEnabled) { onAction(BoardAction.RETRY_WATCH) }
                }
                BoardAction.ALLOW_NOTIFICATIONS -> BoardLink(stringResource(R.string.guard_board_phone_allow), true) { onAction(BoardAction.ALLOW_NOTIFICATIONS) }
                // At the row's end instead (below), so the armed Wache fits one screen.
                BoardAction.OPEN_BATTERY -> Unit
            }
        }
        if (row.action == BoardAction.OPEN_BATTERY) {
            Spacer(Modifier.width(S3.s))
            BoardLink(
                stringResource(R.string.guard_board_battery_fix),
                true,
                description = stringResource(R.string.guard_battery_open),
            ) { onAction(BoardAction.OPEN_BATTERY) }
        }
        if (row.action == BoardAction.SIREN_SWITCH) {
            Spacer(Modifier.width(S3.s))
            SirenToggle(sirenImmediate, onSirenImmediate)
        }
    }
}

/** The status line with its values: numbers as they are, [BoardTime] in the locale's short time. */
@Composable
private fun boardText(row: BoardRow): String {
    val locale = appLocale()
    val args = row.args.map { a -> if (a is BoardTime) guardTime(a.millis, locale) else a }
    return if (args.isEmpty()) stringResource(row.text) else stringResource(row.text, *args.toTypedArray())
}

/** The board's dot: led, signal and lamp filled (led glows in the dark theme, as the tube), fog hollow. */
@Composable
private fun BoardDotView(dot: BoardDot, modifier: Modifier = Modifier) {
    val c = S3.colors
    val color = when (dot) {
        BoardDot.HOLDS -> c.led
        BoardDot.ALARM -> c.signal
        BoardDot.DEGRADED -> c.lamp
        BoardDot.PENDING -> c.fog
    }
    val glow = when (dot) {
        BoardDot.HOLDS -> if (c.isDark) c.ledGlow else Color.Transparent
        BoardDot.ALARM -> if (c.isDark) c.signal.copy(alpha = 0.33f) else Color.Transparent
        else -> Color.Transparent
    }
    Canvas(modifier.size(BoardDotSize).clearAndSetSemantics {}) {
        val r = size.minDimension / 2f
        if (dot == BoardDot.PENDING) {
            val w = 1.dp.toPx()
            drawCircle(color, r - w / 2f, style = Stroke(width = w))
        } else {
            if (glow.alpha > 0f) drawCircle(glow, r * 1.8f)
            drawCircle(color, r)
        }
    }
}

/** An action inside a row: one underlined line in fog, 48 dp to touch, left under its status line. */
@Composable
private fun BoardLink(text: String, enabled: Boolean, description: String? = null, onClick: () -> Unit) {
    val c = S3.colors
    Row(
        Modifier
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = S3.type.label,
            color = if (enabled) c.paint else c.fog,
            textDecoration = TextDecoration.Underline,
        )
    }
}

/** "Sofort": the switch for "Sirene sofort", its word under it. TalkBack: "Sirene sofort, Schalter, an". */
@Composable
private fun SirenToggle(checked: Boolean, onChange: (Boolean) -> Unit) {
    val c = S3.colors
    val haptics = rememberHaptics()
    val spoken = stringResource(R.string.guard_siren_now)
    Column(
        Modifier
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                role = Role.Switch,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onValueChange = { haptics.tick(); onChange(it) },
            )
            .semantics(mergeDescendants = true) { contentDescription = spoken },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = c.onLed,
                checkedTrackColor = c.led,
                checkedBorderColor = c.led,
                uncheckedThumbColor = c.fog,
                uncheckedTrackColor = c.frame,
                uncheckedBorderColor = c.fog,
            ),
            modifier = Modifier.clearAndSetSemantics {},
        )
        Text(stringResource(R.string.guard_board_siren_switch), style = S3.type.caption, color = c.fog, modifier = Modifier.clearAndSetSemantics {})
    }
}

internal fun guardTime(millis: Long, locale: Locale): String =
    DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
        .format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))

// --- Human lines of the Wache's log (UX 1.2, 5.8) ----------------------------------------------------------------------

/**
 * Whether [e] is a line for people ("Zuletzt", the history). A line kept as TRACE but marked as an alert (an alarm from
 * before kinds existed) counts as the trigger it is.
 */
internal fun isHumanEvent(e: GuardEvent): Boolean = e.kind != GuardEventKind.TRACE || e.alert

/** The own sentence of [kind]; null for TRIGGER and ISSUE (they show the line's text) and for TRACE. */
@StringRes
internal fun humanEventRes(kind: GuardEventKind): Int? = when (kind) {
    GuardEventKind.ARMED -> R.string.guard_event_armed
    GuardEventKind.ARMED_UNCONFIRMED -> R.string.guard_event_armed_unconfirmed
    GuardEventKind.ARM_FAILED -> R.string.guard_event_arm_failed
    GuardEventKind.SIREN -> R.string.guard_event_siren
    GuardEventKind.SILENCE -> R.string.guard_event_silence
    GuardEventKind.REARMED -> R.string.guard_event_rearmed
    GuardEventKind.RELOCKED -> R.string.guard_event_relocked
    GuardEventKind.LOST -> R.string.guard_event_lost
    GuardEventKind.BACK -> R.string.guard_event_back
    GuardEventKind.ENDED -> R.string.guard_event_ended
    GuardEventKind.TRIGGER, GuardEventKind.ISSUE, GuardEventKind.TRACE -> null
}

/** [e] as a human line: the kind's own short sentence, or the trigger's or issue's own text. */
@Composable
internal fun humanEventText(e: GuardEvent): String {
    val res = humanEventRes(e.kind)
    return if (res != null) stringResource(res) else e.text
}

/** The newest human lines of [events] (newest first), at most [max]. */
internal fun humanEvents(events: List<GuardEvent>, max: Int): List<GuardEvent> =
    events.asSequence().filter(::isHumanEvent).take(max).toList()
