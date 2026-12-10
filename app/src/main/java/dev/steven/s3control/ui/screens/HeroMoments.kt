package dev.steven.s3control.ui.screens

import android.content.res.Resources
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.Link
import dev.steven.s3control.ble.LockState
import dev.steven.s3control.data.BikeCredentials
import dev.steven.s3control.ui.components.Moment
import dev.steven.s3control.ui.components.OutburstCue
import dev.steven.s3control.ui.components.Outbursts
import dev.steven.s3control.ui.components.outburstFor
import dev.steven.s3control.ui.components.rememberEpisode
import kotlinx.coroutines.delay

// The rare calls on the hero's top tube: bike not found, fault 42, the unlock that came through. Split from RideScreen.kt.

/** The bike has to be silent this long before YABA says it was not found (the text says "more than 12 seconds"). */
private const val NotFoundAfterMs = 12_000L

/** When the person started the unlock; read once when the bike reports the lock open. */
internal class UnlockClock {
    var startedAt = 0L
}

/** [relief]: a bike was not found earlier in this session, so this unlock may be answered with HÈ HÈ. Fixed when the note is made. */
internal class UnlockNote(val seconds: Float, val battery: Int, val first: Boolean, val relief: Boolean, val token: Int)

internal class HeroMoments(val cue: OutburstCue?, val notFound: Boolean, val vanMoofApp: Boolean, val unlockNote: UnlockNote?)

/**
 * Which of the hero's moments is on right now: the bike is not found (no answer for more than 12 seconds while
 * it stands: BALEN, or GEDOE with the VanMoof app installed), fault 42 stands on the tube (VERDORIE), or the
 * person's unlock has just come through after one of those (HÈ HÈ). At most one cue at a time.
 */
@Composable
internal fun rememberHeroMoments(
    vm: AppViewModel,
    s: BikeState,
    view: RideTubeView,
    bike: BikeCredentials?,
    bleReady: Boolean,
    unlockClock: UnlockClock,
    suppressed: Boolean = false,
): HeroMoments {
    val context = LocalContext.current
    val policy = remember { Outbursts.policy(context) }

    // [suppressed]: the Wache is active (its Wachposten says what the link does), the tube shows a transfer, or the hero
    // has no tube of its own here; the tube calls nothing out.
    val searching = !suppressed && bike != null && bleReady && (s.link == Link.SEARCHING || s.link == Link.LOST)
    var notFound by remember { mutableStateOf(false) }
    LaunchedEffect(searching, bike?.mac) {
        notFound = false
        if (searching) {
            delay(NotFoundAfterMs)
            // A link that dropped during a ride is not a bike that was not found: it rides on.
            notFound = !Outbursts.driveLock(context).locked()
        }
    }
    val notFoundEpisode = rememberEpisode(notFound)
    val vanMoofApp = remember(notFound) { notFound && vm.officialAppInstalled() }

    // E42 on the tube means the bike stands (speed under 1 km/h) and is not charging.
    val fault42 = s.isReady && view.fault == 42
    val faultEpisode = rememberEpisode(fault42)

    var note by remember { mutableStateOf<UnlockNote?>(null) }
    var notes by remember { mutableIntStateOf(0) }
    LaunchedEffect(s.lock, s.isReady) {
        if (s.isReady && s.lock == LockState.UNLOCKED) {
            val seconds = (SystemClock.elapsedRealtime() - unlockClock.startedAt) / 1000f
            val battery = s.battery
            // Only the person's own unlock counts here; a stale start (the unlock failed once) is ignored.
            if (unlockClock.startedAt != 0L && seconds in 0f..30f && battery != null) {
                val first = !policy.firstRideDone
                if (first) policy.firstRideDone = true
                notes++
                note = UnlockNote(seconds, battery, first, policy.sighPending, notes)
            }
            unlockClock.startedAt = 0L
        } else {
            note = null
        }
    }

    val shown = note
    val cue = when {
        suppressed -> null
        // The flag is the one from when the unlock came through: the count that the strike frame raises must not change the cue mid-call.
        shown != null && shown.relief -> OutburstCue(Moment.Relief, outburstFor(Moment.Relief), shown.token)
        fault42 -> OutburstCue(Moment.Fault42, outburstFor(Moment.Fault42), faultEpisode)
        notFound -> OutburstCue(Moment.NotFound, outburstFor(Moment.NotFound, vanMoofApp), notFoundEpisode)
        else -> null
    }
    return HeroMoments(cue, notFound, vanMoofApp, shown)
}

internal fun notFoundView(res: Resources, vanMoofApp: Boolean, view: RideTubeView) = RideTubeView(
    bleWordFrame(if (vanMoofApp) res.getString(R.string.onb_matrix_scan) else "?"),
    view.tone,
    res.getString(R.string.shell_notfound_title),
)

@Composable
internal fun unlockText(note: UnlockNote): String {
    val locale = LocalConfiguration.current.locales[0]
    val done = stringResource(R.string.shell_unlock_done_text, String.format(locale, "%.1f", note.seconds), note.battery)
    return if (note.first) done + " " + stringResource(R.string.shell_unlock_first_ride) else done
}
