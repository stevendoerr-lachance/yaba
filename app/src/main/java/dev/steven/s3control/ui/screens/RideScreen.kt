package dev.steven.s3control.ui.screens

import android.os.Build
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.ble.BikeFamily
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.BikeStatus
import dev.steven.s3control.ble.GuardPhase
import dev.steven.s3control.ble.GuardState
import dev.steven.s3control.ble.LightMode
import dev.steven.s3control.ble.Link
import dev.steven.s3control.ble.LockState
import dev.steven.s3control.ble.Op
import dev.steven.s3control.data.BikeCredentials
import dev.steven.s3control.ui.BleReadiness
import dev.steven.s3control.ui.ConsumeShellLink
import dev.steven.s3control.ui.Destination
import dev.steven.s3control.ui.FamilyGate
import dev.steven.s3control.ui.LinkPaths
import dev.steven.s3control.ui.LocalNavigator
import dev.steven.s3control.ui.cockpit.CockpitOffer
import dev.steven.s3control.ui.cockpit.CockpitRuntime
import dev.steven.s3control.ui.cockpit.rememberCockpitOpener
import dev.steven.s3control.ui.cockpit.rememberHeroCockpitOffer
import dev.steven.s3control.ui.components.BigButton
import dev.steven.s3control.ui.components.Fact
import dev.steven.s3control.ui.components.GuardArmSheet
import dev.steven.s3control.ui.components.GuardHistorySheet
import dev.steven.s3control.ui.components.GuardPost
import dev.steven.s3control.ui.components.GuardSheets
import dev.steven.s3control.ui.components.Hint
import dev.steven.s3control.ui.components.LinkIndicator
import dev.steven.s3control.ui.components.LocalShellBle
import dev.steven.s3control.ui.components.LocalShellBlePrompt
import dev.steven.s3control.ui.components.LocalShellCommands
import dev.steven.s3control.ui.components.Moment
import dev.steven.s3control.ui.components.OfficialAppNotice
import dev.steven.s3control.ui.components.OutburstStage
import dev.steven.s3control.ui.components.QuietButton
import dev.steven.s3control.ui.components.ShellCommandError
import dev.steven.s3control.ui.components.ShellCornerLine
import dev.steven.s3control.ui.components.ShellFitText
import dev.steven.s3control.ui.components.ShellLed
import dev.steven.s3control.ui.components.ShellNotice
import dev.steven.s3control.ui.components.UnlockSlider
import dev.steven.s3control.ui.components.coverUntilSentence
import dev.steven.s3control.ui.components.openAppSettings
import dev.steven.s3control.ui.components.rememberHaptics
import dev.steven.s3control.ui.components.rememberOutburstStage
import dev.steven.s3control.ui.components.rememberReducedMotion
import dev.steven.s3control.ui.components.skipOnTouch
import dev.steven.s3control.ui.theme.S3
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.delay

/** Commands whose errors the hero shows under the lock slider. */
internal val LockOps = setOf(Op.LOCK, Op.UNLOCK)

/** A proper name, the same in every language. */
private const val DefaultModel = "VanMoof S3"

/** The same for a bike YABA knows as an S2/X2 (the account usually names the model itself). */
private const val DefaultModelS2 = "VanMoof S2"

/** Where a link into Fahren wants the page to go ("ride/light", "ride/assist", "ride/shift"). */
enum class RideJump { ASSIST, LIGHT, SHIFT }

/**
 * The Fahren destination. On the cover screen: the bike on top, its controls below. In the right
 * pane of the inner screen ([wide]) the bike already sits in the left pane, so only the controls.
 * RideControls stays at the same place in both cases, so folding keeps its state (an open shifting section).
 * Links into Fahren (UX 1.2, 4.3) open the arm sheet, the history, or bring a riding control into view.
 */
@Composable
fun RideScreen(vm: AppViewModel, wide: Boolean, modifier: Modifier = Modifier) {
    val side = if (wide) S3.l else S3.gutter
    var jump by remember { mutableStateOf<RideJump?>(null) }
    ConsumeShellLink(Destination.RIDE) { link ->
        when (link.route) {
            LinkPaths.RIDE_GUARD_ARM -> GuardSheets.arm = true
            LinkPaths.RIDE_HISTORY -> GuardSheets.history = true
            LinkPaths.RIDE_ASSIST -> jump = RideJump.ASSIST
            LinkPaths.RIDE_LIGHT -> jump = RideJump.LIGHT
            LinkPaths.RIDE_SHIFT -> jump = RideJump.SHIFT
        }
    }
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = side, end = side, top = S3.l, bottom = S3.xl),
    ) {
        if (!wide) BikeHeroPanel(vm, controlsVisible = true, cover = true)
        RideControls(vm, inner = wide, afterHero = !wide, jump = jump, onJumped = { jump = null })
    }
}

// --- Hero ----------------------------------------------------------------------------------------

/**
 * The bike itself: name, link, the top tube with its matrix, the key numbers, the lock lever,
 * and whatever it takes to get connected. Does not scroll on its own.
 *
 * [controlsVisible]: RideControls are on screen next to or below the hero, so the hero leaves assist level and speed limit
 * to them and gives the battery the room. [base] (UX 1.2, 5.7) decides what stands below the name on the inner screen's left pane: RIDE today's hero and the
 * parking bar, SOUND the tube in the Klangrohr role and the fault in one line, DIAGNOSIS the tube, BIKE no tube at all (the
 * stage carries the one matrix). While the Wache is active the base is ignored: the tube and the Wachposten stand under
 * the name. [cover]: Fahren on the cover screen, which adds the facts under the Wachposten.
 */
@Composable
internal fun BikeHeroPanel(
    vm: AppViewModel,
    controlsVisible: Boolean,
    modifier: Modifier = Modifier,
    base: HeroBase = HeroBase.RIDE,
    cover: Boolean = false,
) {
    val s by vm.bikeState.collectAsStateWithLifecycle()
    val vault by vm.vault.collectAsStateWithLifecycle()
    val nav = LocalNavigator.current
    val readiness = LocalShellBle.current
    val bleReady = readiness?.ready != false
    val c = S3.colors

    val preferred = remember(vault) { vm.preferredBike() }
    val bike = s.bike ?: preferred
    val needsChoice = bike == null && vault.bikes.size > 1
    // Before the first connect the stored bike's family decides what the lever offers (an S2 locks with the foot);
    // the values, the link and busy stay the live state's.
    val s2TestMode by vm.bike.s2Prefs.testMode.collectAsStateWithLifecycle()
    val gate = FamilyGate.beforeConnect(s, preferred, s2TestMode)
    // The Wache owns the bike while it is active (UX 1.2, 5.5): tube, header, lever and what stands under the tube. S3 only.
    val guardState by vm.guardState.collectAsStateWithLifecycle()
    val guardOffered = FamilyGate.guard(gate)
    val guard = guardState.takeIf { it.active && guardOffered }
    val inputs = rememberTubeInputs(vm, s, bleReady, guard, base)
    val view = inputs.view
    // The tube says nothing of its own while it shows a transfer or a recording, where it plays the Klangrohr, and where
    // there is no tube (the Bike tab's stage).
    val callsAllowed = base == HeroBase.RIDE || base == HeroBase.DIAGNOSIS
    val tubeBusy = inputs.soundOwnsTube
    val unlockClock = remember { UnlockClock() }
    // Theft is a serious moment: while the Wache or a live mic recording is active the tube calls nothing out.
    val moments = rememberHeroMoments(vm, s, view, bike, bleReady, unlockClock, suppressed = guard != null || tubeBusy || !callsAllowed)
    // After more than 12 seconds without an answer the tube settles on the Bluetooth glyph: "?" for a bike that
    // is simply not found, the search word when the VanMoof app probably holds the connection.
    val res = LocalContext.current.resources
    val shown = if (moments.notFound) notFoundView(res, moments.vanMoofApp, view) else view
    val stage = rememberOutburstStage(calm = shown.frame, cue = moments.cue, blocked = !bleReady || guard != null || tubeBusy || !callsAllowed)
    GuardAlarmHaptics(guard)
    val openCockpit = rememberCockpitOpener(vm)
    val heroOffer = rememberHeroCockpitOffer(vm)
    val offerDismissed by CockpitRuntime.suggestDismissedState.collectAsStateWithLifecycle()
    val config = LocalConfiguration.current

    // The last moment the bike was connected: the facts below say from when their values are once it is not.
    var lastReadyAt by rememberSaveable { mutableLongStateOf(0L) }
    val ready = s.isReady
    DisposableEffect(ready) {
        if (ready) lastReadyAt = System.currentTimeMillis()
        onDispose { if (ready) lastReadyAt = System.currentTimeMillis() }
    }

    // Shipping-mode warning outside the cockpit (BRAND Block 7): two reject pulses 300 ms apart, short message while
    // moving, full recovery guidance after stopping until a healthy non-shipping connection returns.
    val haptics = rememberHaptics()
    val reducedMotion = rememberReducedMotion()
    var shippingAtMillis by rememberSaveable { mutableLongStateOf(0L) }
    LaunchedEffect(s.shippingImminent) {
        if (s.shippingImminent) {
            if (shippingAtMillis == 0L) shippingAtMillis = System.currentTimeMillis()
            if (!reducedMotion) {
                haptics.reject()
                delay(300)
                haptics.reject()
            }
        }
    }
    LaunchedEffect(s.isReady, s.shippingImminent, s.status) {
        if (s.isReady && !s.shippingImminent && s.status != BikeStatus.SHIPPING && s.status != null) {
            shippingAtMillis = 0L
        }
    }

    // Faults count only from a bike that is connected; a list kept from earlier is one quiet line.
    val faults = if (ready) s.faults else emptyList()
    val tubeShown = guard != null || base != HeroBase.BIKE
    // On the inner screen's other tabs the tube is a way back to Fahren.
    val tubeToRide = !cover && guard == null && (base == HeroBase.SOUND || base == HeroBase.DIAGNOSIS)

    Column(modifier.fillMaxWidth().skipOnTouch(stage)) {
        HeroHeader(s, guard)
        Spacer(Modifier.height(S3.m))

        if (bike != null) {
            ShellFitText(bike.name, S3.type.display, c.paint)
            // While the Wache is active every line counts: the Wachposten has to fit the first screen.
            if (guard == null) {
                Spacer(Modifier.height(S3.xs))
                Text(bikeCaption(bike, if (s.bike != null) s.family else bike.family), style = S3.type.caption, color = c.fog)
            }
        } else {
            ShellFitText(
                stringResource(if (needsChoice) R.string.shell_hero_which_bike else R.string.shell_hero_no_bike),
                S3.type.display,
                c.paint,
            )
            Spacer(Modifier.height(S3.xs))
            Text(
                if (needsChoice) pluralStringResource(R.plurals.shell_hero_bikes_saved, vault.bikes.size, vault.bikes.size)
                else stringResource(R.string.shell_hero_add_bike),
                style = S3.type.caption,
                color = c.fog,
            )
        }

        if (tubeShown) {
            Spacer(Modifier.height(if (guard != null) S3.m else S3.l))
            HeroTube(
                shown,
                stage,
                lightsOn = s.light == LightMode.ON,
                onClick = if (tubeToRide) ({ nav.go(Destination.RIDE) }) else null,
            )
        }

        if (s.shippingImminent || (shippingAtMillis > 0L && (!s.isReady || s.status == BikeStatus.SHIPPING))) {
            Spacer(Modifier.height(S3.l))
            if (s.shippingImminent && s.moving) {
                ShellNotice(
                    title = stringResource(R.string.shell_ride_shipping_title),
                    text = stringResource(R.string.shell_ride_shipping_text),
                )
            } else {
                val atText = remember(shippingAtMillis, config) {
                    java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(shippingAtMillis))
                }
                ShellNotice(
                    title = stringResource(R.string.shell_ride_shipping_after_title),
                    text = stringResource(R.string.shell_ride_shipping_after_text, atText),
                )
            }
        }

        // What it takes to get connected stands right under the tube, with its one action. While the Wache is active the
        // Wachposten carries "Jetzt erneut suchen" itself, and the controller's advice ("move the bike or press the bell")
        // would set off the bike's own watch; only Bluetooth itself stays here.
        when {
            guard != null -> if (readiness != null && !readiness.ready) {
                Spacer(Modifier.height(S3.l))
                HeroBleFix(readiness)
            }
            bike == null -> {
                Spacer(Modifier.height(S3.l))
                BigButton(stringResource(R.string.shell_hero_choose_bike), onClick = nav.openGarage)
            }
            // Bluetooth itself is the blocker: fix that here, where the bike lives.
            readiness != null && !readiness.ready -> {
                Spacer(Modifier.height(S3.l))
                HeroBleFix(readiness)
            }
            s.link == Link.LOST || (s.link == Link.SEARCHING && s.linkMessage != null) || moments.notFound -> {
                Spacer(Modifier.height(S3.l))
                if (moments.notFound) {
                    // More than 12 seconds without an answer, the bike stands: title and button from the start,
                    // the explaining sentence after BALEN (or GEDOE, when the VanMoof app is installed).
                    ShellNotice(
                        title = stringResource(R.string.shell_notfound_title),
                        text = stringResource(R.string.shell_notfound_text, bike.name),
                        textModifier = Modifier.coverUntilSentence(stage, Moment.NotFound),
                    )
                } else {
                    Hint(s.linkMessage ?: stringResource(R.string.shell_hero_link_lost))
                }
                Spacer(Modifier.height(S3.m))
                BigButton(stringResource(R.string.shell_hero_search_again), onClick = { vm.bike.retryNow() })
                Spacer(Modifier.height(S3.l))
                OfficialAppNotice(vm, explainModifier = Modifier.coverUntilSentence(stage, Moment.NotFound))
            }
            s.link == Link.OFFLINE -> {
                Spacer(Modifier.height(S3.l))
                BigButton(stringResource(R.string.shell_hero_connect), onClick = { vm.connect(bike) })
                Spacer(Modifier.height(S3.s))
                OfficialAppNotice(vm, fallback = { Hint(stringResource(R.string.shell_hero_close_vanmoof)) })
            }
        }

        if (guard != null) {
            // The Wachposten (UX 1.2, 5.5); the cover adds the facts in the data cut, except in ALARM, which must fit.
            Spacer(Modifier.height(S3.m))
            GuardPost(vm, s, guard)
            if (cover && guard.phase != GuardPhase.ALARM) {
                Spacer(Modifier.height(S3.s))
                GuardFacts(s)
            }
        } else when (base) {
            HeroBase.RIDE -> {
                Spacer(Modifier.height(S3.l))
                HeroFacts(
                    s,
                    controlsVisible,
                    staleSince = lastReadyAt.takeIf { !ready && bike != null && it > 0L },
                    // The quiet way into the cockpit while the bike stands, as the facts' third column. While riding the
                    // offer takes the lever's place; after "Nicht jetzt" the link comes back here.
                    cockpit = if (ready && (!s.moving || offerDismissed)) openCockpit else null,
                )
                if (faults.isNotEmpty()) {
                    Spacer(Modifier.height(S3.m))
                    FaultLine(faults, gate, stage) { nav.go(Destination.DIAGNOSIS) }
                } else if (!ready && bike != null && s.faults.isNotEmpty()) {
                    // Not connected: what the bike said last, without signal and without a way in.
                    Spacer(Modifier.height(S3.m))
                    Hint(stringResource(R.string.shell_fault_last, s.faults.min()))
                }
                if (bike != null) {
                    Spacer(Modifier.height(S3.m))
                    HeroLever(vm, s, gate, heroOffer, unlockClock)
                    // After the person's own unlock: how long it took and what the battery says. HÈ HÈ comes before this sentence.
                    moments.unlockNote?.takeIf { s.isReady && s.lock == LockState.UNLOCKED }?.let { note ->
                        Spacer(Modifier.height(S3.l))
                        ShellNotice(
                            title = stringResource(R.string.shell_lock_unlocked),
                            text = unlockText(note),
                            textModifier = Modifier.coverUntilSentence(stage, Moment.Relief),
                        )
                    }
                    // The lever locks; this row decides what a locked bike does (UX 1.2, 5.2).
                    Spacer(Modifier.height(S3.l))
                    ParkingSection(vm, s, gate, guardState)
                }
            }
            HeroBase.SOUND -> if (faults.isNotEmpty()) {
                Spacer(Modifier.height(S3.m))
                FaultLine(faults, gate, stage, titleOnly = true) { nav.go(Destination.DIAGNOSIS) }
            }
            HeroBase.DIAGNOSIS, HeroBase.BIKE -> Unit
        }
    }

    // The Wache's sheets: on the cover over the whole window, on the inner screen over the right pane (the hero stays live).
    if (guardOffered) {
        if (GuardSheets.arm) GuardArmSheet(vm, s, guardState) { GuardSheets.arm = false }
        if (GuardSheets.history) GuardHistorySheet(vm, guardState) { GuardSheets.history = false }
    }
}

/**
 * The lock lever while the Wache is off: unlock and (standing) lock, or the cockpit offer while riding; its error and the
 * one hint that explains it.
 */
@Composable
private fun HeroLever(vm: AppViewModel, s: BikeState, gate: BikeState, heroOffer: Boolean, unlockClock: UnlockClock) {
    val c = S3.colors
    val tracker = LocalShellCommands.current
    if (heroOffer) {
        // Riding: the lever has nothing to do (locking waits for the stop), so the cockpit takes its place.
        CockpitOffer(vm)
        return
    }
    UnlockSlider(
        locked = s.lock?.let { it != LockState.UNLOCKED },
        busy = Op.UNLOCK in s.busy || Op.LOCK in s.busy,
        onUnlock = {
            unlockClock.startedAt = SystemClock.elapsedRealtime()
            tracker.mark(Op.UNLOCK); vm.bike.clearCommandError(); vm.bike.unlock()
        },
        // Locking only while the bike stands (every family); an S2 locks with the foot at the kick lock, its
        // remote lock exists only in S2 test mode. Unlocking stays offered while rolling.
        onLock = if (FamilyGate.remoteLock(gate)) ({ tracker.mark(Op.LOCK); vm.bike.clearCommandError(); vm.bike.lock() }) else null,
        enabled = s.isReady,
        // The lever has no disabled look of its own; offline it steps back instead of glowing red.
        modifier = Modifier.alpha(if (s.isReady) 1f else 0.45f),
    )
    val error = s.lastCommandError?.takeIf { tracker.op in LockOps }
    when {
        error != null -> {
            Spacer(Modifier.height(S3.s))
            ShellCommandError(error, onExpire = { vm.bike.clearCommandError(); tracker.clear() })
        }
        // Not connected: the action to connect stands under the tube, the lever needs no sentence.
        !s.isReady -> Unit
        s.lock == LockState.PIN_ENTRY -> {
            Spacer(Modifier.height(S3.s))
            Hint(stringResource(R.string.shell_hero_pin_entry), color = c.lamp)
        }
        // S2: the kick lock opens once the bike rolls; locking is done with the foot.
        FamilyGate.rollToUnlock(gate) && s.lock == LockState.LOCKED -> {
            Spacer(Modifier.height(S3.s))
            Hint(stringResource(R.string.s2ui_roll_to_unlock))
        }
        // Not while rolling: the slider has no lock then (FamilyGate.remoteLock), and the foot is busy.
        FamilyGate.rollToUnlock(gate) && s.lock == LockState.UNLOCKED && !FamilyGate.remoteLock(gate) && !s.moving -> {
            Spacer(Modifier.height(S3.s))
            Hint(stringResource(R.string.s2ui_lock_by_foot))
        }
        // Rolling and open: the lever says why it does not lock now.
        s.moving && s.lock == LockState.UNLOCKED && !FamilyGate.rollToUnlock(gate) -> {
            Spacer(Modifier.height(S3.s))
            Hint(stringResource(R.string.shell_hero_lock_parked))
        }
    }
}

/**
 * What blocks Bluetooth and the one action that fixes it. Replaces "Verbinden" while Bluetooth
 * is not ready; the other destinations show their own short prompt with the same verb.
 */
@Composable
private fun HeroBleFix(readiness: BleReadiness) {
    val c = S3.colors
    val context = LocalContext.current
    val prompt = LocalShellBlePrompt.current
    val needsPermission = !readiness.permissionsGranted
    val needsLocation = !needsPermission && readiness.bluetoothOn && !readiness.locationOn
    val message = stringResource(
        when {
            needsLocation -> R.string.shell_ble_location_off
            !needsPermission -> R.string.shell_ble_off
            Build.VERSION.SDK_INT >= 31 -> R.string.shell_ble_needs_nearby
            else -> R.string.shell_ble_needs_location
        },
    )
    val action = stringResource(
        when {
            needsLocation -> R.string.shell_ble_action_location
            needsPermission -> R.string.shell_ble_action_allow
            else -> R.string.shell_ble_action_enable
        },
    )

    Row(
        Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(S3.xs),
    ) {
        ShellLed(lit = true, color = c.lamp, glow = Color.Transparent, modifier = Modifier.padding(top = 3.dp))
        Text(message, style = S3.type.body, color = c.paint, modifier = Modifier.weight(1f))
    }
    Spacer(Modifier.height(S3.m))
    BigButton(
        action,
        onClick = {
            when {
                needsLocation -> readiness.openLocationSettings()
                needsPermission -> {
                    prompt.asked = true
                    readiness.requestPermissions()
                }
                else -> readiness.requestEnable()
            }
        },
    )
    // Android stops showing the prompt after two refusals; then only the settings page helps.
    if (needsPermission && prompt.asked) {
        Spacer(Modifier.height(S3.m))
        Hint(stringResource(R.string.shell_ble_settings_hint))
        Spacer(Modifier.height(S3.s))
        QuietButton(
            stringResource(R.string.shell_ble_open_settings),
            onClick = { openAppSettings(context) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * [guard]: the Wache is active, so the note on the right is its own (5561 may read 2 while plainly watching; UX 1.2, 5.6):
 * „Schaltet scharf …“ in fog while arming, „Wache“ in led (lamp when the bike did not confirm its watch), „Alarm“ in
 * signal; none while the link is down or the Wache ends (the link indicator says it).
 */
@Composable
private fun HeroHeader(s: BikeState, guard: GuardState? = null) {
    val c = S3.colors
    val reduce = rememberReducedMotion()
    val (textRes, color) = when (s.link) {
        Link.SEARCHING -> R.string.shell_link_searching to c.lamp
        Link.CONNECTING -> R.string.shell_link_connecting to c.lamp
        Link.AUTHENTICATING -> R.string.shell_link_authenticating to c.lamp
        Link.READY -> R.string.shell_link_ready to c.led
        Link.LOST -> R.string.shell_link_lost to c.signal
        Link.OFFLINE -> R.string.shell_link_offline to c.fog
    }
    val pulsing = s.link != Link.READY && s.link != Link.OFFLINE && !reduce
    // What the bike is doing, when it is worth knowing.
    val status = s.status
    val noteColor: Color? = if (s.isReady) {
        when (status) {
            BikeStatus.SLEEPING, BikeStatus.UPDATING -> c.lamp
            BikeStatus.SHIPPING, BikeStatus.ALARM -> c.signal
            else -> null
        }
    } else null
    val guardNote: Pair<String, Color>? = when (guard?.phase) {
        GuardPhase.ARMING -> stringResource(R.string.guard_arming) to c.fog
        GuardPhase.WATCHING -> stringResource(R.string.guard_header_armed) to (if (guard?.bikeWatch == true) c.led else c.lamp)
        GuardPhase.REARMING -> stringResource(R.string.guard_header_armed) to c.led
        GuardPhase.ALARM -> stringResource(R.string.guard_header_alarm) to c.signal
        else -> null
    }

    // The first line of Fahren on the cover screen: the shell's corner (the language) stands at its end, beside the status.
    ShellCornerLine {
        Row(Modifier.fillMaxWidth().heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically) {
            LinkIndicator(
                text = stringResource(textRes),
                color = color,
                pulsing = pulsing,
                modifier = Modifier
                    .weight(1f)
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            )
            when {
                guard != null -> guardNote?.let { (text, color) -> Text(text, style = S3.type.label, color = color) }
                status != null && noteColor != null -> Text(status.label, style = S3.type.label, color = noteColor)
            }
        }
    }
}

@Composable
private fun bikeCaption(bike: BikeCredentials, family: BikeFamily): String {
    val fallback = if (family == BikeFamily.S2) DefaultModelS2 else DefaultModel
    val model = bike.modelName?.takeIf { it.isNotBlank() } ?: fallback
    val owner = bike.ownerName?.takeIf { it.isNotBlank() }
    return if (owner != null) stringResource(R.string.shell_bike_caption_owner, model, owner) else model
}

// --- Facts ----------------------------------------------------------------------------------------

/**
 * Battery is the live number a rider checks, so it is the big one; the odometer sits next to it, and „Cockpit öffnen“
 * stands as the third column while the bike is connected ([cockpit]). Assist level and limit only show while
 * RideControls are off screen ([controlsVisible] false).
 * [staleSince]: not connected, the values are the last ones seen; they step back to fog and say from when.
 */
@Composable
private fun HeroFacts(s: BikeState, controlsVisible: Boolean, staleSince: Long? = null, cockpit: (() -> Unit)? = null) {
    val c = S3.colors
    val battery = s.battery
    val charging = s.charging == true
    val low = battery != null && battery <= 15
    val locale = LocalConfiguration.current.locales[0]
    val dash = "–"
    val stale = !s.isReady
    val valueColor = if (stale) c.fog else c.paint

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(S3.m)) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(S3.m),
                verticalAlignment = Alignment.Bottom,
            ) {
                Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                    Text(
                        battery?.let { stringResource(R.string.shell_fact_battery_value, it) } ?: dash,
                        style = S3.type.dataLarge,
                        color = when {
                            stale -> c.fog
                            charging || low -> c.lamp
                            else -> c.paint
                        },
                        maxLines = 1,
                    )
                    Text(
                        stringResource(if (charging && !stale) R.string.shell_fact_battery_charging else R.string.shell_fact_battery),
                        style = S3.type.caption,
                        color = c.fog,
                        maxLines = 1,
                    )
                }
                Fact(
                    label = stringResource(R.string.shell_fact_odometer),
                    value = s.distanceKm?.let { stringResource(R.string.shell_fact_odometer_value, formatKm(it, locale)) } ?: dash,
                    modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {},
                    valueColor = valueColor,
                )
                Box(Modifier.weight(1f), contentAlignment = Alignment.BottomStart) {
                    if (cockpit != null) {
                        Box(
                            Modifier
                                .heightIn(min = 48.dp)
                                .clickable(role = Role.Button, onClick = cockpit),
                            contentAlignment = Alignment.BottomStart,
                        ) {
                            Text(
                                stringResource(R.string.cockpit_open),
                                style = S3.type.label,
                                color = c.fog,
                                textDecoration = TextDecoration.Underline,
                            )
                        }
                    }
                }
            }
            if (staleSince != null && (battery != null || s.distanceKm != null)) {
                val time = remember(staleSince, locale) {
                    DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
                        .format(Instant.ofEpochMilli(staleSince).atZone(ZoneId.systemDefault()))
                }
                Spacer(Modifier.height(S3.xs))
                Hint(stringResource(R.string.shell_facts_stale, time))
            }
        }
        if (!controlsVisible) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(S3.m)) {
                Fact(
                    label = stringResource(R.string.shell_fact_level),
                    value = s.powerLevel?.let { if (it == 0) stringResource(R.string.shell_power_off) else it.toString() } ?: dash,
                    modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {},
                    valueColor = valueColor,
                )
                Fact(
                    label = stringResource(R.string.shell_fact_limit),
                    value = s.speedLimit?.let { stringResource(R.string.shell_fact_limit_value, it.kmh) } ?: dash,
                    modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {},
                    valueColor = valueColor,
                )
            }
        }
    }
}

/** The facts under the Wachposten on the cover (UX 1.2, 5.5): battery and odometer in one line, in the data cut. */
@Composable
private fun GuardFacts(s: BikeState) {
    val c = S3.colors
    val locale = LocalConfiguration.current.locales[0]
    val dash = "–"
    val color = if (s.isReady) c.paint else c.fog
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(S3.l), verticalAlignment = Alignment.Bottom) {
        Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.Bottom) {
            Text(s.battery?.let { stringResource(R.string.shell_fact_battery_value, it) } ?: dash, style = S3.type.data, color = color, modifier = Modifier.alignByBaseline())
            Spacer(Modifier.width(S3.xs))
            Text(stringResource(R.string.shell_fact_battery), style = S3.type.caption, color = c.fog, modifier = Modifier.alignByBaseline())
        }
        Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.Bottom) {
            Text(
                s.distanceKm?.let { stringResource(R.string.shell_fact_odometer_value, formatKm(it, locale)) } ?: dash,
                style = S3.type.data,
                color = color,
                modifier = Modifier.alignByBaseline(),
            )
            Spacer(Modifier.width(S3.xs))
            Text(stringResource(R.string.shell_fact_odometer), style = S3.type.caption, color = c.fog, modifier = Modifier.alignByBaseline())
        }
    }
}

private fun formatKm(km: Double, locale: java.util.Locale): String =
    NumberFormat.getNumberInstance(locale).apply {
        minimumFractionDigits = 1
        maximumFractionDigits = 1
    }.format(km)

/**
 * The lowest fault, tappable into Diagnose (UX 1.2, 5.1): the code and its name, then one line that says where to look
 * (for 42 the plug and the cable) and that a tap leads to Diagnose, where the full paragraph stands. On fault 42 that line
 * is the sentence that waits for the call on the tube. [titleOnly]: the inner screen's Klang pane keeps to the first line.
 */
@Composable
private fun FaultLine(faults: List<Int>, s: BikeState, stage: OutburstStage, titleOnly: Boolean = false, onOpen: () -> Unit) {
    val c = S3.colors
    val code = faults.min()
    // The family's own table: an S2's 16 is a hall-sensor fault, an S3's the battery.
    val fault = s.describeFault(code)
    val more = faults.size - 1
    val openLabel = stringResource(R.string.shell_fault_open_cd)
    val title = S3.type.bodyStrong
    // The dot centred on the first line of the title, whatever the font size.
    val dot = 8.dp
    val dotTop = with(LocalDensity.current) { ((title.lineHeight.toDp() - dot) / 2).coerceAtLeast(0.dp) }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClickLabel = openLabel, role = Role.Button, onClick = onOpen)
            .padding(vertical = S3.s),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.padding(top = dotTop).size(dot).clip(CircleShape).background(c.signal))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.shell_fault_title, code, fault.name), style = title, color = c.signal)
            if (!titleOnly) {
                val is42 = code == 42 && s.family != BikeFamily.S2
                Text(
                    when {
                        more > 0 -> pluralStringResource(R.plurals.shell_fault_more, more, more)
                        is42 -> stringResource(R.string.shell_fault_42_tap)
                        else -> stringResource(R.string.shell_fault_tap)
                    },
                    style = S3.type.caption,
                    color = c.fog,
                    modifier = if (is42 && more == 0) Modifier.coverUntilSentence(stage, Moment.Fault42) else Modifier,
                )
            }
        }
    }
}
