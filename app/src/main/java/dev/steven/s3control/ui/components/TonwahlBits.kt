package dev.steven.s3control.ui.components

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.audio.ArchiveItem
import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.BellConverter
import dev.steven.s3control.audio.BundledBell
import dev.steven.s3control.audio.BundledS6
import dev.steven.s3control.audio.BundledS6Sound
import dev.steven.s3control.audio.CandidateClips
import dev.steven.s3control.audio.Clip
import dev.steven.s3control.audio.ClipJobs
import dev.steven.s3control.audio.CopySource
import dev.steven.s3control.audio.FactoryCopy
import dev.steven.s3control.audio.PlaceContent
import dev.steven.s3control.audio.PlaceView
import dev.steven.s3control.audio.Places
import dev.steven.s3control.audio.SlotChange
import dev.steven.s3control.audio.SlotCheck
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.SoundPlan
import dev.steven.s3control.audio.SoundPlans
import dev.steven.s3control.audio.SoundQueueState
import dev.steven.s3control.audio.SoundSetFamily
import dev.steven.s3control.audio.SoundSource
import dev.steven.s3control.audio.StepState
import dev.steven.s3control.audio.VmSound
import dev.steven.s3control.audio.loadSoundSource
import dev.steven.s3control.audio.plan
import dev.steven.s3control.audio.s6Category
import dev.steven.s3control.audio.soundDisplayName
import dev.steven.s3control.audio.soundEmoji
import dev.steven.s3control.ble.LabProtocol
import dev.steven.s3control.ble.SoundSendBlock
import dev.steven.s3control.ui.theme.S3
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Tonwahl (UX 1.2 sections 6.6 and 6.7): one sheet per place to change it. A tap on a candidate selects it and plays it on
 * the phone; the send button stays pinned at the bottom; a factory tone without an exact copy is never overwritten
 * without the overwrite step, which replaces the list inside the sheet while "Am Handy" and "Am Bike" stay at the top,
 * so the factory tone can be heard one last time. Progress, done and failure stay in the sheet; closing it never stops
 * the queue.
 */

enum class TonwahlStep { LIST, OVERWRITE }

/** The groups of the candidate list, in their fixed order. */
internal enum class CandGroup { SUGGEST, S6, YABA, ARCHIVE, FILE }

/** One sound Tonwahl offers for a place. [key]: s6:<id>, bell:<BundledBell>, synth:<family>, archive:<id>, factory, file:<uri>. */
@Immutable
internal class Candidate(
    val key: String,
    val group: CandGroup,
    val emoji: String,
    val name: String,
    val tag: String,
    val seconds: Float?,
    val wave: IntArray?,
    val unfit: String?,
    val source: SoundSource,
    val storedName: String,
    /** CRC-32 of the file as it would go to the bike, when known without converting. */
    val crc: Long?,
    val s6: BundledS6Sound? = null,
    val bell: BundledBell? = null,
    val item: ArchiveItem? = null,
    val family: SoundSetFamily? = null,
)

/** The display name of a Klangbild family ("Gracht" is shown as „Messing“, BRAND: no Amsterdam costume). */
@Composable
internal fun familyName(family: SoundSetFamily): String = stringResource(
    when (family) {
        SoundSetFamily.CRYSTAL -> R.string.sets_crystal_name
        SoundSetFamily.ANALOG -> R.string.sets_analog_name
        SoundSetFamily.GRACHT -> R.string.sets_brass_name
    },
)

/** The moment a place plays (the sheet's lead). */
internal fun placeMomentRes(place: SoundPlace): Int = when (place) {
    SoundPlace.BELL -> R.string.klang_moment_bell
    SoundPlace.LOCK -> R.string.klang_moment_lock
    SoundPlace.UNLOCK -> R.string.klang_moment_unlock
    SoundPlace.STARTUP -> R.string.klang_moment_startup
    SoundPlace.SHUTDOWN -> R.string.klang_moment_shutdown
    SoundPlace.CHARGING -> R.string.klang_moment_charging
}

internal fun placeDoneRes(place: SoundPlace): Int = when (place) {
    SoundPlace.BELL -> R.string.klang_done_bell
    SoundPlace.LOCK -> R.string.klang_done_lock
    SoundPlace.UNLOCK -> R.string.klang_done_unlock
    SoundPlace.STARTUP -> R.string.klang_done_startup
    SoundPlace.SHUTDOWN -> R.string.klang_done_shutdown
    SoundPlace.CHARGING -> R.string.klang_done_charging
}

/** Why a send waits now, as the existing sentence; null when it may go. */
internal fun sendBlockRes(block: SoundSendBlock?): Int? = when (block) {
    null -> null
    SoundSendBlock.NOT_CONNECTED -> R.string.sound_custom_connect_first
    SoundSendBlock.GUARD_ACTIVE -> R.string.guard_core_error_active
    SoundSendBlock.MOVING, SoundSendBlock.BUTTON_HELD -> R.string.sound_send_standstill
    SoundSendBlock.TRANSFER_RUNNING, SoundSendBlock.RECORDING_RUNNING -> R.string.sound_custom_wait_transfer
}

/** The technical guards for a send from the UI: the queue checks them again before every transfer. */
@Composable
internal fun rememberSendBlock(vm: AppViewModel): SoundSendBlock? {
    val s by vm.bikeState.collectAsStateWithLifecycle()
    val guard by vm.guardState.collectAsStateWithLifecycle()
    val run by vm.soundRunState.collectAsStateWithLifecycle()
    val queue by vm.soundQueue.collectAsStateWithLifecycle()
    return LabProtocol.soundSendBlock(
        state = s,
        guardActive = guard.active,
        otherTransfer = queue is SoundQueueState.Running,
        recording = run.running,
    )
}

/** True when the microphone may be used (asked elsewhere with the system dialog). */
internal fun micGranted(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

/** The picked file's name without its extension ("ufo.mp3" is "ufo"). */
internal fun pickedName(context: Context, uri: Uri, fallback: String): String {
    val name = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
    }.getOrNull()
    return name?.takeIf { it.isNotBlank() }?.substringBeforeLast('.')?.ifBlank { null }
        ?: uri.lastPathSegment?.substringAfterLast('/')
        ?: fallback
}

/** A file the phone can play for [clip] (VM_SOUND), kept in the cache under [key]. */
internal suspend fun clipPreviewFile(context: Context, key: String, clip: Clip): File = withContext(Dispatchers.IO) {
    val dir = File(context.cacheDir, "klang_preview").apply { mkdirs() }
    val f = File(dir, "p_${key.hashCode().toUInt()}.vms")
    if (!f.isFile || f.length() != clip.bytes.size.toLong()) f.writeBytes(clip.bytes)
    f
}

/** A synthesised Klangbild tone for [place], in memory (milliseconds; nothing is stored until it is sent). */
internal fun synthClip(family: SoundSetFamily, place: SoundPlace, name: String): Clip? {
    if (place == SoundPlace.CHARGING) return null
    val set = family.synthesize(name, name, slotLabel = { name })
    return if (place == SoundPlace.BELL) set.bell else set.slots[place.clip]
}

/**
 * Plays [cand] on the phone through [preview], with the Klangrohr told what plays. Some candidates load first (a file
 * from the pack, a synthesised tone): [token] is the request this play belongs to, and when a newer request or
 * [BellPreview.stop] came meanwhile (another row tapped, the sheet closed) nothing is played. A candidate that cannot
 * be loaded is marked as failed at its row.
 */
internal suspend fun playCandidate(context: Context, preview: BellPreview, cand: Candidate, token: Int = preview.newRequest()) {
    val app = context.applicationContext
    val bell = cand.bell
    if (bell != null) {
        if (preview.isCurrent(token)) preview.play(bell, cand.name, cand.wave)
        return
    }
    val found: Pair<File, Boolean>? = withContext(Dispatchers.IO) {
        when {
            cand.s6 != null -> BundledS6.previewFile(app, cand.s6.id)?.let { it to true }
            cand.item != null -> cand.item.file to cand.item.isVmSound
            cand.source is SoundSource.Factory -> {
                val copy = (cand.source as SoundSource.Factory).copy
                copy.item?.let { it.file to it.isVmSound } ?: copy.pack?.let { p -> BundledS6.previewFile(app, p.id)?.let { it to true } }
            }
            cand.family != null -> null
            else -> null
        }
    }
    val file: Pair<File, Boolean> = found ?: run {
        val clip = when (val s = cand.source) {
            is SoundSource.Synth -> withContext(Dispatchers.Default) { synthClip(s.family, s.place, cand.name) }
            is SoundSource.Picked -> CandidateClips.get(s.uri.toString())
            else -> null
        }
        if (clip == null) {
            if (preview.isCurrent(token)) preview.markFailed(cand.key)
            return
        }
        clipPreviewFile(app, cand.key, clip) to true
    }
    if (preview.isCurrent(token)) preview.playFile(cand.key, file.first, file.second, cand.name, cand.wave)
}

/**
 * A tap on a single candidate: stops it when it plays, else ends whatever runs (a sequence too) and plays it. The
 * request token is taken here, at the tap, so a stop that follows (the sheet closes) outdates it before it has loaded.
 */
internal fun BellPreview.tapCandidate(context: Context, cand: Candidate) {
    val wasPlaying = isPlaying(cand)
    stop()
    if (wasPlaying) return
    val token = newRequest()
    scope.launch(Dispatchers.Main) { runCatching { playCandidate(context, this@tapCandidate, cand, token) } }
}

/** Whether [cand] is playing in [preview] right now. */
internal fun BellPreview.isPlaying(cand: Candidate): Boolean =
    if (cand.bell != null) playing == cand.bell else playingFileId == cand.key

/** A playing state that stays at least [minMs] (a 0,2 s tone is seen to play). */
@Composable
internal fun rememberMinVisible(on: Boolean, minMs: Long = 600L): Boolean {
    var shown by remember { mutableStateOf(on) }
    LaunchedEffect(on) {
        if (on) {
            shown = true
        } else if (shown) {
            delay(minMs)
            shown = false
        }
    }
    return on || shown
}

/** How a prepared candidate stands: converting, ready (with the clip) or failed. */
private sealed interface Prep {
    data object None : Prep
    data object Loading : Prep
    class Ready(val clip: Clip, val crc: Long) : Prep
    class Failed(val message: String) : Prep
}

private const val KEY_FACTORY = "factory"

/**
 * Builds the candidate list for [place] (pure apart from string lookups done by the caller): Vorschläge, S6-Töne, Von
 * YABA, Aus dem Archiv, Eigene Datei (picked files go to the top of Vorschläge).
 */
@Composable
private fun rememberCandidates(
    vm: AppViewModel,
    view: PlaceView,
    picked: List<Pair<String, String>>,
): List<Candidate> {
    val res = LocalContext.current.resources
    val locale = appLocale()
    val pack by vm.s6Catalog.collectAsStateWithLifecycle()
    val items by vm.archiveItems.collectAsStateWithLifecycle()
    val facts = rememberBundledBellFacts()
    val place = view.place
    val familyNames = SoundSetFamily.entries.associateWith { familyName(it) }
    val synthWaves by produceState(emptyMap<SoundSetFamily, Pair<Float, IntArray>>(), place) {
        value = withContext(Dispatchers.Default) {
            SoundSetFamily.entries.mapNotNull { f ->
                synthClip(f, place, f.id)?.let { f to (it.seconds to VmSound.waveformColumns(it.bytes, BELL_WAVE_COLUMNS)) }
            }.toMap()
        }
    }
    val tagS6 = stringResource(R.string.klang_tag_s6)
    val tagS3 = stringResource(R.string.klang_tag_s3)
    val tagYaba = stringResource(R.string.klang_tag_yaba)
    val tagFile = stringResource(R.string.klang_tag_file)
    val unfitLong = stringResource(R.string.klang_unfit_long)
    val unfitBig = stringResource(R.string.klang_unfit_big)
    val archiveTags = mapOf(
        ArchiveKind.RECORDED to stringResource(R.string.klang_tag_recorded),
        ArchiveKind.DUMP to stringResource(R.string.klang_tag_dump),
        ArchiveKind.SENT to stringResource(R.string.klang_tag_sent),
        ArchiveKind.IMPORTED to stringResource(R.string.klang_tag_imported),
    )
    val fileFallback = stringResource(R.string.sound_audio_file)
    // Keyed on what the place holds, not on its queue step: a running transfer changes the step on every block, and
    // the list of some 80 candidates would be rebuilt each time.
    val held = view.copy(step = null)
    return remember(held, pack, items, facts, synthWaves, picked, locale, familyNames) {
        val bellPlace = place == SoundPlace.BELL
        fun s6Unfit(s: BundledS6Sound): String? = when {
            s.bytes > VmSound.MAX_UPLOAD_BYTES -> unfitBig
            bellPlace && s.seconds > BellConverter.MAX_SECONDS + 0.05f -> unfitLong
            else -> null
        }
        fun s6Cand(s: BundledS6Sound, group: CandGroup) = Candidate(
            key = "s6:${s.id}",
            group = group,
            emoji = s.emoji,
            name = soundDisplayName(s.name, s.sourceTag, res),
            tag = if (s.s3Original) tagS3 else tagS6,
            seconds = s.seconds,
            wave = s.wave24,
            unfit = s6Unfit(s),
            source = SoundSource.S6(s),
            storedName = s.name,
            crc = s.crc,
            s6 = s,
        )
        fun synthCand(f: SoundSetFamily, group: CandGroup): Candidate? {
            val (sec, wave) = synthWaves[f] ?: return null
            val name = familyNames.getValue(f)
            return Candidate(
                key = "synth:${f.id}", group = group, emoji = factoryEmojiFor(place), name = name, tag = tagYaba,
                seconds = sec, wave = wave, unfit = null, source = SoundSource.Synth(f, place), storedName = name, crc = null,
                family = f,
            )
        }
        fun copyCand(copy: FactoryCopy): Candidate {
            val item = copy.item
            val p = copy.pack
            val name = when {
                item != null -> soundDisplayName(item, res)
                p != null -> soundDisplayName(p.name, p.sourceTag, res)
                else -> ""
            }
            val tag = when (copy.source) {
                CopySource.DUMP -> archiveTags.getValue(ArchiveKind.DUMP)
                CopySource.PACK -> tagS3
                CopySource.RECORDED -> archiveTags.getValue(ArchiveKind.RECORDED)
            }
            return Candidate(
                key = KEY_FACTORY, group = CandGroup.SUGGEST, emoji = factoryEmojiFor(place), name = name, tag = tag,
                seconds = item?.seconds ?: p?.seconds, wave = item?.wave24 ?: p?.wave24, unfit = null,
                source = SoundSource.Factory(copy), storedName = item?.name ?: p?.name ?: name,
                crc = (item?.id ?: p?.id)?.toLongOrNull(16),
            )
        }
        val out = ArrayList<Candidate>()
        // Vorschläge: files just picked, two S6 sounds made for this place, the factory tone (copy or S3 original).
        picked.forEach { (uri, name) ->
            val clip = CandidateClips.get(uri)
            out += Candidate(
                key = "file:$uri", group = CandGroup.SUGGEST, emoji = soundEmoji(null, place.soundId, null, null, name),
                name = name.ifBlank { fileFallback }, tag = tagFile, seconds = clip?.seconds,
                wave = clip?.let { VmSound.waveformColumns(it.bytes, BELL_WAVE_COLUMNS) },
                unfit = null, source = SoundSource.Picked(Uri.parse(uri), name), storedName = name,
                crc = clip?.let { VmSound.crcId(it.bytes).toLongOrNull(16) },
            )
        }
        val featured = if (pack.isEmpty()) emptyList() else {
            val (f, _) = BundledS6.splitForTarget(pack, if (bellPlace) dev.steven.s3control.audio.ClipSlot.BELL_SOUND_ID else place.soundId)
            f.filter { !it.s3Original }.take(2)
        }
        featured.forEach { out += s6Cand(it, CandGroup.SUGGEST) }
        val copy = view.copy ?: Places.packOriginal(place, pack)?.let { FactoryCopy(CopySource.PACK, null, it, 0L) }
        val holdsFactory = view.content is PlaceContent.Factory
        if (copy != null && !holdsFactory) out += copyCand(copy)
        if (featured.isEmpty()) {
            // Without the pack the suggestions are YABA's own tones for this place.
            SoundSetFamily.entries.take(2).mapNotNull { synthCand(it, CandGroup.SUGGEST) }.forEach { out += it }
            if (place == SoundPlace.CHARGING) BundledBell.entries.take(2).forEach { b ->
                out += bellCand(b, CandGroup.SUGGEST, res.getString(b.nameRes), facts[b], tagYaba, place)
            }
        }
        // S6-Töne by category (a suggestion stands in its group too; both rows select the same sound).
        pack.sortedWith(compareBy({ s6Category(it.shortName).ordinal }, { it.shortName })).forEach { s ->
            out += s6Cand(s, CandGroup.S6)
        }
        // Von YABA: the Klangbild tones for this place, then the ten bundled bells.
        SoundSetFamily.entries.mapNotNull { synthCand(it, CandGroup.YABA) }.forEach { out += it }
        BundledBell.entries.forEach { b ->
            out += bellCand(b, CandGroup.YABA, res.getString(b.nameRes), facts[b], tagYaba, place)
        }
        // Aus dem Archiv: what was sent to this place first, then everything else, newest first.
        val sentHere = { i: ArchiveItem -> i.soundId == place.soundId && i.kind == ArchiveKind.SENT }
        items.sortedWith(compareByDescending<ArchiveItem> { sentHere(it) }.thenByDescending { maxOf(it.lastSentAt, it.firstSeenAt) })
            .forEach { item ->
                val unfit = when {
                    item.isVmSound && item.fitsUploadSlot && bellPlace && item.seconds > BellConverter.MAX_SECONDS + 0.05f -> unfitLong
                    else -> null
                }
                out += Candidate(
                    key = "archive:${item.id}", group = CandGroup.ARCHIVE, emoji = soundEmoji(item),
                    name = soundDisplayName(item, res), tag = archiveTags[item.kind] ?: tagYaba,
                    seconds = item.seconds, wave = item.wave24, unfit = unfit, source = SoundSource.Archived(item.id),
                    storedName = item.name, crc = item.id.toLongOrNull(16), item = item,
                )
            }
        out
    }
}

private fun factoryEmojiFor(place: SoundPlace): String = dev.steven.s3control.audio.factoryEmoji(place)

/** [this] candidate standing in [group] as well (a suggestion stands in its own group too; both select the same). */
private fun Candidate.inGroup(group: CandGroup) = Candidate(
    key = key, group = group, emoji = emoji, name = name, tag = tag, seconds = seconds, wave = wave, unfit = unfit,
    source = source, storedName = storedName, crc = crc, s6 = s6, bell = bell, item = item, family = family,
)

/** How long what [view]'s place holds plays, as far as YABA knows; 1,5 s when it does not. */
private fun placeSeconds(view: PlaceView): Float =
    placeItem(view)?.seconds ?: view.copy?.item?.seconds ?: view.copy?.pack?.seconds ?: 1.5f

private fun bellCand(b: BundledBell, group: CandGroup, name: String, facts: BundledBellFacts?, tag: String, place: SoundPlace) =
    Candidate(
        key = "bell:${b.name}", group = group, emoji = b.emoji, name = name, tag = tag, seconds = facts?.seconds,
        wave = facts?.wave?.columns, unfit = null, source = SoundSource.Bundled(b), storedName = name, crc = null, bell = b,
    )

/**
 * Tonwahl for [place]. [preselect]: a candidate key to select at once (the archive's „An einen Platz senden“, a link).
 * [step]: OVERWRITE only for demo links; otherwise the step follows the send check. [wide]: the inner screen's right
 * pane (the hero tube on the left carries the transfer, so the bar shows no Klangrohr).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SlotPickSheet(
    vm: AppViewModel,
    place: SoundPlace,
    onDismiss: () -> Unit,
    preselect: String? = null,
    step: TonwahlStep = TonwahlStep.LIST,
    wide: Boolean = false,
    preview: BellPreview = rememberBellPreview(),
) {
    val c = S3.colors
    val context = LocalContext.current
    val app = context.applicationContext
    val res = context.resources
    val locale = appLocale()
    val places by vm.places.collectAsStateWithLifecycle()
    val queue by vm.soundQueue.collectAsStateWithLifecycle()
    val run by vm.soundRunState.collectAsStateWithLifecycle()
    val pack by vm.s6Catalog.collectAsStateWithLifecycle()
    val view = places.firstOrNull { it.place == place } ?: return
    val playable = rememberBikePlayable(vm)
    val block = rememberSendBlock(vm)
    val placeTitle = stringResource(placeNameRes(place))

    var selectedKey by rememberSaveable(place) { mutableStateOf(preselect) }
    var stepNow by rememberSaveable(place) { mutableStateOf(step) }
    var startedHere by rememberSaveable(place) { mutableStateOf(false) }
    var pickedRaw by rememberSaveable(place) { mutableStateOf("") }
    // Vorschläge stands open; a preselected sound stands at its top (below), so no other group needs to open.
    var openGroups by rememberSaveable(place) { mutableStateOf(CandGroup.SUGGEST.name) }
    var pickError by remember { mutableStateOf<String?>(null) }
    var converting by remember { mutableStateOf(false) }
    val picked = remember(pickedRaw) {
        pickedRaw.split('\n').filter { it.isNotBlank() }.map { it.substringBefore('\t') to it.substringAfter('\t', "") }
    }
    val listed = rememberCandidates(vm, view, picked)
    // A sound chosen elsewhere (the archive, the S6 page, a link) stands at the top of Vorschläge, selected, wherever
    // its own group is: the owner sees what he chose and can hear it again before sending.
    val candidates = remember(listed, preselect) {
        val pre = preselect ?: return@remember listed
        if (listed.any { it.key == pre && it.group == CandGroup.SUGGEST }) return@remember listed
        val own = listed.firstOrNull { it.key == pre } ?: return@remember listed
        listOf(own.inGroup(CandGroup.SUGGEST)) + listed
    }
    val selected = candidates.firstOrNull { it.key == selectedKey }
    val listState = rememberLazyListState()
    // The overwrite step is one item in the same list: with its own state the candidate list keeps its place, and
    // "Zurück zur Auswahl" shows the sound that was chosen.
    val overState = rememberLazyListState()

    // The selected candidate in the bike's format (facts, the SAME check), loaded in the app's scope.
    var prep by remember { mutableStateOf<Prep>(Prep.None) }
    LaunchedEffect(selected?.key, selected?.crc) {
        val cand = selected ?: run { prep = Prep.None; return@LaunchedEffect }
        prep = Prep.Loading
        val change = SlotChange(place, cand.source, cand.storedName)
        val deferred = vm.appScope.async { runCatching { loadSoundSource(app, vm.soundArchive, change) } }
        prep = try {
            deferred.await().fold(
                onSuccess = { Prep.Ready(it, VmSound.crcId(it.bytes).toLong(16)) },
                onFailure = { e ->
                    if (e is CancellationException) Prep.None else Prep.Failed(e.message ?: res.getString(R.string.core_bell_cannot_open))
                },
            )
        } catch (e: CancellationException) {
            throw e
        }
    }

    val ourQueue = queue.plan?.id == SoundPlan.slotId(place) &&
        (queue is SoundQueueState.Running || startedHere || queue is SoundQueueState.Failed)

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val name = pickedName(context, uri, res.getString(R.string.sound_audio_file))
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        converting = true
        pickError = null
        vm.appScope.launch {
            val result = runCatching { ClipJobs.loadPicked(app, uri, name) }
            withContext(Dispatchers.Main) {
                converting = false
                result.fold(
                    onSuccess = { clip ->
                        CandidateClips.put(uri.toString(), clip)
                        pickedRaw = (listOf("$uri\t$name") + picked.map { "${it.first}\t${it.second}" }).distinct().joinToString("\n")
                        selectedKey = "file:$uri"
                        openGroups = (openGroups.split(',') + CandGroup.SUGGEST.name).distinct().joinToString(",")
                        // The new sound stands first in Vorschläge; the file row it came from is the list's last.
                        listState.requestScrollToItem(0)
                    },
                    onFailure = { e -> if (e !is CancellationException) pickError = e.message ?: res.getString(R.string.archive_import_failed) },
                )
            }
        }
    }

    var pendingRecord by remember { mutableStateOf<(() -> Unit)?>(null) }
    // The microphone was refused: the record buttons say why they do nothing, until it is allowed.
    var micDenied by remember { mutableStateOf(false) }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val go = pendingRecord
        pendingRecord = null
        micDenied = !granted
        if (granted) go?.invoke()
    }
    fun withMic(action: () -> Unit) {
        if (micGranted(context)) { micDenied = false; action() } else {
            pendingRecord = action
            runCatching { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        }
    }

    val change = selected?.let { SlotChange(place, it.source, it.storedName) }
    val ready = prep as? Prep.Ready
    val packCrc = Places.packOriginal(place, pack)?.crc
    val check = if (change != null) SoundPlans.check(change, view, ready?.crc ?: selected?.crc, packCrc) else null

    fun send(recordFirst: Boolean) {
        val ch = change ?: return
        preview.stop()
        startedHere = true
        stepNow = TonwahlStep.LIST
        vm.sendPlan(SoundPlan(SoundPlan.slotId(place), listOf(ch)), if (recordFirst) setOf(place) else emptySet())
    }

    val closeSheet = {
        preview.stop()
        if (startedHere && queue is SoundQueueState.Done) vm.dismissQueue()
        onDismiss()
    }

    YabaSheet(
        title = placeTitle,
        onDismiss = closeSheet,
        lead = stringResource(placeMomentRes(place)),
        listState = if (stepNow == TonwahlStep.OVERWRITE && !ourQueue) overState else listState,
        header = {
            TonwahlHeader(
                vm = vm,
                view = view,
                preview = preview,
                playable = playable,
                recording = run.running,
                onRecordNow = { withMic { preview.stop(); vm.soundRunner.recordSingle(place.soundId) } },
                showUnsecured = !(stepNow == TonwahlStep.OVERWRITE && !ourQueue),
                micDenied = micDenied,
            )
        },
        bottomBar = {
            if (stepNow == TonwahlStep.OVERWRITE && !ourQueue) {
                OverwriteBar(
                    newName = selected?.name,
                    check = check,
                    canRecord = playable && block == null,
                    micDenied = micDenied,
                    onRecordFirst = { withMic { send(recordFirst = true) } },
                    onReplace = { send(recordFirst = false) },
                    onBack = { stepNow = TonwahlStep.LIST },
                )
            } else {
                SendBar(
                    vm = vm,
                    place = place,
                    placeName = placeTitle,
                    view = view,
                    wide = wide,
                    queue = queue.takeIf { ourQueue },
                    selected = selected,
                    prep = prep,
                    check = check,
                    block = block,
                    otherQueue = queue is SoundQueueState.Running && !ourQueue,
                    locale = locale,
                    onSend = {
                        val now = check
                        when {
                            now == null || now == SlotCheck.SAME -> Unit
                            SoundPlans.losesFactory(now) -> stepNow = TonwahlStep.OVERWRITE
                            else -> send(recordFirst = false)
                        }
                    },
                    onRetry = { vm.resumeQueue() },
                    onClose = closeSheet,
                    onListen = { vm.playPlaceOnBike(place) },
                    listenEnabled = playable,
                )
            }
        },
    ) {
        if (stepNow == TonwahlStep.OVERWRITE && !ourQueue) {
            overwriteStep(check, view, placeTitle, selected, preview, context, locale)
        } else {
            candidateList(
                candidates = candidates,
                selectedKey = selectedKey,
                openGroups = openGroups.split(',').toSet(),
                onToggleGroup = { g ->
                    val set = openGroups.split(',').filter { it.isNotBlank() }.toMutableSet()
                    if (g.name in set) {
                        set -= g.name
                        // Closed from its pinned header deep inside the group: the header stays at the top instead of
                        // the list jumping to whatever row takes the vanished one's index.
                        val header = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "h_${g.name}" }
                        if (header != null && header.index < listState.firstVisibleItemIndex) listState.requestScrollToItem(header.index)
                    } else {
                        set += g.name
                    }
                    openGroups = set.joinToString(",")
                },
                preview = preview,
                context = context,
                onSelect = { cand ->
                    // Choosing another sound after a failed send starts afresh (the place shows what it holds now).
                    if (queue is SoundQueueState.Failed && ourQueue && cand.key != selectedKey) vm.dismissQueue()
                    if (selectedKey == cand.key && preview.isPlaying(cand)) {
                        preview.stop()
                    } else {
                        selectedKey = cand.key
                        // Selecting always plays: end what runs first, so the tap below starts this sound.
                        preview.stop()
                        preview.tapCandidate(context, cand)
                    }
                },
                onPickFile = { runCatching { filePicker.launch(arrayOf("audio/*", "application/octet-stream")) } },
                converting = converting,
                pickError = pickError,
                hasPack = pack.isNotEmpty(),
            )
        }
    }
}

/** "Jetzt: …", „Am Handy“ / „Am Bike“, and the lamp line for a factory tone without a copy. */
@Composable
private fun ColumnScope.TonwahlHeader(
    vm: AppViewModel,
    view: PlaceView,
    preview: BellPreview,
    playable: Boolean,
    recording: Boolean,
    onRecordNow: () -> Unit,
    showUnsecured: Boolean = true,
    micDenied: Boolean = false,
) {
    val c = S3.colors
    val context = LocalContext.current
    val res = context.resources
    val now = rememberNowLine(view)
    val phoneFile: Pair<String, () -> Unit>? = remember(view) {
        val item = placeItem(view)
        val copy = view.copy
        val name = when {
            item != null -> soundDisplayName(item, res)
            copy?.item != null -> soundDisplayName(copy.item, res)
            copy?.pack != null -> soundDisplayName(copy.pack.name, copy.pack.sourceTag, res)
            else -> null
        } ?: return@remember null
        val nowKey = "now:${view.place.name}"
        name to play@{
            val target = item ?: copy?.item
            if (target != null) {
                preview.toggleFile(nowKey, target.file, target.isVmSound, name, target.wave24)
                return@play
            }
            // A pack original is unpacked first: the token taken at the tap keeps it from starting after a stop.
            val pack = copy?.pack ?: return@play
            val wasPlaying = preview.playingFileId == nowKey
            preview.stop()
            if (wasPlaying) return@play
            val token = preview.newRequest()
            val app = context.applicationContext
            preview.scope.launch(Dispatchers.Main) {
                val f = withContext(Dispatchers.IO) { BundledS6.previewFile(app, pack.id) }
                if (!preview.isCurrent(token)) return@launch
                if (f == null) preview.markFailed(nowKey) else preview.playFile(nowKey, f, true, name, pack.wave24)
            }
            Unit
        }
    }
    Spacer(Modifier.height(S3.s))
    Text(
        stringResource(R.string.klang_now_label, now.text),
        style = S3.type.body,
        color = if (now.tone == NowTone.FOG) c.paint else now.tone.color(),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
    Spacer(Modifier.height(S3.s))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(S3.s)) {
        Column(Modifier.weight(1f)) {
            val phonePlaying = preview.playingFileId == "now:${view.place.name}"
            PlayButton(
                text = stringResource(R.string.klang_pick_on_phone),
                playing = phonePlaying,
                enabled = phoneFile != null,
                onClick = { phoneFile?.second?.invoke() },
            )
            if (phoneFile == null) Hint(stringResource(R.string.klang_pick_no_copy))
            if (preview.failedId == "now:${view.place.name}") PreviewFailedHint()
        }
        Column(Modifier.weight(1f)) {
            // The bike gives no word when it plays: the button stays lit about as long as the sound (at least 1,5 s),
            // and a write the bike refused shows its reason under it.
            val bikeState by vm.bikeState.collectAsStateWithLifecycle()
            var bikeTap by remember { mutableIntStateOf(0) }
            var errorBefore by remember { mutableStateOf<String?>(null) }
            var bikeLit by remember { mutableStateOf(false) }
            var bikeError by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(bikeTap) {
                if (bikeTap == 0) return@LaunchedEffect
                bikeLit = true
                bikeError = null
                val ms = (placeSeconds(view) * 1000).toLong().coerceIn(1_500L, 6_000L)
                delay(minOf(ms, 1_200L))
                vm.bikeState.value.lastCommandError?.takeIf { it != errorBefore }?.let { bikeError = it; bikeLit = false; return@LaunchedEffect }
                delay((ms - 1_200L).coerceAtLeast(0L))
                bikeLit = false
            }
            PlayButton(
                text = stringResource(R.string.klang_pick_on_bike),
                playing = bikeLit,
                enabled = playable,
                onClick = {
                    preview.stop()
                    errorBefore = bikeState.lastCommandError
                    vm.playPlaceOnBike(view.place)
                    bikeTap++
                },
            )
            if (!playable) Hint(stringResource(R.string.klang_pick_bike_blocked))
            bikeError?.let { Hint(it, color = c.signal) }
        }
    }
    // The overwrite step says it in full below; the header does not say it a third time.
    if (showUnsecured && view.content is PlaceContent.Factory && view.copy == null) {
        Spacer(Modifier.height(S3.s))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) { }) {
            FactoryStatusDot(view.status)
            Spacer(Modifier.width(S3.s))
            Text(
                if (recording) stringResource(R.string.klang_send_recording, stringResource(placeNameRes(view.place)))
                else stringResource(R.string.klang_pick_unsecured),
                style = S3.type.caption,
                color = c.lamp,
                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (!recording) {
                UnderlinedAction(
                    stringResource(R.string.klang_pick_record_now),
                    onClick = onRecordNow,
                    enabled = playable,
                    color = c.lamp,
                )
            }
        }
        if (micDenied && !recording) Hint(stringResource(R.string.archive_mic_perm_hint))
    }
}

/** A QuietButton with the play glyph before its text, 48 dp high. */
@Composable
private fun PlayButton(text: String, playing: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val c = S3.colors
    val haptics = rememberHaptics()
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .background(Color.Transparent, androidx.compose.foundation.shape.RoundedCornerShape(24.dp))
            .drawBehind {
                drawRoundRect(
                    color = if (enabled) c.paint.copy(alpha = 0.5f) else c.rib,
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f),
                    style = Stroke(1.5.dp.toPx()),
                )
            }
            .clickable(enabled = enabled, role = Role.Button) { haptics.tick(); onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        PlayGlyph(playing, Modifier.width(16.dp), enabled = enabled)
        Spacer(Modifier.width(S3.s))
        // Two lines rather than a cut word ("На телефоне" at 130 % font size on the cover).
        Text(
            text,
            style = S3.type.bodyStrong,
            color = if (enabled) c.paint else c.fog,
            maxLines = 2,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

/** The candidate list: caption, groups with sticky headers, the file row. */
@OptIn(ExperimentalFoundationApi::class)
private fun LazyListScope.candidateList(
    candidates: List<Candidate>,
    selectedKey: String?,
    openGroups: Set<String>,
    onToggleGroup: (CandGroup) -> Unit,
    preview: BellPreview,
    context: Context,
    onSelect: (Candidate) -> Unit,
    onPickFile: () -> Unit,
    converting: Boolean,
    pickError: String?,
    hasPack: Boolean,
) {
    item(key = "caption") {
        Hint(context.getString(R.string.klang_pick_caption), Modifier.padding(bottom = S3.s))
    }
    val groups = CandGroup.entries.filter { g -> g == CandGroup.FILE || candidates.any { it.group == g } }
    groups.forEach { group ->
        if (group == CandGroup.S6 && !hasPack) return@forEach
        val inGroup = candidates.filter { it.group == group }
        val open = group.name in openGroups || group == CandGroup.FILE
        stickyHeader(key = "h_${group.name}") {
            GroupHeader(group, inGroup.size, open, onToggle = { onToggleGroup(group) })
        }
        if (group == CandGroup.FILE) {
            item(key = "file_row") {
                Column(Modifier.fillMaxWidth()) {
                    Hint(context.getString(R.string.klang_group_file_hint))
                    EntryRow(
                        title = context.getString(R.string.klang_file_choose),
                        onClick = onPickFile,
                        enabled = !converting,
                        summary = if (converting) context.getString(R.string.sound_custom_converting) else null,
                    )
                    if (pickError != null) Hint(pickError, color = S3.colors.signal)
                }
            }
        } else if (open) {
            groupHint(group)?.let { hint ->
                item(key = "hint_${group.name}") { Hint(context.getString(hint), Modifier.padding(bottom = S3.xs)) }
            }
            var lastCat: Int? = null
            inGroup.forEach { cand ->
                if (group == CandGroup.S6) {
                    val cat = cand.s6?.let { s6Category(it.shortName) }
                    if (cat != null && cat.ordinal != lastCat) {
                        lastCat = cat.ordinal
                        item(key = "cat_${cat.name}") {
                            Text(
                                context.getString(cat.labelRes),
                                style = S3.type.label,
                                color = S3.colors.fog,
                                modifier = Modifier.padding(top = S3.s, bottom = S3.xs).semantics { heading() },
                            )
                        }
                    }
                }
                item(key = "c_${cand.key}_${group.name}") {
                    CandidateRow(
                        cand = cand,
                        selected = cand.key == selectedKey,
                        playing = preview.isPlaying(cand),
                        positionMs = preview::positionMs,
                        onTap = { onSelect(cand) },
                        failed = preview.failedId == cand.key,
                    )
                }
            }
        }
    }
}

private fun groupHint(group: CandGroup): Int? = when (group) {
    CandGroup.SUGGEST -> null
    CandGroup.S6 -> R.string.klang_group_s6_hint
    CandGroup.YABA -> R.string.klang_group_yaba_hint
    CandGroup.ARCHIVE -> R.string.klang_group_archive_hint
    CandGroup.FILE -> R.string.klang_group_file_hint
}

@Composable
private fun GroupHeader(group: CandGroup, count: Int, open: Boolean, onToggle: () -> Unit) {
    val c = S3.colors
    val title = stringResource(
        when (group) {
            CandGroup.SUGGEST -> R.string.klang_group_suggest
            CandGroup.S6 -> R.string.klang_group_s6
            CandGroup.YABA -> R.string.klang_group_yaba
            CandGroup.ARCHIVE -> R.string.klang_group_archive
            CandGroup.FILE -> R.string.klang_group_file
        },
    )
    val stateText = stringResource(if (open) R.string.soundlab_state_expanded else R.string.soundlab_state_collapsed)
    Column(Modifier.fillMaxWidth().background(c.asphalt)) {
        Hairline()
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .then(if (group == CandGroup.FILE) Modifier else Modifier.clickable(role = Role.Button, onClick = onToggle))
                .semantics {
                    heading()
                    if (group != CandGroup.FILE) stateDescription = stateText
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = S3.type.bodyStrong, color = c.paint, modifier = Modifier.weight(1f))
            if (group != CandGroup.FILE) {
                Text(count.toString(), style = S3.type.data, color = c.fog)
                Spacer(Modifier.width(S3.s))
                Chevron(if (open) 180f else 0f, c.fog, Modifier.size(20.dp))
            }
        }
    }
}

/** Room for "12,0 s" in the label cut, so no length is ever clipped. */
@Composable
internal fun lengthColumnWidth(): Dp {
    val measurer = rememberTextMeasurer()
    val style = S3.type.label
    val density = LocalDensity.current
    val sample = stringResource(R.string.bells_seconds, "12,0")
    return remember(style, sample, density) {
        with(density) { measurer.measure(sample, style, softWrap = false, maxLines = 1).size.width.toDp() + 2.dp }
    }
}

/**
 * One candidate: led rule and filled radio when selected, emoji, name, origin tag, a 24-column wave in fog that fills
 * in led with the playback position, the length in a fixed column. One tap selects and plays; a second tap on the
 * playing row stops it. Unfit rows are fog, not selectable, with the reason.
 */
@Composable
private fun CandidateRow(
    cand: Candidate,
    selected: Boolean,
    playing: Boolean,
    positionMs: () -> Int,
    onTap: () -> Unit,
    /** The phone could not play this row's preview: said under its tag until the next preview. */
    failed: Boolean = false,
) {
    val c = S3.colors
    val haptics = rememberHaptics()
    val locale = appLocale()
    val shownPlaying = rememberMinVisible(playing)
    var progress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(playing, cand.seconds) {
        progress = 0f
        val span = (cand.seconds ?: 0f) * 1000f
        if (!playing || span <= 0f) return@LaunchedEffect
        while (true) {
            withFrameMillis { }
            progress = (positionMs() / span).coerceIn(0f, 1f)
        }
    }
    val fit = cand.unfit == null
    val length = cand.seconds?.let { stringResource(R.string.bells_seconds, bellSecondsNumber(it, locale)) }.orEmpty()
    // TalkBack hears the length in words ("1.9 seconds"), not the column's "1,9 s".
    val lengthSpoken = cand.seconds?.let { bellSecondsSpoken(it, locale) }.orEmpty()
    val lengthWidth = lengthColumnWidth()
    val failedText = stringResource(R.string.core_bell_cannot_open)
    val stateText = listOfNotNull(
        stringResource(R.string.klang_cand_selected).takeIf { selected },
        stringResource(R.string.bells_state_playing).takeIf { shownPlaying },
        failedText.takeIf { failed },
    ).joinToString(", ")
    val cd = listOf(cand.name, cand.tag, lengthSpoken, cand.unfit.orEmpty()).filter { it.isNotBlank() }.joinToString(", ")
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .selectable(selected = selected, enabled = fit, role = Role.RadioButton) { haptics.tick(); onTap() }
            .semantics(mergeDescendants = true) {
                contentDescription = cd
                if (stateText.isNotEmpty()) stateDescription = stateText
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(3.dp).height(44.dp).background(if (selected) c.led else Color.Transparent))
        Spacer(Modifier.width(S3.s))
        RadioDot(selected, fit)
        Spacer(Modifier.width(S3.s))
        SoundEmoji(cand.emoji, faded = !fit)
        Spacer(Modifier.width(S3.s))
        Column(Modifier.weight(1f).padding(vertical = 6.dp).clearAndSetSemantics { }) {
            Text(
                cand.name,
                style = S3.type.bodyStrong,
                color = when {
                    !fit -> c.fog
                    shownPlaying -> c.led
                    else -> c.paint
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(cand.tag, style = S3.type.caption, color = c.fog, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(S3.s))
                BellWave(cand.wave?.let(::MatrixFrame), shownPlaying, { progress }, Modifier.width(72.dp))
            }
            if (!fit) Text(cand.unfit.orEmpty(), style = S3.type.caption, color = c.fog)
            if (failed) Text(failedText, style = S3.type.caption, color = c.signal)
        }
        Spacer(Modifier.width(S3.s))
        Text(length, style = S3.type.label, color = c.fog, maxLines = 1, softWrap = false, modifier = Modifier.width(lengthWidth).clearAndSetSemantics { })
    }
}

/** "The file cannot be opened." where a phone preview failed, read out once by TalkBack. */
@Composable
internal fun PreviewFailedHint(modifier: Modifier = Modifier) {
    Hint(
        stringResource(R.string.core_bell_cannot_open),
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = S3.colors.signal,
    )
}

@Composable
private fun RadioDot(selected: Boolean, enabled: Boolean) {
    val c = S3.colors
    androidx.compose.foundation.Canvas(Modifier.size(16.dp).clearAndSetSemantics { }) {
        val r = size.width / 2f
        drawCircle(if (enabled) c.fog else c.rib, r - 1.dp.toPx(), style = Stroke(1.5.dp.toPx()))
        if (selected) drawCircle(c.led, r * 0.5f)
    }
}

/** The overwrite step's text in the list area (the buttons stand in the bar below). */
private fun LazyListScope.overwriteStep(
    check: SlotCheck?,
    view: PlaceView,
    placeName: String,
    selected: Candidate?,
    preview: BellPreview,
    context: Context,
    locale: Locale,
) {
    val res = context.resources
    item(key = "over") {
        val c = S3.colors
        Column(Modifier.fillMaxWidth()) {
            Text(
                stringResource(R.string.klang_over_title),
                style = S3.type.section,
                color = c.paint,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(S3.s))
            if (check == SlotCheck.FACTORY_RECORDED_COPY) {
                val copy = view.copy
                Text(
                    stringResource(R.string.klang_over_body_recorded, klangDate(copy?.atMillis ?: 0L, locale)),
                    style = S3.type.body,
                    color = c.paint,
                )
                val item = copy?.item
                if (item != null) {
                    Spacer(Modifier.height(S3.s))
                    val key = "rec:${item.id}"
                    val playing = preview.playingFileId == key
                    val name = soundDisplayName(item, res)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button) { preview.toggleFile(key, item.file, item.isVmSound, name, item.wave24) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PlayGlyph(playing, Modifier.width(22.dp))
                        Spacer(Modifier.width(S3.s))
                        Text(stringResource(R.string.klang_over_listen), style = S3.type.bodyStrong, color = if (playing) c.led else c.paint)
                    }
                    if (preview.failedId == key) PreviewFailedHint()
                }
            } else {
                Text(stringResource(R.string.klang_over_body_none, placeName), style = S3.type.body, color = c.paint)
                Spacer(Modifier.height(S3.s))
                val secs = recordSeconds(view)
                Hint(pluralStringResource(R.plurals.klang_over_caption, secs, secs))
            }
        }
    }
}

/**
 * How long the recording takes: the factory tone's length rounded up, plus two seconds. YABA has no copy here (that is
 * why it records), so the length is the microphone run's take window of about three seconds.
 */
private fun recordSeconds(view: PlaceView): Int {
    val base = view.copy?.item?.seconds ?: view.copy?.pack?.seconds ?: 3f
    return kotlin.math.ceil(base).toInt() + 2
}

/** The overwrite step's buttons, pinned: record first (safe, first), replace without a copy, back to the list. */
@Composable
private fun ColumnScope.OverwriteBar(
    newName: String?,
    check: SlotCheck?,
    canRecord: Boolean,
    micDenied: Boolean,
    onRecordFirst: () -> Unit,
    onReplace: () -> Unit,
    onBack: () -> Unit,
) {
    val c = S3.colors
    // What comes instead, so the decision names both sounds.
    if (newName != null) Text(stringResource(R.string.klang_over_new, newName), style = S3.type.body, color = c.paint, maxLines = 2, overflow = TextOverflow.Ellipsis)
    if (check == SlotCheck.FACTORY_RECORDED_COPY) {
        BigButton(stringResource(R.string.klang_over_replace), onClick = onReplace)
    } else {
        BigButton(stringResource(R.string.klang_over_record), onClick = onRecordFirst, enabled = canRecord)
        if (!canRecord) Hint(stringResource(R.string.klang_over_cannot_record))
        if (micDenied) Hint(stringResource(R.string.archive_mic_perm_hint))
        QuietButton(stringResource(R.string.klang_over_without), onClick = onReplace, color = c.lamp, modifier = Modifier.fillMaxWidth())
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        UnderlinedAction(stringResource(R.string.klang_over_back), onClick = onBack)
    }
}

/** The bottom bar of Tonwahl in every state of section 6.6 (B's state machine). */
@Composable
private fun ColumnScope.SendBar(
    vm: AppViewModel,
    place: SoundPlace,
    placeName: String,
    view: PlaceView,
    wide: Boolean,
    queue: SoundQueueState?,
    selected: Candidate?,
    prep: Prep,
    check: SlotCheck?,
    block: SoundSendBlock?,
    otherQueue: Boolean,
    locale: Locale,
    onSend: () -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    onListen: () -> Unit,
    listenEnabled: Boolean,
) {
    val c = S3.colors
    val res = LocalContext.current.resources
    val live = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (queue != null) {
        val step = queue.plan?.changes?.firstOrNull()?.let { ch -> (queue as? SoundQueueState.Running)?.steps?.firstOrNull { it.place == ch.place } }
        val newName = queue.plan?.changes?.firstOrNull()?.let { soundDisplayName(it.name, null, res) }.orEmpty()
        when (queue) {
            is SoundQueueState.Running -> {
                if (!wide) {
                    rememberKlangRohrState(vm)?.let { KlangRohr(it) }
                }
                if (step?.state == StepState.Recording) {
                    Text(stringResource(R.string.klang_send_recording, placeName), style = S3.type.bodyStrong, color = c.paint, modifier = live)
                } else {
                    val f = (step?.state as? StepState.Sending)?.fraction ?: 0f
                    Text(stringResource(R.string.klang_send_sending, (f * 100).toInt().coerceIn(0, 99)), style = S3.type.bodyStrong, color = c.paint, modifier = live)
                    Hint(stringResource(R.string.sound_custom_keep_close))
                    Hint(stringResource(R.string.klang_send_close_note))
                }
            }
            is SoundQueueState.Done -> {
                Text(stringResource(placeDoneRes(place), newName), style = S3.type.body, color = c.paint, modifier = live)
                BigButton(stringResource(R.string.klang_send_listen), onClick = onListen, enabled = listenEnabled)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    UnderlinedAction(stringResource(R.string.shell_sheet_close), onClick = onClose)
                }
            }
            is SoundQueueState.Failed -> {
                val failed = queue.steps.getOrNull(queue.index)?.state as? StepState.Failed
                val text = if (failed?.touched == true) {
                    val f = failed.fraction
                    stringResource(R.string.klang_send_failed_at, ((f ?: 0.01f) * 100).toInt().coerceIn(1, 99), placeName)
                } else {
                    stringResource(R.string.sound_custom_failed_before, placeName)
                }
                Text(text, style = S3.type.body, color = c.signal, modifier = live)
                queueFailDetail(failed?.detail)?.let { Hint(it) }
                BigButton(stringResource(R.string.sound_custom_resend), onClick = onRetry, enabled = block == null)
                sendBlockRes(block)?.let { Hint(stringResource(it)) }
            }
            SoundQueueState.Idle -> Unit
        }
        return
    }
    if (otherQueue) {
        Hint(stringResource(R.string.sound_custom_wait_transfer))
        BigButton(stringResource(R.string.klang_send), onClick = {}, enabled = false)
        return
    }
    if (selected == null) {
        Hint(stringResource(R.string.klang_send_hint))
        BigButton(stringResource(R.string.klang_send), onClick = {}, enabled = false)
        return
    }
    val facts = when (prep) {
        is Prep.Ready -> stringResource(
            R.string.klang_send_facts,
            stringResource(R.string.sound_value_seconds, bellSecondsNumber(prep.clip.seconds, locale)),
            stringResource(R.string.sound_value_khz, khz(prep.clip.sampleRate, locale)),
            stringResource(R.string.sound_value_kb, (prep.clip.bytes.size + 500) / 1000),
        )
        Prep.Loading -> stringResource(R.string.sound_custom_converting)
        is Prep.Failed -> prep.message
        Prep.None -> ""
    }
    Text(
        stringResource(R.string.klang_send_new, selected.name, facts),
        style = S3.type.body,
        color = if (prep is Prep.Failed) c.signal else c.paint,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
    val safe = when (check) {
        // A pack original is no archive entry: it stays in YABA (in a build with the pack), not "im Archiv".
        SlotCheck.FACTORY_EXACT_COPY ->
            stringResource(if (view.copy?.source == CopySource.PACK) R.string.klang_safe_pack else R.string.klang_safe_copy)
        SlotCheck.YABA_SOUND -> placeItem(view)?.let { stringResource(R.string.klang_safe_yaba, soundDisplayName(it, res)) }
        else -> null
    }
    if (safe != null) Hint(safe)
    if (check == SlotCheck.SAME) {
        BigButton(stringResource(R.string.klang_send_same), onClick = {}, enabled = false)
        return
    }
    sendBlockRes(block)?.let { Hint(stringResource(it)) }
    BigButton(
        stringResource(R.string.klang_send),
        onClick = onSend,
        enabled = block == null && prep is Prep.Ready,
    )
}

private fun khz(rate: Int, locale: Locale): String =
    java.text.DecimalFormat("0.##", java.text.DecimalFormatSymbols.getInstance(locale)).format(rate / 1000.0)
