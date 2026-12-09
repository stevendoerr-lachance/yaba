package dev.steven.s3control.ui.components

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.audio.ArchiveItem
import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.BundledBell
import dev.steven.s3control.audio.BundledS6
import dev.steven.s3control.audio.BundledS6Sound
import dev.steven.s3control.audio.Clip
import dev.steven.s3control.audio.ClipJob
import dev.steven.s3control.audio.ClipJobs
import dev.steven.s3control.audio.ClipSlot
import dev.steven.s3control.audio.FlashDump
import dev.steven.s3control.audio.SoundImport
import dev.steven.s3control.audio.SoundSetFamily
import dev.steven.s3control.audio.SoundSetJob
import dev.steven.s3control.ble.BellTone
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.LabProtocol
import dev.steven.s3control.ble.SOUNDS
import dev.steven.s3control.ble.SoundRunBlock
import dev.steven.s3control.ble.SoundRunPolicy
import dev.steven.s3control.ble.SoundRunState
import dev.steven.s3control.ui.PromptAnswers
import dev.steven.s3control.ui.theme.S3
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Date
import java.util.Locale

/**
 * Fourth block on the Klang screen (`Archiv`):
 *  - Works offline for browsing, phone preview, SPI flash dump / S6 `audio.pak` / WAV / VM_SOUND import,
 *    and ZIP backup/share.
 *  - When connected & parked: microphone recording run (with live 36-col dot-matrix level on cover and
 *    40-col top-tube matrix on inner screen), 1-tap send of any archived sound to the bell or any of the
 *    5 replaceable slots, and queued Sound Sets (3 CC0 families + imported VanMoof S6 family).
 */
@Composable
fun SoundArchiveSection(
    vm: AppViewModel,
    state: BikeState,
    wide: Boolean,
    uploading: Boolean,
    preview: BellPreview,
    modifier: Modifier = Modifier,
) {
    val c = S3.colors
    val context = LocalContext.current
    val app = context.applicationContext
    val locale = appLocale()
    val scope = rememberCoroutineScope()

    val items by vm.archiveItems.collectAsStateWithLifecycle()
    val runState by vm.soundRunState.collectAsStateWithLifecycle()
    val guardOn = vm.guardState.collectAsStateWithLifecycle().value.active
    val setJob by ClipJobs.setJob.collectAsStateWithLifecycle()

    // Stop any foreground mic run if the app goes into the background; completed takes stay saved.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (runState.running) vm.soundRunner.stop()
    }

    var statusLine by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var targetItem by remember { mutableStateOf<ArchiveItem?>(null) }
    var targetBundledS6 by remember { mutableStateOf<BundledS6Sound?>(null) }
    var s6CatalogOpen by rememberSaveable { mutableStateOf(false) }
    var shownCount by rememberSaveable { mutableIntStateOf(12) }
    val bundledS6 by produceState(emptyList<BundledS6Sound>(), app) {
        value = withContext(Dispatchers.IO) { BundledS6.catalog(app) }
    }

    val totalBytes = remember(items) { items.sumOf { it.bytes.toLong() } }
    val sizeLabel = formatArchiveBytes(totalBytes, locale)

    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        statusLine = null
        scope.launch {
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
            importing = false
            result.fold(
                onSuccess = { rep ->
                    statusIsError = false
                    statusLine = when (rep.sourceKind) {
                        SoundImport.SourceKind.SPI_DUMP ->
                            context.resources.getQuantityString(R.plurals.archive_imported_dump, rep.imported, rep.imported)
                        SoundImport.SourceKind.S6_PAK ->
                            context.resources.getQuantityString(R.plurals.archive_imported_s6, rep.imported, rep.imported)
                        else ->
                            context.resources.getQuantityString(R.plurals.archive_imported_ok, rep.imported, rep.imported)
                    }
                },
                onFailure = { e ->
                    statusIsError = true
                    statusLine = (e as? dev.steven.s3control.audio.BellConvertException)?.message
                        ?: context.getString(R.string.archive_import_failed)
                },
            )
        }
    }

    val saveZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    app.contentResolver.openOutputStream(uri)?.use { out -> vm.soundArchive.exportZip(out) }
                }.isSuccess
            }
            statusIsError = !ok
            statusLine = if (ok) context.getString(R.string.archive_saved_zip_ok) else context.getString(R.string.soundlab_clip_store_failed)
        }
    }

    Column(modifier.fillMaxWidth()) {
        SectionTitle(stringResource(R.string.archive_title))
        Spacer(Modifier.height(S3.s))
        Hint(stringResource(R.string.archive_hint))
        if (items.isNotEmpty()) {
            Spacer(Modifier.height(S3.xs))
            Text(
                pluralStringResource(R.plurals.archive_summary_count, items.size, items.size, sizeLabel),
                style = S3.type.label,
                color = c.fog,
            )
        }

        // --- 1. Microphone Recording Run --------------------------------------------------------
        Spacer(Modifier.height(S3.l))
        RecordingRunBlock(
            vm = vm,
            state = state,
            runState = runState,
            guardOn = guardOn,
            uploading = uploading,
            wide = wide,
            preview = preview,
        )

        // --- 2. Sound Sets (3 CC0 families + built-in or imported S6 family) --------------------
        Spacer(Modifier.height(S3.l))
        SoundSetsBlock(
            vm = vm,
            state = state,
            items = items,
            bundledS6 = bundledS6,
            setJob = setJob,
            guardOn = guardOn,
            uploading = uploading,
            recording = runState.running,
            wide = wide,
            preview = preview,
        )

        // --- 3. Import & ZIP Backup Actions -----------------------------------------------------
        Spacer(Modifier.height(S3.l))
        SoundSubTitle(stringResource(R.string.archive_title))
        Spacer(Modifier.height(S3.s))
        QuietButton(
            text = stringResource(R.string.archive_import_button),
            onClick = {
                runCatching {
                    importPicker.launch(arrayOf("audio/*", "application/zip", "application/octet-stream", "*/*"))
                }
            },
            enabled = !importing && !runState.running,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(S3.xs))
        Hint(stringResource(R.string.archive_import_hint))

        if (importing) {
            Spacer(Modifier.height(S3.s))
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.led, trackColor = c.rib)
        }

        if (items.isNotEmpty()) {
            Spacer(Modifier.height(S3.m))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(S3.s)) {
                QuietButton(
                    text = stringResource(R.string.archive_export_zip),
                    onClick = {
                        scope.launch {
                            shareArchiveZip(context, vm)
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                QuietButton(
                    text = stringResource(R.string.archive_save_zip),
                    onClick = {
                        runCatching { saveZipLauncher.launch("yaba-klang-archiv.zip") }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        statusLine?.let { msg ->
            Spacer(Modifier.height(S3.s))
            Hint(msg, color = if (statusIsError) c.signal else c.led)
        }

        // --- 4. Built-in VanMoof S6 Catalog & Archived Sound List -------------------------------
        val sendEnabled = !uploading && !runState.running && setJob !is SoundSetJob.Running
        if (bundledS6.isNotEmpty()) {
            Spacer(Modifier.height(S3.m))
            Hairline()
            SoundGroupHeader(
                title = stringResource(R.string.archive_kind_s6),
                summary = stringResource(R.string.archive_s6_catalog_summary, bundledS6.size),
                expanded = s6CatalogOpen,
                onToggle = { s6CatalogOpen = !s6CatalogOpen },
            )
            if (s6CatalogOpen) {
                Hint(stringResource(R.string.archive_s6_chooser_hint))
                Spacer(Modifier.height(S3.xs))
                Hairline()
                bundledS6.forEach { s6 ->
                    key(s6.id) {
                        val playKey = "s6_${s6.id}"
                        val s6Facts = remember(s6.id) { BundledBellFacts(s6.seconds, MatrixFrame(s6.wave24)) }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            BundledBellRow(
                                name = s6.shortName,
                                emoji = s6.emoji,
                                facts = s6Facts,
                                playing = preview.playingFileId == playKey,
                                positionMs = preview::positionMs,
                                onBike = false,
                                chooseEnabled = sendEnabled,
                                onPreview = {
                                    if (preview.playingFileId == playKey) {
                                        preview.stop()
                                    } else {
                                        scope.launch {
                                            val file = withContext(Dispatchers.IO) { BundledS6.previewFile(app, s6.id) }
                                            if (file != null) preview.toggleFile(playKey, file, isVmSound = true)
                                        }
                                    }
                                },
                                onChoose = null,
                                chooseDescription = s6.name,
                                modifier = Modifier.weight(1f),
                                locale = locale,
                            )
                            UnderlinedAction(
                                text = stringResource(R.string.archive_send_action),
                                enabled = sendEnabled,
                                onClick = {
                                    preview.stop()
                                    targetBundledS6 = s6
                                },
                            )
                        }
                        Hairline()
                    }
                }
                Spacer(Modifier.height(S3.m))
            } else {
                Hairline()
            }
        }

        Spacer(Modifier.height(S3.m))
        if (items.isEmpty()) {
            if (bundledS6.isEmpty()) Hint(stringResource(R.string.archive_empty))
        } else {
            Hairline()
            items.take(shownCount).forEach { entry ->
                key(entry.id) {
                    ArchiveEntryRow(
                        item = entry,
                        preview = preview,
                        sendEnabled = !uploading && !runState.running && setJob !is SoundSetJob.Running,
                        locale = locale,
                        onSend = {
                            preview.stop()
                            targetItem = entry
                        },
                        onDelete = {
                            if (preview.playingFileId == entry.id) preview.stop()
                            scope.launch(Dispatchers.IO) { vm.soundArchive.delete(entry.id) }
                        },
                    )
                    Hairline()
                }
            }
            if (items.size > shownCount) {
                Spacer(Modifier.height(S3.m))
                QuietButton(
                    text = stringResource(R.string.archive_more),
                    onClick = { shownCount += 20 },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    targetItem?.let { item ->
        SendTargetDialog(
            vm = vm,
            item = item,
            onDismiss = { targetItem = null },
            onSentQueued = { targetItem = null },
        )
    }

    targetBundledS6?.let { s6 ->
        BundledS6TargetDialog(
            vm = vm,
            item = s6,
            onDismiss = { targetBundledS6 = null },
            onSentQueued = { targetBundledS6 = null },
        )
    }
}

@Composable
private fun RecordingRunBlock(
    vm: AppViewModel,
    state: BikeState,
    runState: SoundRunState,
    guardOn: Boolean,
    uploading: Boolean,
    wide: Boolean,
    preview: BellPreview,
) {
    val c = S3.colors
    val context = LocalContext.current
    var includeLoud by rememberSaveable { mutableStateOf(false) }
    var micGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var micPrompt by remember { mutableStateOf(PromptAnswers()) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        micGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micGranted = granted
        val rationale = context.findActivity()?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) == true
        micPrompt = micPrompt.next(granted, rationale)
        Outbursts.dialogClosed()
        if (granted) {
            preview.stop()
            vm.soundRunner.startRun(includeLoud)
        }
    }

    SoundSubTitle(stringResource(R.string.archive_run_title))
    Spacer(Modifier.height(S3.s))
    Hint(stringResource(R.string.archive_run_hint))
    Spacer(Modifier.height(S3.m))

    if (runState.running) {
        val currentName = runState.currentId?.let { id ->
            SOUNDS.firstOrNull { it.id == id }?.label ?: FlashDump.defaultSlotName(id)
        } ?: "…"
        if (!wide) {
            val frame = remember(runState.liveMatrix, runState.doneCount, runState.totalPlanned) {
                soundRunCoverFrame(runState)
            }
            MatrixDisplay(
                frame = frame,
                columns = 36,
                description = stringResource(R.string.archive_run_tube_cd, (runState.currentIndex + 1).coerceAtLeast(1), runState.totalPlanned.coerceAtLeast(1)),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(S3.m))
        }
        Text(
            if (runState.singleTake) {
                stringResource(R.string.archive_run_single_progress, currentName)
            } else {
                stringResource(
                    R.string.archive_run_progress,
                    currentName,
                    (runState.currentIndex + 1).coerceAtMost(runState.totalPlanned.coerceAtLeast(1)),
                    runState.totalPlanned.coerceAtLeast(1),
                )
            },
            style = S3.type.bodyStrong,
            color = c.led,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Spacer(Modifier.height(S3.xs))
        Hint(stringResource(R.string.archive_run_keep_quiet))
        Spacer(Modifier.height(S3.m))
        QuietButton(
            text = stringResource(R.string.archive_run_stop),
            onClick = { vm.soundRunner.stop() },
            modifier = Modifier.fillMaxWidth(),
        )
        return
    }

    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Checkbox) { includeLoud = !includeLoud }
            .padding(vertical = S3.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = includeLoud,
            onCheckedChange = null,
            colors = CheckboxDefaults.colors(checkedColor = c.led, uncheckedColor = c.fog, checkmarkColor = c.frame),
        )
        Spacer(Modifier.width(S3.s))
        Text(stringResource(R.string.archive_run_include_loud), style = S3.type.body, color = c.paint)
    }

    Spacer(Modifier.height(S3.s))
    val plannedCount = SoundRunPolicy.plannedIds(includeLoud).size
    val canRunNow = state.isReady && LabProtocol.isParked(state) && !guardOn && !uploading && !ClipJobs.isSending

    if (!micGranted) {
        Hint(stringResource(R.string.archive_mic_perm_hint))
        Spacer(Modifier.height(S3.s))
        QuietButton(
            text = stringResource(if (micPrompt.blocked) R.string.archive_mic_perm_settings else R.string.archive_mic_perm_allow),
            onClick = {
                if (micPrompt.blocked) {
                    openAppDetailsSettings(context)
                } else {
                    val rationale = context.findActivity()?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) == true
                    micPrompt = micPrompt.asking(rationale)
                    Outbursts.dialogOpened()
                    micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            enabled = canRunNow || !micGranted,
            modifier = Modifier.fillMaxWidth(),
        )
    } else {
        BigButton(
            text = pluralStringResource(R.plurals.archive_run_start, plannedCount, plannedCount),
            onClick = {
                // Keep phone completely silent right before the mic opens (no haptic tick, no preview audio).
                preview.stop()
                vm.soundRunner.startRun(includeLoud)
            },
            enabled = canRunNow,
        )
    }

    val whyBlocked = when {
        !state.isReady -> stringResource(R.string.sound_custom_connect_first)
        guardOn -> stringResource(R.string.guard_core_error_active)
        uploading || ClipJobs.isSending -> stringResource(R.string.sound_custom_wait_transfer)
        !LabProtocol.isParked(state) -> stringResource(R.string.sound_send_standstill)
        else -> null
    }
    if (whyBlocked != null) {
        Spacer(Modifier.height(S3.s))
        Hint(whyBlocked)
    }

    if (runState.finishedAtMillis > 0L) {
        Spacer(Modifier.height(S3.s))
        if (runState.disturbedStopped) {
            Hint(stringResource(R.string.archive_run_disturbed), color = c.lamp)
        } else if (runState.savedIds.isNotEmpty() || runState.silentIds.isNotEmpty()) {
            val savedCount = runState.savedIds.size
            Hint(pluralStringResource(R.plurals.archive_run_done, savedCount, savedCount), color = c.led)
            if (runState.silentIds.isNotEmpty() || runState.skippedMutedIds.isNotEmpty()) {
                Hint(stringResource(R.string.archive_run_done_notes, runState.silentIds.size, runState.skippedMutedIds.size))
            }
        }
        runState.errorDetail?.let { Hint(it, color = c.signal) }
    }
}

private class PendingSoundSetSend(
    val setTitle: String,
    val bellClip: Pair<String, Clip>,
    val slotClips: List<Triple<ClipSlot, String, Clip>>,
    val unbackedIds: List<Int>,
    val unbackedNames: List<String>,
)

@Composable
private fun SoundSetsBlock(
    vm: AppViewModel,
    state: BikeState,
    items: List<ArchiveItem>,
    bundledS6: List<BundledS6Sound>,
    setJob: SoundSetJob,
    guardOn: Boolean,
    uploading: Boolean,
    recording: Boolean,
    wide: Boolean,
    preview: BellPreview,
) {
    val c = S3.colors
    val context = LocalContext.current
    val app = context.applicationContext
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val activeMac by vm.activeBikeMac.collectAsStateWithLifecycle()
    val canSend = state.isReady && LabProtocol.isParked(state) && !guardOn && !uploading && !recording && !ClipJobs.isSending
    var confirmSet by remember { mutableStateOf<PendingSoundSetSend?>(null) }
    var pendingMicForSet by remember { mutableStateOf<PendingSoundSetSend?>(null) }

    val setMicPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = pendingMicForSet
        pendingMicForSet = null
        if (granted && pending != null) {
            preview.stop()
            vm.soundRunner.recordSpecific(pending.unbackedIds) {
                ClipJobs.startSoundSet(vm, pending.setTitle, pending.bellClip, pending.slotClips)
            }
        }
    }

    val bellLabel = stringResource(R.string.sound_bell_title)
    val foghornLabel = BellTone.FOGHORN.label
    fun slotLabel(slot: ClipSlot): String = SOUNDS.firstOrNull { it.id == slot.soundId }?.label ?: slot.name

    fun queueOrConfirmSet(
        setTitle: String,
        bellClip: Pair<String, Clip>,
        slotClips: List<Triple<ClipSlot, String, Clip>>,
    ) {
        preview.stop()
        scope.launch {
            val targetPairs = buildList {
                add(ClipSlot.BELL_SOUND_ID to foghornLabel)
                slotClips.forEach { (slot, label, _) -> add(slot.soundId to label) }
            }
            val unbacked = withContext(Dispatchers.IO) {
                targetPairs.filter { (sid, _) -> !runCatching { vm.soundArchive.hasOriginalBackup(activeMac, sid) }.getOrDefault(false) }
            }
            if (unbacked.isEmpty()) {
                ClipJobs.startSoundSet(vm, setTitle, bellClip, slotClips)
            } else {
                confirmSet = PendingSoundSetSend(
                    setTitle = setTitle,
                    bellClip = bellClip,
                    slotClips = slotClips,
                    unbackedIds = unbacked.map { it.first },
                    unbackedNames = unbacked.map { it.second },
                )
            }
        }
    }

    SoundSubTitle(stringResource(R.string.archive_sets_title))
    Spacer(Modifier.height(S3.s))
    Hint(stringResource(R.string.archive_sets_hint))
    Spacer(Modifier.height(S3.m))

    when (setJob) {
        is SoundSetJob.Running -> {
            val overall = ((setJob.stepIndex + setJob.stepProgress) / setJob.totalSteps.coerceAtLeast(1)).coerceIn(0f, 1f)
            if (!wide) {
                UploadMeter(fraction = overall, done = false)
                Spacer(Modifier.height(S3.s))
            }
            Text(
                stringResource(
                    R.string.archive_set_sending,
                    setJob.setTitle,
                    setJob.stepLabel,
                    setJob.stepIndex + 1,
                    setJob.totalSteps,
                    (setJob.stepProgress * 100).toInt().coerceIn(0, 99),
                ),
                style = S3.type.bodyStrong,
                color = c.led,
            )
            Hint(stringResource(R.string.sound_custom_keep_close))
            Spacer(Modifier.height(S3.m))
        }
        is SoundSetJob.Done -> {
            Hint(stringResource(R.string.archive_set_done, setJob.setTitle, setJob.count), color = c.led)
            Spacer(Modifier.height(S3.s))
        }
        is SoundSetJob.Failed -> {
            Hint(stringResource(R.string.archive_set_failed, setJob.setTitle, setJob.completed, setJob.total), color = c.signal)
            setJob.detail?.let { Hint(it) }
            Spacer(Modifier.height(S3.s))
        }
        SoundSetJob.Idle -> Unit
    }

    val families = listOf(
        Triple(SoundSetFamily.CRYSTAL, stringResource(R.string.archive_set_crystal_name), stringResource(R.string.archive_set_crystal_desc)),
        Triple(SoundSetFamily.ANALOG, stringResource(R.string.archive_set_analog_name), stringResource(R.string.archive_set_analog_desc)),
        Triple(SoundSetFamily.GRACHT, stringResource(R.string.archive_set_gracht_name), stringResource(R.string.archive_set_gracht_desc)),
    )

    Hairline()
    families.forEach { (family, title, desc) ->
        key(family) {
            val playKey = "set_${family.id}"
            val playing = preview.playingFileId == playKey
            Row(Modifier.fillMaxWidth().heightIn(min = 68.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier
                        .weight(1f)
                        .clickable(role = Role.Button) {
                            haptics.tick()
                            if (playing) {
                                preview.stop()
                            } else {
                                scope.launch {
                                    val file = withContext(Dispatchers.IO) {
                                        val dir = File(app.cacheDir, "set_previews").apply { mkdirs() }
                                        val f = File(dir, "${family.id}_bell.vms")
                                        if (!f.isFile) {
                                            val gen = family.synthesize(title, bellLabel, ::slotLabel)
                                            f.writeBytes(gen.bell.bytes)
                                        }
                                        f
                                    }
                                    preview.toggleFile(playKey, file, isVmSound = true)
                                }
                            }
                        }
                        .padding(top = 10.dp, bottom = 10.dp, end = S3.s),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PlayGlyph(playing, Modifier.width(24.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(title, style = S3.type.bodyStrong, color = if (playing) c.led else c.paint)
                        Text(
                            if (playing) stringResource(R.string.bells_state_playing) else desc,
                            style = S3.type.caption,
                            color = if (playing) c.led else c.fog,
                        )
                    }
                }
                UnderlinedAction(
                    text = stringResource(R.string.archive_set_send),
                    enabled = canSend,
                    onClick = {
                        val gen = family.synthesize(title, bellLabel, ::slotLabel)
                        queueOrConfirmSet(
                            setTitle = title,
                            bellClip = bellLabel to gen.bell,
                            slotClips = gen.slots.map { (slot, clip) -> Triple(slot, slotLabel(slot), clip) },
                        )
                    },
                )
            }
            Hairline()
        }
    }

    // Built-in S6 Sound Set out of the box (falls back to user-imported S6 clips if built without dist/s6-pack).
    val builtinS6Set = remember(bundledS6) { BundledS6.soundSetPicks(bundledS6) }
    val s6Items = remember(items) { items.filter { it.sourceTag == "S6" && it.fitsUploadSlot } }
    val s6Bell = remember(s6Items) { s6Items.firstOrNull { it.name.contains("Ping", ignoreCase = true) } ?: s6Items.firstOrNull { it.soundId == 0x18 } }
    val s6Lock = remember(s6Items) { s6Items.firstOrNull { it.soundId == 0x0C } }
    val s6Startup = remember(s6Items) { s6Items.firstOrNull { it.name.contains("Startup", ignoreCase = true) } ?: s6Items.firstOrNull { it.soundId == 0x10 } }
    val s6Shutdown = remember(s6Items) { s6Items.firstOrNull { it.name.contains("Shutdown", ignoreCase = true) } ?: s6Items.firstOrNull { it.soundId == 0x11 } }
    val s6Charging = remember(s6Items) { s6Items.firstOrNull { it.soundId == 0x12 } }

    if (builtinS6Set != null) {
        val s6Title = stringResource(R.string.archive_set_s6_name)
        val s6Desc = stringResource(R.string.archive_set_s6_builtin_desc)
        val playKey = "set_s6_builtin"
        val playing = preview.playingFileId == playKey
        Row(Modifier.fillMaxWidth().heightIn(min = 68.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .weight(1f)
                    .clickable(role = Role.Button) {
                        haptics.tick()
                        if (playing) {
                            preview.stop()
                        } else {
                            scope.launch {
                                val file = withContext(Dispatchers.IO) { BundledS6.previewFile(app, builtinS6Set.bell.id) }
                                if (file != null) preview.toggleFile(playKey, file, isVmSound = true)
                            }
                        }
                    }
                    .padding(top = 10.dp, bottom = 10.dp, end = S3.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlayGlyph(playing, Modifier.width(24.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(s6Title, style = S3.type.bodyStrong, color = if (playing) c.led else c.paint)
                    Text(
                        if (playing) stringResource(R.string.bells_state_playing) else s6Desc,
                        style = S3.type.caption,
                        color = if (playing) c.led else c.fog,
                    )
                }
            }
            UnderlinedAction(
                text = stringResource(R.string.archive_set_send),
                enabled = canSend,
                onClick = {
                    scope.launch {
                        val bellClip = withContext(Dispatchers.IO) { runCatching { BundledS6.loadClip(app, builtinS6Set.bell) }.getOrNull() }
                            ?: return@launch
                        val slotPairs = withContext(Dispatchers.IO) {
                            builtinS6Set.slots.mapNotNull { (slot, s6) ->
                                runCatching { BundledS6.loadClip(app, s6) }.getOrNull()?.let { Triple(slot, slotLabel(slot), it) }
                            }
                        }
                        queueOrConfirmSet(
                            setTitle = s6Title,
                            bellClip = bellLabel to bellClip,
                            slotClips = slotPairs,
                        )
                    }
                },
            )
        }
        Hairline()
    } else if (s6Bell != null && s6Lock != null && s6Startup != null && s6Shutdown != null) {
        val s6Title = stringResource(R.string.archive_set_s6_name)
        val s6Desc = stringResource(R.string.archive_set_s6_desc)
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                Text(s6Title, style = S3.type.bodyStrong, color = c.paint)
                Text(s6Desc, style = S3.type.caption, color = c.fog)
            }
            UnderlinedAction(
                text = stringResource(R.string.archive_set_send),
                enabled = canSend,
                onClick = {
                    scope.launch {
                        val bellClip = runCatching { ClipJobs.loadFromArchive(app, s6Bell) }.getOrNull() ?: return@launch
                        val slotPairs = buildList {
                            add(ClipSlot.LOCK to s6Lock)
                            add(ClipSlot.STARTUP to s6Startup)
                            add(ClipSlot.SHUTDOWN to s6Shutdown)
                            if (s6Charging != null) add(ClipSlot.CHARGING to s6Charging)
                        }.mapNotNull { (slot, item) ->
                            runCatching { ClipJobs.loadFromArchive(app, item) }.getOrNull()?.let {
                                Triple(slot, slotLabel(slot), it)
                            }
                        }
                        queueOrConfirmSet(
                            setTitle = s6Title,
                            bellClip = bellLabel to bellClip,
                            slotClips = slotPairs,
                        )
                    }
                },
            )
        }
        Hairline()
    }

    confirmSet?.let { pending ->
        val totalSlots = 1 + pending.slotClips.size
        AlertDialog(
            onDismissRequest = { confirmSet = null },
            title = {
                Text(
                    stringResource(R.string.archive_set_confirm_title, totalSlots),
                    style = S3.type.section,
                    color = c.paint,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(S3.s)) {
                    Text(
                        stringResource(
                            R.string.archive_set_confirm_text,
                            pending.unbackedNames.joinToString(", "),
                            pending.setTitle,
                        ),
                        style = S3.type.body,
                        color = c.paint,
                    )
                    Text(stringResource(R.string.labx_clip_factory_warning), style = S3.type.body, color = c.lamp)
                    if (canSend) {
                        Spacer(Modifier.height(S3.xs))
                        QuietButton(
                            stringResource(R.string.archive_record_first_action),
                            onClick = {
                                confirmSet = null
                                val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                                if (hasMic) {
                                    preview.stop()
                                    vm.soundRunner.recordSpecific(pending.unbackedIds) {
                                        ClipJobs.startSoundSet(vm, pending.setTitle, pending.bellClip, pending.slotClips)
                                    }
                                } else {
                                    pendingMicForSet = pending
                                    runCatching { setMicPermLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmSet = null
                    ClipJobs.startSoundSet(vm, pending.setTitle, pending.bellClip, pending.slotClips)
                }) {
                    Text(stringResource(R.string.soundlab_clip_confirm_ok), style = S3.type.bodyStrong, color = c.lamp)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmSet = null }) {
                    Text(stringResource(R.string.soundlab_clip_cancel), style = S3.type.bodyStrong, color = c.paint)
                }
            },
        )
    }
}

@Composable
private fun ArchiveEntryRow(
    item: ArchiveItem,
    preview: BellPreview,
    sendEnabled: Boolean,
    locale: Locale,
    onSend: () -> Unit,
    onDelete: () -> Unit,
) {
    val c = S3.colors
    val haptics = rememberHaptics()
    val playing = preview.playingFileId == item.id
    val waveFrame = remember(item.id) { MatrixFrame(item.wave24) }

    var progress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(playing, item.seconds) {
        progress = 0f
        val spanMs = item.seconds * 1000f
        if (!playing || spanMs <= 0f) return@LaunchedEffect
        while (true) {
            withFrameMillis { }
            progress = (preview.positionMs() / spanMs).coerceIn(0f, 1f)
        }
    }

    val emoji = remember(item.soundId, item.bundledId) {
        item.bundledId?.let { id -> BundledBell.entries.firstOrNull { it.name == id }?.emoji }
            ?: item.soundId?.let { sid -> SOUNDS.firstOrNull { it.id == sid }?.emoji }
            ?: "🔊"
    }
    val kindLabel = when {
        item.sourceTag == "S6" -> stringResource(R.string.archive_kind_s6)
        item.sourceTag == "CC0" -> stringResource(R.string.archive_kind_cc0)
        item.kind == ArchiveKind.DUMP -> stringResource(R.string.archive_kind_dump)
        item.kind == ArchiveKind.RECORDED -> stringResource(R.string.archive_kind_recorded)
        item.kind == ArchiveKind.SENT -> stringResource(R.string.archive_kind_sent)
        else -> stringResource(R.string.archive_kind_imported)
    }
    val dateStamp = (item.lastSentAt.takeIf { it > 0L } ?: item.firstSeenAt).takeIf { it > 0L }
    val caption = if (dateStamp != null) {
        val dateStr = DateFormat.getDateInstance(DateFormat.SHORT, locale).format(Date(dateStamp))
        stringResource(R.string.archive_row_meta, kindLabel, dateStr)
    } else {
        kindLabel
    }
    val secShown = stringResource(R.string.bells_seconds, bellSecondsNumber(item.seconds, locale))
    val actionLabel = stringResource(if (playing) R.string.bells_stop_action else R.string.bells_play_action)

    Row(Modifier.fillMaxWidth().heightIn(min = 72.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier
                .weight(1f)
                .clickable(role = Role.Button, onClickLabel = actionLabel) {
                    haptics.tick()
                    preview.toggleFile(item.id, item.file, item.isVmSound)
                }
                .semantics { contentDescription = "${item.name}, $secShown, $caption" }
                .padding(top = 10.dp, bottom = 10.dp, end = S3.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PlayGlyph(playing, Modifier.width(24.dp))
            Spacer(Modifier.width(12.dp))
            SoundEmoji(emoji)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f).clearAndSetSemantics { }) {
                Text(
                    item.name,
                    style = S3.type.bodyStrong,
                    color = if (playing) c.led else c.paint,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BellWave(waveFrame, playing, { progress }, Modifier.width(96.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(secShown, style = S3.type.label, color = c.fog, maxLines = 1, softWrap = false)
                }
                Text(
                    if (playing) stringResource(R.string.bells_state_playing) else caption,
                    style = S3.type.caption,
                    color = if (playing) c.led else c.fog,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        UnderlinedAction(
            text = stringResource(R.string.archive_send_action),
            onClick = onSend,
            enabled = sendEnabled,
        )
        UnderlinedAction(
            text = stringResource(R.string.archive_delete_action),
            onClick = onDelete,
            color = c.fog,
        )
    }
}

@Composable
private fun SendTargetDialog(
    vm: AppViewModel,
    item: ArchiveItem,
    onDismiss: () -> Unit,
    onSentQueued: () -> Unit,
) {
    val c = S3.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val foghorn = BellTone.FOGHORN.label

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.archive_send_sheet_title, item.name), style = S3.type.section, color = c.paint)
        },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Hairline()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clickable(role = Role.Button) {
                            vm.chooseKeptBell(item.id)
                            onSentQueued()
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.archive_send_bell_slot, foghorn), style = S3.type.bodyStrong, color = c.paint)
                }
                Hairline()
                ClipSlot.entries.forEach { slot ->
                    val slotName = SOUNDS.firstOrNull { it.id == slot.soundId }?.label ?: slot.name
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .clickable(role = Role.Button) {
                                ClipJobs.job.value = ClipJob.Converting(slot, item.name)
                                scope.launch {
                                    runCatching { ClipJobs.loadFromArchive(context.applicationContext, item) }.fold(
                                        onSuccess = { clip -> ClipJobs.job.value = ClipJob.Ready(slot, clip) },
                                        onFailure = { e ->
                                            ClipJobs.job.value = ClipJob.Failed(
                                                slot, null, dev.steven.s3control.audio.ClipFailReason.READ, null, e.message,
                                            )
                                        },
                                    )
                                }
                                onSentQueued()
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(slotName, style = S3.type.body, color = c.paint)
                    }
                    Hairline()
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.soundlab_clip_cancel), style = S3.type.bodyStrong, color = c.paint)
            }
        },
    )
}

@Composable
private fun BundledS6TargetDialog(
    vm: AppViewModel,
    item: BundledS6Sound,
    onDismiss: () -> Unit,
    onSentQueued: () -> Unit,
) {
    val c = S3.colors
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val foghorn = BellTone.FOGHORN.label

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.archive_send_sheet_title, item.name), style = S3.type.section, color = c.paint)
        },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Hairline()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clickable(role = Role.Button) {
                            vm.chooseBundledS6Bell(item)
                            onSentQueued()
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.archive_send_bell_slot, foghorn), style = S3.type.bodyStrong, color = c.paint)
                }
                Hairline()
                ClipSlot.entries.forEach { slot ->
                    val slotName = SOUNDS.firstOrNull { it.id == slot.soundId }?.label ?: slot.name
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .clickable(role = Role.Button) {
                                ClipJobs.job.value = ClipJob.Converting(slot, item.name)
                                scope.launch {
                                    runCatching { withContext(Dispatchers.IO) { BundledS6.loadClip(app, item) } }.fold(
                                        onSuccess = { clip -> ClipJobs.job.value = ClipJob.Ready(slot, clip) },
                                        onFailure = { e ->
                                            ClipJobs.job.value = ClipJob.Failed(
                                                slot, null, dev.steven.s3control.audio.ClipFailReason.READ, null, e.message,
                                            )
                                        },
                                    )
                                }
                                onSentQueued()
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(slotName, style = S3.type.body, color = c.paint)
                    }
                    Hairline()
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.soundlab_clip_cancel), style = S3.type.bodyStrong, color = c.paint)
            }
        },
    )
}

/** 36-column cover dot-matrix frame during an active microphone recording run: BELL (5) + gap(2) + liveMic(24) + gap(1) + bar(4). */
internal fun soundRunCoverFrame(run: SoundRunState): MatrixFrame =
    MatrixFrame.text(MatrixFont.BELL.toString()) +
        MatrixFrame.gap(2) +
        MatrixFrame(run.liveMatrix) +
        MatrixFrame.gap(1) +
        MatrixFrame.bar(run.fraction, 4)

/** 40-column inner-screen top-tube frame during an active microphone recording run: BELL (5) + gap(2) + liveMic(24) + gap(2) + bar(7). */
internal fun soundRunTubeFrame(run: SoundRunState): MatrixFrame =
    MatrixFrame.text(MatrixFont.BELL.toString()) +
        MatrixFrame.gap(2) +
        MatrixFrame(run.liveMatrix) +
        MatrixFrame.gap(2) +
        MatrixFrame.bar(run.fraction, 7)

@Composable
private fun formatArchiveBytes(bytes: Long, locale: Locale): String {
    if (bytes >= 1_000_000L) {
        val mb = DecimalFormat("0.0", DecimalFormatSymbols.getInstance(locale)).format(bytes / 1_000_000.0)
        return stringResource(R.string.archive_size_mb, mb)
    }
    val kb = ((bytes + 500L) / 1000L).toInt().coerceAtLeast(1)
    return stringResource(R.string.archive_size_kb, kb)
}

private suspend fun shareArchiveZip(context: Context, vm: AppViewModel) {
    val file = withContext(Dispatchers.IO) {
        val exportsDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val out = File(exportsDir, "yaba-klang-archiv.zip")
        out.outputStream().use { vm.soundArchive.exportZip(it) }
        out
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val subject = context.getString(R.string.archive_export_subject)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, subject)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching {
        context.startActivity(Intent.createChooser(send, subject).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

internal fun openAppDetailsSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", context.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
