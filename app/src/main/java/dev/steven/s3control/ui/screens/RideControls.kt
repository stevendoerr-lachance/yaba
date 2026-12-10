package dev.steven.s3control.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.ble.LightMode
import dev.steven.s3control.ble.Link
import dev.steven.s3control.ble.Op
import dev.steven.s3control.ble.SpeedLimit
import dev.steven.s3control.ble.SpeedPlus
import dev.steven.s3control.ble.SpeedPlusView
import dev.steven.s3control.ui.FamilyGate
import dev.steven.s3control.ui.components.ChoiceBar
import dev.steven.s3control.ui.components.EntryRow
import dev.steven.s3control.ui.components.GuardHistoryList
import dev.steven.s3control.ui.components.Hint
import dev.steven.s3control.ui.components.LocalShellCommands
import dev.steven.s3control.ui.components.PowerLadder
import dev.steven.s3control.ui.components.SectionTitle
import dev.steven.s3control.ui.components.ShellCommandError
import dev.steven.s3control.ui.components.ShellSending
import dev.steven.s3control.ui.components.ShiftSection
import dev.steven.s3control.ui.components.SpeedSign
import dev.steven.s3control.ui.components.shiftSummary
import dev.steven.s3control.ui.theme.S3
import kotlinx.coroutines.delay

// The riding controls of Fahren: assist, light, speed limit, shifting. Split from RideScreen.kt.

/** Commands whose errors the riding controls or the parking bar show under their own control. */
private val ControlOps = setOf(Op.SPEED, Op.POWER, Op.SHIFT, Op.LIGHT, Op.ALARM)

private val Sending: @Composable RowScope.() -> Unit = { ShellSending() }

/**
 * Everything you set before riding (UX 1.2, 5.1): assist (compact), light, the speed limit (the signs are the second
 * screen's loud element) and the shifting last, folded into a door row until it is opened. The alarm stands under the
 * lever as „Beim Parken“ (the hero). While the Wache is active none of it stands here, only the line that says when it
 * comes back; [inner] (the inner screen's right pane) adds the Wache's history in place.
 * It sits inside RideScreen, which scrolls and pads ([afterHero]: right under the cover's hero).
 * [jump]: a link asked for one control.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RideControls(
    vm: AppViewModel,
    modifier: Modifier = Modifier,
    inner: Boolean = false,
    afterHero: Boolean = false,
    jump: RideJump? = null,
    onJumped: () -> Unit = {},
) {
    val s by vm.bikeState.collectAsStateWithLifecycle()
    // Before the first connect the stored bike's family decides which controls stand here (an S2: levels 0 to 4,
    // no shifting). Values, link and busy come from the live state.
    val vault by vm.vault.collectAsStateWithLifecycle()
    val s2TestMode by vm.bike.s2Prefs.testMode.collectAsStateWithLifecycle()
    val preferred = remember(vault) { vm.preferredBike() }
    val gate = FamilyGate.beforeConnect(s, preferred, s2TestMode)
    val guardState by vm.guardState.collectAsStateWithLifecycle()
    val guardOn = FamilyGate.guard(gate) && guardState.active
    val tracker = LocalShellCommands.current
    val c = S3.colors
    val res = LocalContext.current.resources
    val ready = s.isReady
    val owner = tracker.op
    val error = s.lastCommandError
    val expire = { vm.bike.clearCommandError(); tracker.clear() }
    fun errorFor(op: Op): String? = error?.takeIf { owner == op }
    fun send(op: Op, action: () -> Unit) {
        tracker.mark(op)
        vm.bike.clearCommandError()
        action()
    }

    val applyLimit: (SpeedLimit) -> Unit = { limit -> send(Op.SPEED) { vm.bike.setSpeedLimit(limit) } }
    val lightOptions = LightMode.entries.map { it to it.label }
    // Speed++: a 28-inch bike set to 24 inches. Its own matrix then reads low, the app shows the real speed.
    // Exactly when YABA scales the speed: it follows a stock answered on the Bike tab at once.
    val speedPlus = s.speedFactor > 1f
    // The bike reads 24″ and nothing says S3 or X3 (the question on the Bike tab): the speed is the bike's own, and this says so.
    val stockOpen = s.wheelStock?.let { SpeedPlus.view(s.isReady, s.wheelSize, it) } == SpeedPlusView.ASK
    val shiftShown = FamilyGate.shifting(gate) && (!ready || s.shiftSupported)
    var shiftOpen by rememberSaveable { mutableStateOf(false) }
    // An error from the shifting opens it, so the line stands next to what failed.
    val shiftError = errorFor(Op.SHIFT)
    LaunchedEffect(shiftError) { if (shiftError != null) shiftOpen = true }

    val assistReq = remember { BringIntoViewRequester() }
    val lightReq = remember { BringIntoViewRequester() }
    val shiftReq = remember { BringIntoViewRequester() }
    LaunchedEffect(jump, guardOn) {
        val target = jump ?: return@LaunchedEffect
        if (!guardOn) {
            if (target == RideJump.SHIFT && shiftShown) shiftOpen = true
            // One frame for an opened section to be laid out before it is brought into view.
            delay(60)
            runCatching {
                when (target) {
                    RideJump.ASSIST -> assistReq.bringIntoView()
                    RideJump.LIGHT -> lightReq.bringIntoView()
                    RideJump.SHIFT -> shiftReq.bringIntoView()
                }
            }
        }
        onJumped()
    }

    Column(modifier.fillMaxWidth()) {
        // Under the hero on the cover: a section's gap, a smaller one before the single line the Wache leaves here.
        if (afterHero) Spacer(Modifier.height(if (guardOn) S3.m else S3.l))
        // Not connected: the hero carries the action to connect; while it connects, one line says the wait is short.
        if (!ready && !guardOn && (s.link == Link.SEARCHING || s.link == Link.CONNECTING || s.link == Link.AUTHENTICATING)) {
            Hint(stringResource(R.string.shell_controls_almost))
            Spacer(Modifier.height(S3.l))
        }
        // An error nobody here asked for (Touch-Unlock, another screen) still gets shown, up top.
        val orphan = error?.takeIf { owner == null || (owner !in ControlOps && owner !in LockOps) }
        if (orphan != null) {
            ShellCommandError(orphan, onExpire = expire)
            Spacer(Modifier.height(S3.l))
        }

        // The active Wache owns the bike: its Wachposten stands under the tube, the riding settings come back after it.
        if (guardOn) {
            Hint(stringResource(R.string.ride_guard_hidden))
            if (inner) {
                Spacer(Modifier.height(S3.xl))
                GuardHistoryList(guardState)
            }
            return@Column
        }

        // Assist: compact on the cover, where it closes the first screen.
        SectionTitle(
            stringResource(R.string.shell_section_assist),
            modifier = Modifier.bringIntoViewRequester(assistReq),
            trailing = if (Op.POWER in s.busy) Sending else null,
        )
        Spacer(Modifier.height(S3.s))
        PowerLadder(
            level = s.powerLevel,
            maxLevel = FamilyGate.maxPowerLevel(gate),
            onSelect = { level -> if (level != s.powerLevel) send(Op.POWER) { vm.bike.setPowerLevel(level) } },
            enabled = ready,
            height = if (inner) 112.dp else 72.dp,
        )
        errorFor(Op.POWER)?.let {
            Spacer(Modifier.height(S3.s))
            ShellCommandError(it, onExpire = expire)
        }

        // Light: the word and its bar on one line (UX 1.2, 5.1). The bar stays led like every choice; a lamp dot marks a
        // light that is on (lamp is never a surface). The slot after the word holds the spinner while the bike answers.
        Spacer(Modifier.height(S3.l))
        Row(
            Modifier.fillMaxWidth().bringIntoViewRequester(lightReq),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.shell_section_light),
                style = S3.type.section,
                color = c.paint,
                modifier = Modifier.semantics { heading() },
            )
            Box(Modifier.width(S3.l), contentAlignment = Alignment.Center) {
                if (Op.LIGHT in s.busy) BusySpinner()
            }
            ChoiceBar(
                options = lightOptions,
                selected = s.light,
                onSelect = { mode -> if (mode != s.light) send(Op.LIGHT) { vm.bike.setLight(mode) } },
                modifier = Modifier.weight(1f),
                enabled = ready,
                accent = c.led,
                onAccent = c.onLed,
                selectedDot = if (s.light == LightMode.ON || s.light == LightMode.AUTO) c.lamp else null,
            )
        }
        errorFor(Op.LIGHT)?.let {
            Spacer(Modifier.height(S3.s))
            ShellCommandError(it, onExpire = expire)
        }

        // Speed limit
        Spacer(Modifier.height(S3.l))
        SectionTitle(stringResource(R.string.shell_section_speed), trailing = if (Op.SPEED in s.busy) Sending else null)
        Spacer(Modifier.height(S3.s))
        val limits = FamilyGate.speedLimits(gate)
        Row(
            Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(S3.m, Alignment.CenterHorizontally),
        ) {
            for (limit in limits) {
                SpeedSign(
                    kmh = limit.kmh,
                    region = limit.region,
                    selected = s.speedLimit == limit,
                    onClick = { if (limit != s.speedLimit) applyLimit(limit) },
                    enabled = ready,
                    modifier = Modifier.weight(1f, fill = false).widthIn(max = 110.dp),
                )
            }
        }
        if (speedPlus) {
            Spacer(Modifier.height(S3.m))
            SpeedPlusNote(stringResource(R.string.shell_speedplus_note))
        } else if (stockOpen) {
            Spacer(Modifier.height(S3.m))
            SpeedPlusNote(stringResource(R.string.speedplus_stock_open_note, stringResource(R.string.shell_dest_bike), stringResource(R.string.bike_exp_title)))
        }
        errorFor(Op.SPEED)?.let {
            Spacer(Modifier.height(S3.s))
            ShellCommandError(it, onExpire = expire)
        }

        // Shifting (ShiftingBits.kt); only on bikes that offer 5537 and 5538. A door row with the mode and profile until
        // it is opened; then today's section in place.
        if (shiftShown) {
            Spacer(Modifier.height(S3.l))
            Box(Modifier.bringIntoViewRequester(shiftReq)) {
                if (shiftOpen) {
                    ShiftSection(vm, s, error = errorFor(Op.SHIFT), onExpire = expire, send = { action -> send(Op.SHIFT, action) })
                } else {
                    EntryRow(
                        title = stringResource(R.string.shift_section),
                        onClick = { shiftOpen = true },
                        summary = shiftSummary(s, res),
                    )
                }
            }
        }
    }
}

/** The small spinner of [ShellSending] without its word, where a line has no room for it; TalkBack hears "Sendet …". */
@Composable
private fun BusySpinner() {
    val c = S3.colors
    val sending = stringResource(R.string.shell_sending)
    androidx.compose.material3.CircularProgressIndicator(
        modifier = Modifier.size(14.dp).semantics { contentDescription = sending },
        color = c.fog,
        strokeWidth = 2.dp,
        trackColor = Color.Transparent,
    )
}

/**
 * A lamp dot and a line in paint under the speed limit: Speed++ is on, so the bike's own speed reading is low; or the factory
 * wheel size is open, so YABA shows the bike's own reading and says where to answer.
 */
@Composable
private fun SpeedPlusNote(text: String) {
    val c = S3.colors
    val line = S3.type.label
    val dot = 6.dp
    val dotTop = with(LocalDensity.current) { ((line.lineHeight.toDp() - dot) / 2).coerceAtLeast(0.dp) }
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.padding(top = dotTop).size(dot).clip(CircleShape).background(c.lamp))
        Text(text, style = line, color = c.paint, modifier = Modifier.weight(1f))
    }
}
