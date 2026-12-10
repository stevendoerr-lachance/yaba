package dev.steven.s3control

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.steven.s3control.audio.ArchiveItem
import dev.steven.s3control.audio.BellSlotRecord
import dev.steven.s3control.audio.BellSlotStore
import dev.steven.s3control.audio.BundledS6
import dev.steven.s3control.audio.BundledS6Sound
import dev.steven.s3control.audio.PlaceView
import dev.steven.s3control.audio.Places
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.SoundPlan
import dev.steven.s3control.audio.SoundQueueState
import dev.steven.s3control.audio.SlotState
import dev.steven.s3control.audio.SoundArchive
import dev.steven.s3control.ble.BikeController
import dev.steven.s3control.ble.BikeFamily
import dev.steven.s3control.ble.BikeGuard
import dev.steven.s3control.ble.BikeLab
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.GuardState
import dev.steven.s3control.ble.LabState
import dev.steven.s3control.ble.SoundRunState
import dev.steven.s3control.ble.SoundRunner
import kotlinx.coroutines.CoroutineScope
import dev.steven.s3control.data.AccountBikes
import dev.steven.s3control.data.AppSettings
import dev.steven.s3control.data.BikeCredentials
import dev.steven.s3control.data.OfficialApp
import dev.steven.s3control.data.Share
import dev.steven.s3control.data.Vault
import dev.steven.s3control.ride.EventLog
import dev.steven.s3control.ride.RideRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One async account operation at a time; the UI shows [running], [error] or [info]. */
data class AccountOp(val running: Boolean = false, val error: String? = null, val info: String? = null)

data class SharesState(
    val loading: Boolean = false,
    val shares: List<Share>? = null,
    val error: String? = null,
    val info: String? = null,
)

/**
 * The single façade the UI talks to. Bike commands go straight to [bike];
 * account and sharing are wrapped with UI-friendly state here; sounds go through [soundQueue].
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = (app as S3App).graph

    val bike: BikeController get() = graph.bike
    val bikeState: StateFlow<BikeState> = graph.bike.state

    /** Bike-Lab / Sound-Lab / Experimente (ble/BikeLab.kt). UI calls these for the lab screens. */
    val lab: BikeLab get() = graph.lab
    val labState: StateFlow<LabState> = graph.lab.state

    /** The Wache (ble/BikeGuard.kt, the guard design): arm, disarm, silence; [guardState] for the screens. */
    val guard: BikeGuard get() = graph.guard
    val guardState: StateFlow<GuardState> = graph.guard.state

    /** Klang-Archiv store and process-wide microphone recording runner. */
    val appScope: CoroutineScope get() = graph.scope
    val soundArchive: SoundArchive get() = graph.soundArchive
    val soundRunner: SoundRunner get() = graph.soundRunner
    val soundRunState: StateFlow<SoundRunState> = graph.soundRunner.state
    val vault: StateFlow<Vault.Contents> = graph.account.contents
    val events: StateFlow<List<EventLog.Event>> = graph.log.events
    val recorder: StateFlow<RideRecorder.Status> = graph.recorder.status
    val settings: StateFlow<AppSettings> = graph.settings.state
    /** Non-null while the startup vault read failed (an empty bike list is then no reason to reset onboarding). */
    val vaultReadError: StateFlow<String?> = graph.account.readError

    fun retryVaultRead() {
        viewModelScope.launch(Dispatchers.IO) {
            if (graph.account.reload()) graph.guard.restore()
        }
    }

    private val _account = MutableStateFlow(AccountOp())
    val account: StateFlow<AccountOp> = _account.asStateFlow()

    private val _shares = MutableStateFlow(SharesState())
    val shares: StateFlow<SharesState> = _shares.asStateFlow()

    val isLoggedIn: Boolean get() = graph.account.isLoggedIn

    // --- Account -------------------------------------------------------------------------------

    fun login(email: String, password: String, onSuccess: (AccountBikes) -> Unit = {}) = accountOp {
        val result = graph.account.login(email, password)
        val info = buildString {
            append(I18n.plural(R.plurals.core_account_bikes_loaded, result.bikes.size, result.bikes.size))
            if (result.skipped.isNotEmpty()) append(" ").append(I18n.get(R.string.core_account_without_key, result.skipped.joinToString()))
        }
        onSuccess(result)
        info
    }

    fun refreshBikes() = accountOp {
        val r = graph.account.refreshBikes()
        I18n.plural(R.plurals.core_account_bikes_refreshed, r.bikes.size, r.bikes.size)
    }

    /**
     * The key vault's error when the write just made did not go through (nothing was changed then), as the line the
     * account's screens show; null when it was stored. Every write sets or clears the repository's error, so this is
     * read straight after the call.
     */
    private fun vaultFailure(): AccountOp? = graph.account.vaultError.value?.let { AccountOp(error = it) }

    fun logout() {
        graph.account.logout()
        _account.value = vaultFailure() ?: AccountOp(info = I18n.get(R.string.core_account_logged_out))
    }

    fun addManualBike(bike: BikeCredentials) {
        graph.account.addManual(bike)
        _account.value = vaultFailure() ?: AccountOp(info = I18n.get(R.string.core_account_bike_added, bike.name))
    }

    fun removeBike(mac: String) {
        if (bikeState.value.bike?.normalizedMac == dev.steven.s3control.data.normalizeMac(mac)) graph.bike.disconnect()
        graph.account.remove(mac)
        vaultFailure()?.let { _account.value = it }
    }

    fun renameBike(mac: String, name: String) {
        graph.account.rename(mac, name)
        vaultFailure()?.let { _account.value = it }
    }

    /** Garage: S3/X3 or S2/X2 for a bike the account does not describe. A live link reconnects with the new driver. */
    fun setBikeModel(mac: String, model: BikeFamily) {
        graph.account.setModel(mac, model)
        vaultFailure()?.let { _account.value = it }
    }

    fun exportKeys(): String = graph.account.exportKeys()

    fun importKeys(text: String) {
        _account.value = runCatching { graph.account.importKeys(text) }.fold(
            onSuccess = {
                val n = I18n.plural(R.plurals.core_account_imported, it.imported, it.imported)
                val skipped = I18n.plural(R.plurals.core_account_import_skipped, it.skipped, it.skipped)
                AccountOp(info = if (it.skipped > 0) "$n $skipped" else n)
            },
            onFailure = { AccountOp(error = it.message ?: I18n.get(R.string.core_account_import_failed)) },
        )
    }

    fun clearAccountMessage() = _account.update { it.copy(error = null, info = null) }

    private fun accountOp(block: suspend () -> String?) {
        if (_account.value.running) return
        _account.value = AccountOp(running = true)
        viewModelScope.launch {
            _account.value = runCatching { block() }.fold(
                onSuccess = { AccountOp(info = it) },
                onFailure = { AccountOp(error = it.message ?: I18n.get(R.string.core_error_unknown)) },
            )
        }
    }

    // --- Bike link -----------------------------------------------------------------------------

    fun connect(bike: BikeCredentials) {
        graph.account.setLastBike(bike.mac)
        graph.bike.connect(bike)
    }

    /** The bike to open on launch: the last one used, else the only one. */
    fun preferredBike(): BikeCredentials? {
        val c = vault.value
        return c.bikes.firstOrNull { it.normalizedMac == c.lastBikeMac } ?: c.bikes.singleOrNull()
    }

    // --- Sharing -------------------------------------------------------------------------------

    fun loadShares(info: String? = null) {
        val id = bikeState.value.bike?.id ?: return
        _shares.update { it.copy(loading = true, error = null, info = info) }
        viewModelScope.launch {
            _shares.value = runCatching { graph.account.shares(id) }.fold(
                onSuccess = { SharesState(shares = it, info = info) },
                onFailure = { SharesState(shares = _shares.value.shares, error = it.message, info = info) },
            )
        }
    }

    fun share(email: String, durationSeconds: Long?) {
        val id = bikeState.value.bike?.id ?: return
        _shares.update { it.copy(loading = true, error = null, info = null) }
        viewModelScope.launch {
            runCatching { graph.account.share(id, email, durationSeconds) }.fold(
                onSuccess = { loadShares(info = I18n.get(R.string.core_share_shared_with, email.trim())) },
                onFailure = { e -> _shares.update { it.copy(loading = false, error = e.message) } },
            )
        }
    }

    fun revokeShare(guid: String) {
        _shares.update { it.copy(loading = true, error = null, info = null) }
        viewModelScope.launch {
            runCatching { graph.account.revoke(guid) }.fold(
                onSuccess = { loadShares(info = I18n.get(R.string.core_share_revoked)) },
                onFailure = { e -> _shares.update { it.copy(loading = false, error = e.message) } },
            )
        }
    }

    // --- Custom bell ---------------------------------------------------------------------------

    private val bellSlots = BellSlotStore(app)

    val activeBikeMac: StateFlow<String?> = combine(
        bikeState.map { it.bike?.normalizedMac }.distinctUntilChanged(),
        vault.map { c -> (c.bikes.firstOrNull { it.normalizedMac == c.lastBikeMac } ?: c.bikes.singleOrNull())?.normalizedMac }
            .distinctUntilChanged(),
    ) { live, preferred -> live ?: preferred }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val archiveItems: StateFlow<List<ArchiveItem>> = soundArchive.revision
        .mapLatest { withContext(Dispatchers.IO) { runCatching { soundArchive.items() }.getOrDefault(emptyList()) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** What the custom bell slot of the connected bike (else the preferred one) holds, as far as YABA sent it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val bellSlot: StateFlow<BellSlotRecord?> = combine(activeBikeMac, soundArchive.revision) { mac, _ -> mac }
        .mapLatest { mac ->
            mac?.let {
                withContext(Dispatchers.IO) {
                    runCatching { soundArchive.bellSlotRecord(it) ?: bellSlots.load(it) }.getOrNull()
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // --- Klang 1.2: places, plans and the send queue (UX 1.2 section 6.13) -----------------------

    /** The one send queue (process-wide, survives tabs, sheets and folds). */
    val soundQueue: StateFlow<SoundQueueState> = graph.soundQueue.state

    /** Bytes per second of finished transfers per normalized MAC (the plan sheet's time estimate). */
    val soundQueueRates: StateFlow<Map<String, Long>> = graph.soundQueue.lastRateBytesPerSec

    /** The optional S6 pack's catalog (empty in a public build). */
    val s6Catalog: StateFlow<List<BundledS6Sound>> = kotlinx.coroutines.flow.flow {
        emit(withContext(Dispatchers.IO) { BundledS6.catalog(getApplication()) })
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * What the six places hold and, from the same read of the bike's slot file, the custom bell slot's state (null
     * without a bike): read from disk once per archive change; the queue steps are laid over the places.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val placesBase: StateFlow<Pair<List<PlaceView>, SlotState?>> =
        combine(activeBikeMac, soundArchive.revision, s6Catalog) { mac, _, pack -> mac to pack }
            .mapLatest { (mac, pack) ->
                withContext(Dispatchers.IO) {
                    val states = runCatching { soundArchive.slotStates(mac) }.getOrNull()
                    val views = runCatching {
                        val slots = SoundPlace.entries.associateWith { states!!.getValue(it.slotKey) }
                        Places.views(slots, soundArchive.items(), mac, pack, SoundQueueState.Idle)
                    }.getOrDefault(emptyList())
                    views to (if (mac != null) states?.get(SoundArchive.BELL_SLOT_KEY) else null)
                }
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList<PlaceView>() to null)

    /** The custom bell slot of the connected (else the preferred) bike: what it holds and what is kept of the original. */
    val bellSlotState: StateFlow<SlotState?> = placesBase.map { it.second }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The six places of the connected (else the preferred) bike, with the queue's step on each. */
    val places: StateFlow<List<PlaceView>> = combine(placesBase, soundQueue) { read, queue -> Places.withQueue(read.first, queue) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Runs [plan] in the queue; [recordFirst]: places whose factory tone is recorded before anything is sent. */
    fun sendPlan(plan: SoundPlan, recordFirst: Set<SoundPlace> = emptySet()) = graph.soundQueue.start(plan, recordFirst)

    /** "Rest senden": the failed plan once more from the step that failed. */
    fun resumeQueue() = graph.soundQueue.resume()

    /** Clears a finished or failed plan ("Später", "Schließen" after done). */
    fun dismissQueue() = graph.soundQueue.dismiss()

    /** Plays what [place] holds on the bike (its sound id; the bike plays whatever the place holds). */
    fun playPlaceOnBike(place: SoundPlace) {
        val known = dev.steven.s3control.ble.SOUNDS.firstOrNull { it.id == place.soundId }
        val sound = known ?: dev.steven.s3control.ble.Sound(
            place.soundId,
            I18n.get(R.string.klang_place_bell),
            dev.steven.s3control.ble.SoundGroup.HORN,
        )
        graph.bike.play(sound)
    }

    /**
     * Whether the bike may play a sound now: connected, standing, no Wache, no transfer and no recording (the bike plays
     * one thing at a time, and the microphone must not hear it). The same as the UI's rememberBikePlayable, for code
     * that runs on after a tap.
     */
    fun bikePlayableNow(): Boolean {
        val s = bikeState.value
        return s.isReady && dev.steven.s3control.ble.LabProtocol.isParked(s) && !guardState.value.active &&
            !soundRunState.value.running && soundQueue.value !is SoundQueueState.Running &&
            dev.steven.s3control.ble.Op.UPLOAD !in s.busy
    }

    /** The one running „Alle am Bike anhören“ ([playPlacesOnBike]). */
    private var placesJob: Job? = null

    /**
     * „Alle am Bike anhören“: the [places] one after the other, 1,5 s apart. Asks again before every one whether the bike
     * may play (the owner may ride off, arm the Wache or start a recording meanwhile) and stops at the first no. One run
     * at a time: a tap while it runs starts over from the first place; [stopPlacesOnBike] ends it.
     */
    fun playPlacesOnBike(places: List<SoundPlace>) {
        placesJob?.cancel()
        placesJob = viewModelScope.launch {
            places.forEachIndexed { i, p ->
                if (i > 0) kotlinx.coroutines.delay(1_500)
                if (!bikePlayableNow()) return@launch
                playPlaceOnBike(p)
            }
        }
    }

    /** Stops a running „Alle am Bike anhören“ (its sheet closes); the tone the bike plays right now still ends by itself. */
    fun stopPlacesOnBike() {
        placesJob?.cancel()
    }

    // --- Official VanMoof app ------------------------------------------------------------------

    fun officialAppInstalled(): Boolean = OfficialApp.installed(getApplication())

    /** Push the VanMoof app out of the background, then look for the bike again. */
    fun quitOfficialApp() {
        OfficialApp.pushOutOfBackground(getApplication())
        val s = bikeState.value
        val bike = s.bike ?: return
        if (s.link == dev.steven.s3control.ble.Link.OFFLINE) connect(bike) else graph.bike.retryNow()
    }

    /** Its App info page (Force stop, Permissions → Nearby devices). False if it could not be opened. */
    fun openOfficialAppInfo(): Boolean = OfficialApp.openAppInfo(getApplication())

    // --- Intro ----------------------------------------------------------------------------------

    private val _introReplay = MutableStateFlow(0)
    /** Bumped when the user asks to see the opening again; MainActivity plays it on change. */
    val introReplay: StateFlow<Int> = _introReplay.asStateFlow()

    fun replayIntro() { _introReplay.value++ }

    // --- Bike log -------------------------------------------------------------------------------

    /** Result of the last internal-log download; survives tab switches and fold/unfold. */
    data class BikeLog(
        val text: String?,
        val atMillis: Long,
        val failed: Boolean,
        /** The download requested every block up to the bike's count (no early stop after empty answers).
         *  Read by the Fahrtenschreiber's log-seek guard (ui/screens/LogInsightsScreen.kt). */
        val complete: Boolean = false,
    )

    private val _bikeLog = MutableStateFlow<BikeLog?>(null)
    val bikeLog: StateFlow<BikeLog?> = _bikeLog.asStateFlow()

    fun readBikeLog() = graph.bike.readBikeLog { text ->
        val now = System.currentTimeMillis()
        // Called before readBikeLog's finally clears logProgress: 1f means the loop reached the last block.
        val complete = text != null && (graph.bike.state.value.logProgress ?: 0f) >= 1f
        _bikeLog.value = BikeLog(text, now, failed = text == null, complete = complete)
        // On disk at once: the lines before a shutdown are the evidence, and process death would lose them.
        if (!text.isNullOrEmpty()) {
            graph.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val dir = java.io.File(getApplication<Application>().filesDir, "logs").apply { mkdirs() }
                    val stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                        .withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(now))
                    java.io.File(dir, "bikelog-$stamp.txt").writeText(text)
                }
            }
        }
    }

    fun clearBikeLog() { _bikeLog.value = null }

    /**
     * Mac the shell already auto-connected to in this process. Lives here (not in saved state) so a
     * manual disconnect stays a disconnect, while a restart after process death connects again.
     */
    var autoConnectTriedMac: String? = null

    // --- Ride logger & settings ----------------------------------------------------------------

    fun stopRideLogger() = graph.recorder.stop()
    fun rideLogs() = graph.recorder.files()
    fun shareRideLog(file: java.io.File) = graph.recorder.shareIntent(file)
    fun deleteRideLog(file: java.io.File) = graph.recorder.delete(file)
    fun clearEvents() = graph.log.clear()

    fun updateSettings(transform: (AppSettings) -> AppSettings) = graph.settings.update(transform)

    // --- Cockpit (handlebar view, ui/cockpit) ----------------------------------------------------

    private val cockpit = dev.steven.s3control.ui.cockpit.CockpitController(graph, viewModelScope, bikeLog)
    private val cockpitPrefsStore = dev.steven.s3control.ui.cockpit.CockpitRuntime.prefs(app)

    /** True while the full-screen cockpit replaces both shells. */
    val cockpitOpen: StateFlow<Boolean> = cockpit.open

    /** Session, bike state, logger, bike log and a 1 s clock folded into one value; null while closed. */
    val cockpitView: StateFlow<dev.steven.s3control.ui.cockpit.CockpitView?> = cockpit.view

    val cockpitPrefs: StateFlow<dev.steven.s3control.ui.cockpit.CockpitPrefsState> = cockpitPrefsStore.state

    fun updateCockpitPrefs(transform: (dev.steven.s3control.ui.cockpit.CockpitPrefsState) -> dev.steven.s3control.ui.cockpit.CockpitPrefsState) =
        cockpitPrefsStore.update(transform)

    /** Raw cause of the last failed logger start from the cockpit or Diagnose (null once one worked). */
    val cockpitLoggerError: StateFlow<String?> = dev.steven.s3control.ui.cockpit.CockpitRuntime.loggerError

    /** Starts the ride logger and records the outcome for [cockpitLoggerError]. */
    fun startRideLoggerReporting(): Boolean {
        val error = runCatching { graph.recorder.start() }.exceptionOrNull()
        dev.steven.s3control.ui.cockpit.CockpitRuntime.loggerError.value = error?.let { it.message ?: it.javaClass.simpleName }
        return error == null
    }

    /** New session, live feed and the fast poll claim. */
    fun openCockpit() = cockpit.open()

    /**
     * Entry from the riding suggestion: the logger only starts when nothing has to be asked,
     * so no permission dialog ever shows up while riding.
     */
    fun openCockpitFromRiding() {
        if (cockpitPrefsStore.state.value.startsLogger && !recorder.value.active &&
            dev.steven.s3control.ui.BlePermissions.notificationsGranted(getApplication())
        ) {
            startRideLoggerReporting()
        }
        cockpit.open()
    }

    /** Restores the poll interval; marks and a dismissed takeover stay for the next opening. */
    fun closeCockpit() = cockpit.close()

    /** "Marke n" into the event log and the running ride log; null within 1.5 s of the last mark. */
    fun markMoment(viaKey: Boolean = false): Int? = cockpit.mark(viaKey)

    fun tagSituation(tag: dev.steven.s3control.ui.cockpit.SituationTag) = cockpit.tag(tag)

    /** The big capsule in takeover phase 1: sets the moment's mark once, then acknowledges. */
    fun cockpitTakeoverTap() = cockpit.takeoverTap()

    fun cockpitDismissTakeover() = cockpit.dismissTakeover()

    fun cockpitReopenTakeover() = cockpit.reopenTakeover()

    /** What the back gesture does inside the cockpit; CLOSE means the screen should close now. */
    fun cockpitBack(): dev.steven.s3control.ui.cockpit.BackResult = cockpit.back()

    /** The riding suggestion's "Nicht jetzt", for the rest of the process. */
    var cockpitSuggestDismissed: Boolean
        get() = dev.steven.s3control.ui.cockpit.CockpitRuntime.suggestDismissed
        set(value) { dev.steven.s3control.ui.cockpit.CockpitRuntime.suggestDismissed = value }

    init {
        dev.steven.s3control.ui.cockpit.CockpitRuntime.ensureBatteryWatch(graph)
        // An armed Wache restored at process start gets its foreground service now (the app is in the foreground).
        graph.guard.ensureService()
        if (dev.steven.s3control.ui.cockpit.CockpitRuntime.consumeOpenOnLaunch()) cockpit.open()
    }

    override fun onCleared() {
        cockpit.close()
        super.onCleared()
    }
}
