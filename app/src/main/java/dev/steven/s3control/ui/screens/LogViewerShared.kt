package dev.steven.s3control.ui.screens

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowLayoutInfo
import dev.steven.s3control.R
import dev.steven.s3control.ui.components.ShellFitText
import dev.steven.s3control.ui.components.appLocale
import dev.steven.s3control.ui.theme.S3
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * What the two log viewers share (RideLogViewer.kt: a ride log; BikeLogViewer.kt: the bike's own log as text): times,
 * numbers and units in the app language, the title with its buttons, the two panes at the fold, and sharing a file.
 */

// --- Formatting -----------------------------------------------------------------------------------

/**
 * Times, numbers and units in the app language. [days]: the log runs over more than one date, so every
 * moment carries its day ("Do. 15.10., 17:21:02 Uhr") and the axis marks the midnights.
 */
@Stable
internal data class LogFmt(
    val locale: Locale,
    val zone: ZoneId,
    private val timeF: DateTimeFormatter,
    private val timeShortF: DateTimeFormatter,
    private val dateTimeF: DateTimeFormatter,
    private val dayTimeF: DateTimeFormatter,
    private val dayTimeSecF: DateTimeFormatter,
    private val dayF: DateTimeFormatter,
    private val dayHeaderF: DateTimeFormatter,
    private val headingF: DateTimeFormatter,
    private val atP: String,
    private val atMomentP: String,
    private val atDayMomentP: String,
    private val kmhP: String,
    private val kmP: String,
    private val pctP: String,
    private val secP: String,
    private val minSecP: String,
    private val hourMinP: String,
    val days: Boolean = false,
) {
    private fun zdt(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone)
    fun localDate(ms: Long): LocalDate = zdt(ms).toLocalDate()
    fun time(ms: Long): String = timeF.format(zdt(ms))
    fun timeShort(ms: Long): String = timeShortF.format(zdt(ms))
    /** "07:52:14", or with the day across dates. */
    fun clock(ms: Long): String = if (days) dayTimeSecF.format(zdt(ms)) else time(ms)
    /** "07:52:14 Uhr" (a moment standing alone, as in the readout). */
    fun atTime(ms: Long): String = String.format(locale, atP, clock(ms))
    /** "um 07:52:14 Uhr", or "am Do. 15.10. um 07:52:14 Uhr" across dates (inside a sentence). */
    fun at(ms: Long, withDay: Boolean = days): String =
        if (withDay) String.format(locale, atDayMomentP, dayF.format(zdt(ms)), time(ms)) else String.format(locale, atMomentP, time(ms))
    fun dateTime(ms: Long): String = dateTimeF.format(zdt(ms)).replaceFirstChar { it.titlecase(locale) }
    fun dayTime(ms: Long): String = dayTimeF.format(zdt(ms))
    fun day(ms: Long): String = dayF.format(zdt(ms))
    fun dayHeader(ms: Long): String = dayHeaderF.format(zdt(ms)).replaceFirstChar { it.titlecase(locale) }
    /** The heading of a recording: "Sa. 17.10., 15:37 Uhr". */
    fun heading(ms: Long): String = headingF.format(zdt(ms)).replaceFirstChar { it.titlecase(locale) }
    fun kmh(k: Int): String = String.format(locale, kmhP, k.toString())
    fun kmh(v: Double): String = String.format(locale, kmhP, String.format(locale, "%.1f", v))
    fun km(v: Double): String = String.format(locale, kmP, String.format(locale, if (v < 1.0) "%.2f" else "%,.1f", v))
    fun pct(n: Int): String = String.format(locale, pctP, n.toString())
    fun count(n: Int): String = String.format(locale, "%,d", n)
    /** "34 s", "22 min 16 s", "1 h 12 min": a duration never reads like a clock time. */
    fun duration(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        if (s < 60) return String.format(locale, secP, s)
        if (s < 3600) return String.format(locale, minSecP, s / 60, s % 60)
        val min = (s + 30) / 60
        return String.format(locale, hourMinP, min / 60, min % 60)
    }

    /** This format for a log from [startMs] to [endMs]: with days when they fall on different dates. */
    fun forSpan(startMs: Long?, endMs: Long?): LogFmt {
        val d = startMs != null && endMs != null && localDate(startMs) != localDate(endMs)
        return if (d == days) this else copy(days = d)
    }
}

@Composable
internal fun rememberLogFmt(): LogFmt {
    val locale = appLocale()
    val patterns = listOf(
        stringResource(R.string.logview_fmt_time),
        stringResource(R.string.logview_fmt_time_short),
        stringResource(R.string.logview_fmt_date_time),
        stringResource(R.string.logview_fmt_day_time),
        stringResource(R.string.logview_fmt_day_time_sec),
        stringResource(R.string.logview_fmt_day),
        stringResource(R.string.logview_fmt_day_header),
        stringResource(R.string.logview_fmt_heading),
    )
    val units = listOf(
        stringResource(R.string.logview_at_time),
        stringResource(R.string.logview_at_moment),
        stringResource(R.string.logview_at_day_moment),
        stringResource(R.string.logview_unit_kmh),
        stringResource(R.string.logview_unit_km),
        stringResource(R.string.logview_unit_pct),
        stringResource(R.string.logview_unit_sec),
        stringResource(R.string.logview_unit_min_sec),
        stringResource(R.string.logview_unit_h_min),
    )
    return remember(locale, patterns, units) {
        val f = patterns.map { DateTimeFormatter.ofPattern(it, locale) }
        LogFmt(
            locale, ZoneId.systemDefault(), f[0], f[1], f[2], f[3], f[4], f[5], f[6], f[7],
            units[0], units[1], units[2], units[3], units[4], units[5], units[6], units[7], units[8],
        )
    }
}

private val FILE_STAMP = Regex("""(\d{8})-(\d{6})""")
private val FILE_STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

/** The moment in a log file name ("ride-20261017-075214.csv", "bikelog-…"), or null. */
internal fun logFileStamp(name: String, zone: ZoneId = ZoneId.systemDefault()): Long? =
    FILE_STAMP.find(name)?.let { m ->
        runCatching {
            LocalDateTime.parse(m.groupValues[1] + m.groupValues[2], FILE_STAMP_FORMAT).atZone(zone).toInstant().toEpochMilli()
        }.getOrNull()
    }

// --- Shared pieces --------------------------------------------------------------------------------

/**
 * Title with its buttons. Narrow: the buttons above, so the one long word keeps its size; wide: in
 * one row. [buttons] null leaves them out (the two-pane ride view puts them over the right pane).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ViewerTitle(title: String, buttons: (@Composable RowScope.() -> Unit)?, style: TextStyle = S3.type.display) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (buttons == null || maxWidth < 460.dp) {
            Column(Modifier.fillMaxWidth()) {
                if (buttons != null) {
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(S3.s, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(S3.s),
                    ) { buttons() }
                    Spacer(Modifier.height(S3.s))
                }
                ShellFitText(
                    title, style, S3.colors.paint, maxLines = 2, minFontSize = 26.sp,
                    modifier = Modifier.semantics { heading() },
                )
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(S3.s), verticalAlignment = Alignment.CenterVertically) {
                ShellFitText(
                    title, style, S3.colors.paint, maxLines = 2, minFontSize = 26.sp,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                buttons()
            }
        }
    }
}

/** Left and right pane widths and the hinge gap: split at a vertical fold, else in the middle. */
private fun viewerSplit(info: WindowLayoutInfo?, originXPx: Float, total: Dp, density: Density): Pair<Dp, Dp> {
    val fallback = total / 2 to 0.dp
    val fold = info?.displayFeatures
        ?.filterIsInstance<FoldingFeature>()
        ?.firstOrNull { it.orientation == FoldingFeature.Orientation.VERTICAL }
        ?: return fallback
    val start = with(density) { (fold.bounds.left - originXPx).toDp() }
    val end = with(density) { (fold.bounds.right - originXPx).toDp() }
    if (end < start || start < total * 0.25f || end > total * 0.75f) return fallback
    return start to (end - start)
}

/** Two panes split like the shell's: [left] and [right] each pad S3.l on the hinge side. */
@Composable
internal fun TwoPanes(
    layoutInfo: WindowLayoutInfo?,
    modifier: Modifier,
    left: @Composable (Modifier) -> Unit,
    right: @Composable (Modifier) -> Unit,
) {
    val density = LocalDensity.current
    var originX by remember { mutableFloatStateOf(0f) }
    BoxWithConstraints(modifier.fillMaxSize().onGloballyPositioned { originX = it.positionInWindow().x }) {
        val (leftWidth, hinge) = viewerSplit(layoutInfo, originX, maxWidth, density)
        Row(Modifier.fillMaxSize()) {
            left(Modifier.width(leftWidth).fillMaxHeight())
            Spacer(Modifier.width(hinge))
            right(Modifier.weight(1f).fillMaxHeight())
        }
    }
}

internal fun shareFile(context: Context, file: File, mime: String, subject: String, chooserTitle: String): Boolean = runCatching {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, subject)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, chooserTitle))
}.isSuccess
