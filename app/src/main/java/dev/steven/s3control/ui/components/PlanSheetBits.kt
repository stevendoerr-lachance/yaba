package dev.steven.s3control.ui.components

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.audio.CopySource
import dev.steven.s3control.audio.FactoryStatus
import dev.steven.s3control.audio.PlaceContent
import dev.steven.s3control.audio.PlaceView
import dev.steven.s3control.audio.Places
import dev.steven.s3control.audio.SlotChange
import dev.steven.s3control.audio.SlotCheck
import dev.steven.s3control.audio.SoundArchive
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.SoundPlan
import dev.steven.s3control.audio.SoundPlans
import dev.steven.s3control.audio.SoundQueueState
import dev.steven.s3control.audio.SoundSetFamily
import dev.steven.s3control.audio.SoundSource
import dev.steven.s3control.audio.StepState
import dev.steven.s3control.audio.VmSound
import dev.steven.s3control.audio.factoryEmoji
import dev.steven.s3control.audio.plan
import dev.steven.s3control.audio.soundDisplayName
import dev.steven.s3control.audio.soundEmoji
import dev.steven.s3control.audio.steps
import dev.steven.s3control.ble.SoundRunPolicy
import dev.steven.s3control.ui.theme.S3
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/*
 * The plan sheet (UX 1.2 section 6.9): several places at once. "Alles auf S6 umstellen", a Klangbild, "Werkstöne
 * zurückholen" and "Werkstöne sichern". One compact row per place: what it holds now and what it gets, each with its ▷,
 * so all six fit on the cover above the pinned decision. The bar pins only the decision: "Erst aufnehmen, dann senden"
 * first, the lamp line naming how many factory tones would go without a copy and "Ohne Kopie senden" beside it. The full
 * warning sentence stands under the rows.
 */

/** The family a plan id stands for ("crystal", "analog", "gracht"), or null. */
internal fun familyOf(planId: String): SoundSetFamily? = SoundSetFamily.entries.firstOrNull { it.id == planId }

/**
 * The places as they stood when a plan sheet sent its plan, by plan id. Kept beside the composition: the owner may wait
 * on any tab while the plan runs, and the sheet that comes back must still say what was there and what comes. Written
 * when a plan is sent, taken away when its queue is dismissed; lost with the process, like the queue itself.
 */
private object PlanBefore {
    val byPlan = mutableStateMapOf<String, List<PlaceView>>()
}

/** One row of a plan: the place, its new sound (null: nothing to send), and why it cannot go. */
private class PlanRow(
    val view: PlaceView,
    val change: SlotChange?,
    /** Disabled with this line instead of "Neu" (identical, no source, already factory, overwritten). */
    val note: String?,
    val newEmoji: String?,
    val newName: String?,
    val newWave: IntArray?,
    val newSeconds: Float?,
    val newBytes: Int?,
)

/**
 * The plan sheet for [planId] (s6, crystal, analog, gracht, factory, secure). [wide]: inner right pane.
 */
@Composable
fun PlanSheet(
    vm: AppViewModel,
    planId: String,
    onDismiss: () -> Unit,
    wide: Boolean = false,
    preview: BellPreview = rememberBellPreview(),
) {
    if (planId == SoundPlan.SECURE) {
        SecureSheet(vm, onDismiss, wide)
        return
    }
    val context = LocalContext.current
    val res = context.resources
    val livePlaces by vm.places.collectAsStateWithLifecycle()
    val pack by vm.s6Catalog.collectAsStateWithLifecycle()
    val queue by vm.soundQueue.collectAsStateWithLifecycle()
    val rates by vm.soundQueueRates.collectAsStateWithLifecycle()
    val bike by vm.bikeState.collectAsStateWithLifecycle()
    val block = rememberSendBlock(vm)
    val playable = rememberBikePlayable(vm)
    val family = familyOf(planId)
    val famName = family?.let { familyName(it) }
    var unchecked by rememberSaveable(planId) { mutableStateOf("") }
    var startedHere by rememberSaveable(planId) { mutableStateOf(false) }
    // The places as they stood when this sheet sent: while its plan runs, each finished step changes what the place
    // holds, and the rows must keep saying what was there and what comes, not "already on the bike". Outside the
    // composition (PlanBefore), so it is still there after another tab was shown meanwhile.
    val frozen = PlanBefore.byPlan[planId]
    val uncheckedSet = unchecked.split(',').filter { it.isNotBlank() }.toSet()
    if (livePlaces.isEmpty()) return
    val ourQueue = queue.plan?.id == planId && (queue is SoundQueueState.Running || startedHere || queue is SoundQueueState.Failed)
    val places = frozen?.takeIf { ourQueue } ?: livePlaces
    val queuePlaces = if (ourQueue) queue.steps.map { it.place }.toSet() else emptySet()

    // The full plan as it would go, before unchecking.
    val base: Pair<SoundPlan, List<SoundPlace>>? = remember(planId, places, pack, famName) {
        when {
            planId == SoundPlan.S6 -> SoundPlans.s6(pack)?.let { it to emptyList() }
            planId == SoundPlan.FACTORY -> SoundPlans.factory(places)
            family != null -> SoundPlans.synth(family, famName ?: family.id) to emptyList()
            else -> null
        }
    }
    if (base == null) return
    val (fullPlan, unavailable) = base

    // Synthesised tones: their size and CRC (for "Schon am Bike") without storing anything.
    val synthFacts by produceState(emptyMap<SoundPlace, Pair<Long, IntArray>>(), planId, famName) {
        value = if (family == null) emptyMap() else withContext(Dispatchers.Default) {
            fullPlan.changes.mapNotNull { ch ->
                synthClip(family, ch.place, famName ?: family.id)?.let { clip ->
                    ch.place to (VmSound.crcId(clip.bytes).toLong(16) to VmSound.waveformColumns(clip.bytes, BELL_WAVE_COLUMNS))
                }
            }.toMap()
        }
    }

    val sameText = stringResource(R.string.klang_plan_same)
    val noneText = stringResource(R.string.klang_plan_src_none)
    val factoryText = stringResource(R.string.klang_plan_already_factory)
    val rows: List<PlanRow> = remember(fullPlan, unavailable, places, synthFacts, pack, queuePlaces) {
        places.map { view ->
            val ch = fullPlan.changes.firstOrNull { it.place == view.place }
            if (ch == null) {
                val note = when {
                    planId == SoundPlan.FACTORY && view.place in unavailable -> noneText
                    planId == SoundPlan.FACTORY -> factoryText
                    else -> null
                }
                return@map PlanRow(view, null, note, null, null, null, null, null)
            }
            val (crc, wave, seconds, bytes) = when (val src = ch.source) {
                is SoundSource.S6 -> Quad(src.sound.crc, src.sound.wave24, src.sound.seconds, src.sound.bytes)
                is SoundSource.Synth -> synthFacts[ch.place].let { Quad(it?.first, it?.second, null, null) }
                is SoundSource.Factory -> {
                    val item = src.copy.item
                    val p = src.copy.pack
                    Quad((item?.id ?: p?.id)?.toLongOrNull(16), item?.wave24 ?: p?.wave24, item?.seconds ?: p?.seconds, item?.bytes ?: p?.bytes)
                }
                else -> Quad(null, null, null, null)
            }
            // A place this sheet's queue works on is never "already there": it is that because the queue sent it.
            val same = planId != SoundPlan.FACTORY && view.place !in queuePlaces &&
                SoundPlans.check(ch, view, crc, Places.packOriginal(view.place, pack)?.crc) == SlotCheck.SAME
            val newName = when (val src = ch.source) {
                is SoundSource.S6 -> soundDisplayName(src.sound.name, src.sound.sourceTag, res)
                else -> soundDisplayName(ch.name, null, res)
            }
            val newEmoji = when (val src = ch.source) {
                is SoundSource.S6 -> src.sound.emoji
                is SoundSource.Factory -> src.copy.item?.let(::soundEmoji) ?: factoryEmoji(view.place)
                else -> factoryEmoji(view.place)
            }
            PlanRow(view, if (same) null else ch, if (same) sameText else null, newEmoji, newName, wave, seconds, bytes)
        }.filter { it.change != null || it.note != null }
    }

    val checked = rows.filter { it.change != null && it.view.place.name !in uncheckedSet }
    val plan = fullPlan.copy(changes = checked.mapNotNull { it.change })
    val unbacked = if (planId == SoundPlan.FACTORY) emptyList() else checked.filter {
        it.view.content is PlaceContent.Factory && it.view.copy == null
    }.map { it.view.place }

    var pendingMic by remember { mutableStateOf<(() -> Unit)?>(null) }
    // The microphone was refused: "Erst aufnehmen" says why it does nothing, until it is allowed.
    var micDenied by remember { mutableStateOf(false) }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val go = pendingMic
        pendingMic = null
        micDenied = !granted
        if (granted) go?.invoke()
    }
    fun send(recordFirst: Boolean) {
        preview.stop()
        KlangPreview.set.value = null
        PlanBefore.byPlan[planId] = livePlaces.map { it.copy(step = null) }
        startedHere = true
        vm.sendPlan(plan, if (recordFirst) unbacked.toSet() else emptySet())
    }

    val title = when {
        planId == SoundPlan.S6 -> stringResource(R.string.klang_s6_all)
        planId == SoundPlan.FACTORY -> stringResource(R.string.klang_plan_factory_title)
        else -> stringResource(R.string.klang_plan_set_title, famName.orEmpty())
    }
    val lead = when {
        planId == SoundPlan.S6 -> pluralStringResource(R.plurals.klang_plan_s6_lead, fullPlan.changes.size, fullPlan.changes.size)
        planId == SoundPlan.FACTORY -> stringResource(R.string.klang_plan_factory_lead)
        else -> stringResource(R.string.klang_plan_set_lead, famName.orEmpty())
    }
    val close = {
        preview.stop()
        KlangPreview.set.value = null
        vm.stopPlacesOnBike()
        if (startedHere && queue is SoundQueueState.Done) {
            vm.dismissQueue()
            PlanBefore.byPlan.remove(planId)
        }
        onDismiss()
    }
    val canListenAll = planId != SoundPlan.FACTORY && !ourQueue && checked.isNotEmpty()

    YabaSheet(
        title = title,
        onDismiss = close,
        lead = lead,
        listState = rememberLazyListState(),
        // "Jetzt" over what the places hold, "Neu" over what they get, and "Alle anhören" (the new sounds in order)
        // where the eye reads "Neu": one fixed line instead of a label on every row.
        header = {
            PlanColumnsHeader(
                newLabel = stringResource(R.string.klang_plan_new),
                listenAll = if (canListenAll) {
                    {
                        // A second tap while the sounds still play stops them.
                        if (preview.sequenceRunning) {
                            preview.stop()
                        } else {
                            val entries = checked.mapNotNull { r -> r.change?.let { r.view.place to planCandidate(it, r) } }
                            preview.playSequence { playSetSequence(context, preview, title, entries) }
                        }
                    }
                } else null,
            )
        },
        bottomBar = {
            PlanBar(
                vm = vm,
                plan = plan,
                queue = queue.takeIf { ourQueue },
                unbacked = unbacked,
                allSame = rows.isNotEmpty() && rows.all { it.change == null && it.note == sameText },
                block = block,
                playable = playable,
                wide = wide,
                micDenied = micDenied,
                onSend = { recordFirst ->
                    if (recordFirst && micGranted(context)) micDenied = false
                    if (recordFirst && !micGranted(context)) {
                        pendingMic = { send(true) }
                        runCatching { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                    } else {
                        send(recordFirst)
                    }
                },
                onClose = close,
                onLater = {
                    vm.dismissQueue()
                    PlanBefore.byPlan.remove(planId)
                    close()
                },
            )
        },
    ) {
        rows.forEach { row ->
            item(key = "row_${row.view.place.name}") {
                PlanRowView(
                    vm = vm,
                    row = row,
                    planId = planId,
                    checked = row.change != null && row.view.place.name !in uncheckedSet,
                    onChecked = { on ->
                        val set = uncheckedSet.toMutableSet()
                        if (on) set -= row.view.place.name else set += row.view.place.name
                        unchecked = set.joinToString(",")
                    },
                    step = if (ourQueue) queue.steps.firstOrNull { it.place == row.view.place }?.state else null,
                    preview = preview,
                    playable = playable,
                    enabled = !ourQueue,
                )
            }
        }
        if (!ourQueue) {
            item(key = "plan_footer") {
                PlanFooter(
                    unbacked = unbacked,
                    rateBytesPerSec = bike.bike?.normalizedMac?.let(SoundArchive::macKey)?.let { rates[it] },
                    totalBytes = checked.sumOf { it.newBytes ?: 60_000 },
                )
            }
        }
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

/** A plan row's new sound as a candidate, so the phone preview and the Klangrohr treat it like any other. */
private fun planCandidate(ch: SlotChange, row: PlanRow): Candidate = Candidate(
    key = "plan:${ch.place.name}:${ch.name}",
    group = CandGroup.SUGGEST,
    emoji = row.newEmoji ?: "",
    name = row.newName ?: ch.name,
    tag = "",
    seconds = row.newSeconds,
    wave = row.newWave,
    unfit = null,
    source = ch.source,
    storedName = ch.name,
    crc = null,
    s6 = (ch.source as? SoundSource.S6)?.sound,
    item = (ch.source as? SoundSource.Factory)?.copy?.item,
    family = (ch.source as? SoundSource.Synth)?.family,
)

/**
 * Plays [entries] on the phone one after the other, 350 ms apart, with the Klangrohr in SetPreview: six segments in
 * place order, the playing one lit, the places the set leaves alone empty. Run it through [BellPreview.playSequence]:
 * the preview then owns it, [BellPreview.stop] cancels it, and the last sound is stopped when it ends by itself.
 */
internal suspend fun playSetSequence(
    context: android.content.Context,
    preview: BellPreview,
    setName: String,
    entries: List<Pair<SoundPlace, Candidate>>,
) {
    val waves = SoundPlace.entries.map { p -> entries.firstOrNull { it.first == p }?.second?.wave ?: if (entries.any { it.first == p }) IntArray(5) { 0b0011100 } else null }
    var mine: KlangRohrState.SetPreview? = null
    try {
        for ((place, cand) in entries) {
            mine = KlangRohrState.SetPreview(setName, waves, place.ordinal)
            KlangPreview.set.value = mine
            try {
                playCandidate(context, preview, cand)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // One sound that cannot play does not end the sequence.
            }
            val ms = ((cand.seconds ?: 1f) * 1000).toLong().coerceIn(200L, 6_000L)
            delay(ms + 350L)
        }
    } finally {
        // Only what this sequence put on the Klangrohr: a newer sequence may already show its own.
        if (mine != null && KlangPreview.set.value === mine) KlangPreview.set.value = null
    }
}

/** The row's two halves start where these do: the dot check and the emoji stand on the row's first line only. */
private val HalfGap = 12.dp

/** "Jetzt" and "Neu" over the rows' two halves; [listenAll] as „Alle anhören“ at the end of the "Neu" half. */
@Composable
private fun PlanColumnsHeader(newLabel: String, listenAll: (() -> Unit)?) {
    val c = S3.colors
    Spacer(Modifier.height(S3.xs))
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.klang_plan_now),
            style = S3.type.label,
            color = c.fog,
            maxLines = 1,
            modifier = Modifier.weight(1f).padding(start = PlayLead),
        )
        Spacer(Modifier.width(HalfGap))
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(
                newLabel,
                style = S3.type.label,
                color = c.fog,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = PlayLead),
            )
            if (listenAll != null) {
                // "▷ Alle": the column's ▷ for all new sounds at once, short enough for every language at 130 %.
                val spoken = stringResource(R.string.klang_plan_listen_all)
                Row(
                    Modifier
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button, onClick = listenAll)
                        .clearAndSetSemantics { contentDescription = spoken }
                        .padding(start = S3.s),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PlayGlyph(false, Modifier.width(14.dp), enabled = true)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        stringResource(R.string.klang_plan_listen_all_short),
                        style = S3.type.label,
                        color = c.paint,
                        textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** The room a half's ▷ takes before its text (the header's labels start after it, over the text). */
private val PlayLead = 22.dp

/**
 * One place of a plan in two lines (UX 1.2, 6.9 after the review): the dot check, the place's emoji and name (and the
 * queue's step at the end); under it the two halves, what the place holds now and what it gets, each with its ▷. "Jetzt"
 * plays on the phone when YABA has the sound, else on the bike; "Neu" plays on the phone. A factory tone without a copy
 * says so in lamp in its "Jetzt" half; the bar counts them.
 */
@Composable
private fun PlanRowView(
    vm: AppViewModel,
    row: PlanRow,
    planId: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
    step: StepState?,
    preview: BellPreview,
    playable: Boolean,
    enabled: Boolean,
) {
    val c = S3.colors
    val context = LocalContext.current
    val res = context.resources
    val locale = appLocale()
    val view = row.view
    val name = placeNameOf(view)
    val disabled = row.change == null
    val now = rememberNowLine(view)
    // The "Jetzt" half in a few words: the full caption is TalkBack's and the Töne page's.
    val nowShort: Pair<String, androidx.compose.ui.graphics.Color> = when (val content = view.content) {
        is PlaceContent.Yaba -> if (Places.holdsFactory(view)) stringResource(R.string.klang_plan_now_factory_secured) to c.fog
        else stringResource(R.string.klang_plan_keeps, soundDisplayName(content.item, res)) to c.fog
        PlaceContent.Factory -> if (view.copy == null) stringResource(R.string.klang_plan_now_factory_none) to c.lamp
        else stringResource(R.string.klang_plan_now_factory_secured) to c.fog
        is PlaceContent.Silent -> stringResource(R.string.klang_now_silent) to c.signal
        is PlaceContent.Missing -> now.text to c.fog
    }
    Column(Modifier.fillMaxWidth().padding(bottom = S3.xs)) {
        Hairline()
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 34.dp)
                .toggleable(value = checked, enabled = enabled && !disabled, role = Role.Checkbox, onValueChange = onChecked)
                .semantics { contentDescription = "$name: ${now.text}" },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DotCheck(checked = checked, enabled = enabled && !disabled)
            Spacer(Modifier.width(10.dp))
            SoundEmoji(placeEmoji(view), faded = disabled)
            Spacer(Modifier.width(S3.s))
            Text(
                name,
                style = S3.type.bodyStrong,
                color = if (disabled) c.fog else c.paint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (step != null) {
                Spacer(Modifier.width(S3.s))
                StepWord(step)
            }
        }
        if (row.note != null) {
            Text(row.note, style = S3.type.caption, color = c.fog, modifier = Modifier.padding(start = 30.dp, bottom = S3.xs))
            return@Column
        }
        val ch = row.change ?: return@Column
        val phoneItem = placeItem(view) ?: view.copy?.item
        val nowKey = "plannow:${view.place.name}"
        val cand = planCandidate(ch, row)
        val newText = if (planId == SoundPlan.FACTORY) {
            val copy = (ch.source as? SoundSource.Factory)?.copy
            when (copy?.source) {
                CopySource.RECORDED -> stringResource(R.string.klang_plan_src_recorded, klangDate(copy.atMillis, locale))
                CopySource.DUMP -> stringResource(R.string.klang_plan_src_dump)
                CopySource.PACK -> stringResource(R.string.klang_plan_src_pack)
                null -> ""
            }
        } else row.newName.orEmpty()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            PlanHalf(
                emoji = null,
                text = nowShort.first,
                color = nowShort.second,
                playing = preview.playingFileId == nowKey,
                playEnabled = phoneItem != null || playable,
                playCd = stringResource(
                    if (phoneItem != null) R.string.klang_plan_play_now_phone_cd else R.string.klang_plan_play_now_bike_cd,
                ) + ": " + now.text,
                onPlay = {
                    if (phoneItem != null) {
                        preview.toggleFile(nowKey, phoneItem.file, phoneItem.isVmSound, soundDisplayName(phoneItem, res), phoneItem.wave24)
                    } else {
                        vm.playPlaceOnBike(view.place)
                    }
                },
                bikeFlash = phoneItem == null,
            )
            Spacer(Modifier.width(HalfGap))
            PlanHalf(
                emoji = if (planId == SoundPlan.FACTORY) null else row.newEmoji,
                text = newText,
                color = if (planId == SoundPlan.FACTORY) c.fog else c.paint,
                playing = preview.isPlaying(cand),
                playEnabled = true,
                playCd = stringResource(R.string.klang_plan_play_new_cd) + ": " + newText,
                // Through the preview's own tap: it ends a running "Alle anhören" first.
                onPlay = { preview.tapCandidate(context, cand) },
            )
        }
        if (preview.failedId == nowKey || preview.failedId == cand.key) PreviewFailedHint(Modifier.padding(start = PlayLead))
    }
}

/**
 * One half of a plan row: ▷ and the text, the whole half one target. [bikeFlash]: the ▷ plays on the bike, so it lights
 * for a moment after the tap (the phone's preview cannot say when the bike plays).
 */
@Composable
private fun RowScope.PlanHalf(
    emoji: String?,
    text: String,
    color: androidx.compose.ui.graphics.Color,
    playing: Boolean,
    playEnabled: Boolean,
    playCd: String,
    onPlay: () -> Unit,
    bikeFlash: Boolean = false,
) {
    var flash by remember { mutableStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(flash) {
        if (flash > 0) {
            delay(1_500)
            flash = 0
        }
    }
    Row(
        Modifier
            .weight(1f)
            .heightIn(min = 30.dp)
            .clickable(enabled = playEnabled, role = Role.Button) {
                if (bikeFlash) flash++
                onPlay()
            }
            .clearAndSetSemantics { contentDescription = playCd },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlayGlyph(rememberMinVisible(playing || flash > 0), Modifier.width(14.dp), enabled = playEnabled)
        Spacer(Modifier.width(PlayLead - 14.dp))
        if (emoji != null) {
            SoundEmoji(emoji)
            Spacer(Modifier.width(6.dp))
        }
        Text(text, style = S3.type.caption, color = color, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    }
}

/**
 * The check of a plan row, drawn like the top tube: a 5 × 5 patch of dots, its ring in fog when unchecked, all of it lit
 * in led when checked; a row that cannot be chosen shows ghost dots only. The row carries Role.Checkbox for TalkBack.
 */
@Composable
private fun DotCheck(checked: Boolean, enabled: Boolean, size: Dp = 18.dp) {
    val c = S3.colors
    val ring = when {
        !enabled -> c.ledOff
        checked -> c.led
        else -> c.fog
    }
    val inner = if (checked && enabled) c.led else c.ledOff
    Canvas(Modifier.size(size).clearAndSetSemantics { }) {
        val pitch = this.size.width / 5
        val r = pitch * 0.36f
        for (x in 0 until 5) for (y in 0 until 5) {
            val edge = x == 0 || y == 0 || x == 4 || y == 4
            val center = Offset(pitch * (x + 0.5f), pitch * (y + 0.5f))
            val color = if (edge) ring else inner
            drawCircle(color, if (color == c.ledOff) r * 0.78f else r, center)
        }
    }
}

/** A queue step as one word at the row's end. */
@Composable
private fun StepWord(step: StepState) {
    val c = S3.colors
    val (text, color) = when (step) {
        StepState.Waiting, StepState.Converting -> stringResource(R.string.klang_plan_step_waiting) to c.fog
        StepState.Recording -> stringResource(R.string.klang_plan_step_recording) to c.led
        is StepState.Sending -> stringResource(R.string.klang_plan_step_sending, (step.fraction * 100).toInt().coerceIn(0, 99)) to c.led
        StepState.Done -> stringResource(R.string.klang_plan_step_done) to c.led
        StepState.Skipped -> stringResource(R.string.klang_plan_step_skipped) to c.fog
        is StepState.Failed -> if (step.touched) stringResource(R.string.klang_plan_step_silent) to c.signal
        else stringResource(R.string.klang_plan_step_failed) to c.signal
    }
    Text(text, style = S3.type.label, color = color, maxLines = 1, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

/**
 * "Startton, Abschaltton und Ladeton": commas and the language's "und". Place names are common nouns: inside a sentence
 * only German keeps their capital ("звук включения, звук выключения и звук зарядки", "startup tone and charging tone").
 */
@Composable
internal fun joinNames(names: List<String>): String {
    val and = stringResource(R.string.klang_plan_and)
    val locale = LocalConfiguration.current.locales[0]
    val inSentence = if (locale.language == "de") names else names.map { n -> n.replaceFirstChar { it.lowercase(locale) } }
    return when (inSentence.size) {
        0 -> ""
        1 -> inSentence[0]
        else -> inSentence.dropLast(1).joinToString(", ") + " $and " + inSentence.last()
    }
}

/**
 * What a failed plan says (UX 1.2, 6.9, the count fixed after the review): which sound did not arrive, how many are on
 * the bike in words that fit 0, 1 and more, and what the place holds now. The Töne page's block says the same.
 */
@Composable
internal fun queueFailedText(failed: SoundQueueState.Failed): String {
    val res = LocalContext.current.resources
    val step = failed.steps.getOrNull(failed.index)
    val touched = (step?.state as? StepState.Failed)?.touched == true
    val name = step?.let { res.getString(placeNameRes(it.place)) }.orEmpty()
    val arrived = failed.steps.take(failed.index).count { it.state == StepState.Done || it.state == StepState.Skipped }
    val head = stringResource(R.string.klang_plan_failed_head, failed.index + 1, failed.steps.size, name)
    val count = if (arrived == 0) stringResource(R.string.klang_plan_failed_none)
    else pluralStringResource(R.plurals.klang_plan_failed_arrived, arrived, arrived)
    val tail = stringResource(if (touched) R.string.klang_plan_failed_silent else R.string.klang_plan_failed_keeps, name)
    return "$head $count $tail"
}

/** A link error's raw code ("Status 133") as the next step; any other detail as it is. The code stays in Diagnose. */
@Composable
internal fun queueFailDetail(detail: String?): String? {
    if (detail.isNullOrBlank()) return null
    return if (RawLinkError.containsMatchIn(detail)) stringResource(R.string.klang_fail_link) else detail
}

private val RawLinkError = Regex("""(?i)\bgatt\b|\bstatus\s*-?\d+""")

/**
 * The plan's bottom bar: only the decision. With factory tones about to go without a copy: "Erst aufnehmen, dann
 * senden" first, then one lamp line with how many and "Ohne Kopie senden" beside it; otherwise "6 Töne senden". During,
 * after and on failure: the queue's state.
 */
@Composable
private fun ColumnScope.PlanBar(
    vm: AppViewModel,
    plan: SoundPlan,
    queue: SoundQueueState?,
    unbacked: List<SoundPlace>,
    allSame: Boolean,
    block: dev.steven.s3control.ble.SoundSendBlock?,
    playable: Boolean,
    wide: Boolean,
    micDenied: Boolean,
    onSend: (recordFirst: Boolean) -> Unit,
    onClose: () -> Unit,
    onLater: () -> Unit,
) {
    val c = S3.colors
    val live = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (queue != null) {
        when (queue) {
            is SoundQueueState.Running -> {
                if (!wide) rememberKlangRohrState(vm)?.let { KlangRohr(it) }
                Hint(stringResource(R.string.sound_custom_keep_close))
                Hint(stringResource(R.string.klang_send_close_note))
            }
            is SoundQueueState.Done -> {
                val n = queue.steps.count { it.state == StepState.Done }
                val bell = queue.steps.any { it.place == SoundPlace.BELL && it.state == StepState.Done }
                val text = pluralStringResource(R.plurals.klang_plan_done, n, n) +
                    if (bell) " " + stringResource(R.string.klang_plan_done_bell) else ""
                Text(text, style = S3.type.body, color = c.paint, modifier = live)
                val changed = queue.steps.filter { it.state == StepState.Done }.map { it.place }
                BigButton(
                    stringResource(R.string.klang_plan_listen_bike),
                    // The view model asks before every sound whether the bike may still play (parked, no Wache, ...).
                    onClick = { vm.playPlacesOnBike(changed) },
                    enabled = playable && changed.isNotEmpty(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    UnderlinedAction(stringResource(R.string.shell_sheet_close), onClick = onClose)
                }
            }
            is SoundQueueState.Failed -> {
                val failed = queue.steps.getOrNull(queue.index)?.state as? StepState.Failed
                Text(queueFailedText(queue), style = S3.type.body, color = c.signal, modifier = live)
                queueFailDetail(failed?.detail)?.let { Hint(it) }
                BigButton(stringResource(R.string.klang_plan_resume), onClick = { vm.resumeQueue() }, enabled = block == null)
                sendBlockRes(block)?.let { Hint(stringResource(it)) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    UnderlinedAction(stringResource(R.string.klang_plan_later), onClick = onLater)
                }
            }
            SoundQueueState.Idle -> Unit
        }
        return
    }
    val count = plan.changes.size
    when {
        allSame -> BigButton(stringResource(R.string.klang_send_same), onClick = {}, enabled = false)
        unbacked.isNotEmpty() -> {
            BigButton(stringResource(R.string.klang_over_record), onClick = { onSend(true) }, enabled = block == null && playable && count > 0)
            if (micDenied) Hint(stringResource(R.string.archive_mic_perm_hint))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                FactoryStatusDot(FactoryStatus.UNSECURED)
                Spacer(Modifier.width(S3.s))
                Text(
                    pluralStringResource(R.plurals.klang_plan_warn_bar, unbacked.size, unbacked.size),
                    style = S3.type.caption,
                    color = c.lamp,
                    modifier = Modifier.weight(1f),
                )
                UnderlinedAction(
                    stringResource(R.string.klang_plan_without),
                    onClick = { onSend(false) },
                    enabled = block == null && count > 0,
                    color = c.lamp,
                )
            }
        }
        else -> BigButton(
            pluralStringResource(R.plurals.klang_plan_send, count, count),
            onClick = { onSend(false) },
            enabled = block == null && count > 0,
        )
    }
    sendBlockRes(block)?.let { Hint(stringResource(it)) }
}

/**
 * Under the rows, before sending: the warning in full (which factory tones would go for good), what "Erst aufnehmen"
 * does, and how long it takes or to stay with the bike. It scrolls; the bar keeps the decision.
 */
@Composable
private fun PlanFooter(unbacked: List<SoundPlace>, rateBytesPerSec: Long?, totalBytes: Int) {
    val c = S3.colors
    val res = LocalContext.current.resources
    Column(Modifier.fillMaxWidth().padding(top = S3.s), verticalArrangement = Arrangement.spacedBy(S3.s)) {
        Hairline()
        if (unbacked.isNotEmpty()) {
            val names = unbacked.map { res.getString(placeNameRes(it)) }
            Row(verticalAlignment = Alignment.Top) {
                FactoryStatusDot(FactoryStatus.UNSECURED, Modifier.padding(top = 6.dp))
                Spacer(Modifier.width(S3.s))
                Text(
                    if (names.size == 1) stringResource(R.string.klang_plan_warn_one, names[0])
                    else stringResource(R.string.klang_plan_warn_many, names.size, joinNames(names)),
                    style = S3.type.body,
                    color = c.paint,
                )
            }
            Hint(stringResource(R.string.klang_plan_record_caption))
        }
        if (rateBytesPerSec != null && rateBytesPerSec > 0) {
            val minutes = ((totalBytes / rateBytesPerSec.toDouble()) / 60.0).let { kotlin.math.ceil(it).toInt().coerceAtLeast(1) }
            Hint(pluralStringResource(R.plurals.klang_plan_time, minutes, minutes))
        } else {
            Hint(stringResource(R.string.klang_plan_stay))
        }
    }
}

/** "Werkstöne sichern": record the factory tones that have no copy, and optionally the other everyday tones. */
@Composable
private fun SecureSheet(vm: AppViewModel, onDismiss: () -> Unit, wide: Boolean) {
    val c = S3.colors
    val context = LocalContext.current
    val places by vm.places.collectAsStateWithLifecycle()
    val run by vm.soundRunState.collectAsStateWithLifecycle()
    val playable = rememberBikePlayable(vm)
    var unchecked by rememberSaveable { mutableStateOf("") }
    var more by rememberSaveable { mutableStateOf(false) }
    var startedHere by rememberSaveable { mutableStateOf(false) }
    val uncheckedSet = unchecked.split(',').filter { it.isNotBlank() }.toSet()
    val recordable = SoundPlans.secure(places)
    val overwritten = places.filter { it.status == FactoryStatus.GONE }
    val chosen = recordable.filter { it.name !in uncheckedSet }
    val placeIds = chosen.map { it.soundId }
    val others = SoundRunPolicy.DEFAULT_MEDIUM_IDS.filter { id -> SoundPlace.entries.none { it.soundId == id } }
    val ids = (placeIds + if (more) others else emptyList()).distinct()

    var pendingMic by remember { mutableStateOf(false) }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && pendingMic) {
            startedHere = true
            vm.soundRunner.recordSpecific(ids)
        }
        pendingMic = false
    }
    val start: () -> Unit = {
        if (micGranted(context)) {
            startedHere = true
            vm.soundRunner.recordSpecific(ids)
        } else {
            pendingMic = true
            runCatching { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        }
    }

    YabaSheet(
        title = stringResource(R.string.klang_plan_secure_title),
        onDismiss = onDismiss,
        lead = stringResource(R.string.klang_plan_secure_lead),
        bottomBar = {
            val live = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            when {
                run.running -> {
                    if (!wide) rememberKlangRohrState(vm)?.let { KlangRohr(it) }
                    val name = run.currentId?.let { id -> dev.steven.s3control.ble.SOUNDS.firstOrNull { it.id == id }?.label }.orEmpty()
                    Text(stringResource(R.string.archive_run_progress, name, (run.currentIndex + 1).coerceAtMost(run.totalPlanned.coerceAtLeast(1)), run.totalPlanned.coerceAtLeast(1)), style = S3.type.bodyStrong, color = c.paint, modifier = live)
                    Hint(stringResource(R.string.archive_run_keep_quiet))
                    QuietButton(stringResource(R.string.archive_run_stop), onClick = { vm.soundRunner.stop() }, modifier = Modifier.fillMaxWidth())
                }
                startedHere && run.finishedAtMillis > 0L -> {
                    if (run.disturbedStopped) {
                        Text(stringResource(R.string.archive_run_disturbed), style = S3.type.body, color = c.lamp, modifier = live)
                    } else {
                        val n = run.savedIds.size
                        Text(pluralStringResource(R.plurals.archive_run_done, n, n), style = S3.type.body, color = c.paint, modifier = live)
                        if (run.silentIds.isNotEmpty() || run.skippedMutedIds.isNotEmpty()) {
                            Hint(stringResource(R.string.archive_run_done_notes, run.silentIds.size, run.skippedMutedIds.size))
                        }
                    }
                    run.errorDetail?.let { Hint(it, color = c.signal) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        UnderlinedAction(stringResource(R.string.shell_sheet_close), onClick = onDismiss)
                    }
                }
                else -> {
                    BigButton(
                        pluralStringResource(R.plurals.archive_run_start, ids.size, ids.size),
                        onClick = start,
                        enabled = playable && ids.isNotEmpty(),
                    )
                    if (!playable) Hint(stringResource(R.string.klang_record_blocked))
                    if (!micGranted(context)) Hint(stringResource(R.string.archive_mic_perm_hint))
                }
            }
        },
    ) {
        (recordable.map { places.first { v -> v.place == it } } + overwritten).forEach { view ->
            item(key = "s_${view.place.name}") {
                val disabled = view.status == FactoryStatus.GONE
                val checked = !disabled && view.place.name !in uncheckedSet
                val stepText = when {
                    run.currentId == view.place.soundId && run.running -> stringResource(R.string.klang_plan_step_recording)
                    startedHere && view.place.soundId in run.savedIds -> stringResource(R.string.klang_plan_step_done)
                    startedHere && view.place.soundId in run.silentIds -> stringResource(R.string.klang_plan_step_failed)
                    else -> null
                }
                Column(Modifier.fillMaxWidth()) {
                    Hairline()
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .toggleable(value = checked, enabled = !disabled && !run.running, role = Role.Checkbox) { on ->
                                val set = uncheckedSet.toMutableSet()
                                if (on) set -= view.place.name else set += view.place.name
                                unchecked = set.joinToString(",")
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DotCheck(checked = checked, enabled = !disabled)
                        Spacer(Modifier.width(10.dp))
                        SoundEmoji(placeEmoji(view), faded = disabled)
                        Spacer(Modifier.width(S3.s))
                        Column(Modifier.weight(1f)) {
                            Text(placeNameOf(view), style = S3.type.bodyStrong, color = if (disabled) c.fog else c.paint)
                            Text(
                                if (disabled) stringResource(R.string.klang_plan_secure_overwritten) else rememberNowLine(view).text,
                                style = S3.type.caption,
                                color = if (disabled) c.fog else c.lamp,
                            )
                        }
                        if (stepText != null) Text(stepText, style = S3.type.label, color = c.led)
                    }
                }
            }
        }
        item(key = "more") {
            Column(Modifier.fillMaxWidth().padding(top = S3.s)) {
                Hairline()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .toggleable(value = more, enabled = !run.running, role = Role.Checkbox) { more = it },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DotCheck(checked = more, enabled = !run.running)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.klang_plan_secure_more, others.size), style = S3.type.body, color = c.paint, modifier = Modifier.weight(1f))
                }
                Hint(stringResource(R.string.klang_plan_secure_more_hint), Modifier.padding(start = 28.dp))
            }
        }
    }
}
