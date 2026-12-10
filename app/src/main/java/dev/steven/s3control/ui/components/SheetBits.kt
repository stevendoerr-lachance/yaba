package dev.steven.s3control.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.steven.s3control.R
import dev.steven.s3control.ui.theme.S3
import java.util.UUID

/*
 * Das Blatt: YABA's sheet. A page that lies over the tab for one task (choose a sound, arm the Wache, check a plan) and
 * keeps the tab exactly as it was underneath. It comes in with one stroke from the left like the top tube redraws and
 * goes with a cut. Nothing comes up from below, nothing is dragged, there is no handle and no scrim. See BRAND „Das Blatt“.
 *
 * Mechanics: a screen composes YabaSheet where it decides the sheet is open; YabaSheet registers itself with the
 * [SheetHost] AppRoot provides, and the host's layer ([SheetHostLayer]) draws it: over the whole window on the cover
 * screen, over the right pane on the inner screen (the left pane stays live). One host serves both layouts and its layer
 * moves with a fold, so an open sheet survives folding and unfolding with everything in it.
 */

/** The reveal: the onboarding's sweep from the left, shortened for a sheet. */
private const val SHEET_REVEAL_MS = 320

/** Everything a [YabaSheet] call hands to the host. Updated on every composition of the caller. */
@Stable
internal class SheetSpec(
    val title: String,
    val onDismiss: () -> Unit,
    val modifier: Modifier,
    val lead: String?,
    val header: @Composable ColumnScope.() -> Unit,
    val bottomBar: (@Composable ColumnScope.() -> Unit)?,
    val listState: LazyListState,
    val content: LazyListScope.() -> Unit,
)

/** One open sheet: a key that survives recreation and folding, and the caller's latest [SheetSpec]. */
internal class SheetEntry(val key: String, val spec: State<SheetSpec>) {
    /** True while its reveal runs: the sheet below stays drawn to the right of the edge until it is over. */
    var revealing by mutableStateOf(false)
}

/**
 * The sheets in the order they opened; the last is on top and the only one drawn. A key that opens again (a recreated
 * caller) replaces its entry in place and keeps its height. Pure snapshot state, so SheetStackTest can drive it without
 * a composition.
 */
internal class SheetStack<T : Any> {
    private val keys = mutableStateListOf<String>()
    private val values = mutableStateMapOf<String, T>()

    val size: Int get() = keys.size
    val isEmpty: Boolean get() = keys.isEmpty()
    val topKey: String? get() = keys.lastOrNull()
    val top: T? get() = keys.lastOrNull()?.let { values[it] }

    /** Bottom to top. */
    val items: List<T> get() = keys.mapNotNull { values[it] }

    fun push(key: String, value: T) {
        values[key] = value
        if (key !in keys) keys.add(key)
    }

    /** Takes [key] off wherever it stands (a lower sheet can close under the top one); the rest keep their order. */
    fun remove(key: String): T? {
        if (!keys.remove(key)) return null
        return values.remove(key)
    }

    /** Takes the top off and returns it. */
    fun pop(): T? = topKey?.let { remove(it) }
}

/** Hosts sheets; AppRoot provides one. A [YabaSheet] registers itself while it is composed; the topmost wins. */
@Stable
class SheetHost internal constructor() {
    internal val stack = SheetStack<SheetEntry>()

    /** Whether a sheet lies over the tab: AppRoot hides the tab from TalkBack while it does. */
    val hasSheets: Boolean get() = !stack.isEmpty

    internal fun open(entry: SheetEntry) = stack.push(entry.key, entry)

    internal fun close(entry: SheetEntry) {
        // Only the entry this caller registered: a recreated caller may already have replaced it under the same key.
        if (stack.items.any { it === entry }) stack.remove(entry.key)
    }

    /**
     * Asks every open sheet's caller to close it, top first. The cover does this when the Wache's alarm starts: no sheet
     * may lie over „Sirene aus“ (UX 1.2, Stand nach der Prüfung).
     */
    fun dismissAll() {
        stack.items.asReversed().forEach { it.spec.value.onDismiss() }
    }

    /** What system back does first: asks the top sheet's caller to close it. */
    internal fun dismissTop(): Boolean {
        val top = stack.top ?: return false
        top.spec.value.onDismiss()
        return true
    }
}

val LocalSheetHost: ProvidableCompositionLocal<SheetHost?> = staticCompositionLocalOf { null }

/**
 * The YABA sheet ("Blatt"). Fills its host: on the cover the whole window above the system bars, on the inner screen
 * the right pane only (the left pane stays live). Enters with one left-to-right reveal (320 ms FastOutSlowIn, the
 * onboarding's StepSweep); closes with a cut. Reduced motion: cut both ways. No drag handle, no drag-to-close.
 * Closed by system back, by "Schließen" (top right TextLink) or by the caller.
 * Layout: title line (title in `title` style + "Schließen"), optional lead (body), optional fixed header, 1 dp rib
 * hairline, the lazy list (the only part that scrolls), optional bottom bar pinned above the nav-bar and IME insets
 * with a 1 dp rib hairline above it. Ground asphalt, square corners, no shadow, no scrim on the cover.
 *
 * Without a host (a gallery) the sheet stands where it is called.
 */
@Composable
fun YabaSheet(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    lead: String? = null,
    header: @Composable ColumnScope.() -> Unit = {},
    bottomBar: (@Composable ColumnScope.() -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
    content: LazyListScope.() -> Unit,
) {
    val spec = SheetSpec(title, onDismiss, modifier, lead, header, bottomBar, listState, content)
    val host = LocalSheetHost.current
    if (host == null) {
        SheetFrame(spec, wide = false)
        return
    }
    val key = rememberSaveable { UUID.randomUUID().toString() }
    val latest = rememberUpdatedState(spec)
    DisposableEffect(host, key) {
        val entry = SheetEntry(key, latest)
        host.open(entry)
        onDispose { host.close(entry) }
    }
}

/**
 * Draws [host]'s sheets: only the topmost (the ones under it stay composed, with their state, but are not drawn or
 * heard). System back goes to the top sheet first. AppRoot only.
 *
 * [wide]: the inner screen's right pane (its gutter is [S3.l], the cover's [S3.gutter]).
 */
@Composable
internal fun SheetHostLayer(host: SheetHost, modifier: Modifier = Modifier, wide: Boolean = false) {
    val entries = host.stack.items
    if (entries.isEmpty()) return
    val top = entries.last()
    // Composed after the tab and every sub page, so its callback runs before theirs.
    key(top.key) { BackHandler { host.dismissTop() } }
    Layout(
        content = {
            entries.forEach { entry ->
                key(entry.key) { SheetFrame(entry.spec.value, wide, entry) }
            }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val fixed = Constraints.fixed(constraints.maxWidth, constraints.maxHeight)
        val placeables = measurables.map { it.measure(fixed) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            val last = placeables.lastIndex
            // The sheet under a revealing one shows right of the edge; everything else under the top stays unplaced.
            if (last >= 1 && entries.getOrNull(last)?.revealing == true) placeables[last - 1].place(0, 0)
            placeables[last].place(0, 0)
        }
    }
}

@Composable
private fun SheetFrame(spec: SheetSpec, wide: Boolean, entry: SheetEntry? = null) {
    val c = S3.colors
    val reduce = rememberReducedMotion()
    val edge = remember { Animatable(if (reduce || entry == null) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (edge.value < 1f) {
            entry?.revealing = true
            edge.animateTo(1f, tween(SHEET_REVEAL_MS, easing = FastOutSlowInEasing))
        }
        entry?.revealing = false
    }
    val gutter = if (wide) S3.l else S3.gutter
    Box(
        spec.modifier
            .fillMaxSize()
            .drawWithContent {
                val e = edge.value
                if (e >= 1f) drawContent() else clipRect(right = size.width * e) { this@drawWithContent.drawContent() }
            }
            .background(c.asphalt)
            // Takes every touch inside the sheet, also where nothing in it reacts, so nothing reaches the tab below.
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
            .semantics { paneTitle = spec.title },
    ) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            SheetTitleLine(spec.title, spec.onDismiss, gutter)
            if (spec.lead != null) {
                Text(
                    spec.lead,
                    style = S3.type.body,
                    color = c.paint,
                    modifier = Modifier.padding(start = gutter, end = gutter, top = S3.s),
                )
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = gutter), content = spec.header)
            Spacer(Modifier.height(S3.m))
            Hairline()
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                state = spec.listState,
                contentPadding = PaddingValues(
                    start = gutter,
                    end = gutter,
                    top = S3.m,
                    bottom = if (spec.bottomBar == null) S3.xl else S3.m,
                ),
                content = spec.content,
            )
            val bar = spec.bottomBar
            if (bar != null) {
                Hairline()
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = gutter, end = gutter, top = S3.m, bottom = S3.m),
                    verticalArrangement = Arrangement.spacedBy(S3.s),
                    content = bar,
                )
            }
        }
        if (edge.value < 1f) {
            // Nothing can be pressed in a sheet that is still coming in.
            Box(
                Modifier
                    .matchParentSize()
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) awaitPointerEvent().changes.forEach { it.consume() }
                        }
                    },
            )
        }
    }
}

/**
 * The title in `title` style (two lines at most, down to 20 sp) and "Schließen" at its end: a TextLink in fog, 48 dp to
 * touch, centred on the title's first line.
 */
@Composable
private fun SheetTitleLine(title: String, onDismiss: () -> Unit, gutter: androidx.compose.ui.unit.Dp) {
    val c = S3.colors
    val closeCd = stringResource(R.string.shell_sheet_close_cd, title)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = gutter, end = gutter - S3.s, top = S3.s),
        verticalAlignment = Alignment.Top,
    ) {
        ShellFitText(
            title,
            S3.type.title,
            c.paint,
            modifier = Modifier
                .weight(1f)
                .padding(top = 9.dp)
                .semantics { heading() },
            maxLines = 2,
            minFontSize = 20.sp,
        )
        Spacer(Modifier.width(S3.m))
        Box(
            Modifier
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onDismiss)
                .semantics { contentDescription = closeCd }
                .padding(horizontal = S3.s),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResource(R.string.shell_sheet_close),
                style = S3.type.label,
                color = c.fog,
                textDecoration = TextDecoration.Underline,
                maxLines = 1,
            )
        }
    }
}

