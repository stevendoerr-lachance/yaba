package dev.steven.s3control.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.steven.s3control.R
import dev.steven.s3control.ui.theme.S3

/*
 * Doors: a row that opens a page inside the tab ([EntryRow]) and the page it opens ([SubPage]). They take the long,
 * rarely used blocks off a tab's first screen (Ersatzcode, Teilen, Rohdaten, Alle Töne am Bike) without a box around
 * anything: a hairline over each row, the name, one line of what is behind it, and a chevron of three dots.
 */

/** The chevron's dots: a little wider than the tab glyphs' pitch, so the door reads at arm's length; quiet cut. */
private val ChevronPitch = 4.dp
private const val ChevronDot = 0.38f

/**
 * Three dots on the tube's grid, pointing in ([pointsBack] false: a door) or out (true: the way back from a sub page).
 * Not an arrow character (BRAND: no arrows), a glyph in dots like the tab glyphs. Decorative for TalkBack.
 */
@Composable
internal fun DotChevron(color: Color, modifier: Modifier = Modifier, pointsBack: Boolean = false) {
    Canvas(modifier.size(ChevronPitch * 2, ChevronPitch * 3).clearAndSetSemantics {}) {
        val p = ChevronPitch.toPx()
        val r = p * ChevronDot
        val (outer, tip) = if (pointsBack) 1.5f to 0.5f else 0.5f to 1.5f
        drawLedDot(Offset(p * outer, p * 0.5f), r, color, Color.Transparent)
        drawLedDot(Offset(p * tip, p * 1.5f), r, color, Color.Transparent)
        drawLedDot(Offset(p * outer, p * 2.5f), r, color, Color.Transparent)
    }
}

/** One door row, min 56 dp: title bodyStrong paint, summary caption under it, a 3-dot chevron in fog at the end
 *  (drawn here, not KLANG's Chevron), hairlines between rows, no boxes. TalkBack: "title, summary, Taste".
 *
 *  Every row draws the hairline over itself, so a run of rows has one over the first (to set it off from what stands
 *  above) and one between each two. A [badge] stands as a 6 dp dot after the title, at cap height. */
@Composable
fun EntryRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    summaryColor: Color = S3.colors.fog,
    badge: RailBadge? = null,
    enabled: Boolean = true,
) {
    val c = S3.colors
    val badgeCd = badge?.let { railBadgeDescription(it, title) }
    Column(modifier.fillMaxWidth()) {
        Hairline()
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(vertical = S3.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.Top) {
                    Text(
                        title,
                        style = S3.type.bodyStrong,
                        color = if (enabled) c.paint else c.fog,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            // With a badge TalkBack reads "Töne, braucht Aufmerksamkeit" in the title's place, then the summary.
                            .then(if (badgeCd != null) Modifier.clearAndSetSemantics { text = AnnotatedString(badgeCd) } else Modifier),
                    )
                    if (badge != null) {
                        val capTop = with(LocalDensity.current) { (S3.type.bodyStrong.fontSize.toPx() * 0.42f).toDp() }
                        RailBadgeDot(badge, Modifier.padding(start = 6.dp, top = capTop))
                    }
                }
                if (summary != null) {
                    Text(summary, style = S3.type.caption, color = if (enabled) summaryColor else c.fog)
                }
            }
            Spacer(Modifier.width(S3.m))
            DotChevron(if (enabled) c.fog else c.rib, Modifier.padding(end = S3.xs))
        }
    }
}

/** A page inside a tab. First line: TextLink [backLabel] (the tab's name) where the language tube sits, the tube at the
 *  line's end on the cover (ShellCornerLine). Then [title] in `title` style, then the content. Handles system back.
 *
 *  The first line and the title scroll with the content, as every tab's first line does; [bottomBar] stays pinned under
 *  the list with a hairline over it (an apply bar). The way back is the tab's name after a chevron of three dots
 *  pointing out, underlined in fog; TalkBack says "Zurück zu Klang". */
@Composable
fun SubPage(
    title: String,
    backLabel: String,
    onBack: () -> Unit,
    wide: Boolean,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    bottomBar: (@Composable ColumnScope.() -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) {
    BackHandler(onBack = onBack)
    val c = S3.colors
    val gutter = if (wide) S3.l else S3.gutter
    val backCd = stringResource(R.string.shell_subpage_back_cd, backLabel)
    Column(modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(start = gutter, end = gutter, top = S3.l, bottom = S3.xl),
        ) {
            item(key = "shell-subpage-head", contentType = "shell-subpage-head") {
                Column(Modifier.fillMaxWidth()) {
                    ShellCornerLine {
                        Row(
                            Modifier
                                .heightIn(min = 48.dp)
                                .clickable(role = Role.Button, onClick = onBack)
                                .semantics(mergeDescendants = true) { contentDescription = backCd }
                                .padding(end = S3.s),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DotChevron(c.fog, pointsBack = true)
                            Spacer(Modifier.width(S3.s))
                            Text(
                                backLabel,
                                style = S3.type.label,
                                color = c.fog,
                                textDecoration = TextDecoration.Underline,
                                maxLines = 1,
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                    }
                    Spacer(Modifier.height(S3.s))
                    ShellFitText(
                        title,
                        S3.type.title,
                        c.paint,
                        modifier = Modifier.semantics { heading() },
                        maxLines = 2,
                        minFontSize = 20.sp,
                    )
                    Spacer(Modifier.height(S3.m))
                }
            }
            content()
        }
        if (bottomBar != null) {
            Hairline()
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = gutter, end = gutter, top = S3.m, bottom = S3.m),
                verticalArrangement = Arrangement.spacedBy(S3.s),
                content = bottomBar,
            )
        }
    }
}
