package dev.steven.s3control.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.audio.PlaceContent
import dev.steven.s3control.audio.soundDisplayName
import dev.steven.s3control.audio.Places
import dev.steven.s3control.ble.Op
import dev.steven.s3control.ble.SOUNDS
import dev.steven.s3control.ble.SoundGroup
import dev.steven.s3control.ui.screens.endsCleanly
import dev.steven.s3control.ui.theme.S3

/*
 * "Alle Töne am Bike" (UX 1.2 section 6.11): a sub page of Klang › Töne. One list of the 26 sounds the bike plays, in its
 * four groups with sticky headers and no accordions, either as pads (a tap plays the sound on the bike) or as volume
 * ladders (read, edit as a draft, save in one go from the pinned bar).
 */

enum class AllSoundsMode { PLAY, VOLUME }

/** SoundPad's horizontal padding (12 dp each side, Controls.kt): the room its label really gets. */
private val PadTextInset = 24.dp
private val PadGap = 8.dp

/**
 * Most pads per row (up to [maxColumns]) at which every label shows whole: at most two lines, every line ending between
 * words. Falls back to one column.
 */
private fun padColumns(labels: List<String>, maxColumns: Int, rowPx: Int, gapPx: Int, insetPx: Int, measurer: TextMeasurer, style: TextStyle): Int {
    if (rowPx == Constraints.Infinity) return 2
    for (n in maxColumns downTo 2) {
        val textPx = (rowPx - gapPx * (n - 1)) / n - insetPx
        if (textPx <= 0) continue
        val whole = labels.all { label ->
            val layout = measurer.measure(label, style, constraints = Constraints(maxWidth = textPx))
            layout.lineCount <= 2 && (0 until layout.lineCount - 1).all { line -> endsCleanly(label, layout.getLineEnd(line)) }
        }
        if (whole) return n
    }
    return 1
}

/** The sub page. [onBack] goes back to Klang › Töne. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AllSoundsPage(vm: AppViewModel, wide: Boolean, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val c = S3.colors
    val state by vm.bikeState.collectAsStateWithLifecycle()
    val places by vm.places.collectAsStateWithLifecycle()
    var mode by rememberSaveable { mutableStateOf(AllSoundsMode.PLAY) }
    val feedback = rememberCommandFeedback(vm.bike)
    val uploading = state.upload != null || Op.UPLOAD in state.busy || rememberClipSending(vm)
    val editor = rememberTierEditor(vm, state)
    val yabaIds = remember(places) { places.filter { it.content is PlaceContent.Yaba }.map { it.place.soundId }.toSet() }
    // A place that holds a YABA sound plays that sound: its pad shows that sound's emoji and name, under the place's
    // own label (the Klingel tile does the same: „Eigener Ton statt Nebelhorn“).
    val heldBySound = remember(places) {
        places.filter { it.content is PlaceContent.Yaba && !Places.holdsFactory(it) }.associateBy { it.place.soundId }
    }
    val res = LocalContext.current.resources
    val measurer = rememberTextMeasurer()
    val labelStyle = S3.type.label
    val density = LocalDensity.current
    val yabaCd = stringResource(R.string.klang_pad_yaba_cd)

    SubPage(
        title = stringResource(R.string.klang_all_title),
        backLabel = stringResource(R.string.sound_title),
        onBack = onBack,
        wide = wide,
        modifier = modifier,
        bottomBar = if (mode == AllSoundsMode.VOLUME && editor.read != null && editor.changes > 0) {
            { TierApplyBar(editor, state, uploading) }
        } else {
            null
        },
    ) {
        item(key = "mode") {
            Column(Modifier.fillMaxWidth().padding(bottom = S3.m)) {
                ChoiceBar(
                    options = listOf(
                        AllSoundsMode.PLAY to stringResource(R.string.klang_all_mode_play),
                        AllSoundsMode.VOLUME to stringResource(R.string.klang_all_mode_volume),
                    ),
                    selected = mode,
                    onSelect = { mode = it },
                )
                Spacer(Modifier.height(S3.s))
                if (mode == AllSoundsMode.PLAY) {
                    Hint(stringResource(if (uploading) R.string.sound_board_quiet else R.string.sound_board_hint))
                } else {
                    TierIntro(editor, state)
                }
            }
        }
        SoundGroup.entries.forEach { group ->
            val sounds = SOUNDS.filter { it.group == group }
            if (sounds.isEmpty()) return@forEach
            stickyHeader(key = "g_${group.name}") {
                Column(Modifier.fillMaxWidth().background(c.asphalt)) {
                    Spacer(Modifier.height(S3.s))
                    Text(group.label, style = S3.type.bodyStrong, color = c.paint, modifier = Modifier.padding(vertical = S3.xs).semantics { heading() })
                    Hairline()
                }
            }
            if (mode == AllSoundsMode.PLAY) {
                item(key = "pads_${group.name}") {
                    Column(Modifier.fillMaxWidth().padding(top = S3.s, bottom = S3.m)) {
                        if (group == SoundGroup.ALARM) {
                            Hint(stringResource(R.string.sound_board_alarm_warning), color = c.lamp)
                            Spacer(Modifier.height(S3.s))
                        }
                        if (group == SoundGroup.SIGNAL) {
                            Hint(stringResource(R.string.archive_findmy_standstill), color = if (state.moving) c.lamp else c.fog)
                            Spacer(Modifier.height(S3.s))
                        }
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            val rowPx = constraints.maxWidth
                            val gapPx = with(density) { PadGap.roundToPx() }
                            val insetPx = with(density) { PadTextInset.roundToPx() }
                            // Up to four across; fewer where a label would not stand whole (padColumns measures).
                            val maxColumns = 4
                            val labels = sounds.map { padLabel(it.label) }
                            val columns = remember(labels, rowPx, gapPx, insetPx, measurer, labelStyle, maxColumns) {
                                padColumns(labels, maxColumns, rowPx, gapPx, insetPx, measurer, labelStyle)
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(PadGap)) {
                                sounds.chunked(columns).forEach { row ->
                                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(PadGap)) {
                                        row.forEach { sound ->
                                            val enabled = state.isReady && !uploading && !(sound.id == 0x05 && state.moving)
                                            val yaba = sound.id in yabaIds
                                            val held = heldBySound[sound.id]
                                            Box(
                                                Modifier
                                                    .weight(1f)
                                                    .fillMaxHeight()
                                                    .then(if (yaba) Modifier.semantics { stateDescription = yabaCd } else Modifier),
                                            ) {
                                                SoundPad(
                                                    label = sound.label,
                                                    emoji = held?.let(::placeEmoji) ?: sound.emoji,
                                                    caption = (held?.content as? PlaceContent.Yaba)?.let { soundDisplayName(it.item, res) },
                                                    onClick = { feedback.run(group, Op.SOUND) { vm.bike.play(sound) } },
                                                    enabled = enabled,
                                                    modifier = Modifier.fillMaxWidth().fillMaxHeight(),
                                                )
                                                if (yaba) {
                                                    Canvas(Modifier.align(Alignment.TopEnd).padding(8.dp).size(6.dp)) { drawCircle(c.led) }
                                                }
                                            }
                                        }
                                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                                    }
                                }
                            }
                        }
                        feedback.errorFor(group, state.lastCommandError)?.let {
                            Spacer(Modifier.height(S3.s))
                            Hint(it, color = c.signal)
                        }
                    }
                }
            } else {
                if (group == SoundGroup.SIGNAL) {
                    item(key = "fmn_note") { Hint(stringResource(R.string.archive_fmn_tiers_note), Modifier.padding(vertical = S3.s)) }
                }
                sounds.forEach { sound ->
                    item(key = "t_${sound.id}") {
                        Column(Modifier.fillMaxWidth()) {
                            TierSoundRow(editor, sound, state.bell?.code)
                            Hairline()
                        }
                    }
                }
            }
        }
        if (mode == AllSoundsMode.VOLUME) {
            item(key = "tier_footer") { TierFooter(editor, state) }
        }
    }
}
