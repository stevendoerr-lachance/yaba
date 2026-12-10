package dev.steven.s3control.ui.components

import android.content.res.Resources
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.audio.ArchiveItem
import dev.steven.s3control.audio.CopySource
import dev.steven.s3control.audio.FactoryStatus
import dev.steven.s3control.audio.PlaceContent
import dev.steven.s3control.audio.PlaceView
import dev.steven.s3control.audio.Places
import dev.steven.s3control.audio.SoundQueueState
import dev.steven.s3control.audio.StepState
import dev.steven.s3control.audio.factoryEmoji
import dev.steven.s3control.audio.soundDisplayName
import dev.steven.s3control.audio.soundEmoji
import dev.steven.s3control.ble.LabProtocol
import dev.steven.s3control.ble.Op
import dev.steven.s3control.ui.theme.S3
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

/*
 * The six places as rows (UX 1.2 sections 6.3 to 6.5): the board on Töne, the bell row on Klingel and the inner left
 * pane. Each row: ▷ plays the place on the bike, the emoji of what it holds, the fixed name, the "Jetzt" caption, and
 * at the end either the factory dot (● gesichert, ◇ ungesichert, ○ nicht mehr da) or "Ersetzen".
 */

/** How a caption is coloured: what it says about the place. */
enum class NowTone { FOG, LAMP, SIGNAL, LED }

/** A "Jetzt" caption: what the place holds, in one line. */
class NowLine(val text: String, val tone: NowTone)

@Composable
fun NowTone.color(): Color = when (this) {
    NowTone.FOG -> S3.colors.fog
    NowTone.LAMP -> S3.colors.lamp
    NowTone.SIGNAL -> S3.colors.signal
    NowTone.LED -> S3.colors.led
}

/**
 * A short date in the app's language: "10.12." in this year, "10.12.25" before (the locale's own order and
 * separators). Short, because the date is the part of a caption that says which copy exists, and a long one was cut
 * at 130 % font size ("10 дек. 202…").
 */
fun klangDate(millis: Long, locale: Locale): String {
    val cal = java.util.Calendar.getInstance()
    val thisYear = cal.get(java.util.Calendar.YEAR)
    cal.timeInMillis = millis
    val skeleton = if (cal.get(java.util.Calendar.YEAR) == thisYear) "ddMM" else "ddMMyy"
    return runCatching {
        val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton)
        java.text.SimpleDateFormat(pattern, locale).format(Date(millis))
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: DateFormat.getDateInstance(DateFormat.SHORT, locale).format(Date(millis))
}

/**
 * What [view]'s place holds, as the caption under its name (section 6.3): the factory tone and where its copy is, the
 * YABA sound since when, probably silent; while the queue works on it, its step.
 */
fun placeNowLine(view: PlaceView, res: Resources, locale: Locale): NowLine {
    when (val state = view.step?.state) {
        StepState.Waiting, StepState.Converting -> return NowLine(res.getString(R.string.klang_step_waiting), NowTone.LED)
        StepState.Recording -> return NowLine(res.getString(R.string.klang_step_recording), NowTone.LED)
        is StepState.Sending -> return NowLine(
            res.getString(R.string.klang_step_sending, (state.fraction * 100).toInt().coerceIn(0, 99)),
            NowTone.LED,
        )
        else -> Unit
    }
    return when (val content = view.content) {
        PlaceContent.Factory -> factoryLine(view, res, locale)
        // "Werkstöne zurückholen" sent it back: the place sounds like the factory again.
        is PlaceContent.Yaba -> if (Places.holdsFactory(view)) factoryLine(view, res, locale) else {
            // Whether the factory tone can come back, in words (the owner's "Sind die Originale jetzt weg?").
            val date = klangDate(content.sentAt.takeIf { it > 0 } ?: content.item.lastSentAt, locale)
            val text = res.getString(
                if (view.copy != null) R.string.klang_now_yaba_secured else R.string.klang_now_yaba_gone,
                soundDisplayName(content.item, res),
                date,
            )
            // "seit 10.12.. Werkston": a date that ends in a full stop ends the sentence itself.
            NowLine(if (date.endsWith('.')) text.replace("$date.", date) else text, NowTone.FOG)
        }
        is PlaceContent.Missing -> NowLine(res.getString(R.string.klang_now_missing), NowTone.FOG)
        is PlaceContent.Silent -> NowLine(res.getString(R.string.klang_now_silent), NowTone.SIGNAL)
    }
}

private fun factoryLine(view: PlaceView, res: Resources, locale: Locale): NowLine {
    val copy = view.copy ?: return NowLine(res.getString(R.string.klang_now_factory_none), NowTone.LAMP)
    return when (copy.source) {
        CopySource.DUMP -> NowLine(res.getString(R.string.klang_now_factory_dump), NowTone.FOG)
        CopySource.PACK -> NowLine(res.getString(R.string.klang_now_factory_pack), NowTone.FOG)
        CopySource.RECORDED -> NowLine(res.getString(R.string.klang_now_factory_recorded, klangDate(copy.atMillis, locale)), NowTone.FOG)
    }
}

/** The emoji of what [view]'s place holds: its sound's own, the factory tone's for a factory place. */
fun placeEmoji(view: PlaceView): String = when (val content = view.content) {
    is PlaceContent.Yaba -> soundEmoji(content.item)
    is PlaceContent.Silent -> content.interrupted?.let(::soundEmoji) ?: factoryEmoji(view.place)
    else -> factoryEmoji(view.place)
}

/** The item a place holds now, if YABA has it on this phone (for "Am Handy"). */
fun placeItem(view: PlaceView): ArchiveItem? = (view.content as? PlaceContent.Yaba)?.item

/**
 * Whether a sound may be played on the bike now: connected, standing, no button held, no Wache, no transfer and no
 * recording (the bike plays one thing at a time and the microphone must not hear it).
 */
@Composable
fun rememberBikePlayable(vm: AppViewModel): Boolean {
    val s by vm.bikeState.collectAsStateWithLifecycle()
    val guard by vm.guardState.collectAsStateWithLifecycle()
    val run by vm.soundRunState.collectAsStateWithLifecycle()
    val queue by vm.soundQueue.collectAsStateWithLifecycle()
    return s.isReady && LabProtocol.isParked(s) && !guard.active && !run.running &&
        queue !is SoundQueueState.Running && Op.UPLOAD !in s.busy
}

/** What a place's factory dot says, as words (TalkBack and the legend). */
@Composable
fun statusWord(status: FactoryStatus): String = stringResource(
    when (status) {
        FactoryStatus.SECURED -> R.string.klang_status_secured
        FactoryStatus.UNSECURED -> R.string.klang_status_unsecured
        FactoryStatus.GONE -> R.string.klang_status_gone
    },
)

/** ● gesichert (fog, filled), ◇ ungesichert (lamp, hollow diamond), ○ nicht mehr da (fog, hollow). Drawn, not a font glyph. */
@Composable
fun FactoryStatusDot(status: FactoryStatus, modifier: Modifier = Modifier, size: Dp = 10.dp) {
    val c = S3.colors
    Canvas(modifier.size(size).clearAndSetSemantics { }) {
        val w = this.size.width
        val stroke = 1.5.dp.toPx()
        when (status) {
            FactoryStatus.SECURED -> drawCircle(c.fog, w / 2f)
            FactoryStatus.GONE -> drawCircle(c.fog, w / 2f - stroke / 2f, style = Stroke(stroke))
            FactoryStatus.UNSECURED -> {
                val h = w / 2f
                val r = h - stroke / 2f
                val p = Path().apply {
                    moveTo(h, h - r)
                    lineTo(h + r, h)
                    lineTo(h, h + r)
                    lineTo(h - r, h)
                    close()
                }
                drawPath(p, c.lamp, style = Stroke(stroke))
            }
        }
    }
}

/**
 * "Werkstöne  ● 3 gesichert  ◇ 1 ungesichert  ○ 2 nicht mehr da": the answer to "Sind die Originale jetzt weg?" in
 * one line, with the board's own dots, so it is the legend too (caption, fog; a count of zero is left out). Wraps like
 * text. TalkBack reads it as one sentence.
 */
@Composable
fun FactoryCounts(places: List<PlaceView>, modifier: Modifier = Modifier) {
    val c = S3.colors
    val counts = FactoryStatus.entries.associateWith { s -> places.count { it.status == s } }.filterValues { it > 0 }
    if (counts.isEmpty()) return
    val label = stringResource(R.string.klang_counts_label)
    val words = counts.map { (status, n) ->
        status to pluralStringResource(
            when (status) {
                FactoryStatus.SECURED -> R.plurals.klang_count_secured
                FactoryStatus.UNSECURED -> R.plurals.klang_count_unsecured
                FactoryStatus.GONE -> R.plurals.klang_count_gone
            },
            n,
            n,
        )
    }
    val spoken = label + ": " + words.joinToString(", ") { it.second }
    androidx.compose.foundation.layout.FlowRow(
        modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = spoken },
        verticalArrangement = Arrangement.spacedBy(2.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = S3.type.caption, color = c.fog, maxLines = 1, modifier = Modifier.padding(end = S3.s))
        words.forEach { (status, text) ->
            Row(Modifier.padding(end = S3.s), verticalAlignment = Alignment.CenterVertically) {
                FactoryStatusDot(status, size = 8.dp)
                Spacer(Modifier.width(5.dp))
                Text(text, style = S3.type.caption, color = if (status == FactoryStatus.UNSECURED) c.lamp else c.fog, maxLines = 1)
            }
        }
    }
}

/** How long the ▷ stays lit after a tap: the bike plays the sound, the row shows it was sent. */
private const val PLAY_FLASH_MS = 900L

/**
 * One place: ▷ (plays it on the bike, [playEnabled]), the emoji of what it holds, [name] and its "Jetzt" [now] line.
 * A tap anywhere else calls [onOpen] (Tonwahl). At the end: [action] as an underlined word ("Ersetzen"), else the
 * factory dot. TalkBack: „Sperrton: Werkston, nicht gesichert. Werkston ungesichert.“
 */
@Composable
fun PlaceRow(
    view: PlaceView,
    name: String,
    now: NowLine,
    playEnabled: Boolean,
    onPlayOnBike: () -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    action: String? = null,
    actionDescription: String? = null,
    showDot: Boolean = action == null,
    compact: Boolean = false,
) {
    val c = S3.colors
    val haptics = rememberHaptics()
    var flash by remember { mutableIntStateOf(0) }
    LaunchedEffect(flash) {
        if (flash > 0) {
            delay(PLAY_FLASH_MS)
            flash = 0
        }
    }
    val emoji = placeEmoji(view)
    val status = statusWord(view.status)
    val rowCd = stringResource(R.string.klang_place_cd, name, now.text, status)
    val playLabel = stringResource(R.string.klang_play_on_bike_cd, name)
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = if (compact) 52.dp else 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(48.dp)
                .clickable(enabled = playEnabled, role = Role.Button) {
                    haptics.tick()
                    flash++
                    onPlayOnBike()
                }
                .semantics { contentDescription = playLabel },
            contentAlignment = Alignment.CenterStart,
        ) {
            PlayGlyph(playing = flash > 0, modifier = Modifier.width(22.dp), enabled = playEnabled)
        }
        Row(
            Modifier
                .weight(1f)
                .clickable(role = Role.Button, onClick = onOpen)
                .clearAndSetSemantics { contentDescription = rowCd }
                .padding(vertical = if (compact) 6.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SoundEmoji(emoji)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(name, style = S3.type.bodyStrong, color = c.paint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(now.text, style = S3.type.caption, color = now.tone.color(), maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            if (showDot) {
                Spacer(Modifier.width(S3.s))
                Box(Modifier.widthIn(min = 24.dp), contentAlignment = Alignment.Center) { FactoryStatusDot(view.status) }
            }
        }
        if (action != null) {
            UnderlinedAction(action, onClick = onOpen, description = actionDescription)
        }
    }
}

/** The fixed place name for [view] from resources. */
@Composable
fun placeNameOf(view: PlaceView): String = stringResource(placeNameRes(view.place))

/** [placeNowLine] in a composable, in the app's language. */
@Composable
fun rememberNowLine(view: PlaceView): NowLine {
    val res = LocalContext.current.resources
    val locale = appLocale()
    return remember(view, locale) { placeNowLine(view, res, locale) }
}
