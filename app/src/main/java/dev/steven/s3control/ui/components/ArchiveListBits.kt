package dev.steven.s3control.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.audio.ArchiveItem
import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.BellConverter
import dev.steven.s3control.audio.BundledS6
import dev.steven.s3control.audio.BundledS6Sound
import dev.steven.s3control.audio.PlaceContent
import dev.steven.s3control.audio.PlaceView
import dev.steven.s3control.audio.Places
import dev.steven.s3control.audio.S6Category
import dev.steven.s3control.audio.SoundImport
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.VmSound
import dev.steven.s3control.audio.s6Category
import dev.steven.s3control.audio.soundDisplayName
import dev.steven.s3control.audio.soundEmoji
import dev.steven.s3control.ui.theme.S3
import java.io.File
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Archiv (UX 1.2 section 6.10): every sound on this phone in groups (Am Bike, Aufnahmen, Gesendet, Nicht angekommen,
 * Eingelesen). A tap plays a row on the phone and opens its actions under it; the row does not move. Every send goes
 * through a place picker and Tonwahl. The S6 catalog is a sub page; backup and import live in their own sheet.
 */

/** The archive groups, in page order. */
enum class ArchiveGroup { ON_BIKE, RECORDINGS, SENT, NOT_ARRIVED, IMPORTED }

/**
 * Which group [item] belongs to (pure): the current sound of a place first ([onBikeIds]), then recordings and dumps, sent
 * (with a finished transfer), not arrived (a write-ahead whose transfer never finished), imported.
 */
fun archiveGroup(item: ArchiveItem, onBikeIds: Set<String>): ArchiveGroup = when {
    item.id in onBikeIds -> ArchiveGroup.ON_BIKE
    item.kind == ArchiveKind.RECORDED || item.kind == ArchiveKind.DUMP -> ArchiveGroup.RECORDINGS
    item.kind == ArchiveKind.SENT && item.lastSentAt > 0L -> ArchiveGroup.SENT
    item.kind == ArchiveKind.SENT -> ArchiveGroup.NOT_ARRIVED
    else -> ArchiveGroup.IMPORTED
}

/** The page's state that must survive recompositions: the open row and the row asked to delete. */
@Stable
class ArchivePageState {
    var openId by mutableStateOf<String?>(null)
    var deleteId by mutableStateOf<String?>(null)
}

/** What the archive page shows, gathered in the screen's composition. */
class ArchiveUi(
    val items: List<ArchiveItem>,
    val onBikeIds: Set<String>,
    val packCount: Int,
)

@Composable
fun rememberArchiveUi(vm: AppViewModel): ArchiveUi {
    val items by vm.archiveItems.collectAsStateWithLifecycle()
    val places by vm.places.collectAsStateWithLifecycle()
    val pack by vm.s6Catalog.collectAsStateWithLifecycle()
    return remember(items, places, pack) {
        ArchiveUi(items, places.mapNotNull { (it.content as? PlaceContent.Yaba)?.item?.id }.toSet(), pack.size)
    }
}

/** "397 kB" or "1,2 MB" in the app's language. */
@Composable
internal fun archiveSize(bytes: Long, locale: Locale): String {
    if (bytes >= 1_000_000L) {
        val mb = DecimalFormat("0.0", DecimalFormatSymbols.getInstance(locale)).format(bytes / 1_000_000.0)
        return stringResource(R.string.archive_size_mb, mb)
    }
    val kb = ((bytes + 500L) / 1000L).toInt().coerceAtLeast(1)
    return stringResource(R.string.archive_size_kb, kb)
}

/** Where an archived sound comes from, in a few words („Gesendet an „Sperrton““, „Mikrofonaufnahme“, …). */
@Composable
internal fun archiveOrigin(item: ArchiveItem): String {
    val res = LocalContext.current.resources
    return when {
        item.kind == ArchiveKind.SENT && item.lastSentAt > 0L -> {
            val place = SoundPlace.forSoundId(item.soundId)
            if (place != null) stringResource(R.string.klang_origin_sent, placeName(place, res)) else stringResource(R.string.archive_kind_sent)
        }
        item.kind == ArchiveKind.SENT -> stringResource(R.string.klang_origin_unsent)
        item.kind == ArchiveKind.DUMP -> stringResource(R.string.klang_origin_dump)
        item.kind == ArchiveKind.RECORDED -> stringResource(R.string.klang_origin_recorded)
        item.sourceTag == "S6" -> stringResource(R.string.klang_origin_s6)
        item.sourceTag == "S3_ORIG" -> stringResource(R.string.klang_tag_s3)
        item.sourceTag == "CC0" -> stringResource(R.string.klang_origin_yaba)
        else -> stringResource(R.string.klang_origin_imported)
    }
}

private fun groupLabel(group: ArchiveGroup): Int = when (group) {
    ArchiveGroup.ON_BIKE -> R.string.klang_archive_group_bike
    ArchiveGroup.RECORDINGS -> R.string.klang_archive_group_recorded
    ArchiveGroup.SENT -> R.string.klang_archive_group_sent
    ArchiveGroup.NOT_ARRIVED -> R.string.klang_archive_group_unsent
    ArchiveGroup.IMPORTED -> R.string.klang_archive_group_imported
}

/**
 * The Archiv page as list items: the summary with "Sichern und einlesen", the groups with sticky labels, the S6 door.
 */
@OptIn(ExperimentalFoundationApi::class)
fun LazyListScope.archivePage(
    ui: ArchiveUi,
    state: ArchivePageState,
    preview: BellPreview,
    stickyTop: Boolean,
    onBackup: () -> Unit,
    onToPlace: (String) -> Unit,
    onShare: (ArchiveItem) -> Unit,
    onS6: () -> Unit,
) {
    item(key = "a_summary") {
        val c = S3.colors
        val locale = appLocale()
        Column(Modifier.fillMaxWidth()) {
            if (ui.items.isEmpty()) {
                Hint(stringResource(R.string.archive_empty))
            } else {
                val total = ui.items.sumOf { it.bytes.toLong() }
                val size = archiveSize(total, locale)
                val full = pluralStringResource(R.plurals.klang_archive_summary, ui.items.size, ui.items.size, size)
                val number = ui.items.size.toString()
                Text(
                    buildAnnotatedString {
                        val at = full.indexOf(number)
                        if (at < 0) append(full) else {
                            append(full.substring(0, at))
                            withStyle(SpanStyle(fontWeight = S3.type.bodyStrong.fontWeight, color = c.paint)) { append(number) }
                            append(full.substring(at + number.length))
                        }
                    },
                    style = S3.type.caption,
                    color = c.fog,
                )
            }
            UnderlinedAction(stringResource(R.string.klang_archive_backup), onClick = onBackup, modifier = Modifier.padding(start = 0.dp))
        }
    }
    val grouped = ui.items.groupBy { archiveGroup(it, ui.onBikeIds) }
    ArchiveGroup.entries.forEach { group ->
        val rows = grouped[group].orEmpty()
        if (rows.isEmpty()) return@forEach
        val header: @Composable () -> Unit = {
            val c = S3.colors
            Column(Modifier.fillMaxWidth().background(c.asphalt)) {
                Spacer(Modifier.height(S3.s))
                Text(
                    stringResource(groupLabel(group)),
                    style = S3.type.label,
                    color = c.fog,
                    modifier = Modifier.padding(vertical = S3.xs).semantics { heading() },
                )
                Hairline()
            }
        }
        if (stickyTop) stickyHeader(key = "ag_${group.name}") { header() } else item(key = "ag_${group.name}") { header() }
        rows.forEach { item ->
            item(key = "ar_${item.id}") {
                ArchiveRow(
                    item = item,
                    open = state.openId == item.id,
                    preview = preview,
                    onTap = {
                        state.openId = item.id
                        preview.toggleFile(item.id, item.file, item.isVmSound, it, item.wave24)
                    },
                    onToPlace = { onToPlace("archive:${item.id}") },
                    onShare = { onShare(item) },
                    onDelete = { state.deleteId = item.id },
                )
            }
        }
    }
    if (ui.packCount > 0) {
        item(key = "a_s6") {
            Column(Modifier.fillMaxWidth().padding(top = S3.l)) {
                EntryRow(
                    title = stringResource(R.string.klang_archive_s6_entry),
                    onClick = onS6,
                    summary = pluralStringResource(R.plurals.klang_archive_s6_summary, ui.packCount, ui.packCount),
                )
                Hairline()
            }
        }
    }
}

/**
 * One archived sound: ▷, emoji, name (two lines at most), dot wave, length in a fixed column, and "origin, date" under
 * it. A tap plays it on the phone and opens its actions under the row ([open]); the row itself does not move.
 * [onTap] gets the display name (for the Klangrohr).
 */
@Composable
private fun ArchiveRow(
    item: ArchiveItem,
    open: Boolean,
    preview: BellPreview,
    onTap: (String) -> Unit,
    onToPlace: () -> Unit,
    onShare: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    val c = S3.colors
    val res = LocalContext.current.resources
    val locale = appLocale()
    val haptics = rememberHaptics()
    val name = remember(item, locale) { soundDisplayName(item, res) }
    val playing = preview.playingFileId == item.id
    val shown = rememberMinVisible(playing)
    var progress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(playing, item.seconds) {
        progress = 0f
        val span = item.seconds * 1000f
        if (!playing || span <= 0f) return@LaunchedEffect
        while (true) {
            withFrameMillis { }
            progress = (preview.positionMs() / span).coerceIn(0f, 1f)
        }
    }
    val origin = archiveOrigin(item)
    val date = (item.lastSentAt.takeIf { it > 0L } ?: item.firstSeenAt).takeIf { it > 0L }?.let { klangDate(it, locale) }
    val caption = if (date != null) stringResource(R.string.klang_row_caption, origin, date) else origin
    val length = stringResource(R.string.bells_seconds, bellSecondsNumber(item.seconds, locale))
    // TalkBack hears the length in words ("1.9 seconds"), not the column's "1,9 s".
    val lengthSpoken = bellSecondsSpoken(item.seconds, locale)
    val lengthWidth = lengthColumnWidth()
    val action = stringResource(if (playing) R.string.bells_stop_action else R.string.bells_play_action)
    val openState = stringResource(if (open) R.string.soundlab_state_expanded else R.string.soundlab_state_collapsed)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .clickable(role = Role.Button, onClickLabel = action) { haptics.tick(); onTap(name) }
                .semantics {
                    contentDescription = "$name, $lengthSpoken, $caption"
                    stateDescription = openState
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PlayGlyph(shown, Modifier.width(22.dp))
            Spacer(Modifier.width(S3.s))
            SoundEmoji(soundEmoji(item))
            Spacer(Modifier.width(S3.s))
            Column(Modifier.weight(1f).padding(vertical = 8.dp).clearAndSetSemantics { }) {
                Text(name, style = S3.type.bodyStrong, color = if (shown) c.led else c.paint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BellWave(MatrixFrame(item.wave24), shown, { progress }, Modifier.width(72.dp))
                }
                Text(caption, style = S3.type.caption, color = c.fog, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(S3.s))
            Text(length, style = S3.type.label, color = c.fog, maxLines = 1, softWrap = false, modifier = Modifier.width(lengthWidth).clearAndSetSemantics { })
        }
        if (open) {
            FlowRow(Modifier.fillMaxWidth().padding(start = 30.dp, bottom = S3.xs)) {
                UnderlinedAction(stringResource(R.string.klang_archive_to_place), onClick = onToPlace, color = c.paint)
                if (onShare != null) UnderlinedAction(stringResource(R.string.klang_archive_share), onClick = onShare)
                if (onDelete != null) UnderlinedAction(stringResource(R.string.klang_archive_delete), onClick = onDelete, color = c.signal)
            }
        }
        if (preview.failedId == item.id) PreviewFailedHint(Modifier.padding(start = 30.dp, bottom = S3.xs))
        Hairline()
    }
}

/**
 * „Ton löschen“: what goes and what stays; names the factory tone when this is its only copy and the place no longer
 * holds it (then it cannot come back).
 */
@Composable
fun ArchiveDeleteDialog(vm: AppViewModel, state: ArchivePageState, preview: BellPreview) {
    val id = state.deleteId ?: return
    val c = S3.colors
    val res = LocalContext.current.resources
    val items by vm.archiveItems.collectAsStateWithLifecycle()
    val places by vm.places.collectAsStateWithLifecycle()
    val pack by vm.s6Catalog.collectAsStateWithLifecycle()
    val mac by vm.activeBikeMac.collectAsStateWithLifecycle()
    val item = items.firstOrNull { it.id == id }
    if (item == null) {
        LaunchedEffect(id) { state.deleteId = null }
        return
    }
    val name = soundDisplayName(item, res)
    // Asked with the same "since" the board uses: a recording made after YABA first wrote to the place holds YABA's
    // sound, so it must not count as the copy that would be left.
    val onlyCopyOf: PlaceView? = places.firstOrNull { v ->
        v.copy?.item?.id == item.id && v.content !is PlaceContent.Factory &&
            Places.factoryCopy(v.place, items.filter { it.id != item.id }, mac, pack, v.overwrittenSince) == null
    }
    val text = buildString {
        append(stringResource(R.string.klang_delete_text, name))
        if (onlyCopyOf != null) append(" ").append(stringResource(R.string.klang_delete_only_copy, name, placeName(onlyCopyOf.place, res)))
    }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { state.deleteId = null },
        title = { Text(stringResource(R.string.klang_delete_title), style = S3.type.section, color = c.paint) },
        text = { Text(text, style = S3.type.body, color = c.paint) },
        confirmButton = {
            TextButton(onClick = {
                state.deleteId = null
                if (state.openId == item.id) state.openId = null
                if (preview.playingFileId == item.id) preview.stop()
                scope.launch(Dispatchers.IO) { vm.soundArchive.delete(item.id) }
            }) { Text(stringResource(R.string.klang_delete_confirm), style = S3.type.bodyStrong, color = c.signal) }
        },
        dismissButton = {
            TextButton(onClick = { state.deleteId = null }) {
                Text(stringResource(R.string.klang_delete_cancel), style = S3.type.bodyStrong, color = c.paint)
            }
        },
    )
}

/** Shares one archived sound as a playable WAV file. */
internal suspend fun shareArchiveItem(context: Context, item: ArchiveItem, displayName: String) {
    val file = withContext(Dispatchers.IO) {
        val raw = item.file.readBytes()
        val wav = if (item.isVmSound) VmSound.unwrapWav(raw) else raw
        wav ?: return@withContext null
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val slug = displayName.lowercase(Locale.ROOT).replace(Regex("""[^a-z0-9äöüß_-]+"""), "_").trim('_').take(40).ifBlank { "sound" }
        File(dir, "${slug}_${item.id}.wav").apply { writeBytes(wav) }
    } ?: return
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "audio/wav"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, displayName)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching { context.startActivity(Intent.createChooser(send, displayName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/**
 * „An einen Platz senden“: the six places with what they hold; a sound too long for the bell is not offered there.
 * [itemKey]: the candidate key (archive:<id>, s6:<id>). [onPlace] opens Tonwahl with it preselected.
 */
@Composable
fun PlacePickerSheet(vm: AppViewModel, itemKey: String, onPlace: (SoundPlace) -> Unit, onDismiss: () -> Unit) {
    val c = S3.colors
    val places by vm.places.collectAsStateWithLifecycle()
    val items by vm.archiveItems.collectAsStateWithLifecycle()
    val pack by vm.s6Catalog.collectAsStateWithLifecycle()
    val locale = appLocale()
    val seconds: Float? = when {
        itemKey.startsWith("archive:") -> items.firstOrNull { it.id == itemKey.removePrefix("archive:") }?.takeIf { it.isVmSound && it.fitsUploadSlot }?.seconds
        itemKey.startsWith("s6:") -> pack.firstOrNull { it.id == itemKey.removePrefix("s6:") }?.seconds
        else -> null
    }
    val bellTooLong = seconds != null && seconds > BellConverter.MAX_SECONDS + 0.05f
    YabaSheet(title = stringResource(R.string.klang_picker_title), onDismiss = onDismiss) {
        places.forEach { view ->
            item(key = "p_${view.place.name}") {
                val disabled = view.place == SoundPlace.BELL && bellTooLong
                val now = rememberNowLine(view)
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clickable(enabled = !disabled, role = Role.Button) { onPlace(view.place) }
                            .padding(vertical = S3.s),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SoundEmoji(placeEmoji(view), faded = disabled)
                        Spacer(Modifier.width(S3.s))
                        Column(Modifier.weight(1f)) {
                            Text(placeNameOf(view), style = S3.type.bodyStrong, color = if (disabled) c.fog else c.paint)
                            Text(
                                if (disabled) stringResource(R.string.klang_picker_bell_long, bellSecondsNumber(seconds ?: 0f, locale)) else now.text,
                                style = S3.type.caption,
                                color = if (disabled) c.fog else now.tone.color(),
                            )
                        }
                        DotChevron(if (disabled) c.rib else c.fog)
                    }
                    Hairline()
                }
            }
        }
    }
}

/** „Sichern und einlesen“: import a file or a dump, share or save the archive as a ZIP. */
@Composable
fun ArchiveBackupSheet(vm: AppViewModel, onDismiss: () -> Unit) {
    val c = S3.colors
    val context = LocalContext.current
    val app = context.applicationContext
    val state by vm.bikeState.collectAsStateWithLifecycle()
    val items by vm.archiveItems.collectAsStateWithLifecycle()
    val run by vm.soundRunState.collectAsStateWithLifecycle()
    var status by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var importing by remember { mutableStateOf(false) }
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        status = null
        vm.appScope.launch {
            val result = runCatching {
                SoundImport.importUri(
                    context = app,
                    archive = vm.soundArchive,
                    uri = uri,
                    mac = state.bike?.normalizedMac,
                    bikeName = state.bike?.name,
                    firmware = state.firmware,
                )
            }
            withContext(Dispatchers.Main) {
                importing = false
                status = result.fold(
                    onSuccess = { rep ->
                        when (rep.sourceKind) {
                            SoundImport.SourceKind.SPI_DUMP -> context.resources.getQuantityString(R.plurals.archive_imported_dump, rep.imported, rep.imported)
                            SoundImport.SourceKind.S6_PAK -> context.resources.getQuantityString(R.plurals.archive_imported_s6, rep.imported, rep.imported)
                            else -> context.resources.getQuantityString(R.plurals.archive_imported_ok, rep.imported, rep.imported)
                        } to false
                    },
                    onFailure = { e ->
                        ((e as? dev.steven.s3control.audio.BellConvertException)?.message ?: context.getString(R.string.archive_import_failed)) to true
                    },
                )
            }
        }
    }
    val saveZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        vm.appScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { app.contentResolver.openOutputStream(uri)?.use { out -> vm.soundArchive.exportZip(out) } }.isSuccess
            }
            withContext(Dispatchers.Main) {
                status = (if (ok) context.getString(R.string.archive_saved_zip_ok) else context.getString(R.string.soundlab_clip_store_failed)) to !ok
            }
        }
    }
    YabaSheet(title = stringResource(R.string.klang_archive_backup), onDismiss = onDismiss) {
        item(key = "import") {
            Column(Modifier.fillMaxWidth()) {
                EntryRow(
                    title = stringResource(R.string.archive_import_button),
                    summary = stringResource(R.string.archive_import_hint),
                    onClick = { runCatching { importPicker.launch(arrayOf("audio/*", "application/zip", "application/octet-stream", "*/*")) } },
                    enabled = !importing && !run.running,
                )
                if (importing) LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.led, trackColor = c.rib)
            }
        }
        if (items.isNotEmpty()) {
            item(key = "share") {
                EntryRow(
                    title = stringResource(R.string.archive_export_zip),
                    onClick = { vm.appScope.launch(Dispatchers.Main) { shareArchiveZipFile(context, vm) } },
                )
            }
            item(key = "save") {
                Column(Modifier.fillMaxWidth()) {
                    EntryRow(
                        title = stringResource(R.string.archive_save_zip),
                        onClick = { runCatching { saveZip.launch("yaba-klang-archiv.zip") } },
                    )
                    Hairline()
                }
            }
        }
        item(key = "status") {
            status?.let { (msg, error) ->
                Hint(msg, Modifier.padding(top = S3.m).semantics { liveRegion = LiveRegionMode.Polite }, color = if (error) c.signal else c.led)
            }
        }
    }
}

private suspend fun shareArchiveZipFile(context: Context, vm: AppViewModel) {
    val file = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        File(dir, "yaba-klang-archiv.zip").apply { outputStream().use { vm.soundArchive.exportZip(it) } }
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val subject = context.getString(R.string.archive_export_subject)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, subject)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching { context.startActivity(Intent.createChooser(send, subject).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** The S6-Töne sub page's list: sticky category headers, rows that play on the phone, one action each. */
@OptIn(ExperimentalFoundationApi::class)
fun LazyListScope.s6Page(
    pack: List<BundledS6Sound>,
    preview: BellPreview,
    openId: String?,
    onOpen: (String?) -> Unit,
    onToPlace: (String) -> Unit,
    context: Context,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    item(key = "s6_lead") {
        // The S3 originals of the pack are no S6 sounds: they are counted apart.
        val r = context.resources
        val s6 = pack.count { !it.s3Original }
        val originals = pack.size - s6
        Hint(
            listOfNotNull(
                r.getQuantityString(R.plurals.klang_s6_lead, s6, s6),
                originals.takeIf { it > 0 }?.let { r.getQuantityString(R.plurals.klang_s6_lead_originals, it, it) },
                r.getString(R.string.klang_s6_lead_tap),
            ).joinToString(" "),
            Modifier.padding(bottom = S3.m),
        )
    }
    val byCat = pack.groupBy { s6Category(it.shortName) }
    S6Category.entries.forEach { cat ->
        val rows = byCat[cat].orEmpty().sortedBy { it.shortName }
        if (rows.isEmpty()) return@forEach
        stickyHeader(key = "s6c_${cat.name}") {
            val c = S3.colors
            Column(Modifier.fillMaxWidth().background(c.asphalt)) {
                Spacer(Modifier.height(S3.s))
                Text(stringResource(cat.labelRes), style = S3.type.label, color = c.fog, modifier = Modifier.padding(vertical = S3.xs).semantics { heading() })
                Hairline()
            }
        }
        rows.forEach { s ->
            item(key = "s6r_${s.id}") {
                S6Row(s, open = openId == s.id, preview = preview, onTap = { name ->
                    onOpen(s.id)
                    val key = "s6:${s.id}"
                    val wasPlaying = preview.playingFileId == key
                    preview.stop()
                    if (!wasPlaying) {
                        // The file is unpacked first: the token taken at the tap keeps an older tap, or one before the
                        // page was left, from starting to play afterwards.
                        val token = preview.newRequest()
                        scope.launch(Dispatchers.Main) {
                            val f = withContext(Dispatchers.IO) { BundledS6.previewFile(context.applicationContext, s.id) }
                            if (!preview.isCurrent(token)) return@launch
                            if (f == null) preview.markFailed(key) else preview.playFile(key, f, true, name, s.wave24)
                        }
                    }
                }, onToPlace = { onToPlace("s6:${s.id}") })
            }
        }
    }
}

@Composable
private fun S6Row(s: BundledS6Sound, open: Boolean, preview: BellPreview, onTap: (String) -> Unit, onToPlace: () -> Unit) {
    val c = S3.colors
    val res = LocalContext.current.resources
    val locale = appLocale()
    val haptics = rememberHaptics()
    val name = remember(s, locale) { soundDisplayName(s.name, s.sourceTag, res) }
    val key = "s6:${s.id}"
    val playing = preview.playingFileId == key
    val shown = rememberMinVisible(playing)
    var progress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(playing) {
        progress = 0f
        val span = s.seconds * 1000f
        if (!playing || span <= 0f) return@LaunchedEffect
        while (true) {
            withFrameMillis { }
            progress = (preview.positionMs() / span).coerceIn(0f, 1f)
        }
    }
    val tag = stringResource(if (s.s3Original) R.string.klang_tag_s3 else R.string.klang_origin_s6)
    val length = stringResource(R.string.bells_seconds, bellSecondsNumber(s.seconds, locale))
    val lengthSpoken = bellSecondsSpoken(s.seconds, locale)
    val action = stringResource(if (playing) R.string.bells_stop_action else R.string.bells_play_action)
    // Like the archive row: whether its action stands open under it, and that it plays.
    val stateText = listOfNotNull(
        stringResource(R.string.bells_state_playing).takeIf { playing },
        stringResource(if (open) R.string.soundlab_state_expanded else R.string.soundlab_state_collapsed),
    ).joinToString(", ")
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(role = Role.Button, onClickLabel = action) { haptics.tick(); onTap(name) }
                .semantics {
                    contentDescription = "$name, $tag, $lengthSpoken"
                    stateDescription = stateText
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PlayGlyph(shown, Modifier.width(22.dp))
            Spacer(Modifier.width(S3.s))
            SoundEmoji(s.emoji)
            Spacer(Modifier.width(S3.s))
            Column(Modifier.weight(1f).padding(vertical = 6.dp).clearAndSetSemantics { }) {
                Text(name, style = S3.type.bodyStrong, color = if (shown) c.led else c.paint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tag, style = S3.type.caption, color = c.fog, maxLines = 1)
                    Spacer(Modifier.width(S3.s))
                    BellWave(MatrixFrame(s.wave24), shown, { progress }, Modifier.width(72.dp))
                }
            }
            Spacer(Modifier.width(S3.s))
            Text(length, style = S3.type.label, color = c.fog, maxLines = 1, softWrap = false, modifier = Modifier.width(lengthColumnWidth()).clearAndSetSemantics { })
        }
        if (open) {
            Row(Modifier.fillMaxWidth().padding(start = 30.dp, bottom = S3.xs)) {
                UnderlinedAction(stringResource(R.string.klang_archive_to_place), onClick = onToPlace, color = c.paint)
            }
        }
        if (preview.failedId == key) PreviewFailedHint(Modifier.padding(start = 30.dp, bottom = S3.xs))
        Hairline()
    }
}
