package dev.steven.s3control.ui.components

import android.content.Context
import android.icu.text.MeasureFormat
import android.icu.text.NumberFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.steven.s3control.audio.BellConverter
import dev.steven.s3control.audio.BundledBell
import dev.steven.s3control.audio.VmSound
import dev.steven.s3control.ui.theme.S3
import java.io.File
import java.io.FileInputStream
import java.math.BigDecimal
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// --- Preview on the phone -------------------------------------------------------------------------

/**
 * Plays sounds on the phone, one at a time: starting one stops the one before. Takes transient focus (music ducks and
 * comes back) and stops when another app takes the audio.
 *
 * It owns everything that plays through it: a sequence ("Alle anhören") runs in [scope], the scope of the screen that
 * remembers the preview, and [stop] ends the sound, the sequence and any preview that is still loading. So closing a
 * sheet, changing the page or the tab, starting a transfer or leaving the app (each calls [stop]) leaves nothing that
 * could start to play afterwards. Main thread only.
 */
@Stable
class BellPreview internal constructor(context: Context, internal val scope: CoroutineScope) {
    private val app = context.applicationContext
    private val audio: AudioManager = app.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener(
            { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) stop()
            },
            Handler(Looper.getMainLooper()),
        )
        .build()
    private var player: MediaPlayer? = null

    /** The bell sounding on the phone right now. */
    var playing by mutableStateOf<BundledBell?>(null)
        private set

    /** The archived sound entry ID sounding on the phone right now. */
    var playingFileId by mutableStateOf<String?>(null)
        private set

    /**
     * The key of the row whose preview could not be played (a file id, a candidate key, "bell:<name>"), so the hint
     * stands at that row. Cleared by the next preview and by [stop].
     */
    var failedId by mutableStateOf<String?>(null)
        private set

    /** The running "Alle anhören", if any. */
    private var sequence: Job? = null

    /** Counts the user's preview requests: a preview that had to load first only plays if its token is still the last. */
    private var request = 0

    /** A token for a preview the user just asked for; every newer request and every [stop] outdates it. */
    fun newRequest(): Int = ++request

    /** False once a newer preview was asked for or [stop] was called after [token] was taken. */
    fun isCurrent(token: Int): Boolean = token == request

    /** The preview for the row [id] could not be loaded or played. */
    fun markFailed(id: String) {
        failedId = id
    }

    /** A user's tap on a single file: stops it when it plays, else ends whatever runs and plays it. */
    fun toggleFile(id: String, file: File, isVmSound: Boolean, tubeName: String? = null, tubeWave: IntArray? = null) {
        val wasPlaying = playingFileId == id
        stop()
        if (!wasPlaying) playFile(id, file, isVmSound, tubeName, tubeWave)
    }

    /**
     * Runs [block] as the one sequence of this preview ("Alle anhören"), in [scope]. A sequence before it is ended;
     * [stop] cancels it. When it ends by itself the last sound is stopped.
     */
    fun playSequence(block: suspend () -> Unit) {
        stop()
        lateinit var job: Job
        job = scope.launch(Dispatchers.Main, start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                // Only the sequence that still owns the preview may silence it: one cancelled by stop() or replaced
                // by a newer sequence must not cut what plays now.
                if (sequence === job) {
                    sequence = null
                    halt()
                }
            }
        }
        sequence = job
        job.start()
    }

    /** True while an "Alle anhören" started with [playSequence] runs. */
    val sequenceRunning: Boolean get() = sequence?.isActive == true

    /** The preview this player put on the Klangrohr, cleared again when it stops. */
    private var announced: KlangRohrState.Preview? = null

    /** Shows what plays on the Klangrohr (UX 1.2 section 6.2), when the caller named it. */
    private fun announce(mp: MediaPlayer, name: String?, wave: IntArray?) {
        if (name == null) return
        val duration = runCatching { mp.duration }.getOrDefault(0).coerceAtLeast(200)
        val preview = KlangRohrState.Preview(wave ?: IntArray(24) { 0b0011100 }, System.currentTimeMillis(), duration, name)
        announced = preview
        KlangPreview.single.value = preview
    }

    fun playFile(id: String, file: File, isVmSound: Boolean, tubeName: String? = null, tubeWave: IntArray? = null) {
        halt()
        failedId = null
        if (!file.isFile) {
            failedId = id
            return
        }
        val mp = MediaPlayer()
        val prepared = runCatching {
            mp.setAudioAttributes(attributes)
            mp.audioSessionId = audio.generateAudioSessionId()
            FileInputStream(file).use { fis ->
                val offset = if (isVmSound) VmSound.HEADER_BYTES.toLong() else 0L
                val length = (file.length() - offset).coerceAtLeast(0L)
                mp.setDataSource(fis.fd, offset, length)
            }
            mp.prepare()
            true
        }.getOrDefault(false)
        if (!prepared) {
            failedId = id
            runCatching { mp.release() }
            return
        }
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            mp.release()
            return
        }
        // The end of one sound is not the end of a sequence: these only silence the player.
        mp.setOnCompletionListener { if (player === it) halt() }
        mp.setOnErrorListener { p, _, _ ->
            if (player === p) {
                failedId = id
                halt()
            }
            true
        }
        showVolumeIfMuted()
        player = mp
        playingFileId = id
        mp.start()
        announce(mp, tubeName, tubeWave)
    }

    fun play(bell: BundledBell, tubeName: String? = null, tubeWave: IntArray? = null) {
        halt()
        val mp = runCatching { MediaPlayer.create(app, bell.raw, attributes, audio.generateAudioSessionId()) }.getOrNull()
        failedId = if (mp == null) bellKey(bell) else null
        if (mp == null) return
        // Refused during a phone call: stay quiet rather than talk over it.
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            mp.release()
            return
        }
        mp.setOnCompletionListener { if (player === it) halt() }
        mp.setOnErrorListener { p, _, _ ->
            if (player === p) {
                failedId = bellKey(bell)
                halt()
            }
            true
        }
        showVolumeIfMuted()
        player = mp
        playing = bell
        mp.start()
        announce(mp, tubeName, tubeWave)
    }

    /** Playback position in ms, 0 when nothing plays. Cheap enough to read once per frame. */
    fun positionMs(): Int = player?.let { runCatching { it.currentPosition }.getOrDefault(0) } ?: 0

    /**
     * Media volume at zero: show the system's media slider where the finger is, so the owner sees why nothing is heard
     * (TalkBack reads the slider too). Shows only, changes nothing.
     */
    private fun showVolumeIfMuted() {
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) != 0) return
        runCatching {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
        }
    }

    /**
     * Stops everything this preview owns: the sound, a running sequence, and previews that are still loading (their
     * token is outdated). Also takes a failure hint away. Called for every user action that ends a preview and when
     * the sheet, page, tab or app is left.
     */
    fun stop() {
        val running = sequence
        sequence = null
        running?.cancel()
        request++
        failedId = null
        halt()
    }

    /** Silences the player only; a sequence goes on and a loading preview may still start. */
    private fun halt() {
        announced?.let { mine -> if (KlangPreview.single.value === mine) KlangPreview.single.value = null }
        announced = null
        val p = player ?: return
        player = null
        playing = null
        playingFileId = null
        p.setOnCompletionListener(null)
        p.setOnErrorListener(null)
        runCatching { p.stop() }
        p.release()
        audio.abandonAudioFocusRequest(focus)
    }
}

/** The key a bundled bell has as a candidate row ("bell:<name>"), also the id of its failure hint. */
internal fun bellKey(bell: BundledBell): String = "bell:${bell.name}"

/**
 * A [BellPreview] that falls silent when the app goes to the background and is released with the screen. Its sequences
 * run in the scope of the composable that remembers it, so they end with it.
 */
@Composable
fun rememberBellPreview(): BellPreview {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val preview = remember(context, scope) { BellPreview(context, scope) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { preview.stop() }
    DisposableEffect(preview) { onDispose { preview.stop() } }
    return preview
}

// --- What the bike gets ---------------------------------------------------------------------------

/** Columns of the waveform in a bell row. */
const val BELL_WAVE_COLUMNS = 24

/** A bundled bell as the bike gets it: length after BellConverter's trim, and its waveform. */
@Immutable
class BundledBellFacts(val seconds: Float, val wave: MatrixFrame)

/** Per process: the files never change while the app runs. */
private val bellFacts = ConcurrentHashMap<BundledBell, BundledBellFacts>()

/**
 * Facts for every bundled bell, filled in one by one in the background (about a tenth of a second
 * each, once per process). Bells that could not be read are simply missing.
 */
@Composable
fun rememberBundledBellFacts(): Map<BundledBell, BundledBellFacts> {
    val app = LocalContext.current.applicationContext
    val facts by produceState<Map<BundledBell, BundledBellFacts>>(bellFacts.toMap(), app) {
        for (bell in BundledBell.entries) {
            if (bellFacts.containsKey(bell)) continue
            bellFacts[bell] = analyse(app, bell) ?: continue
            value = bellFacts.toMap()
        }
    }
    return facts
}

private suspend fun analyse(context: Context, bell: BundledBell): BundledBellFacts? = try {
    // The very conversion "Choose" runs later, so length and waveform match the card it opens.
    val result = BellConverter.convert(context, bell.uri(context))
    withContext(Dispatchers.Default) {
        BundledBellFacts(result.seconds, waveformFrame(result.file, BELL_WAVE_COLUMNS))
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null
}

/** "1,9": one decimal, written exactly the way the custom bell card writes the length. */
fun bellSecondsNumber(seconds: Float, locale: Locale): String = String.format(locale, "%.1f", seconds)

/** "1.9 seconds" for TalkBack, in the plural form each language uses for a decimal number. */
internal fun bellSecondsSpoken(seconds: Float, locale: Locale): String {
    val value = BigDecimal(String.format(Locale.ROOT, "%.1f", seconds))
    val number = NumberFormat.getInstance(locale).apply {
        minimumFractionDigits = 1
        maximumFractionDigits = 1
    }
    return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE, number)
        .formatMeasures(Measure(value, MeasureUnit.SECOND))
}

// --- Row parts ------------------------------------------------------------------------------------

/**
 * Play or stop as a 5×5 patch of the matrix: a triangle while quiet, a square while it plays. Lit dots in fog,
 * in led while the bell sounds; the rest are ghost dots like the top tube's. [enabled]: null keeps the quiet fog
 * triangle; true draws it in paint (a ▷ that does something now), false in ghost dots (it cannot play now), so the two
 * states differ at a glance.
 */
@Composable
internal fun PlayGlyph(playing: Boolean, modifier: Modifier = Modifier, enabled: Boolean? = null) {
    val c = S3.colors
    val lit = when {
        playing -> c.led
        enabled == true -> c.paint
        enabled == false -> c.rib
        else -> c.fog
    }
    val ghost = c.ledOff
    val columns = if (playing) StopColumns else PlayColumns
    Canvas(modifier.aspectRatio(1f).clearAndSetSemantics { }) {
        val pitch = size.width / 5
        val r = pitch * 0.34f
        for (x in 0 until 5) {
            for (y in 0 until 5) {
                val center = Offset(pitch * (x + 0.5f), pitch * (y + 0.5f))
                if (columns[x] and (1 shl y) != 0) drawCircle(lit, r, center) else drawCircle(ghost, r * 0.78f, center)
            }
        }
    }
}

private val PlayColumns = intArrayOf(0, 0b11111, 0b01110, 0b00100, 0)
private val StopColumns = intArrayOf(0, 0b01110, 0b01110, 0b01110, 0)

/**
 * The bell's waveform on a strip of the top-tube matrix, same dots as [MatrixDisplay], in fog. While it
 * plays, the part already heard is lit LED-blue. Blank until the bell has been analysed, then it
 * sweeps in from the left like the bike's display.
 */
@Composable
internal fun BellWave(
    frame: MatrixFrame?,
    playing: Boolean,
    progress: () -> Float,
    modifier: Modifier = Modifier,
) {
    val c = S3.colors
    val lit = c.led
    val idle = c.fog
    val unlit = c.ledOff
    val glow = c.ledGlow
    val reduceMotion = rememberReducedMotion()
    val reveal = remember { Animatable(if (frame != null) 1f else 0f) }
    LaunchedEffect(frame != null) {
        if (frame == null || reveal.value >= 1f) return@LaunchedEffect
        if (reduceMotion) reveal.snapTo(1f) else reveal.animateTo(1f, tween(520, easing = FastOutSlowInEasing))
    }
    Canvas(modifier.aspectRatio(BELL_WAVE_COLUMNS / MatrixFont.ROWS.toFloat())) {
        val pitch = size.width / BELL_WAVE_COLUMNS
        val r = pitch * 0.34f
        val head = if (playing) progress() * BELL_WAVE_COLUMNS else 0f
        val shownColumns = reveal.value * (BELL_WAVE_COLUMNS + 2)
        for (x in 0 until BELL_WAVE_COLUMNS) {
            val mask = if (frame != null && x < shownColumns) frame.columns.getOrElse(x) { 0 } else 0
            val heard = x < head
            for (y in 0 until MatrixFont.ROWS) {
                val center = Offset(pitch * (x + 0.5f), pitch * (y + 0.5f))
                if (mask and (1 shl y) != 0) {
                    if (heard && glow.alpha > 0f) drawCircle(glow, r * 1.55f, center)
                    drawCircle(if (heard) lit else idle, r, center)
                } else {
                    drawCircle(unlit, r * 0.78f, center)
                }
            }
        }
    }
}
