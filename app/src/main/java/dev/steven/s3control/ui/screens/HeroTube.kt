package dev.steven.s3control.ui.screens

import android.content.res.Resources
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.coerceAtLeast
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.GuardPhase
import dev.steven.s3control.ble.GuardState
import dev.steven.s3control.ble.Link
import dev.steven.s3control.ble.LockState
import dev.steven.s3control.ble.Op
import dev.steven.s3control.ble.SoundRunState
import dev.steven.s3control.ui.FamilyGate
import dev.steven.s3control.ui.components.BikeTube
import dev.steven.s3control.ui.components.KlangRohrState
import dev.steven.s3control.ui.components.LocalShellBle
import dev.steven.s3control.ui.components.MatrixFont
import dev.steven.s3control.ui.components.MatrixFrame
import dev.steven.s3control.ui.components.OutburstStage
import dev.steven.s3control.ui.components.OutburstTube
import dev.steven.s3control.ui.components.klangRohrDescription
import dev.steven.s3control.ui.components.klangRohrFrame
import dev.steven.s3control.ui.components.ownsHero
import dev.steven.s3control.ui.components.rememberHaptics
import dev.steven.s3control.ui.components.rememberKlangRohrState
import dev.steven.s3control.ui.components.rememberReducedMotion
import dev.steven.s3control.ui.components.soundRunTubeFrame
import dev.steven.s3control.ui.theme.LocalS3Palette
import dev.steven.s3control.ui.theme.S3
import dev.steven.s3control.ui.theme.S3Palette
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

// The hero's top tube: what it shows in each state, for Fahren and for the other tabs' heroes. Split from RideScreen.kt.

/** What stands below the bike's name in the hero (UX 1.2, 5.7); AppRoot passes the tab of the inner screen's right pane. */
enum class HeroBase { RIDE, SOUND, DIAGNOSIS, BIKE }

internal enum class RideTubeTone { LED, SIGNAL, DIM }

/** The calm state of the hero tube (no Dutch call), exactly what Fahren shows once a call is over. */
internal class HeroTubeState(val frame: MatrixFrame, val tone: RideTubeTone, val description: String, val blink: Boolean)

/** [HeroTubeState] for the bike in [vm], as the Fahren hero computes it (the Bike tab's stage carries it). */
@Composable
internal fun rememberHeroTubeState(vm: AppViewModel): HeroTubeState {
    val s by vm.bikeState.collectAsStateWithLifecycle()
    val vault by vm.vault.collectAsStateWithLifecycle()
    val readiness = LocalShellBle.current
    val bleReady = readiness?.ready != false
    val preferred = remember(vault) { vm.preferredBike() }
    val s2TestMode by vm.bike.s2Prefs.testMode.collectAsStateWithLifecycle()
    val gate = FamilyGate.beforeConnect(s, preferred, s2TestMode)
    val guardState by vm.guardState.collectAsStateWithLifecycle()
    val guard = guardState.takeIf { it.active && FamilyGate.guard(gate) }
    val view = rememberTubeInputs(vm, s, bleReady, guard, HeroBase.RIDE).view
    return remember(view) { HeroTubeState(view.frame, view.tone, view.description, view.blink) }
}

/**
 * [blink]: the Wache's alarm, 500 ms on and 500 ms off with hard cuts (BRAND: blinking only for the alarm, never above 3 Hz).
 * [sweep] false: a live reading (a preview's playhead, a transfer's bar) that changes in hard cuts instead of sweeping.
 */
internal class RideTubeView(
    val frame: MatrixFrame,
    val tone: RideTubeTone,
    val description: String,
    val fault: Int? = null,
    val blink: Boolean = false,
    val sweep: Boolean = true,
)

/** The hero tube's view and whether a sound transfer or recording owns it (the tube calls nothing out then). */
internal class TubeInputs(val view: RideTubeView, val soundOwnsTube: Boolean)

/**
 * Everything the hero tube shows, in its priority (UX 1.2, 5.6): Bluetooth off, then the Wache's frames, then the speed,
 * then a sound transfer or recording ([KlangRohrState.ownsHero]), then on [HeroBase.SOUND] any Klangrohr state, then
 * today's frames.
 */
@Composable
internal fun rememberTubeInputs(vm: AppViewModel, s: BikeState, bleReady: Boolean, guard: GuardState?, base: HeroBase): TubeInputs {
    val soundRunState by vm.soundRunState.collectAsStateWithLifecycle()
    val activeSoundRun = soundRunState.takeIf { it.running }
    val klangState = rememberKlangRohrState(vm)
    val klang = klangState?.takeIf { it.ownsHero || base == HeroBase.SOUND }
    val klangNow = rememberKlangClock(klang)
    val res = LocalContext.current.resources
    val config = LocalConfiguration.current
    // The locale's NEU word, the same as on the Klang page's own tube.
    val newWord = stringResource(R.string.klang_matrix_new)
    val view = remember(
        s.link, s.speedKmh, s.charging, s.battery, s.faults, s.lock, s.upload, s.busy,
        bleReady, config, guard?.phase, activeSoundRun, klang, klangNow, newWord,
    ) {
        tubeView(s, bleReady, res, guard?.phase, activeSoundRun, klang, klangNow, newWord)
    }
    return TubeInputs(view, soundOwnsTube = klangState?.ownsHero == true || activeSoundRun != null)
}

/**
 * The clock a Klangrohr frame reads: ticks only while a phone preview reveals its wave (the state itself turns back to
 * idle after a finished transfer), then stands still.
 */
@Composable
private fun rememberKlangClock(state: KlangRohrState?): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state) {
        now = System.currentTimeMillis()
        if (state is KlangRohrState.Preview) {
            while (now <= state.startedAtMillis + state.durationMs + KlangTickGraceMs) {
                delay(KlangTickMs)
                now = System.currentTimeMillis()
            }
        }
    }
    return now
}

private const val KlangTickMs = 50L
private const val KlangTickGraceMs = 150L

/** The hero tube's width in columns ([HeroTube]). */
internal const val HeroTubeColumns = 40

/**
 * The Bluetooth glyph, two columns of air and [word]: the frame onboarding draws while it searches (FindStep), with the same
 * word (onb_matrix_scan: SUCHE, ZOEK, SCAN) for the same state. Every word of the searching and Bluetooth-off frames is at
 * most 5 letters, so the frame keeps to 36 columns (SUCHE) in every language and never runs as a marquee (TubeFrameTest
 * reads the words from the resources).
 */
internal fun bleWordFrame(word: String): MatrixFrame =
    MatrixFrame.text(MatrixFont.BLE.toString()) + MatrixFrame.gap(2) + MatrixFrame.text(word)

/**
 * The armed Wache on the tube: the closed lock, two columns of air and the Wache's word (guard_matrix_armed: WACHE, WAAK,
 * GARDE, GUARD). The lock glyph is 7 columns, so a 5-letter word makes 38 of the hero's 40 (TubeFrameTest).
 */
internal fun guardArmedFrame(word: String): MatrixFrame =
    MatrixFrame.text(MatrixFont.LOCKED.toString()) + MatrixFrame.gap(2) + MatrixFrame.text(word)

/**
 * The Wache while the link to the armed bike is down (UX 1.2, 5.6): the Bluetooth glyph names the cause instead of the
 * lock, two columns of air and the Wache's word; 5 + 2 + 29 = 36 of the 40 columns for WACHE (TubeFrameTest).
 */
internal fun guardLostFrame(word: String): MatrixFrame = bleWordFrame(word)

/**
 * The matrix shows at most 40 columns (5 per letter, 3 for I and 1, 1 between), so every frame
 * here fits without a marquee: short words from the matrix_ resources, glyphs and numbers.
 */
private fun tubeView(
    s: BikeState,
    bleReady: Boolean,
    res: Resources,
    guardPhase: GuardPhase? = null,
    soundRun: SoundRunState? = null,
    klang: KlangRohrState? = null,
    klangNow: Long = 0L,
    newWord: String = "",
): RideTubeView {
    val battery = s.battery
    val percent = if (battery != null) "$battery%" else "--%"
    if (!bleReady && s.link != Link.READY) {
        return RideTubeView(
            bleWordFrame(res.getString(R.string.shell_matrix_ble_off)),
            RideTubeTone.DIM,
            res.getString(R.string.shell_tube_ble_off_cd),
        )
    }
    if (guardPhase != null && guardPhase != GuardPhase.OFF) return guardTubeView(s, guardPhase, res)
    val speed = (s.speedKmh ?: 0).takeIf { s.link == Link.READY } ?: 0
    if (speed >= 1) return speedView(speed, res)
    // A sound on its way to the bike, a recording, a preview on the phone (UX 1.2, 6.2): the Klangrohr's frames.
    if (klang != null) {
        // As the Klangrohr on the Klang page: a preview, a set preview, a recording and a transfer change in hard cuts.
        val live = klang is KlangRohrState.Preview || klang is KlangRohrState.SetPreview ||
            klang is KlangRohrState.Recording || klang is KlangRohrState.Queue
        return RideTubeView(
            klangRohrFrame(klang, klangNow, newWord, HeroTubeColumns),
            RideTubeTone.LED,
            klangRohrDescription(klang, res),
            sweep = !live,
        )
    }
    return when (s.link) {
        Link.READY -> {
            val faults = s.faults
            val upload = s.upload?.takeIf { Op.UPLOAD in s.busy }
            when {
                // A sound on its way to the bike: the bell and how far it is (29 columns move at most 29 times).
                upload != null -> {
                    val fraction = upload.coerceIn(0f, 1f)
                    RideTubeView(
                        MatrixFrame.text(MatrixFont.BELL.toString()) + MatrixFrame.gap(2) + MatrixFrame.bar(fraction, 29),
                        RideTubeTone.LED,
                        res.getString(R.string.shell_tube_upload_cd, (fraction * 100).roundToInt()),
                    )
                }
                // A live microphone recording run on the parked bike: bell + 24-col level meter + 7-col progress bar (40 cols).
                soundRun != null && soundRun.running -> RideTubeView(
                    soundRunTubeFrame(soundRun),
                    RideTubeTone.LED,
                    res.getString(
                        R.string.archive_run_tube_cd,
                        (soundRun.currentIndex + 1).coerceAtLeast(1),
                        soundRun.totalPlanned.coerceAtLeast(1),
                    ),
                    sweep = false,
                )
                s.charging == true -> RideTubeView(
                    MatrixFrame.text("${MatrixFont.BOLT} $percent"),
                    RideTubeTone.LED,
                    if (battery != null) res.getString(R.string.shell_tube_charging_cd, battery)
                    else res.getString(R.string.shell_tube_charging_unknown_cd),
                )
                faults.isNotEmpty() -> {
                    val code = faults.min()
                    RideTubeView(
                        MatrixFrame.text(res.getString(R.string.shell_matrix_fault, code)),
                        RideTubeTone.SIGNAL,
                        res.getString(R.string.shell_fault_title, code, s.describeFault(code).name),
                        fault = code,
                    )
                }
                else -> {
                    val glyph = if (s.lock == LockState.UNLOCKED) MatrixFont.UNLOCKED else MatrixFont.LOCKED
                    var frame = MatrixFrame.text(glyph.toString()) + MatrixFrame.gap(2) + MatrixFrame.text(percent)
                    if (battery != null) frame = frame + MatrixFrame.gap(2) + MatrixFrame.bar(battery / 100f, 8)
                    val lock = res.getString(
                        when (s.lock) {
                            LockState.UNLOCKED -> R.string.shell_lock_unlocked
                            LockState.LOCKED -> R.string.shell_lock_locked
                            LockState.PIN_ENTRY -> R.string.shell_lock_pin_entry
                            null -> R.string.shell_lock_unknown
                        },
                    )
                    RideTubeView(
                        frame,
                        RideTubeTone.LED,
                        if (battery != null) res.getString(R.string.shell_tube_lock_battery_cd, lock, battery) else lock,
                    )
                }
            }
        }
        Link.SEARCHING -> RideTubeView(
            bleWordFrame(res.getString(R.string.onb_matrix_scan)),
            RideTubeTone.LED,
            res.getString(R.string.shell_link_searching),
        )
        // The Bluetooth glyph and three dots: no word, so it fits in every language.
        Link.CONNECTING, Link.AUTHENTICATING -> RideTubeView(
            MatrixFrame.text("${MatrixFont.BLE} ..."),
            RideTubeTone.LED,
            res.getString(R.string.shell_tube_connecting_cd),
        )
        Link.LOST, Link.OFFLINE -> RideTubeView(
            MatrixFrame.text(res.getString(R.string.shell_matrix_offline)),
            RideTubeTone.DIM,
            res.getString(R.string.shell_link_offline),
        )
    }
}

private fun speedView(speed: Int, res: Resources) = RideTubeView(
    MatrixFrame.text(res.getString(R.string.shell_matrix_speed, speed)),
    RideTubeTone.LED,
    res.getString(R.string.shell_tube_riding_cd, speed),
)

/**
 * The tube while the Wache is active (UX 1.2, 5.6), after the Bluetooth-off frame: ALARM blinks in signal; a bike that
 * rolls shows its speed (someone is moving it, the trigger follows within seconds); a lost link the Bluetooth glyph and
 * the Wache's word, dim; otherwise the lock and the word, led while it watches over a live link, dim while it arms, re-arms
 * or ends. It replaces the fault, charging, upload, searching and offline frames: the fault stays in Diagnose, the link
 * in the header.
 */
private fun guardTubeView(s: BikeState, phase: GuardPhase, res: Resources): RideTubeView {
    val speed = s.speedKmh ?: 0
    val live = s.link == Link.READY
    val word = res.getString(R.string.guard_matrix_armed)
    return when {
        phase == GuardPhase.ALARM -> RideTubeView(
            MatrixFrame.text(res.getString(R.string.guard_matrix_alarm)),
            RideTubeTone.SIGNAL,
            res.getString(R.string.guard_tube_alarm_cd),
            blink = true,
        )
        live && speed >= 1 -> speedView(speed, res)
        phase == GuardPhase.LOST -> RideTubeView(guardLostFrame(word), RideTubeTone.DIM, res.getString(R.string.guard_tube_lost_cd))
        else -> {
            val battery = s.battery
            RideTubeView(
                guardArmedFrame(word),
                if (live && phase == GuardPhase.WATCHING) RideTubeTone.LED else RideTubeTone.DIM,
                when {
                    phase == GuardPhase.ARMING -> res.getString(R.string.guard_tube_arming_cd)
                    phase == GuardPhase.DISARMING -> res.getString(R.string.guard_disarming)
                    !live -> res.getString(R.string.guard_tube_lost_cd)
                    battery != null -> res.getString(R.string.guard_tube_armed_cd, battery)
                    else -> res.getString(R.string.guard_tube_armed_nobattery_cd)
                },
            )
        }
    }
}

/** [onClick]: the inner screen's other tabs make the tube the way back to Fahren (TalkBack „Zu Fahren wechseln“). */
@Composable
internal fun HeroTube(view: RideTubeView, stage: OutburstStage, lightsOn: Boolean, onClick: (() -> Unit)? = null) {
    val c = S3.colors
    // A call on the tube is always led. Only when the state is back does a fault turn the matrix signal red
    // and an unreachable bike dim it; BikeTube draws its matrix in the palette's led colour.
    val tone = if (stage.showingState) view.tone else RideTubeTone.LED
    val palette: S3Palette = remember(c, tone) {
        when (tone) {
            RideTubeTone.LED -> c
            RideTubeTone.SIGNAL -> c.copy(led = c.signal, ledGlow = if (c.isDark) c.signal.copy(alpha = 0.33f) else Color.Transparent)
            RideTubeTone.DIM -> c.copy(led = c.fog, ledGlow = Color.Transparent)
        }
    }
    // The Wache's alarm blinks with hard cuts, 500 ms on and 500 ms off; under reduced motion it stands.
    val reduce = rememberReducedMotion()
    var dark by remember { mutableStateOf(false) }
    LaunchedEffect(view.blink, reduce) {
        dark = false
        if (view.blink && !reduce) {
            while (true) {
                delay(500)
                dark = !dark
            }
        }
    }
    val toRide = stringResource(R.string.ride_tube_to_ride_cd)
    val tap = if (onClick != null) Modifier.clickable(onClickLabel = toRide, role = Role.Button, onClick = onClick) else Modifier
    CompositionLocalProvider(LocalS3Palette provides palette) {
        if (view.blink || !view.sweep) {
            BikeTube(
                frame = if (view.blink && dark) MatrixFrame.Empty else stage.frame,
                lightsOn = lightsOn,
                columns = HeroTubeColumns,
                description = view.description,
                sweepMillis = 0,
                modifier = tap,
            )
        } else {
            OutburstTube(stage, lightsOn = lightsOn, description = view.description, columns = HeroTubeColumns, modifier = tap)
        }
    }
}

/** When the Wache turns to ALARM while Fahren is on screen: two hard pulses, 300 ms apart. Not again after a fold. */
@Composable
internal fun GuardAlarmHaptics(guard: GuardState?) {
    val haptics = rememberHaptics()
    val alarming = guard?.alarming == true
    val at = guard?.lastAlarm?.atMillis
    LaunchedEffect(alarming) {
        if (alarming && at != null && System.currentTimeMillis() - at <= 3_000) {
            haptics.reject()
            delay(300)
            haptics.reject()
        }
    }
}
