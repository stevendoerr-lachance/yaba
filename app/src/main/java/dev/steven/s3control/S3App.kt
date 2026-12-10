package dev.steven.s3control

import android.app.Application
import dev.steven.s3control.audio.AndroidSoundMic
import dev.steven.s3control.audio.AppSoundQueueOps
import dev.steven.s3control.audio.FlashDump
import dev.steven.s3control.audio.SoundArchive
import dev.steven.s3control.audio.SoundQueue
import dev.steven.s3control.ble.BellTone
import dev.steven.s3control.ble.BikeController
import dev.steven.s3control.ble.BikeFamily
import dev.steven.s3control.ble.BikeGuard
import dev.steven.s3control.ble.BikeLab
import dev.steven.s3control.ble.LabProtocol
import dev.steven.s3control.ble.Link
import dev.steven.s3control.ble.LockState
import dev.steven.s3control.ble.Op
import dev.steven.s3control.ble.SOUNDS
import dev.steven.s3control.ble.SoundRunBlock
import dev.steven.s3control.ble.SoundRunOps
import dev.steven.s3control.ble.SoundRunner
import dev.steven.s3control.ble.SoundTiers
import dev.steven.s3control.data.AccountRepository
import dev.steven.s3control.data.Settings
import dev.steven.s3control.data.VanMoofApi
import dev.steven.s3control.data.Vault
import dev.steven.s3control.ride.EventLog
import dev.steven.s3control.ride.RideRecorder
import dev.steven.s3control.ui.s2.S2DriveWatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class S3App : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        I18n.init(this)
        graph = AppGraph(this)
        // S2 drive diagnosis: catch every S2 error code from the start, not only while its screen is open.
        S2DriveWatch.attach(this, graph)
    }
}

/** Process-wide singletons. The bike link lives here so it survives fold/unfold and rotation. */
class AppGraph(app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val log = EventLog()
    val vault = Vault(app)
    val api = VanMoofApi()
    val account = AccountRepository(vault, api)
    val settings = Settings(app)
    val bike = BikeController(app, log, scope)
    val lab = BikeLab(bike, scope, log)
    val recorder = RideRecorder(app, bike, log, scope)
    /** Durable sound archive (`filesDir/soundarchive`), shared across Custom Bell, Klang-Labor and Archiv. */
    val soundArchive = SoundArchive(app)
    /** The Wache (the guard design): armed by a tap, it watches the bike and sounds its siren on movement. */
    val guard = BikeGuard(app, bike, log, scope) {
        // An unreadable vault is not "no bikes": retry once, and if still unreadable let the armed Wache wait in its store.
        if (account.readError.value != null) account.reload()
        account.contents.value.bikes.takeIf { account.readError.value == null && account.vaultError.value == null }
    }
    /** Process-wide microphone recording runner so runs survive foldable cover/inner switches. */
    val soundRunner = SoundRunner(
        archive = soundArchive,
        defaultOps = object : SoundRunOps {
            override fun blocked(): SoundRunBlock? {
                val s = bike.state.value
                return when {
                    !s.isReady -> SoundRunBlock.NOT_CONNECTED
                    s.family != BikeFamily.S3 && s.family != BikeFamily.UNKNOWN -> SoundRunBlock.NOT_S3
                    guard.state.value.active -> SoundRunBlock.GUARD_ACTIVE
                    Op.UPLOAD in s.busy || Op.BIKE_LOG in s.busy -> SoundRunBlock.TRANSFER_BUSY
                    !LabProtocol.isParked(s) -> SoundRunBlock.NOT_PARKED
                    else -> null
                }
            }

            override fun isDisturbed(initialLock: LockState?): Boolean {
                val s = bike.state.value
                if (!LabProtocol.isParked(s) || guard.state.value.active) return true
                return initialLock != null && s.lock != null && s.lock != initialLock
            }

            override fun currentLock(): LockState? = bike.state.value.lock

            override fun tierOf(soundId: Int): SoundTiers.Tier? = lab.state.value.soundTiers?.tierOf(soundId)

            override fun bikeInfo(): Triple<String?, String?, String?> {
                val s = bike.state.value
                return Triple(s.bike?.normalizedMac, s.bike?.name, s.firmware)
            }

            override fun soundLabel(soundId: Int): String =
                SOUNDS.firstOrNull { it.id == soundId }?.label ?: FlashDump.defaultSlotName(soundId)

            override suspend fun playNow(soundId: Int) = bike.playNow(soundId)

            override suspend fun pause(ms: Long) = delay(ms)

            override fun onRunActive(active: Boolean) {
                bike.requestPoll("soundrun", if (active) 1_500L else null)
            }
        },
        defaultMic = AndroidSoundMic(app),
        scope = scope,
    )
    /**
     * The one send engine of Klang (UX 1.2 section 6.13): every sound for the bike goes through it, process-wide, so
     * a transfer outlives a closed sheet, a tab switch or a fold. [SoundQueue.demo] is the debug hook.
     */
    val soundQueue = SoundQueue(AppSoundQueueOps(app, bike, lab, guard, soundRunner, soundArchive), scope)

    init {
        scope.launch(Dispatchers.IO) {
            val s3Bikes = account.contents.value.bikes.filter {
                val f = BikeFamily.fromProfile(it.bleProfile)
                f == BikeFamily.S3 || f == BikeFamily.UNKNOWN
            }
            soundArchive.adoptLegacyIfNeeded(app.filesDir, singleS3Mac = s3Bikes.singleOrNull()?.normalizedMac)
            // Names stored broken by 1.1 ("S6 Â· Power2") are repaired once on disk, so a ZIP export carries clean ones.
            runCatching { soundArchive.migrateNamesIfNeeded() }
            // Klangbilder sent by 1.1.5 carry no set id: named after their family, they get it once (UX 1.2, Stand nach der Prüfung).
            runCatching { soundArchive.migrateSetIdsIfNeeded() }
            // A private build may carry the owner's own files (assets/own_sounds): they join the archive once.
            runCatching { dev.steven.s3control.audio.OwnSounds.adoptIfNeeded(app, soundArchive) }
        }
        scope.launch { settings.state.collect { bike.touchUnlock = it.touchUnlock } }
        // Login, refresh, import and rename change credentials; the live link must use the new ones.
        scope.launch { account.contents.collect { bike.updateCredentials(it.bikes) } }
        // The lab's assist-cut writes (siren, alarm stop, re-lock, sleep, self-test) stay off while the Wache owns the bike.
        lab.guardActive = { guard.state.value.active }
        // Self-healing bell fallback: if an earlier custom bell transfer broke after erasing Foghorn (0x18),
        // switch the bike's active handlebar bell to Ding-Dong (0x0A) on link-ready so the rider's bell is never silent.
        scope.launch {
            var lastReadyMac: String? = null
            bike.state.collect { s ->
                if (s.link != Link.READY) {
                    lastReadyMac = null
                    return@collect
                }
                val mac = s.bike?.normalizedMac ?: return@collect
                if (s.family != BikeFamily.S3 && s.family != BikeFamily.UNKNOWN) return@collect
                if (s.bell == null || Op.UPLOAD in s.busy) return@collect
                if (lastReadyMac == mac) return@collect
                lastReadyMac = mac
                val slot = soundArchive.slotState(mac, SoundArchive.BELL_SLOT_KEY)
                if (slot.empty && slot.damagedId != null && !slot.fallbackBellApplied && s.bell == BellTone.FOGHORN) {
                    soundArchive.markFallbackBellApplied(mac)
                    bike.setBell(BellTone.BELL)
                }
            }
        }
        // An armed Wache survives app kill and phone reboot: resume it (the service is started by the view model or the boot receiver).
        guard.restore()
    }
}
