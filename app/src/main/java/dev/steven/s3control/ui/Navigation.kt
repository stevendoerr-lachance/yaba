package dev.steven.s3control.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import dev.steven.s3control.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

enum class Destination(@StringRes val labelRes: Int) {
    RIDE(R.string.shell_dest_ride),
    SOUND(R.string.shell_dest_sound),
    DIAGNOSIS(R.string.shell_dest_diagnosis),
    BIKE(R.string.shell_dest_bike),
}

/**
 * Navigation actions any screen may trigger; provided by AppRoot. [open] posts the link ([ShellLinks]); the shell brings
 * the link's tab to the front and the tab opens its page, sub page or sheet (a stage callout, "Alle Messwerte unter
 * Diagnose", a demo).
 */
class Navigator(
    val go: (Destination) -> Unit,
    val openGarage: () -> Unit,
    val closeOverlay: () -> Unit,
    val open: (ShellLink) -> Unit,
)

val LocalNavigator = staticCompositionLocalOf<Navigator> { error("No Navigator provided") }

/**
 * A deep link inside a tab: [path] is one of [LinkPaths], optionally with a query ("sound/slot/LOCK?pick=s6:lock").
 * The tab that owns [destination] decides what the path opens; a path it does not know is dropped silently.
 */
data class ShellLink(val destination: Destination, val path: String) {
    /** The path without its query ("sound/slot/LOCK"). */
    val route: String get() = path.substringBefore('?')
}

/**
 * The one link on its way to a tab. [post] parks it, the tab's [ConsumeShellLink] takes it once its screen is composed.
 * A link nobody takes within [STALE_MS] (its tab is not offered, say an S2 without Klang) is dropped, so it never opens
 * a page by surprise much later.
 */
object ShellLinks {
    private const val STALE_MS = 30_000L

    private val _pending = MutableStateFlow<ShellLink?>(null)
    val pending: StateFlow<ShellLink?> = _pending.asStateFlow()

    @Volatile private var postedAt = 0L

    /** For the tests: the clock the staleness is measured with. */
    @Volatile internal var clock: () -> Long = System::currentTimeMillis

    fun post(link: ShellLink) {
        postedAt = clock()
        // A link equal to the one still waiting would be swallowed by the StateFlow: clear first, so it counts again.
        _pending.value = null
        _pending.value = link
    }

    /** Returns and clears the pending link if it is for [destination]. */
    fun consume(destination: Destination): ShellLink? {
        while (true) {
            val link = _pending.value ?: return null
            if (clock() - postedAt > STALE_MS) {
                if (_pending.compareAndSet(link, null)) return null
                continue
            }
            if (link.destination != destination) return null
            if (_pending.compareAndSet(link, null)) return link
        }
    }

    /** Whether the waiting link was posted more than [STALE_MS] ago (the shell drops it then instead of following it). */
    fun isStale(): Boolean = _pending.value != null && clock() - postedAt > STALE_MS

    /** Drops whatever is waiting (tests, and a demo that starts afresh). */
    fun clear() {
        _pending.value = null
    }
}

/** Collects [ShellLinks.pending] while composed and hands each link for [destination] to [onLink] once. */
@Composable
fun ConsumeShellLink(destination: Destination, onLink: (ShellLink) -> Unit) {
    val handler by rememberUpdatedState(onLink)
    LaunchedEffect(destination) {
        ShellLinks.pending.collect { link ->
            if (link?.destination == destination) ShellLinks.consume(destination)?.let { handler(it) }
        }
    }
}

/** The value of [key] in the link's query ("pick" in "sound/slot/LOCK?pick=s6:lock&step=overwrite"), or null. */
fun ShellLink.query(key: String): String? = shellLinkQuery(path, key)

/** [ShellLink.query] on a bare path; the value runs to the next '&' and may itself hold ':' or '='. */
internal fun shellLinkQuery(path: String, key: String): String? {
    val q = path.substringAfter('?', missingDelimiterValue = "")
    if (q.isEmpty()) return null
    return q.split('&').firstNotNullOfOrNull { part ->
        val name = part.substringBefore('=')
        if (name == key) part.substringAfter('=', missingDelimiterValue = "") else null
    }
}

/**
 * The link to a tab's first page: its path is the bare tab name ([LinkPaths.RIDE_ROOT] and its siblings). The shell
 * posts it when the open tab is tapped again; the tab closes its sub page for it.
 */
fun tabRoot(destination: Destination): ShellLink = ShellLink(destination, destination.name.lowercase(Locale.ROOT))

/** Every path a [ShellLink] may carry. The owner of each tab handles its own. */
object LinkPaths {
    // The tab itself, without a page: the tab's name in lower case, see [tabRoot].
    const val RIDE_ROOT = "ride"; const val SOUND_ROOT = "sound"; const val DIAG_ROOT = "diagnosis"; const val BIKE_ROOT = "bike"
    const val SOUND_BELL = "sound/bell"; const val SOUND_TONES = "sound/tones"; const val SOUND_SETS = "sound/sets"
    const val SOUND_ARCHIVE = "sound/archive"; const val SOUND_ALL = "sound/all"; const val SOUND_S6 = "sound/s6"
    const val SOUND_SLOT = "sound/slot/"            // + SoundPlace.name, query pick=<candidate key>, step=overwrite
    const val SOUND_PLAN = "sound/plan/"            // + plan id: s6, factory, secure, crystal, analog, gracht
    const val RIDE_GUARD_ARM = "ride/guard/arm"; const val RIDE_LIGHT = "ride/light"; const val RIDE_ASSIST = "ride/assist"
    const val RIDE_SHIFT = "ride/shift"; const val RIDE_HISTORY = "ride/guard/history"
    const val DIAG_FAULT = "diagnosis/fault"; const val DIAG_LIVE = "diagnosis/live"; const val DIAG_EVENTS = "diagnosis/events"
    const val DIAG_LOGGER = "diagnosis/logger"; const val DIAG_LOOKUP = "diagnosis/lookup"
    const val DIAG_BIKE_LOG = "diagnosis/bikelog"; const val DIAG_RAW = "diagnosis/raw"
    const val BIKE_STAGE = "bike/stage"             // query exploded=1, arrival=1
    const val BIKE_EXPERIMENTS = "bike/experiments"; const val BIKE_CODE = "bike/code"; const val BIKE_SHARE = "bike/share"
    const val BIKE_ABOUT = "bike/about"; const val BIKE_COCKPIT = "bike/cockpit"
}
