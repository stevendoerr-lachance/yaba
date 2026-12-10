package dev.steven.s3control.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.steven.s3control.R
import dev.steven.s3control.ui.theme.S3
import kotlin.math.floor

/*
 * Die Schiene: the pages of one tab (Klang: Klingel, Töne, Klangbilder, Archiv) as a row of labels. The open one stands
 * in paint with one row of lit dots under it, the others in fog. Not a matrix (no ghost dots, one row), not a Material
 * TabRow (no pill, no indicator bar, no sideways scroll). See BRAND „Die Schiene“.
 */

/** A dot after a rail label or a door row's title: what the page or row wants from the person. */
enum class RailBadge { ATTENTION /* lamp dot */, FAULT /* signal dot */, RUNNING /* led dot */ }

data class RailItem<T>(val key: T, val label: String, val badge: RailBadge? = null)

/** The rail's lettering at [sizeSp]; with [breakAfter] the labels after that index stand on a second line. */
internal data class RailPlan(val sizeSp: Float, val breakAfter: Int?)

/** The label size the rail starts at (`label`, 14 sp) and the smallest it shrinks to before it breaks. */
internal const val RAIL_BASE_SP = 14f
internal const val RAIL_MIN_SP = 12f

/** Between two labels, and the touch height of a label. */
private val RailGap = 20.dp
private val RailTouch = 48.dp

/** The badge dot: 6 dp, 3 dp after its label (inside the gap to the next one, so a badge never moves a label). */
private val BadgeDot = 6.dp
private val BadgeGap = 3.dp

/** What the rail keeps free after the last label of a line: the room of a badge dot. */
internal val RailEndRoom: Dp = BadgeDot + BadgeGap

/** The lit row under the open label: the tab glyphs' cover pitch, the brand mark's fat cut. */
private val RailPitch = TabGlyphs.CoverPitch
private const val RailDot = 0.41f

/**
 * How the rail stands in [availableDp], decided on measured widths alone. [labelWidthsDp] are the labels' widths at
 * [RAIL_BASE_SP] (text width grows and shrinks with the size), [gapDp] the space between two labels.
 *
 * 1. All on one line at 14 sp if they fit;
 * 2. else the largest size in 1 sp steps down to 12 sp at which they fit on one line;
 * 3. else at 12 sp with a break after the second label ([RailPlan.breakAfter] = 1, the index of the last label of
 *    the first line). Never a sideways scroll.
 */
internal fun planRail(labelWidthsDp: List<Float>, availableDp: Float, gapDp: Float = 20f): RailPlan {
    val n = labelWidthsDp.size
    if (n == 0) return RailPlan(RAIL_BASE_SP, null)
    fun lineFits(from: Int, to: Int, size: Float): Boolean {
        var width = 0f
        for (i in from..to) width += labelWidthsDp[i] * size / RAIL_BASE_SP
        width += gapDp * (to - from)
        // Half a dp of slack per label: a measured width does not scale exactly linearly with the size.
        return width + 0.5f * (to - from + 1) <= availableDp
    }
    var size = RAIL_BASE_SP
    while (size >= RAIL_MIN_SP) {
        if (lineFits(0, n - 1, size)) return RailPlan(size, null)
        size -= 1f
    }
    return RailPlan(RAIL_MIN_SP, if (n > 2) 1 else null)
}

/**
 * The rail's lines as label indices: one line, or with [breakAfter] the labels up to it on the first line and the rest
 * after it. A rest that still does not fit [availableDp] (more labels than Klang's four, a very large font) goes on
 * further lines, as many labels each as fit, never fewer than one: a label is never cut. [widthsDp] are the widths at
 * the planned size.
 */
internal fun railLines(widthsDp: List<Float>, availableDp: Float, gapDp: Float, breakAfter: Int?): List<List<Int>> {
    val n = widthsDp.size
    if (n == 0) return emptyList()
    if (breakAfter == null) return listOf((0 until n).toList())
    val lines = mutableListOf((0..breakAfter.coerceAtMost(n - 1)).toList())
    var line = mutableListOf<Int>()
    var used = 0f
    for (i in breakAfter + 1 until n) {
        val need = if (line.isEmpty()) widthsDp[i] else used + gapDp + widthsDp[i]
        if (line.isNotEmpty() && need > availableDp) {
            lines += line
            line = mutableListOf(i)
            used = widthsDp[i]
        } else {
            line += i
            used = need
        }
    }
    if (line.isNotEmpty()) lines += line
    return lines
}

/**
 * The rail. Labels in `label` style, left-aligned, 20 dp apart, 48 dp to touch; the selected one in `bodyStrong`'s weight
 * and paint, the others fog. Under the selected label one row of lit led dots (pitch 3.25 dp, r 0.41 p, glowing in the
 * dark theme) as wide as the label, no ghost dots; a change lights the new row left to right in 220 ms (a cut under
 * reduced motion). A 1 dp rib hairline spans the width under it. Too narrow: the labels shrink to 12 sp, then the
 * line breaks after the second label ([planRail]). TalkBack: tabs with their selected state, a badge said with the label.
 */
@Composable
fun <T> SegmentRail(items: List<RailItem<T>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val base = S3.type.label
    val bold = base.copy(fontWeight = S3.type.bodyStrong.fontWeight)
    val labels = items.map { it.label }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val available = maxWidth - RailEndRoom
        val widths = remember(labels, bold, density) {
            labels.map { with(density) { measurer.measure(it, bold, softWrap = false, maxLines = 1).size.width.toDp().value } }
        }
        val plan = remember(widths, available) { planRail(widths, available.value, RailGap.value) }
        val style = shellLabelStyle(base, plan.sizeSp)
        val boldAtSize = shellLabelStyle(bold, plan.sizeSp)
        // Every label keeps the width of its bold cut, so selecting another never moves a label.
        val slots = remember(labels, boldAtSize, density) {
            labels.map { with(density) { measurer.measure(it, boldAtSize, softWrap = false, maxLines = 1).size.width.toDp() } }
        }
        val lines = remember(plan, slots, available) {
            railLines(slots.map { it.value }, available.value, RailGap.value, plan.breakAfter)
        }
        Column(Modifier.fillMaxWidth()) {
            lines.forEach { line ->
                Row(Modifier.fillMaxWidth().selectableGroup()) {
                    line.forEachIndexed { pos, i ->
                        val item = items[i]
                        key(item.key) {
                            RailTab(
                                item = item,
                                selected = item.key == selected,
                                slot = slots[i],
                                trailing = if (pos == line.lastIndex) RailEndRoom else RailGap,
                                style = style,
                                strong = boldAtSize,
                                onSelect = onSelect,
                            )
                        }
                    }
                }
            }
            Hairline()
        }
    }
}

@Composable
private fun <T> RailTab(
    item: RailItem<T>,
    selected: Boolean,
    slot: Dp,
    trailing: Dp,
    style: TextStyle,
    strong: TextStyle,
    onSelect: (T) -> Unit,
) {
    val c = S3.colors
    val haptics = rememberHaptics()
    val badgeCd = item.badge?.let { railBadgeDescription(it, item.label) }
    // The gap after a label belongs to its touch area, so a short label ("Töne") still has 48 dp to hit.
    Box(
        Modifier
            .width(slot + trailing)
            .height(RailTouch)
            .selectable(
                selected = selected,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Tab,
                onClick = {
                    if (!selected) haptics.tick()
                    onSelect(item.key)
                },
            )
            .then(if (badgeCd != null) Modifier.semantics { contentDescription = badgeCd } else Modifier),
    ) {
        Column(Modifier.align(Alignment.BottomStart).width(slot)) {
            // The badge stands in the gap after the label (the row may run past the slot): it never moves a label.
            Row(Modifier.wrapContentWidth(Alignment.Start, unbounded = true), verticalAlignment = Alignment.Top) {
                Text(
                    item.label,
                    style = if (selected) strong else style,
                    color = if (selected) c.paint else c.fog,
                    maxLines = 1,
                    softWrap = false,
                    // With a badge the tab says label and badge in one sentence (contentDescription above).
                    modifier = if (badgeCd != null) Modifier.clearAndSetSemantics {} else Modifier,
                )
                if (item.badge != null) {
                    // At cap height, as the fault dot after "Diagnose" in the destination bar.
                    val capTop = with(LocalDensity.current) { (style.fontSize.toPx() * 0.36f).toDp() }
                    RailBadgeDot(item.badge, Modifier.padding(start = BadgeGap, top = capTop))
                }
            }
            Box(Modifier.height(5.dp))
            RailLitRow(selected, slot)
            Box(Modifier.height(6.dp))
        }
    }
}

/** The lit row under the open label. Lights left to right in 220 ms when the label becomes the open one. */
@Composable
private fun RailLitRow(selected: Boolean, width: Dp) {
    val c = S3.colors
    val reduce = rememberReducedMotion()
    val progress = remember { Animatable(if (selected) 1f else 0f) }
    LaunchedEffect(selected, reduce) {
        when {
            !selected -> progress.snapTo(0f)
            reduce -> progress.snapTo(1f)
            progress.value < 1f -> {
                progress.snapTo(0f)
                progress.animateTo(1f, tween(220, easing = LinearEasing))
            }
        }
    }
    val glow = if (c.isDark) c.ledGlow else Color.Transparent
    Canvas(
        Modifier
            .width(width)
            .height(RailPitch)
            .clearAndSetSemantics {},
    ) {
        val p = RailPitch.toPx()
        val count = floor(size.width / p).toInt().coerceAtLeast(1)
        val lit = (count * progress.value + 0.001f).toInt()
        for (i in 0 until minOf(lit, count)) {
            drawLedDot(Offset(p * (i + 0.5f), p / 2f), p * RailDot, c.led, glow)
        }
    }
}

/** A badge as a 6 dp dot: lamp for attention, signal for a fault, led for a running transfer. Decorative for TalkBack. */
@Composable
internal fun RailBadgeDot(badge: RailBadge, modifier: Modifier = Modifier) {
    val c = S3.colors
    val color = when (badge) {
        RailBadge.ATTENTION -> c.lamp
        RailBadge.FAULT -> c.signal
        RailBadge.RUNNING -> c.led
    }
    Box(
        modifier
            .size(BadgeDot)
            .clip(CircleShape)
            .background(color)
            .clearAndSetSemantics {},
    )
}

/** What TalkBack says for a label (or a door row's title) that carries [badge]. */
@Composable
internal fun railBadgeDescription(badge: RailBadge, label: String): String = stringResource(
    when (badge) {
        RailBadge.ATTENTION -> R.string.shell_rail_badge_attention_cd
        RailBadge.FAULT -> R.string.shell_rail_badge_fault_cd
        RailBadge.RUNNING -> R.string.shell_rail_badge_running_cd
    },
    label,
)
