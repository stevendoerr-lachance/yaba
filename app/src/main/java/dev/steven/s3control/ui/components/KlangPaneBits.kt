package dev.steven.s3control.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.audio.SoundQueueState
import dev.steven.s3control.audio.StepState
import dev.steven.s3control.audio.soundDisplayName
import dev.steven.s3control.ui.Destination
import dev.steven.s3control.ui.FamilyGate
import dev.steven.s3control.ui.LinkPaths
import dev.steven.s3control.ui.ShellLink
import dev.steven.s3control.ui.ShellLinks
import dev.steven.s3control.ui.theme.S3

/*
 * The inner screen's left pane under the hero on Klang (UX 1.2 sections 4.2 and 6.1): the place board in compact rows
 * and one line about the queue. The right pane keeps the rail and its pages; a row here opens Tonwahl over the right
 * pane through a link, so the left stays live and the hero tube shows the preview and the transfer.
 */

/** Inner left pane under the hero on Klang: the place board (compact rows) and the queue line. */
@Composable
fun SoundPaneBase(vm: AppViewModel, modifier: Modifier = Modifier) {
    val c = S3.colors
    val res = LocalContext.current.resources
    val state by vm.bikeState.collectAsStateWithLifecycle()
    val vault by vm.vault.collectAsStateWithLifecycle()
    val s2TestMode by vm.bike.s2Prefs.testMode.collectAsStateWithLifecycle()
    val gate = FamilyGate.beforeConnect(state, vault.bikes.firstOrNull { it.normalizedMac == vault.lastBikeMac } ?: vault.bikes.singleOrNull(), s2TestMode)
    if (!FamilyGate.soundLab(gate) && !FamilyGate.customBell(gate)) return
    val places by vm.places.collectAsStateWithLifecycle()
    val queue by vm.soundQueue.collectAsStateWithLifecycle()
    val playable = rememberBikePlayable(vm)
    if (places.isEmpty()) return
    val shown = if (FamilyGate.soundLab(gate)) places else places.filter { it.place == dev.steven.s3control.audio.SoundPlace.BELL }

    Column(modifier.fillMaxWidth()) {
        Spacer(Modifier.height(S3.l))
        SoundSubTitle(stringResource(R.string.klang_tones_title))
        Spacer(Modifier.height(S3.xs))
        shown.forEach { view ->
            key(view.place) {
                Hairline()
                PlaceRow(
                    view = view,
                    name = placeNameOf(view),
                    now = rememberNowLine(view),
                    playEnabled = playable,
                    onPlayOnBike = { vm.playPlaceOnBike(view.place) },
                    onOpen = { ShellLinks.post(ShellLink(Destination.SOUND, LinkPaths.SOUND_SLOT + view.place.name)) },
                    compact = true,
                )
            }
        }
        Hairline()
        Spacer(Modifier.height(S3.s))
        FactoryCounts(places)
        val line = when (val q = queue) {
            is SoundQueueState.Running -> {
                val step = q.steps.getOrNull(q.index)
                val percent = ((step?.state as? StepState.Sending)?.fraction ?: 0f).times(100).toInt().coerceIn(0, 99)
                stringResource(R.string.klang_pane_queue, q.index + 1, q.steps.size, step?.let { soundDisplayName(it.name, null, res) }.orEmpty(), percent)
            }
            is SoundQueueState.Failed -> stringResource(R.string.klang_rohr_cd_failed, q.index + 1, q.steps.size)
            else -> null
        }
        if (line != null) {
            Spacer(Modifier.height(S3.m))
            Text(
                line,
                style = S3.type.body,
                color = if (queue is SoundQueueState.Failed) c.signal else c.paint,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}
