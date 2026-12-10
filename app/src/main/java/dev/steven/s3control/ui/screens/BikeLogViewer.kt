package dev.steven.s3control.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.WindowLayoutInfo
import dev.steven.s3control.AppViewModel
import dev.steven.s3control.R
import dev.steven.s3control.ride.BikeLogArchive
import dev.steven.s3control.ui.components.ChoiceBar
import dev.steven.s3control.ui.components.Hairline
import dev.steven.s3control.ui.components.Hint
import dev.steven.s3control.ui.components.LogGlyphs
import dev.steven.s3control.ui.components.MatrixGlyphButton
import dev.steven.s3control.ui.components.QuietButton
import dev.steven.s3control.ui.components.bikeFieldColors
import dev.steven.s3control.ui.theme.S3
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/*
 * The bike's own log as plain text with line numbers, local times and search. Opens through LogViewNav (RideLogViewer.kt);
 * the shared pieces are in LogViewerShared.kt.
 */

// --- The bike's own log as text ---------------------------------------------------------------------

/** Lines shown at most; a larger file shows its newest ones (the end is where a shutdown sits). */
private const val MAX_LINES = 100_000

/** Bytes read at most from a saved download (the bike's ring holds 128 KB, so this is only a guard). */
private const val MAX_BYTES = 8L * 1024 * 1024

/** Matches marked at most. */
private const val MAX_MATCHES = 20_000

/** The longest line the no-wrap view makes room for (characters). */
private const val MAX_LINE_CHARS = 1_000

@Immutable
internal class TextDoc(
    val lines: List<String>,
    /** Line number of [lines] index 0 in the whole file (1 unless the start was left out). */
    val firstNumber: Int,
    val totalLines: Int,
    val readAt: Long,
    val file: File?,
    /** The text itself when it is not on disk (the download held in memory), for sharing. */
    val text: String?,
    /** The stamped lines fall on more than one date, so their times carry the day. */
    val days: Boolean,
    /** The longest line, in characters (capped), for the no-wrap view. */
    val longest: Int,
)

private sealed interface TextLoad {
    data object Loading : TextLoad
    data object Failed : TextLoad
    class Done(val doc: TextDoc) : TextLoad
}

/** The Unix seconds a stamped line starts with and the length of that prefix with its space, or null. */
private fun stampOf(line: String): Pair<Long, Int>? {
    if (!BikeLogArchive.isStamped(line)) return null
    var n = 0
    while (n < line.length && line[n].isDigit()) n++
    val sec = line.substring(0, n).toLongOrNull() ?: return null
    return sec to (n + 1).coerceAtMost(line.length)
}

/** Splits [text] into lines, dropping the empty piece after a final newline; keeps the newest [MAX_LINES]. */
private fun toDoc(text: String, skippedLines: Int, readAt: Long, file: File?, keepText: Boolean, zone: ZoneId = ZoneId.systemDefault()): TextDoc {
    val all = text.split('\n').map { it.trimEnd('\r') }.let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }
    val dropped = (all.size - MAX_LINES).coerceAtLeast(0)
    val lines = if (dropped > 0) all.subList(dropped, all.size).toList() else all
    val first = lines.firstNotNullOfOrNull { stampOf(it)?.first }
    val last = lines.asReversed().firstNotNullOfOrNull { stampOf(it)?.first }
    fun date(sec: Long) = Instant.ofEpochSecond(sec).atZone(zone).toLocalDate()
    val days = first != null && last != null && date(first) != date(last)
    val longest = lines.maxOfOrNull { it.length }?.coerceAtMost(MAX_LINE_CHARS) ?: 0
    return TextDoc(lines, skippedLines + dropped + 1, skippedLines + all.size, readAt, file, if (keepText) text else null, days, longest)
}

/**
 * Reads [file], or only its last [MAX_BYTES] for a larger one: then the cut first line is dropped and
 * the lines before are counted, so the numbers stay those of the whole file.
 */
private fun readLogFile(file: File, readAt: Long): TextDoc {
    val length = file.length()
    if (length <= MAX_BYTES) return toDoc(file.readText(), 0, readAt, file, keepText = false)
    val from = length - MAX_BYTES
    var newlines = 0
    var lastBefore = '\n'.code
    file.inputStream().buffered().use { input ->
        var left = from
        val buf = ByteArray(64 * 1024)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) break
            for (i in 0 until n) if (buf[i] == '\n'.code.toByte()) newlines++
            if (n > 0) lastBefore = buf[n - 1].toInt()
            left -= n
        }
    }
    val bytes = ByteArray(MAX_BYTES.toInt())
    RandomAccessFile(file, "r").use { raf ->
        raf.seek(from)
        raf.readFully(bytes)
    }
    var text = String(bytes, Charsets.UTF_8)
    var skipped = newlines
    if (lastBefore != '\n'.code) {
        // We start inside a line: drop its rest, it is line newlines + 1.
        val cut = text.indexOf('\n')
        text = if (cut >= 0) text.substring(cut + 1) else ""
        skipped = newlines + 1
    }
    return toDoc(text, skipped, readAt, file, keepText = false)
}

/** One line as shown: the stamp as local time (null when the line has none) and the message after it. */
private class ShownLine(val time: String?, val message: String)

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun BikeLogViewer(
    vm: AppViewModel,
    file: File?,
    wide: Boolean,
    layoutInfo: WindowLayoutInfo?,
    modifier: Modifier,
    onClose: () -> Unit,
) {
    val c = S3.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val memory by vm.bikeLog.collectAsStateWithLifecycle()
    val cacheKey = remember(file, memory?.atMillis) { file?.let(LogViewNav::fileKey) ?: memory?.let { "memory|${it.atMillis}" } }
    val initial = remember(cacheKey) { cacheKey?.let(LogViewNav::cachedText)?.let { TextLoad.Done(it) } ?: TextLoad.Loading }
    val load by produceState<TextLoad>(initial, cacheKey) {
        val cached = cacheKey?.let(LogViewNav::cachedText)
        if (cached != null) {
            value = TextLoad.Done(cached)
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            try {
                if (file != null) {
                    TextLoad.Done(readLogFile(file, logFileStamp(file.name) ?: file.lastModified()).also { LogViewNav.keepText(LogViewNav.fileKey(file), it) })
                } else {
                    val m = memory
                    val t = m?.text
                    if (m == null || t == null) TextLoad.Failed
                    else TextLoad.Done(toDoc(t, 0, m.atMillis, null, keepText = true).also { LogViewNav.keepText("memory|${m.atMillis}", it) })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TextLoad.Failed
            } catch (e: OutOfMemoryError) {
                TextLoad.Failed
            }
        }
    }
    val baseFmt = rememberLogFmt()
    val doc = (load as? TextLoad.Done)?.doc
    val fmt = remember(baseFmt, doc) { if (doc?.days == true) baseFmt.copy(days = true) else baseFmt }
    val listState = rememberLazyListState()
    val hScroll = rememberScrollState()
    var query by rememberSaveable { mutableStateOf("") }
    var current by rememberSaveable { mutableIntStateOf(0) }
    var wrap by rememberSaveable { mutableStateOf(true) }
    var shareFailed by remember { mutableStateOf(false) }
    val matches by produceState(emptyList<Int>(), doc, query) {
        val q = query
        if (doc == null || q.isBlank()) {
            value = emptyList()
            return@produceState
        }
        delay(180)
        value = withContext(Dispatchers.Default) {
            val out = ArrayList<Int>()
            for (i in doc.lines.indices) {
                if (doc.lines[i].contains(q, ignoreCase = true)) {
                    out.add(i)
                    if (out.size >= MAX_MATCHES) break
                }
            }
            out
        }
    }
    val compact = !wide
    // Compact: the head and the search row are the list's first two items.
    val lineOffset = if (compact) 2 else 0
    val density = LocalDensity.current
    val numberStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)
    var stickyPx by remember { mutableIntStateOf(0) }
    fun show(index: Int) {
        scope.launch {
            listState.scrollToItem(lineOffset + index)
            // Below the search row, with up to two lines of context above (less when the keyboard is up).
            val linePx = with(density) { numberStyle.lineHeight.toPx() }
            val free = listState.layoutInfo.viewportSize.height - stickyPx
            val context = minOf(linePx * 2, free / 3f).coerceAtLeast(0f)
            listState.scrollBy(-(stickyPx + context))
        }
    }
    val shownMatch by rememberUpdatedState(matches.getOrNull(current))
    // A new search jumps to the first match at or after the line in view.
    LaunchedEffect(matches) {
        if (matches.isEmpty()) return@LaunchedEffect
        val top = (listState.firstVisibleItemIndex - lineOffset).coerceAtLeast(0)
        current = matches.indexOfFirst { it >= top }.takeIf { it >= 0 } ?: 0
        show(matches[current])
    }
    // When the visible part shrinks (the keyboard comes up), the current match is brought back into view.
    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo.viewportSize.height }
            .distinctUntilChanged()
            .drop(1)
            .collect { shownMatch?.let { show(it) } }
    }
    val step: (Int) -> Unit = { d ->
        if (matches.isNotEmpty()) {
            current = ((current + d) % matches.size + matches.size) % matches.size
            show(matches[current])
        }
    }
    val jumpNewest: () -> Unit = { doc?.let { d -> scope.launch { listState.scrollToItem(lineOffset + d.lines.lastIndex.coerceAtLeast(0)) } } }
    val shareTitle = stringResource(R.string.logview_bike_share_title)
    val share: () -> Unit = {
        val d = doc
        if (d != null) {
            shareFailed = false
            scope.launch {
                val f = d.file ?: withContext(Dispatchers.IO) {
                    runCatching {
                        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
                        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(Instant.ofEpochMilli(d.readAt).atZone(ZoneId.systemDefault()))
                        File(dir, "bike-log-$stamp.txt").apply { writeText(d.text.orEmpty()) }
                    }.getOrNull()
                }
                if (f == null) {
                    shareFailed = true
                    return@launch
                }
                val ok = shareFile(context, f, "text/plain", context.getString(R.string.logview_bike_share_subject, f.nameWithoutExtension), shareTitle)
                if (!ok) shareFailed = true
            }
        }
    }
    val measurer = rememberTextMeasurer()
    val numberWidth = remember(doc, numberStyle, density) {
        val digits = ((doc?.let { it.firstNumber + it.lines.size } ?: 1)).toString().length
        with(density) { measurer.measure(AnnotatedString("0".repeat(digits)), numberStyle).size.width.toDp() }
    }
    val textWidth = remember(doc, numberStyle, density) {
        val ch = with(density) { measurer.measure(AnnotatedString("0"), numberStyle).size.width.toDp() }
        ch * ((doc?.longest ?: 0) + 14)
    }
    val q = query
    val currentLine = matches.getOrNull(current)
    fun shown(raw: String): ShownLine {
        val s = stampOf(raw) ?: return ShownLine(null, raw)
        return ShownLine(fmt.clock(s.first * 1000), raw.substring(s.second))
    }
    val countText = when {
        q.isBlank() -> null
        matches.isEmpty() -> stringResource(R.string.logview_search_none)
        else -> stringResource(R.string.logview_search_count, current + 1, matches.size)
    }
    // Read out when it changes, with the line it points at.
    val countSpoken = when {
        q.isBlank() -> null
        matches.isEmpty() || doc == null -> countText
        else -> {
            val i = matches[current.coerceIn(0, matches.lastIndex)]
            val l = shown(doc.lines[i])
            stringResource(
                R.string.logview_search_count_cd, current + 1, matches.size, doc.firstNumber + i,
                listOfNotNull(l.time, l.message).joinToString(", "),
            )
        }
    }
    val countModifier = Modifier.semantics {
        liveRegion = LiveRegionMode.Polite
        if (countSpoken != null) contentDescription = countSpoken
    }

    val buttons: @Composable RowScope.() -> Unit = {
        QuietButton(stringResource(R.string.logview_share), share, enabled = doc != null && doc.lines.isNotEmpty())
        QuietButton(stringResource(R.string.logview_close), onClose)
    }
    /** Read time, line count, notes; then (wide only) the search with its buttons. */
    val meta: @Composable () -> Unit = {
        Spacer(Modifier.height(S3.m))
        when (load) {
            TextLoad.Loading -> Hint(stringResource(R.string.logview_loading))
            TextLoad.Failed -> Text(stringResource(R.string.logview_read_failed), style = S3.type.body, color = c.paint)
            is TextLoad.Done -> if (doc != null) {
                Text(stringResource(R.string.logview_bike_read_at, fmt.dateTime(doc.readAt)), style = S3.type.bodyStrong, color = c.paint)
                Text(
                    pluralStringResource(R.plurals.logview_bike_lines, doc.totalLines, fmt.count(doc.totalLines)),
                    style = S3.type.caption,
                    color = c.fog,
                )
                if (doc.firstNumber > 1) Hint(stringResource(R.string.logview_bike_tail, fmt.count(doc.lines.size)))
                if (doc.lines.isEmpty()) {
                    Spacer(Modifier.height(S3.m))
                    Text(stringResource(R.string.logview_bike_empty), style = S3.type.body, color = c.paint)
                } else {
                    Spacer(Modifier.height(S3.m))
                    Text(stringResource(R.string.logview_wrap_title), style = S3.type.caption, color = c.fog)
                    Spacer(Modifier.height(S3.xs))
                    ChoiceBar(
                        options = listOf(true to stringResource(R.string.logview_wrap_on), false to stringResource(R.string.logview_wrap_off)),
                        selected = wrap,
                        onSelect = { wrap = it },
                    )
                    Spacer(Modifier.height(S3.s))
                    QuietButton(stringResource(R.string.logview_jump_newest), jumpNewest)
                }
                if (shareFailed) {
                    Text(
                        stringResource(R.string.logview_share_failed),
                        style = S3.type.label,
                        color = c.signal,
                        modifier = Modifier.padding(top = S3.s),
                    )
                }
            }
        }
    }
    val searchField: @Composable (Modifier, Boolean) -> Unit = { m, withCount ->
        OutlinedTextField(
            value = query,
            onValueChange = { query = it.take(80) },
            modifier = m,
            label = { Text(stringResource(R.string.logview_search)) },
            singleLine = true,
            trailingIcon = if (withCount && countText != null) {
                {
                    Text(
                        countText,
                        style = S3.type.caption.copy(fontFeatureSettings = "tnum"),
                        color = c.paint,
                        modifier = countModifier.padding(end = 12.dp),
                    )
                }
            } else null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { step(1) }),
            colors = bikeFieldColors(),
        )
    }
    val hasLines = doc != null && doc.lines.isNotEmpty()
    val lineItems: LazyListScope.(Dp) -> Unit = { side ->
        if (doc != null) {
            itemsIndexed(doc.lines) { i, line ->
                LogLine(
                    doc.firstNumber + i, shown(line), q, i == currentLine, numberWidth, numberStyle,
                    wrap, hScroll, textWidth, side,
                )
            }
        }
    }

    if (wide) {
        TwoPanes(
            layoutInfo,
            modifier,
            left = { m ->
                Column(m.verticalScroll(rememberScrollState()).padding(start = S3.l, end = S3.l, top = S3.l, bottom = S3.xl)) {
                    ViewerTitle(stringResource(R.string.logview_bike_title), buttons)
                    meta()
                    if (hasLines) {
                        Spacer(Modifier.height(S3.m))
                        searchField(Modifier.fillMaxWidth(), false)
                        countText?.let {
                            Text(
                                it,
                                style = S3.type.data.copy(fontFeatureSettings = "tnum"),
                                color = c.paint,
                                modifier = countModifier.padding(top = S3.s),
                            )
                        }
                        if (q.isNotBlank()) {
                            Spacer(Modifier.height(S3.s))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(S3.s), verticalArrangement = Arrangement.spacedBy(S3.s)) {
                                QuietButton(stringResource(R.string.logview_search_prev), { step(-1) }, enabled = matches.isNotEmpty())
                                QuietButton(stringResource(R.string.logview_search_next), { step(1) }, enabled = matches.isNotEmpty())
                            }
                        }
                    }
                }
            },
            right = { m ->
                Column(m) {
                    Spacer(Modifier.height(S3.l))
                    Hairline()
                    if (hasLines) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(top = S3.s, bottom = S3.xl),
                        ) { lineItems(S3.l) }
                    }
                }
            },
        )
    } else {
        // Cover: the head scrolls away with the lines; only the search row stays.
        LazyColumn(
            state = listState,
            modifier = modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(bottom = S3.xl),
        ) {
            item(key = "head") {
                Column(Modifier.fillMaxWidth().padding(horizontal = S3.gutter).padding(top = S3.l, bottom = S3.m)) {
                    // A tool page: the compact title leaves the lines more room.
                    ViewerTitle(stringResource(R.string.logview_bike_title), buttons, S3.type.title)
                    meta()
                }
            }
            if (hasLines) {
                stickyHeader(key = "search") {
                    Column(Modifier.fillMaxWidth().background(c.asphalt).onSizeChanged { stickyPx = it.height }) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = S3.gutter, end = S3.gutter - 4.dp, top = S3.xs, bottom = S3.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            searchField(Modifier.weight(1f), true)
                            Spacer(Modifier.width(S3.xs))
                            MatrixGlyphButton(LogGlyphs.UP, stringResource(R.string.logview_search_prev), { step(-1) }, enabled = matches.isNotEmpty())
                            MatrixGlyphButton(LogGlyphs.DOWN, stringResource(R.string.logview_search_next), { step(1) }, enabled = matches.isNotEmpty())
                        }
                        Hairline()
                    }
                }
                item(key = "top") { Spacer(Modifier.height(S3.s)) }
                lineItems(S3.gutter)
            }
        }
    }
}

/**
 * One line: its number in fog, a rib rule, the bike's stamp as local time in fog, then the message
 * with the search matches marked. [wrap] false keeps it on one line; all lines then scroll sideways
 * together ([hScroll]) inside [textWidth].
 */
@Composable
private fun LogLine(
    number: Int,
    line: ShownLine,
    query: String,
    current: Boolean,
    numberWidth: Dp,
    style: TextStyle,
    wrap: Boolean,
    hScroll: ScrollState,
    textWidth: Dp,
    side: Dp,
) {
    val c = S3.colors
    val marked = remember(line, query, current, c) {
        buildAnnotatedString {
            line.time?.let {
                withStyle(SpanStyle(color = c.fog, fontFeatureSettings = "tnum")) { append(it) }
                append("  ")
            }
            if (query.isBlank()) append(line.message) else append(
                highlight(line.message, query, if (current) SpanStyle(background = c.led, color = c.onLed) else SpanStyle(background = c.rib)),
            )
        }
    }
    val spoken = stringResource(R.string.logview_line_cd, number, listOfNotNull(line.time, line.message).joinToString(", "))
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = side)
            .clearAndSetSemantics { contentDescription = spoken }
            .drawBehind {
                val x = numberWidth.toPx() + 6.dp.toPx()
                drawLine(c.rib, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
            },
    ) {
        Text(number.toString(), style = style.copy(color = c.fog, textAlign = TextAlign.End), modifier = Modifier.width(numberWidth))
        Spacer(Modifier.width(12.dp))
        if (wrap) {
            Text(marked, style = style.copy(color = c.paint), modifier = Modifier.weight(1f).padding(vertical = 1.dp))
        } else {
            Box(Modifier.weight(1f).horizontalScroll(hScroll)) {
                Text(
                    marked,
                    style = style.copy(color = c.paint),
                    softWrap = false,
                    maxLines = 1,
                    modifier = Modifier.width(textWidth).padding(vertical = 1.dp),
                )
            }
        }
    }
}

private fun highlight(text: String, query: String, style: SpanStyle): AnnotatedString = buildAnnotatedString {
    var from = 0
    while (from <= text.length) {
        val at = text.indexOf(query, from, ignoreCase = true)
        if (at < 0) break
        append(text.substring(from, at))
        withStyle(style) { append(text.substring(at, at + query.length)) }
        from = at + query.length
    }
    if (from < text.length) append(text.substring(from))
}
