package dev.steven.s3control.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.audio.BellSlotRecord
import dev.steven.s3control.audio.PlaceContent
import dev.steven.s3control.audio.PlaceView
import dev.steven.s3control.audio.Places
import dev.steven.s3control.audio.SlotChange
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.SoundPlan
import dev.steven.s3control.audio.SoundPlans
import dev.steven.s3control.audio.SoundQueueState
import dev.steven.s3control.audio.SoundSetFamily
import dev.steven.s3control.audio.SoundSource
import dev.steven.s3control.audio.plan
import dev.steven.s3control.audio.soundDisplayName
import dev.steven.s3control.audio.soundEmoji
import dev.steven.s3control.ble.BellTone
import dev.steven.s3control.ble.BikeFamily
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.Op
import dev.steven.s3control.ble.Sound
import dev.steven.s3control.ble.SoundGroup
import dev.steven.s3control.ui.ConsumeShellLink
import dev.steven.s3control.ui.Destination
import dev.steven.s3control.ui.FamilyGate
import dev.steven.s3control.ui.LinkPaths
import dev.steven.s3control.ui.ShellLink
import dev.steven.s3control.ui.components.AllSoundsPage
import dev.steven.s3control.ui.components.ArchiveBackupSheet
import dev.steven.s3control.ui.components.ArchiveDeleteDialog
import dev.steven.s3control.ui.components.ArchivePageState
import dev.steven.s3control.ui.components.BellToneTile
import dev.steven.s3control.ui.components.BigButton
import dev.steven.s3control.ui.components.CommandFeedback
import dev.steven.s3control.ui.components.ConnectNotice
import dev.steven.s3control.ui.components.EntryRow
import dev.steven.s3control.ui.components.FactoryCounts
import dev.steven.s3control.ui.components.Hairline
import dev.steven.s3control.ui.components.Hint
import dev.steven.s3control.ui.components.KlangRohr
import dev.steven.s3control.ui.components.KlangRohrState
import dev.steven.s3control.ui.components.KlangbilderPage
import dev.steven.s3control.ui.components.KlangbilderState
import dev.steven.s3control.ui.components.PlaceRow
import dev.steven.s3control.ui.components.PlacePickerSheet
import dev.steven.s3control.ui.components.PlanSheet
import dev.steven.s3control.ui.components.QuietButton
import dev.steven.s3control.ui.components.RailBadge
import dev.steven.s3control.ui.components.RailItem
import dev.steven.s3control.ui.components.ScreenTitle
import dev.steven.s3control.ui.components.SectionTitle
import dev.steven.s3control.ui.components.SegmentRail
import dev.steven.s3control.ui.components.SlotPickSheet
import dev.steven.s3control.ui.components.SoundSubTitle
import dev.steven.s3control.ui.components.SubPage
import dev.steven.s3control.ui.components.TileNameFit
import dev.steven.s3control.ui.components.TilePadX
import dev.steven.s3control.ui.components.TonwahlStep
import dev.steven.s3control.ui.components.UnderlinedAction
import dev.steven.s3control.ui.components.archivePage
import dev.steven.s3control.ui.components.fitTileName
import dev.steven.s3control.ui.components.placeNameOf
import dev.steven.s3control.ui.components.rememberArchiveUi
import dev.steven.s3control.ui.components.rememberBellPreview
import dev.steven.s3control.ui.components.rememberBikePlayable
import dev.steven.s3control.ui.components.rememberCommandFeedback
import dev.steven.s3control.ui.components.rememberKlangRohrState
import dev.steven.s3control.ui.components.rememberNowLine
import dev.steven.s3control.ui.components.s6Page
import dev.steven.s3control.ui.components.shareArchiveItem
import dev.steven.s3control.ui.query
import dev.steven.s3control.ui.theme.S3
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Where a command was started, so its error shows next to that control. */
private object BellArea

/** The four pages of Klang, in rail order. */
enum class KlangPage { BELL, TONES, SETS, ARCHIVE }

/** The page Klang opens on: Klingel the first time per process, after that the last one. */
private object KlangSession {
    var page: KlangPage? = null
}

/** A sheet of Klang, as a string that survives a fold or a recreation. */
private object Sheets {
    fun slot(place: SoundPlace, pick: String? = null, step: TonwahlStep = TonwahlStep.LIST) =
        listOf("slot", place.name, pick.orEmpty(), step.name).joinToString("\n")
    fun plan(id: String) = "plan\n$id"
    fun picker(key: String) = "picker\n$key"
    const val BACKUP = "backup"
}

private const val SUB_ALL = "all"
private const val SUB_S6 = "s6"

/**
 * Klang in four pages under one rail (UX 1.2 section 6): Klingel (the four tones and the bell place), Töne (the six places
 * and whether their factory tones can come back), Klangbilder (several places at once), Archiv (every sound on this
 * phone). On the cover the title scrolls away and the Klangrohr and the rail stay pinned; nothing expands inline to
 * choose a sound: choosing happens in a sheet, and closing it shows the page exactly as it was.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SoundScreen(vm: AppViewModel, wide: Boolean, modifier: Modifier = Modifier) {
    val state by vm.bikeState.collectAsStateWithLifecycle()
    val vault by vm.vault.collectAsStateWithLifecycle()
    val s2TestMode by vm.bike.s2Prefs.testMode.collectAsStateWithLifecycle()
    val preferred = remember(vault) { vm.preferredBike() }
    val gate = FamilyGate.beforeConnect(state, preferred, s2TestMode)
    val queue by vm.soundQueue.collectAsStateWithLifecycle()
    val places by vm.places.collectAsStateWithLifecycle()
    val pack by vm.s6Catalog.collectAsStateWithLifecycle()
    val gutter = if (wide) S3.l else S3.gutter
    val preview = rememberBellPreview()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    if (!FamilyGate.anySound(gate)) {
        Column(modifier.fillMaxSize().padding(start = gutter, end = gutter, top = S3.l, bottom = S3.xl)) {
            if (!wide) ScreenTitle(stringResource(R.string.sound_title))
            Spacer(Modifier.height(S3.l))
            Text(
                stringResource(if (gate.family == BikeFamily.S2) R.string.s2ui_sound_none else R.string.core_error_not_on_this_bike),
                style = S3.type.body,
                color = S3.colors.paint,
            )
        }
        return
    }

    val offered = buildList {
        if (FamilyGate.bellTones(gate) || FamilyGate.customBell(gate)) add(KlangPage.BELL)
        if (FamilyGate.soundLab(gate)) {
            add(KlangPage.TONES)
            add(KlangPage.SETS)
        }
        add(KlangPage.ARCHIVE)
    }
    var chosen by rememberSaveable { mutableStateOf(KlangSession.page ?: KlangPage.BELL) }
    // A page this bike does not offer (an S3 page before the first connect of another bike) shows the first one.
    val page = if (chosen in offered) chosen else offered.first()
    LaunchedEffect(page) { KlangSession.page = page }
    var sheet by rememberSaveable { mutableStateOf<String?>(null) }
    var subPage by rememberSaveable { mutableStateOf<String?>(null) }
    var s6Open by rememberSaveable { mutableStateOf<String?>(null) }
    val archiveState = remember { ArchivePageState() }
    val setsState = remember { KlangbilderState() }
    val lists = mapOf(
        KlangPage.BELL to rememberLazyListState(),
        KlangPage.TONES to rememberLazyListState(),
        KlangPage.SETS to rememberLazyListState(),
        KlangPage.ARCHIVE to rememberLazyListState(),
    )

    // A transfer that starts (from a sheet, a resend, a resumed queue) ends whatever still plays on the phone.
    val transferRunning = queue is SoundQueueState.Running
    LaunchedEffect(transferRunning) { if (transferRunning) preview.stop() }

    ConsumeShellLink(Destination.SOUND) { link -> handleLink(link, offered, onPage = { chosen = it }, onSheet = { sheet = it }, onSub = { if (it == null && subPage != null) preview.stop(); subPage = it }) }

    val select: (KlangPage) -> Unit = { next ->
        if (next != page) {
            preview.stop()
            // Keep the rail where it is: a page whose title is scrolled away opens with its title away too.
            val pinned = !wide && (lists.getValue(page).firstVisibleItemIndex > 0)
            val target = lists.getValue(next)
            chosen = next
            if (pinned && target.firstVisibleItemIndex == 0 && target.firstVisibleItemScrollOffset == 0) {
                scope.launch { target.scrollToItem(1) }
            }
        }
    }

    when (subPage) {
        SUB_ALL -> AllSoundsPage(vm, wide, onBack = { subPage = null }, modifier = modifier)
        SUB_S6 -> SubPage(
            title = stringResource(R.string.klang_archive_s6_entry),
            backLabel = stringResource(R.string.sound_title),
            onBack = { subPage = null; preview.stop() },
            wide = wide,
            modifier = modifier,
        ) {
            s6Page(
                pack = pack,
                preview = preview,
                openId = s6Open,
                onOpen = { s6Open = it },
                onToPlace = { key -> preview.stop(); sheet = Sheets.picker(key) },
                context = context,
                scope = scope,
            )
        }
        else -> {
            val rohr = rememberKlangRohrState(vm) ?: KlangRohrState.Idle(null)
            val badges = railBadges(places, queue)
            val labels = mapOf(
                KlangPage.BELL to stringResource(R.string.klang_rail_bell),
                KlangPage.TONES to stringResource(R.string.klang_rail_tones),
                KlangPage.SETS to stringResource(R.string.klang_rail_sets),
                KlangPage.ARCHIVE to stringResource(R.string.klang_rail_archive),
            )
            val archiveUi = rememberArchiveUi(vm)
            LazyColumn(
                modifier = modifier.fillMaxSize(),
                state = lists.getValue(page),
                contentPadding = PaddingValues(start = gutter, end = gutter, top = if (wide) 0.dp else S3.l, bottom = S3.xl),
            ) {
                if (!wide) {
                    item(key = "title") { ScreenTitle(stringResource(R.string.sound_title)) }
                }
                stickyHeader(key = "rohr_rail") {
                    Column(Modifier.fillMaxWidth().background(S3.colors.asphalt)) {
                        if (!wide) {
                            Spacer(Modifier.height(S3.s))
                            KlangRohr(rohr)
                        }
                        if (offered.size > 1) {
                            Spacer(Modifier.height(if (wide) S3.s else S3.xs))
                            SegmentRail(
                                items = offered.map { RailItem(it, labels.getValue(it), badges[it]) },
                                selected = page,
                                onSelect = select,
                            )
                        } else {
                            Spacer(Modifier.height(S3.s))
                            Hairline()
                        }
                        Spacer(Modifier.height(S3.s))
                    }
                }
                when (page) {
                    KlangPage.BELL -> bellPage(vm, state, gate, wide, onOpenSlot = { sheet = Sheets.slot(SoundPlace.BELL) })
                    KlangPage.TONES -> tonesPage(
                        vm = vm,
                        state = state,
                        wide = wide,
                        places = places,
                        hasPack = pack.isNotEmpty(),
                        onOpenSlot = { sheet = Sheets.slot(it) },
                        onPlan = { sheet = Sheets.plan(it) },
                        onAll = { subPage = SUB_ALL },
                    )
                    KlangPage.SETS -> item(key = "sets") {
                        KlangbilderPage(vm, setsState, preview, onOpenPlan = { sheet = Sheets.plan(it) })
                    }
                    KlangPage.ARCHIVE -> archivePage(
                        ui = archiveUi,
                        state = archiveState,
                        preview = preview,
                        stickyTop = false,
                        onBackup = { sheet = Sheets.BACKUP },
                        onToPlace = { key -> preview.stop(); sheet = Sheets.picker(key) },
                        onShare = { item ->
                            scope.launch(Dispatchers.Main) { shareArchiveItem(context, item, soundDisplayName(item, context.resources)) }
                        },
                        onS6 = { preview.stop(); subPage = SUB_S6 },
                    )
                }
            }
        }
    }

    // Sheets: each lies over the tab; closing one shows the page as it was.
    val open = sheet
    if (open != null) {
        val parts = open.split('\n')
        when (parts.first()) {
            "slot" -> {
                val place = SoundPlace.entries.firstOrNull { it.name == parts.getOrNull(1) }
                if (place == null) {
                    LaunchedEffect(open) { sheet = null }
                } else {
                    SlotPickSheet(
                        vm = vm,
                        place = place,
                        onDismiss = { sheet = null },
                        preselect = parts.getOrNull(2)?.ifBlank { null },
                        step = TonwahlStep.entries.firstOrNull { it.name == parts.getOrNull(3) } ?: TonwahlStep.LIST,
                        wide = wide,
                        preview = preview,
                    )
                }
            }
            "plan" -> PlanSheet(vm, parts.getOrNull(1).orEmpty(), onDismiss = { sheet = null }, wide = wide, preview = preview)
            "picker" -> {
                val key = parts.getOrNull(1).orEmpty()
                PlacePickerSheet(vm, key, onPlace = { place -> sheet = Sheets.slot(place, key) }, onDismiss = { sheet = null })
            }
            Sheets.BACKUP -> ArchiveBackupSheet(vm, onDismiss = { sheet = null })
            else -> LaunchedEffect(open) { sheet = null }
        }
    }
    ArchiveDeleteDialog(vm, archiveState, preview)
}

/** Opens the page, sub page or sheet a link names (UX 1.2 section 3.1); unknown links are dropped. */
private fun handleLink(
    link: ShellLink,
    offered: List<KlangPage>,
    onPage: (KlangPage) -> Unit,
    onSheet: (String?) -> Unit,
    onSub: (String?) -> Unit,
) {
    val path = link.path.substringBefore('?')
    fun page(p: KlangPage) {
        if (p in offered) onPage(p)
        onSub(null)
    }
    when {
        path == LinkPaths.SOUND_ROOT -> onSub(null)
        path == LinkPaths.SOUND_BELL -> page(KlangPage.BELL)
        path == LinkPaths.SOUND_TONES -> page(KlangPage.TONES)
        path == LinkPaths.SOUND_SETS -> page(KlangPage.SETS)
        path == LinkPaths.SOUND_ARCHIVE -> page(KlangPage.ARCHIVE)
        path == LinkPaths.SOUND_ALL -> {
            page(KlangPage.TONES)
            onSub(SUB_ALL)
        }
        path == LinkPaths.SOUND_S6 -> {
            page(KlangPage.ARCHIVE)
            onSub(SUB_S6)
        }
        path.startsWith(LinkPaths.SOUND_SLOT) -> {
            val place = SoundPlace.entries.firstOrNull { it.name == path.removePrefix(LinkPaths.SOUND_SLOT) } ?: return
            page(if (place == SoundPlace.BELL || KlangPage.TONES !in offered) KlangPage.BELL else KlangPage.TONES)
            val step = if (link.query("step") == "overwrite") TonwahlStep.OVERWRITE else TonwahlStep.LIST
            onSheet(Sheets.slot(place, link.query("pick"), step))
        }
        path.startsWith(LinkPaths.SOUND_PLAN) -> {
            val id = path.removePrefix(LinkPaths.SOUND_PLAN)
            page(if (id == SoundPlan.SECURE) KlangPage.TONES else KlangPage.SETS)
            onSheet(Sheets.plan(id))
        }
    }
}

/** Klingel or Töne FAULT when a place is probably silent; Töne ATTENTION while a failed queue waits; RUNNING where a queue runs. */
private fun railBadges(places: List<PlaceView>, queue: SoundQueueState): Map<KlangPage, RailBadge> {
    val out = HashMap<KlangPage, RailBadge>()
    // The running dot sits where the steps can be followed: the bell row for the bell alone, else the board on Töne.
    val planPage = when (queue.plan?.id) {
        null -> null
        SoundPlan.slotId(SoundPlace.BELL) -> KlangPage.BELL
        else -> KlangPage.TONES
    }
    if (queue is SoundQueueState.Running && planPage != null) out[planPage] = RailBadge.RUNNING
    if (queue is SoundQueueState.Failed) out[KlangPage.TONES] = RailBadge.ATTENTION
    places.filter { it.content is PlaceContent.Silent }.forEach { v ->
        out[if (v.place == SoundPlace.BELL) KlangPage.BELL else KlangPage.TONES] = RailBadge.FAULT
    }
    return out
}

// --- Klingel ---------------------------------------------------------------------------------

/** Smallest size a fixed tone name may take on a tile before the tiles go two across. */
private const val MIN_TILE_SP = 16f

/** The tile name of [tone]: the place's own sound stands in for "Nebelhorn" once YABA knows what it holds. */
private fun toneName(tone: BellTone, slot: BellSlotRecord?, display: (BellSlotRecord) -> String): String =
    if (tone == BellTone.FOGHORN && slot != null) display(slot) else tone.label

/**
 * The tile emoji of [tone] (the owner asked for these, keep them): the Nebelhorn tile shows what the bell place holds
 * (soundEmoji: a bundled bell's own, a retired bell's, an S6 sound's), else the tone's own.
 */
internal fun toneEmoji(tone: BellTone, slot: BellSlotRecord?): String {
    if (tone != BellTone.FOGHORN || slot == null) return tone.emoji
    return soundEmoji(slot.bundledId, tone.code, null, slot.sourceTag, slot.name)
}

private fun LazyListScope.bellPage(
    vm: AppViewModel,
    state: BikeState,
    gate: BikeState,
    wide: Boolean,
    onOpenSlot: () -> Unit,
) {
    if (!state.isReady) {
        item(key = "b_connect") {
            Column(Modifier.padding(top = S3.s, bottom = S3.m)) {
                ConnectNotice(vm, state, stringResource(R.string.sound_connect_needed), heroBeside = wide)
            }
        }
    }
    item(key = "b_tones") {
        val slot by vm.bellSlot.collectAsStateWithLifecycle()
        val feedback = rememberCommandFeedback(vm.bike)
        val sending = rememberClipSendingOrUpload(vm, state)
        Column(Modifier.fillMaxWidth().padding(top = S3.s)) {
            SectionTitle(stringResource(R.string.sound_bell_title))
            Spacer(Modifier.height(S3.xs))
            Hint(stringResource(R.string.sound_bell_hint))
            if (FamilyGate.bellTones(gate)) {
                Spacer(Modifier.height(S3.m))
                BellTiles(vm, state, slot, sending, feedback)
            }
        }
    }
    if (FamilyGate.customBell(gate)) {
        item(key = "b_place") {
            val places by vm.places.collectAsStateWithLifecycle()
            val view = places.firstOrNull { it.place == SoundPlace.BELL } ?: return@item
            val playable = rememberBikePlayable(vm)
            val slotState by vm.bellSlotState.collectAsStateWithLifecycle()
            Column(Modifier.fillMaxWidth().padding(top = S3.m)) {
                Hairline()
                PlaceRow(
                    view = view,
                    name = placeNameOf(view),
                    now = rememberNowLine(view),
                    playEnabled = playable,
                    onPlayOnBike = { vm.playPlaceOnBike(SoundPlace.BELL) },
                    onOpen = onOpenSlot,
                    action = stringResource(R.string.soundlab_clip_replace),
                    actionDescription = stringResource(R.string.sound_custom_replace_cd, BellTone.FOGHORN.label),
                )
                Hairline()
                val content = view.content
                if (content is PlaceContent.Silent) {
                    BellSilentBlock(vm, view, content, slotState?.fallbackBellApplied == true, onOther = onOpenSlot)
                }
            }
        }
    }
}

/** True while any sound goes to the bike or the bell is being set: the tiles wait. */
@Composable
private fun rememberClipSendingOrUpload(vm: AppViewModel, state: BikeState): Boolean {
    val clip = dev.steven.s3control.ui.components.rememberClipSending(vm)
    val run by vm.soundRunState.collectAsStateWithLifecycle()
    return clip || state.upload != null || Op.UPLOAD in state.busy || run.running
}

/** One block for a probably silent bell place: what happened, resend, choose another. */
@Composable
private fun BellSilentBlock(vm: AppViewModel, view: PlaceView, content: PlaceContent.Silent, fallbackApplied: Boolean, onOther: () -> Unit) {
    val c = S3.colors
    val res = LocalContext.current.resources
    val item = content.interrupted
    val name = item?.let { soundDisplayName(it, res) } ?: placeNameOf(view)
    val block = dev.steven.s3control.ui.components.rememberSendBlock(vm) == null
    Column(Modifier.fillMaxWidth().padding(top = S3.m)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.foundation.Canvas(Modifier.width(6.dp).height(6.dp)) { drawCircle(c.signal) }
            Spacer(Modifier.width(S3.s))
            Text(stringResource(R.string.klang_bell_silent_title, name), style = S3.type.bodyStrong, color = c.paint)
        }
        Spacer(Modifier.height(S3.xs))
        val text = stringResource(R.string.klang_bell_silent_text) +
            if (fallbackApplied) " " + stringResource(R.string.klang_bell_silent_fallback, BellTone.BELL.label) else ""
        Text(text, style = S3.type.body, color = c.paint)
        Spacer(Modifier.height(S3.m))
        if (item != null) {
            QuietButton(
                stringResource(R.string.klang_bell_silent_resend, name),
                onClick = {
                    vm.sendPlan(SoundPlan(SoundPlan.slotId(SoundPlace.BELL), listOf(SlotChange(SoundPlace.BELL, SoundSource.Archived(item.id), item.name))))
                },
                enabled = block,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        UnderlinedAction(stringResource(R.string.klang_bell_silent_other), onClick = onOther)
    }
}

@Composable
private fun BellTiles(
    vm: AppViewModel,
    state: BikeState,
    slot: BellSlotRecord?,
    uploading: Boolean,
    feedback: CommandFeedback,
) {
    val c = S3.colors
    val res = LocalContext.current.resources
    val scope = rememberCoroutineScope()
    val setting = Op.BELL in state.busy
    val enabled = state.isReady && !uploading
    var pendingTone by remember { mutableStateOf<BellTone?>(null) }
    val current = state.bell
    val display: (BellSlotRecord) -> String = { soundDisplayName(it.name, it.sourceTag, res) }
    val customCaption = if (slot != null) {
        stringResource(R.string.sound_tone_custom_record, BellTone.FOGHORN.label)
    } else {
        stringResource(R.string.sound_tone_custom_option)
    }
    val canPlay = FamilyGate.soundboard(state)
    val playOnce: (BellTone) -> Unit = { tone ->
        if (canPlay) {
            feedback.run(BellArea, Op.SOUND) { vm.bike.play(Sound(tone.code, toneName(tone, slot, display), SoundGroup.HORN)) }
        }
    }
    // A tap sets the tone and, once the bike took it, plays it there once. The active tone just plays.
    val choose: (BellTone) -> Unit = { tone ->
        if (current == tone) {
            playOnce(tone)
        } else {
            pendingTone = tone
            feedback.run(BellArea, Op.BELL) { vm.bike.setBell(tone) }
            scope.launch {
                var seenBusy = false
                val end = withTimeoutOrNull(8_000) {
                    vm.bikeState.first { s ->
                        if (Op.BELL in s.busy) {
                            seenBusy = true
                            false
                        } else {
                            seenBusy || s.lastCommandError != null || s.bell == tone
                        }
                    }
                } ?: return@launch
                if (end.isReady && end.lastCommandError == null && end.bell == tone) playOnce(tone)
            }
        }
    }

    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val titleStyle = S3.type.title
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 8.dp
        val names = BellTone.entries.map { toneName(it, slot, display) }
        val custom = slot != null
        val fixedNames = BellTone.entries.filter { !(custom && it == BellTone.FOGHORN) }.map { it.label }
        fun roomPx(n: Int) = with(density) { ((maxWidth - gap * (n - 1)) / n - TilePadX * 2).roundToPx() }
        val across = remember(fixedNames, maxWidth, titleStyle, measurer, density) {
            val four = maxWidth >= 360.dp && fixedNames.all { name ->
                fitTileName(name, titleStyle, roomPx(4), measurer).style.fontSize.value >= MIN_TILE_SP
            }
            if (four) 4 else 2
        }
        val textPx = roomPx(across)
        val fits = remember(names, custom, textPx, titleStyle, measurer) {
            val each = names.map { fitTileName(it, titleStyle, textPx, measurer, minSize = 14.sp) }
            val fixed = BellTone.entries.indices.filter { !(custom && BellTone.entries[it] == BellTone.FOGHORN) }
            val shared = fixed.map { each[it] }.minBy { it.style.fontSize.value }
            val sharedLines = fixed.maxOf { each[it].maxLines }
            BellTone.entries.mapIndexed { i, tone ->
                val own = each[i]
                when {
                    custom && tone == BellTone.FOGHORN && own.style.fontSize.value < shared.style.fontSize.value -> own
                    custom && tone == BellTone.FOGHORN -> TileNameFit(shared.style, own.maxLines)
                    else -> TileNameFit(shared.style, sharedLines)
                }
            }
        }
        EvenTileGrid(columns = across, gap = gap, modifier = Modifier.fillMaxWidth().selectableGroup()) {
            BellTone.entries.forEachIndexed { i, tone ->
                BellToneTile(
                    name = names[i],
                    emoji = toneEmoji(tone, slot),
                    caption = if (tone == BellTone.FOGHORN) customCaption else null,
                    selected = current == tone,
                    busy = setting && pendingTone == tone,
                    enabled = enabled && !setting,
                    onClick = { choose(tone) },
                    nameFit = fits[i],
                )
            }
        }
    }

    val note = when {
        setting -> pendingTone?.let { stringResource(R.string.sound_bell_switching, toneName(it, slot, display)) }
        state.isReady && current == null -> stringResource(R.string.sound_bell_unknown)
        state.isReady && current != null -> stringResource(R.string.sound_bell_plays, toneName(current, slot, display))
        else -> null
    }
    if (note != null) {
        Spacer(Modifier.height(S3.m))
        Hint(note, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    feedback.errorFor(BellArea, state.lastCommandError)?.let {
        Spacer(Modifier.height(S3.s))
        Hint(it, color = c.signal)
    }
}

/**
 * Tiles [columns] across, each as tall as the tallest of them: the slot tile's caption or a name on two lines
 * makes the whole grid taller, not one row of a 2 x 2 grid. Children get fixed constraints.
 */
@Composable
private fun EvenTileGrid(columns: Int, gap: Dp, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        val gapPx = gap.roundToPx()
        val width = constraints.maxWidth
        val inner = (width - gapPx * (columns - 1)).coerceAtLeast(0)
        fun left(col: Int) = inner * col / columns + gapPx * col
        fun tileWidth(col: Int) = inner * (col + 1) / columns - inner * col / columns
        val tileHeight = measurables.withIndex().maxOfOrNull { (i, m) -> m.minIntrinsicHeight(tileWidth(i % columns)) } ?: 0
        val placeables = measurables.mapIndexed { i, m -> m.measure(Constraints.fixed(tileWidth(i % columns), tileHeight)) }
        val rows = (placeables.size + columns - 1) / columns
        layout(width, rows * tileHeight + (rows - 1).coerceAtLeast(0) * gapPx) {
            placeables.forEachIndexed { i, p -> p.placeRelative(left(i % columns), (i / columns) * (tileHeight + gapPx)) }
        }
    }
}

// --- Töne ------------------------------------------------------------------------------------

/** The name of the Klangbild a set id stands for. */
@Composable
private fun setName(setId: String): String = when (setId) {
    SoundPlan.S6 -> stringResource(R.string.sets_s6_name)
    SoundSetFamily.CRYSTAL.id -> stringResource(R.string.sets_crystal_name)
    SoundSetFamily.ANALOG.id -> stringResource(R.string.sets_analog_name)
    SoundSetFamily.GRACHT.id -> stringResource(R.string.sets_brass_name)
    else -> setId
}

/** How many places a set covers (S6 from its picks, a YABA set five). */
private fun setCovers(setId: String, pack: Int): Int = if (setId == SoundPlan.S6) pack else 5

@Composable
private fun TonesStatus(places: List<PlaceView>, s6Covers: Int) {
    val c = S3.colors
    val silent = places.any { it.content is PlaceContent.Silent }
    val factory = places.count { Places.holdsFactory(it) }
    // A place "Werkstöne zurückholen" sent back is a factory tone, not part of a Klangbild.
    val bySet = places.filter { !Places.holdsFactory(it) }
        .mapNotNull { (it.content as? PlaceContent.Yaba)?.setId }.groupingBy { it }.eachCount()
    val set = bySet.entries.maxByOrNull { it.value }?.takeIf { (id, n) -> n * 2 >= setCovers(id, s6Covers) }
    val text = when {
        silent -> stringResource(R.string.klang_tones_status_silent)
        factory == places.size -> stringResource(R.string.klang_tones_status_factory)
        set != null -> stringResource(R.string.klang_tones_status_set, setName(set.key), set.value, setCovers(set.key, s6Covers))
        else -> {
            val own = places.size - factory
            stringResource(
                R.string.klang_tones_status_mixed,
                pluralStringResource(R.plurals.klang_tones_own, own, own),
                pluralStringResource(R.plurals.klang_tones_factory_n, factory, factory),
            )
        }
    }
    Text(
        text,
        style = S3.type.body,
        color = if (silent) c.signal else c.paint,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

private fun LazyListScope.tonesPage(
    vm: AppViewModel,
    state: BikeState,
    wide: Boolean,
    places: List<PlaceView>,
    hasPack: Boolean,
    onOpenSlot: (SoundPlace) -> Unit,
    onPlan: (String) -> Unit,
    onAll: () -> Unit,
) {
    if (!state.isReady) {
        item(key = "t_connect") {
            Column(Modifier.padding(top = S3.s, bottom = S3.m)) {
                ConnectNotice(vm, state, stringResource(R.string.sound_connect_needed), heroBeside = wide)
            }
        }
    }
    if (places.isEmpty()) return
    item(key = "t_failed") { QueueFailedBlock(vm) }
    item(key = "t_status") {
        val pack by vm.s6Catalog.collectAsStateWithLifecycle()
        val s6Plan = remember(pack) { SoundPlans.s6(pack) }
        val s6Covers = s6Plan?.changes?.size ?: 6
        // By the file itself too: an S6 set sent by YABA 1.1.5 has no set id, and the button would offer it again.
        val allS6 = s6Plan != null && SoundPlans.holding(s6Plan, places) >= s6Covers
        val queue by vm.soundQueue.collectAsStateWithLifecycle()
        Column(Modifier.fillMaxWidth().padding(top = S3.s)) {
            TonesStatus(places, s6Covers)
            // "Sind die Originale jetzt weg?" in words, with the board's dots: the legend sits right here, not under it.
            if (!wide) {
                Spacer(Modifier.height(S3.xs))
                FactoryCounts(places)
            }
            // One BigButton per page: while a failed plan waits, "Rest senden" above is the one.
            if (hasPack && s6Plan != null && !allS6 && state.family != BikeFamily.S2 && queue !is SoundQueueState.Failed) {
                Spacer(Modifier.height(S3.m))
                BigButton(stringResource(R.string.klang_s6_all), onClick = { onPlan(SoundPlan.S6) })
            }
        }
    }
    if (!wide) {
        item(key = "t_board_title") {
            val playable = rememberBikePlayable(vm)
            val queue by vm.soundQueue.collectAsStateWithLifecycle()
            val run by vm.soundRunState.collectAsStateWithLifecycle()
            Column(Modifier.fillMaxWidth().padding(top = S3.l)) {
                SoundSubTitle(stringResource(R.string.klang_tones_title))
                Spacer(Modifier.height(S3.xs))
                if (!playable) {
                    // While a transfer or a recording runs the bike plays nothing else; otherwise it is the link or riding.
                    val busy = queue is SoundQueueState.Running || run.running
                    Hint(stringResource(if (busy) R.string.sound_board_quiet else R.string.klang_play_bike_blocked))
                } else {
                    // What the ▷ at each row does, with the glyph itself (no font triangle, no emoji).
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        dev.steven.s3control.ui.components.PlayGlyph(false, Modifier.width(12.dp), enabled = true)
                        Spacer(Modifier.width(6.dp))
                        Hint(stringResource(R.string.klang_play_bike_hint))
                    }
                }
                Spacer(Modifier.height(S3.xs))
            }
        }
        places.forEach { view ->
            item(key = "t_${view.place.name}") {
                val playable = rememberBikePlayable(vm)
                Column(Modifier.fillMaxWidth()) {
                    Hairline()
                    PlaceRow(
                        view = view,
                        name = placeNameOf(view),
                        now = rememberNowLine(view),
                        playEnabled = playable,
                        onPlayOnBike = { vm.playPlaceOnBike(view.place) },
                        onOpen = { onOpenSlot(view.place) },
                        // 52 dp: the captions now say in words whether the factory tone can come back.
                        compact = true,
                    )
                }
            }
        }
    }
    item(key = "t_entries") {
        val unsecured = SoundPlans.secure(places).size
        Column(Modifier.fillMaxWidth().padding(top = S3.l)) {
            EntryRow(
                title = stringResource(R.string.klang_entry_secure),
                onClick = { onPlan(SoundPlan.SECURE) },
                summary = if (unsecured > 0) pluralStringResource(R.plurals.klang_entry_secure_summary, unsecured, unsecured)
                else stringResource(R.string.klang_entry_secure_all),
                summaryColor = if (unsecured > 0) S3.colors.lamp else S3.colors.fog,
            )
            EntryRow(
                title = stringResource(R.string.klang_entry_all),
                onClick = onAll,
                summary = stringResource(R.string.klang_entry_all_summary),
            )
            Hairline()
        }
    }
}

/**
 * A failed plan that waits (the rail's ATTENTION on Töne): which sound did not arrive and what the place holds now,
 * „Rest senden“ and „Später“. The same lines as in the sheet that started it.
 */
@Composable
private fun QueueFailedBlock(vm: AppViewModel) {
    val c = S3.colors
    val queue by vm.soundQueue.collectAsStateWithLifecycle()
    val failed = queue as? SoundQueueState.Failed ?: return
    val step = failed.steps.getOrNull(failed.index) ?: return
    val state = step.state as? dev.steven.s3control.audio.StepState.Failed
    val block = dev.steven.s3control.ui.components.rememberSendBlock(vm)
    Column(Modifier.fillMaxWidth().padding(top = S3.s, bottom = S3.m)) {
        Text(
            dev.steven.s3control.ui.components.queueFailedText(failed),
            style = S3.type.body,
            color = c.signal,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        dev.steven.s3control.ui.components.queueFailDetail(state?.detail)?.let { Hint(it) }
        Spacer(Modifier.height(S3.m))
        BigButton(stringResource(R.string.klang_plan_resume), onClick = { vm.resumeQueue() }, enabled = block == null)
        dev.steven.s3control.ui.components.sendBlockRes(block)?.let { Hint(stringResource(it), Modifier.padding(top = S3.xs)) }
        UnderlinedAction(stringResource(R.string.klang_plan_later), onClick = { vm.dismissQueue() })
    }
}

// --- Shared ----------------------------------------------------------------------------------

/** Whether a line of [text] that ends at [end] (exclusive) ends between words: after a space, a hyphen or a ZWSP. */
internal fun endsCleanly(text: String, end: Int): Boolean {
    if (end <= 0 || end >= text.length) return true
    val last = text[end - 1]
    return last.isWhitespace() || last == '-' || last == '​'
}

