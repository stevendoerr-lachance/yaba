package dev.steven.s3control.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.LabOp
import dev.steven.s3control.ble.SOUNDS
import dev.steven.s3control.ble.Sound
import dev.steven.s3control.ble.SoundTiers
import dev.steven.s3control.ui.theme.S3
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/*
 * Volume per sound on the Klang screen (the firmware note 2.1), shown under "Alle Töne am Bike" › Lautstärke: the three
 * firmware tiers (20/30/38) or silent, read from 5572, edited as a draft and written in one go (the write rewrites two
 * flash sectors).
 *
 * Technical guards only: tiers are read before they can be edited (read-modify-write) and written on Save, never per
 * tap; nothing is muted for the owner or blocked. Replacing sounds moved to Tonwahl and the send queue in 1.2.
 */

/** True while a sound goes to the bike (the send queue, or a clip write in the lab): the bell upload and the sound board stay quiet meanwhile. */
@Composable
fun rememberClipSending(vm: AppViewModel): Boolean {
    val lab by vm.labState.collectAsStateWithLifecycle()
    val queue by vm.soundQueue.collectAsStateWithLifecycle()
    return LabOp.CLIP in lab.busy || queue is dev.steven.s3control.audio.SoundQueueState.Running
}

// --- Volume per sound (5572) ----------------------------------------------------------------------

/** The four steps of a ladder, quietest first. */
private val TierSteps = listOf(
    SoundTiers.Tier.SILENT, SoundTiers.Tier.LOW, SoundTiers.Tier.MEDIUM, SoundTiers.Tier.HIGH,
)
private const val TOP_LEVEL = 38f
private val LadderStep = 48.dp
private val LadderGap = 4.dp
private val LadderWidth = LadderStep * 4 + LadderGap * 3
private val LadderBarMax = 28.dp
/** Narrowest room a sound name gets beside its ladder before the ladder goes underneath. */
private val NameMinWidth = 140.dp

private const val ID_NEGATIVE = 0x02
private const val ID_FIND_MY = 0x05
private const val ID_ALARM_ONE = 0x0E
private const val ID_ALARM_TWO = 0x0F
private const val ID_FIND_LOUD = 0x1A

private val TiersSaver = Saver<SoundTiers?, LongArray>(
    save = { tiers -> tiers?.let { longArrayOf(it.low, it.medium, it.high) } },
    restore = { SoundTiers(it[0], it[1], it[2]) },
)

internal sealed interface TierOutcome {
    data object Saved : TierOutcome
    data object NotTaken : TierOutcome
    data class Failed(val message: String) : TierOutcome
}

/** Parts of a sound name a line may not break inside: words, compounds split after their hyphens. */
private fun namePieces(label: String): List<String> =
    label.split(Regex("\\s+")).flatMap { word ->
        val parts = word.split('-')
        parts.mapIndexed { i, p -> if (i < parts.lastIndex) "$p-" else p }
    }.filter { it.isNotEmpty() }

/** The name with a break opportunity after each hyphen, so "Entsperr-Countdown" wraps at the hyphen. */
private fun breakableName(label: String): String = label.replace("-", "-​")

/** Ids whose tier differs between [a] and [b], over all 32 bits (unnamed ids included). */
private fun changedIds(a: SoundTiers, b: SoundTiers): Int = (0 until 32).count { a.tierOf(it) != b.tierOf(it) }

/**
 * The volume draft the ladders edit and the bike value it was taken from, with read and save. A new read replaces the
 * draft only while the owner has not changed anything; unsaved edits survive a re-read and a fold.
 */
@Stable
class TierEditor internal constructor(
    private val vm: AppViewModel,
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val noTiers: String,
    private val draftState: androidx.compose.runtime.MutableState<SoundTiers?>,
    private val haptics: Haptics,
) {
    var read by mutableStateOf<SoundTiers?>(null)
        internal set
    var reading by mutableStateOf(false)
        internal set
    var saving by mutableStateOf(false)
        internal set
    internal var outcome by mutableStateOf<TierOutcome?>(null)
    var readNote by mutableStateOf<String?>(null)
        private set

    /** What the ladders show: the draft, else the bike's value, else the factory table (locked). */
    val shown: SoundTiers get() = if (read != null) draftState.value ?: read!! else SoundTiers.DEFAULT_1_9_1
    val editable: Boolean get() = read != null && !saving
    val changes: Int get() = read?.let { changedIds(shown, it) } ?: 0

    fun select(id: Int, tier: SoundTiers.Tier) {
        draftState.value = shown.withTier(id, tier)
        outcome = null
    }

    fun discard() {
        draftState.value = read
        outcome = null
    }

    fun factory() {
        draftState.value = SoundTiers.DEFAULT_1_9_1
        outcome = null
    }

    fun readNow() {
        readNote = null
        scope.launch {
            vm.lab.clearError()
            vm.lab.readConfig()
            val started = withTimeoutOrNull(3_000) { vm.labState.first { LabOp.READ in it.busy || it.error != null } }
            val end = if (started != null) vm.labState.first { LabOp.READ !in it.busy } else vm.labState.value
            readNote = end.error ?: noTiers.takeIf { end.soundTiers == null }
        }
    }

    fun save() {
        val target = draftState.value ?: return
        outcome = null
        haptics.confirm()
        scope.launch {
            vm.lab.clearError()
            vm.lab.setSoundTiers(target)
            val started = withTimeoutOrNull(3_000) { vm.labState.first { LabOp.SOUND in it.busy || it.error != null } }
            val end = if (started != null) vm.labState.first { LabOp.SOUND !in it.busy } else vm.labState.value
            val error = end.error
            outcome = when {
                error != null -> TierOutcome.Failed(error)
                end.soundTiers == target -> TierOutcome.Saved
                else -> TierOutcome.NotTaken
            }
        }
    }
}

/** The screen's [TierEditor]: reads once per connection, follows the lab's reads. */
@Composable
fun rememberTierEditor(vm: AppViewModel, state: BikeState): TierEditor {
    val lab by vm.labState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()
    val draft = rememberSaveable(stateSaver = TiersSaver) { mutableStateOf<SoundTiers?>(null) }
    var base by rememberSaveable(stateSaver = TiersSaver) { mutableStateOf<SoundTiers?>(null) }
    val noTiers = stringResource(R.string.soundlab_tiers_none)
    val editor = remember(vm) { TierEditor(vm, scope, noTiers, draft, haptics) }
    val read = lab.soundTiers
    editor.read = read
    editor.reading = LabOp.READ in lab.busy
    editor.saving = LabOp.SOUND in lab.busy
    LaunchedEffect(read) {
        if (read == null) return@LaunchedEffect
        if (draft.value == null || draft.value == base) draft.value = read
        base = read
    }
    LaunchedEffect(state.isReady) {
        val now = vm.labState.value
        if (state.isReady && now.soundTiers == null && LabOp.READ !in now.busy && vm.bike.featureSession != null) {
            vm.lab.readConfig()
        }
    }
    return editor
}

/** The volume intro: what the tiers are, and the read button while nothing has been read. */
@Composable
fun TierIntro(editor: TierEditor, state: BikeState, modifier: Modifier = Modifier) {
    val c = S3.colors
    Column(modifier.fillMaxWidth()) {
        Hint(stringResource(R.string.soundlab_tiers_hint))
        if (editor.read == null) {
            Spacer(Modifier.height(S3.m))
            Text(stringResource(R.string.soundlab_tiers_unread), style = S3.type.body, color = c.paint)
            Spacer(Modifier.height(S3.m))
            QuietButton(
                stringResource(if (editor.reading) R.string.soundlab_tiers_reading else R.string.soundlab_tiers_read),
                onClick = editor::readNow,
                enabled = state.isReady && !editor.reading,
            )
            if (!state.isReady) {
                Spacer(Modifier.height(S3.s))
                Hint(stringResource(R.string.soundlab_tiers_offline))
            }
            editor.readNote?.takeIf { !editor.reading }?.let {
                Spacer(Modifier.height(S3.s))
                Hint(it, color = c.signal)
            }
        }
        Spacer(Modifier.height(S3.s))
    }
}

/** One sound's volume ladder; the name goes over the ladder when any name would not fit beside it whole. */
@Composable
fun TierSoundRow(editor: TierEditor, sound: Sound, activeBell: Int?, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val nameStyle = S3.type.bodyStrong
    val density = LocalDensity.current
    val labels = SOUNDS.map { it.label }
    BoxWithConstraints(modifier.fillMaxWidth().padding(vertical = S3.s)) {
        val room = maxWidth - LadderWidth - S3.m
        val stacked = remember(labels, room, nameStyle, density, measurer) {
            val roomPx = with(density) { room.roundToPx() }
            room < NameMinWidth || labels.flatMap(::namePieces).distinct().any { piece ->
                measurer.measure(piece, nameStyle, softWrap = false, maxLines = 1).size.width > roomPx
            }
        }
        val shown = editor.shown
        val tier = shown.tierOf(sound.id)
        TierRow(
            sound = sound,
            tier = tier,
            was = editor.read?.tierOf(sound.id),
            note = if (tier == SoundTiers.Tier.SILENT) muteNote(sound.id, activeBell) else null,
            stacked = stacked,
            enabled = editor.editable,
            onSelect = { editor.select(sound.id, it) },
        )
    }
}

/** The apply bar while the draft differs from the bike: save, discard, and why saving waits. */
@Composable
fun TierApplyBar(editor: TierEditor, state: BikeState, transferring: Boolean) {
    val c = S3.colors
    val changes = editor.changes
    BigButton(
        if (editor.saving) stringResource(R.string.soundlab_tiers_saving) else pluralStringResource(R.plurals.soundlab_tiers_save, changes, changes),
        onClick = editor::save,
        enabled = state.isReady && !editor.saving && !transferring && !state.moving,
    )
    QuietButton(
        stringResource(R.string.soundlab_tiers_discard),
        onClick = editor::discard,
        enabled = !editor.saving,
        modifier = Modifier.fillMaxWidth(),
    )
    if (state.isReady && state.moving) Hint(stringResource(R.string.soundlab_tiers_standstill))
    if (transferring) Hint(stringResource(R.string.soundlab_tiers_wait), color = c.lamp)
    if (!state.isReady) Hint(stringResource(R.string.soundlab_tiers_offline))
}

/** Under the list: back to the factory table, the flash note, and how the last save went. */
@Composable
fun TierFooter(editor: TierEditor, state: BikeState, modifier: Modifier = Modifier) {
    val c = S3.colors
    if (editor.read == null) return
    Column(modifier.fillMaxWidth().padding(top = S3.l)) {
        if (editor.shown != SoundTiers.DEFAULT_1_9_1) {
            QuietButton(
                stringResource(R.string.soundlab_tiers_factory),
                onClick = editor::factory,
                enabled = !editor.saving,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(S3.s))
        }
        Hint(stringResource(R.string.soundlab_tiers_flash))
        when (val o = editor.outcome) {
            TierOutcome.Saved -> Hint(stringResource(R.string.soundlab_tiers_saved), color = c.led)
            TierOutcome.NotTaken -> Hint(stringResource(R.string.soundlab_tiers_not_taken), color = c.lamp)
            is TierOutcome.Failed -> Hint(o.message, color = c.signal)
            null -> {}
        }
    }
}

/** What going silent costs, for the few sounds where that is not obvious. Information, not a gate. */
@Composable
private fun muteNote(id: Int, activeBell: Int?): String? = when (id) {
    activeBell -> stringResource(R.string.soundlab_note_bell)
    ID_ALARM_ONE, ID_ALARM_TWO -> stringResource(R.string.soundlab_note_alarm)
    ID_FIND_LOUD, ID_FIND_MY -> stringResource(R.string.soundlab_note_find)
    ID_NEGATIVE -> stringResource(R.string.soundlab_note_error)
    else -> null
}

@Composable
private fun tierName(tier: SoundTiers.Tier): String = stringResource(
    when (tier) {
        SoundTiers.Tier.SILENT -> R.string.soundlab_tier_silent
        SoundTiers.Tier.LOW -> R.string.soundlab_tier_low
        SoundTiers.Tier.MEDIUM -> R.string.soundlab_tier_medium
        SoundTiers.Tier.HIGH -> R.string.soundlab_tier_high
    },
)

/** "Mittel, Pegel 30", or just "Stumm". */
@Composable
private fun tierLine(tier: SoundTiers.Tier): String {
    val name = tierName(tier)
    return if (tier == SoundTiers.Tier.SILENT) name else stringResource(R.string.soundlab_tier_level, name, tier.resolvedLevel)
}

@Composable
private fun TierRow(
    sound: Sound,
    tier: SoundTiers.Tier,
    was: SoundTiers.Tier?,
    note: String?,
    stacked: Boolean,
    enabled: Boolean,
    onSelect: (SoundTiers.Tier) -> Unit,
) {
    val c = S3.colors
    val moved = was != null && was != tier
    val caption = if (moved) {
        stringResource(R.string.soundlab_tier_changed, tierName(tier), tierName(was!!))
    } else {
        tierLine(tier)
    }
    val name: @Composable (Modifier) -> Unit = { m ->
        Column(m) {
            Text(
                breakableName(sound.label),
                style = S3.type.bodyStrong,
                color = c.paint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(caption, style = S3.type.caption, color = if (moved) c.led else c.fog)
        }
    }
    Column(Modifier.fillMaxWidth()) {
        if (stacked) {
            name(Modifier.fillMaxWidth())
            Spacer(Modifier.height(S3.xs))
            TierLadder(sound.label, tier, enabled, onSelect, Modifier.fillMaxWidth())
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                name(Modifier.weight(1f).padding(end = S3.m))
                TierLadder(sound.label, tier, enabled, onSelect, Modifier.width(LadderWidth))
            }
        }
        if (note != null) {
            Spacer(Modifier.height(S3.xs))
            Hint(note, color = c.lamp)
        }
    }
}

/**
 * The four volume steps as a rising ladder, each bar as tall as its firmware level (0, 20, 30, 38),
 * lit up to the chosen one like [PowerLadder]. Locked (but still showing the tier) when [enabled] is false.
 */
@Composable
private fun TierLadder(
    soundName: String,
    tier: SoundTiers.Tier,
    enabled: Boolean,
    onSelect: (SoundTiers.Tier) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = S3.colors
    val haptics = rememberHaptics()
    val offLabel = stringResource(R.string.soundlab_tier_off)
    Row(
        modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(LadderGap),
        verticalAlignment = Alignment.Bottom,
    ) {
        TierSteps.forEach { step ->
            val selected = step == tier
            val lit = step != SoundTiers.Tier.SILENT && step.resolvedLevel <= tier.resolvedLevel
            val flatOn = selected && step == SoundTiers.Tier.SILENT
            val fill by animateColorAsState(
                when {
                    !enabled && (lit || flatOn) -> c.fog.copy(alpha = 0.55f)
                    !enabled -> c.rib.copy(alpha = 0.5f)
                    lit -> c.led
                    flatOn -> c.lamp
                    else -> c.rib
                },
                label = "tierStep",
            )
            val stepText = tierLine(step)
            val description = stringResource(R.string.soundlab_tier_step_cd, soundName, stepText)
            Column(
                Modifier
                    .weight(1f)
                    .heightIn(min = 56.dp)
                    .selectable(selected = selected, enabled = enabled, role = Role.RadioButton) {
                        haptics.tick()
                        onSelect(step)
                    }
                    // The step reads as one item ("Sperren: Mittel, Pegel 30"), not as its digits.
                    .clearAndSetSemantics { contentDescription = description },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom,
            ) {
                Text(
                    if (step == SoundTiers.Tier.SILENT) offLabel else step.resolvedLevel.toString(),
                    style = if (selected) S3.type.data else S3.type.label,
                    color = when {
                        selected && enabled && flatOn -> c.lamp
                        selected && enabled -> c.paint
                        else -> c.fog
                    },
                    maxLines = 1,
                )
                val barHeight = if (step == SoundTiers.Tier.SILENT) 4.dp else LadderBarMax * (step.resolvedLevel / TOP_LEVEL)
                Box(
                    Modifier
                        .padding(top = 4.dp)
                        .fillMaxWidth()
                        .height(barHeight)
                        .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp, bottomStart = 2.dp, bottomEnd = 2.dp))
                        .background(fill),
                )
            }
        }
    }
}

