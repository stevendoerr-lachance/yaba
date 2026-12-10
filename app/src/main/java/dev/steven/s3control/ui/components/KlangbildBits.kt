package dev.steven.s3control.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.audio.PlaceContent
import dev.steven.s3control.audio.PlaceView
import dev.steven.s3control.audio.Places
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.SoundPlan
import dev.steven.s3control.audio.SoundPlans
import dev.steven.s3control.audio.SoundSetFamily
import dev.steven.s3control.audio.SoundSource
import dev.steven.s3control.audio.VmSound
import dev.steven.s3control.audio.factoryEmoji
import dev.steven.s3control.audio.soundDisplayName
import dev.steven.s3control.ui.theme.S3
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * Klangbilder (UX 1.2 section 6.8): sets of sounds for several places at once. One card stands open with its six cells
 * (the place's emoji and a 12-column wave), "Alle anhören" and the one BigButton of the page; the others are single rows.
 * Every set says where it comes from: the S6 pack, the factory tones, or YABA's own synthesised tones (CC0).
 */

/** One place in a set: the sound it gets, or null when the set leaves it alone ("bleibt"). */
@Immutable
internal class SetCell(val place: SoundPlace, val cand: Candidate?)

/** A Klangbild as the page shows it. [planId]: what its primary opens; null when the primary would do nothing. */
@Immutable
internal class KlangbildSet(
    val id: String,
    val name: String,
    val tag: String,
    val origin: String,
    val primaryLabel: String,
    val planId: String?,
    val cells: List<SetCell>,
    /** Places of the set that hold its sound now, and how many it covers. */
    val onBike: Int,
    val covers: Int,
)

/** The set id each place's sound came with, "factory" for a place that sounds like the factory. */
internal fun setOnBike(view: PlaceView): String? = when {
    Places.holdsFactory(view) -> SoundPlan.FACTORY
    else -> (view.content as? PlaceContent.Yaba)?.setId
}

@Composable
private fun rememberKlangbildSets(vm: AppViewModel): List<KlangbildSet> {
    val res = LocalContext.current.resources
    val pack by vm.s6Catalog.collectAsStateWithLifecycle()
    val places by vm.places.collectAsStateWithLifecycle()
    val familyNames = SoundSetFamily.entries.associateWith { familyName(it) }
    val synth by produceState(emptyMap<Pair<SoundSetFamily, SoundPlace>, Pair<Float, IntArray>>(), familyNames) {
        value = withContext(Dispatchers.Default) {
            buildMap {
                for (f in SoundSetFamily.entries) for (p in SoundPlace.entries) {
                    synthClip(f, p, f.id)?.let { put(f to p, it.seconds to VmSound.waveformColumns(it.bytes, BELL_WAVE_COLUMNS)) }
                }
            }
        }
    }
    val s6Name = stringResource(R.string.sets_s6_name)
    val s6Tag = stringResource(R.string.sets_s6_tag)
    val s6Origin = stringResource(R.string.sets_s6_origin)
    val s6Primary = stringResource(R.string.klang_s6_all)
    val factoryName = stringResource(R.string.sets_factory_name)
    val factoryOrigin = stringResource(R.string.sets_factory_origin)
    val factoryPrimary = stringResource(R.string.sets_factory_primary)
    val selfMade = stringResource(R.string.sets_selfmade_tag)
    val send = stringResource(R.string.sets_send)
    val origins = mapOf(
        SoundSetFamily.CRYSTAL to stringResource(R.string.sets_crystal_origin),
        SoundSetFamily.ANALOG to stringResource(R.string.sets_analog_origin),
        SoundSetFamily.GRACHT to stringResource(R.string.sets_brass_origin),
    )
    // The copies, not "could come back": a factory tone still on the bike without a copy is lost the moment a set goes.
    val secured = places.count { it.copy != null }
    val factoryTag = stringResource(R.string.sets_factory_tag, secured)
    val brassFormerly = stringResource(R.string.sets_brass_formerly)
    return remember(pack, places, synth, familyNames, brassFormerly) {
        val out = ArrayList<KlangbildSet>()
        val byPlace = places.associateBy { it.place }
        fun count(id: String, covered: List<SoundPlace>) = covered.count { p -> byPlace[p]?.let(::setOnBike) == id }
        SoundPlans.s6(pack)?.let { plan ->
            val cells = SoundPlace.entries.map { p ->
                val ch = plan.changes.firstOrNull { it.place == p }
                val s = (ch?.source as? SoundSource.S6)?.sound
                SetCell(p, s?.let {
                    Candidate(
                        key = "set:s6:${it.id}", group = CandGroup.SUGGEST, emoji = it.emoji,
                        name = soundDisplayName(it.name, it.sourceTag, res), tag = "", seconds = it.seconds, wave = it.wave24,
                        unfit = null, source = SoundSource.S6(it), storedName = it.name, crc = it.crc, s6 = it,
                    )
                })
            }
            val covered = plan.changes.map { it.place }
            // By set id or by the file itself: an S6 set sent by 1.1.5 carries no set id.
            val on = SoundPlans.holding(plan, places)
            out += KlangbildSet(SoundPlan.S6, s6Name, s6Tag, s6Origin, s6Primary, SoundPlan.S6.takeIf { on < covered.size }, cells, on, covered.size)
        }
        run {
            val (plan, _) = SoundPlans.factory(places)
            val cells = SoundPlace.entries.map { p ->
                val view = byPlace[p]
                val copy = view?.copy ?: Places.packOriginal(p, pack)?.let { dev.steven.s3control.audio.FactoryCopy(dev.steven.s3control.audio.CopySource.PACK, null, it, 0L) }
                SetCell(p, copy?.let { cp ->
                    val item = cp.item
                    val pk = cp.pack
                    Candidate(
                        key = "set:factory:${p.name}", group = CandGroup.SUGGEST, emoji = factoryEmoji(p),
                        name = item?.let { soundDisplayName(it, res) } ?: pk?.let { soundDisplayName(it.name, it.sourceTag, res) } ?: "",
                        tag = "", seconds = item?.seconds ?: pk?.seconds, wave = item?.wave24 ?: pk?.wave24, unfit = null,
                        source = SoundSource.Factory(cp), storedName = item?.name ?: pk?.name ?: "", crc = null, item = item, s6 = pk,
                    )
                })
            }
            val on = places.count { Places.holdsFactory(it) }
            out += KlangbildSet(
                SoundPlan.FACTORY, factoryName, factoryTag, factoryOrigin, factoryPrimary,
                SoundPlan.FACTORY.takeIf { plan.changes.isNotEmpty() }, cells, on, SoundPlace.entries.size,
            )
        }
        for (f in SoundSetFamily.entries) {
            val name = familyNames.getValue(f)
            val cells = SoundPlace.entries.map { p ->
                val facts = synth[f to p]
                SetCell(p, facts?.let { (sec, wave) ->
                    Candidate(
                        key = "set:${f.id}:${p.name}", group = CandGroup.YABA, emoji = factoryEmoji(p), name = name, tag = "",
                        seconds = sec, wave = wave, unfit = null, source = SoundSource.Synth(f, p), storedName = name, crc = null, family = f,
                    )
                }?.takeIf { p != SoundPlace.CHARGING })
            }
            val covered = SoundPlans.synth(f, name).changes.map { it.place }
            val on = count(f.id, covered)
            // "Gracht" became „Messing“ in 1.2: said once, where the owner looks for the set he applied.
            val origin = if (f == SoundSetFamily.GRACHT) origins.getValue(f) + " " + brassFormerly else origins.getValue(f)
            out += KlangbildSet(f.id, name, selfMade, origin, send, f.id.takeIf { on < covered.size }, cells, on, covered.size)
        }
        out
    }
}

/** The page's state that must survive page changes: which card is open. */
class KlangbilderState {
    var expanded by mutableStateOf<String?>(null)
}

/**
 * The Klangbilder page, one item per card. [onOpenPlan] opens the plan sheet for a plan id; [preview] is the screen's
 * phone preview (the Klangrohr shows what plays).
 */
@Composable
fun KlangbilderPage(
    vm: AppViewModel,
    state: KlangbilderState,
    preview: BellPreview,
    onOpenPlan: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = S3.colors
    val context = LocalContext.current
    val sets = rememberKlangbildSets(vm)
    val playingSet by KlangPreview.set.collectAsStateWithLifecycle()
    val default = sets.firstOrNull { it.id == SoundPlan.S6 }?.id
        ?: sets.firstOrNull { it.covers > 0 && it.onBike == it.covers && it.id != SoundPlan.FACTORY }?.id
        ?: SoundPlan.FACTORY
    val open = state.expanded ?: default

    // The preview owns the sequence: it ends with the page, the tab, a sheet, a transfer and the app in the
    // background (each stops the preview). A second tap on the set that plays stops it.
    fun listenAll(set: KlangbildSet) {
        if (preview.sequenceRunning && playingSet?.setName == set.name) {
            preview.stop()
            return
        }
        val entries = set.cells.mapNotNull { cell -> cell.cand?.let { cell.place to it } }
        preview.playSequence { playSetSequence(context, preview, set.name, entries) }
    }

    Column(modifier.fillMaxWidth()) {
        Hint(stringResource(R.string.klang_sets_intro))
        Spacer(Modifier.height(S3.m))
        sets.forEach { set ->
            if (set.id == open) {
                ExpandedSet(
                    set = set,
                    playingPlace = playingSet?.takeIf { it.setName == set.name }?.lit,
                    preview = preview,
                    onListenAll = { listenAll(set) },
                    // A single cell ends a running "Alle anhören" (the preview's tap stops it first).
                    onCell = { cand -> preview.tapCandidate(context, cand) },
                    onPrimary = { set.planId?.let { preview.stop(); onOpenPlan(it) } },
                )
                Spacer(Modifier.height(S3.s))
            } else {
                CollapsedSet(
                    set = set,
                    playing = playingSet?.setName == set.name,
                    onExpand = { state.expanded = set.id },
                    onListenAll = { listenAll(set) },
                )
            }
        }
        Hairline()
    }
}

@Composable
private fun SetBadge(set: KlangbildSet) {
    val c = S3.colors
    when {
        set.covers > 0 && set.onBike == set.covers ->
            Text(stringResource(R.string.klang_set_badge_all), style = S3.type.label, color = c.led, maxLines = 1)
        set.onBike > 0 ->
            Text(stringResource(R.string.klang_set_badge_part, set.onBike, set.covers), style = S3.type.label, color = c.fog, maxLines = 1)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExpandedSet(
    set: KlangbildSet,
    playingPlace: Int?,
    preview: BellPreview,
    onListenAll: () -> Unit,
    onCell: (Candidate) -> Unit,
    onPrimary: () -> Unit,
) {
    val c = S3.colors
    val res = LocalContext.current.resources
    Hairline()
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(c.led))
        Spacer(Modifier.width(S3.m))
        Column(Modifier.weight(1f).padding(vertical = S3.m)) {
            // The name keeps its words whole: a badge that does not fit beside it goes to the line below.
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    set.name,
                    style = S3.type.section,
                    color = c.paint,
                    modifier = Modifier.padding(end = S3.s).semantics { heading() },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                SetBadge(set)
            }
            Spacer(Modifier.height(S3.xs))
            Text(set.origin, style = S3.type.body, color = c.paint)
            Spacer(Modifier.height(S3.m))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                set.cells.forEach { cell ->
                    KlangbildCell(
                        cell = cell,
                        lit = playingPlace == cell.place.ordinal || (cell.cand != null && preview.isPlaying(cell.cand)),
                        onTap = { cell.cand?.let(onCell) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            val playingName = playingPlace?.let { SoundPlace.entries.getOrNull(it) }?.let { placeName(it, res) }
            Box(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
                if (playingName != null) {
                    Text(stringResource(R.string.klang_sets_playing, playingName), style = S3.type.caption, color = c.led)
                }
            }
            if (set.cells.any { it.cand != null && it.cand.key == preview.failedId }) PreviewFailedHint()
            UnderlinedAction(stringResource(R.string.klang_sets_listen_all), onClick = onListenAll, modifier = Modifier.padding(start = 0.dp))
            if (set.planId != null) {
                Spacer(Modifier.height(S3.s))
                BigButton(set.primaryLabel, onClick = onPrimary)
            }
        }
    }
}

/** A cell: the place's emoji and a 12-column wave in fog (led while it plays); "bleibt" when the set leaves it alone. */
@Composable
private fun KlangbildCell(cell: SetCell, lit: Boolean, onTap: () -> Unit, modifier: Modifier = Modifier) {
    val c = S3.colors
    val res = LocalContext.current.resources
    val place = placeName(cell.place, res)
    val keeps = stringResource(R.string.klang_sets_keeps)
    val cd = if (cell.cand == null) "$place, $keeps" else "$place, ${cell.cand.name}"
    Column(
        modifier
            .heightIn(min = 56.dp)
            .clickable(enabled = cell.cand != null, role = Role.Button, onClick = onTap)
            .clearAndSetSemantics { contentDescription = cd },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // The cell has no text label, so its emoji names the place (two S6 tones may share one, ⚡ for start and charge).
        SoundEmoji(factoryEmoji(cell.place), faded = cell.cand == null)
        Spacer(Modifier.height(4.dp))
        if (cell.cand == null) {
            Text(keeps, style = S3.type.caption, color = c.fog, maxLines = 1)
        } else {
            val wave = remember(cell.cand.wave) { resampleWave(cell.cand.wave ?: IntArray(0), 12) }
            val dot = if (lit) c.led else c.fog
            val ghost = c.ledOff
            Canvas(Modifier.fillMaxWidth().aspectRatio(12f / 7f)) {
                val pitch = size.width / 12
                val r = pitch * 0.34f
                for (x in 0 until 12) for (y in 0 until 7) {
                    val center = Offset(pitch * (x + 0.5f), pitch * (y + 0.5f))
                    if (wave[x] and (1 shl y) != 0) drawCircle(dot, r, center) else drawCircle(ghost, r * 0.78f, center)
                }
            }
        }
    }
}

@Composable
private fun CollapsedSet(set: KlangbildSet, playing: Boolean, onExpand: () -> Unit, onListenAll: () -> Unit) {
    val c = S3.colors
    val expandCd = stringResource(R.string.soundlab_state_collapsed)
    val listenCd = stringResource(R.string.klang_sets_listen_all)
    Hairline()
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier
                .weight(1f)
                .clickable(role = Role.Button, onClick = onExpand)
                .semantics { stateDescription = expandCd }
                .padding(vertical = S3.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(set.name, style = S3.type.bodyStrong, color = c.paint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(set.tag, style = S3.type.caption, color = c.fog, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Spacer(Modifier.width(S3.s))
                    SetBadge(set)
                }
            }
        }
        Box(
            Modifier
                .size(48.dp)
                .clickable(role = Role.Button, onClick = onListenAll)
                .semantics { contentDescription = "$listenCd, ${set.name}" },
            contentAlignment = Alignment.Center,
        ) {
            PlayGlyph(playing, Modifier.width(20.dp))
        }
        // Not a second button for TalkBack: the row before the ▷ already opens the card. A finger may still hit it.
        // clearAndSetSemantics stands before clickable, so it takes the click's semantics away too.
        Box(Modifier.size(32.dp).clearAndSetSemantics { }.clickable(onClick = onExpand), contentAlignment = Alignment.Center) {
            DotChevron(c.fog)
        }
    }
}
