package dev.steven.s3control.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rail's plan ([planRail]): 14 sp on one line while it fits, then smaller in 1 sp steps down to 12 sp, then a break
 * after the second label. Widths are the labels' widths at 14 sp in dp, estimated here from Archivo 600/100 (about
 * 0,55 em a letter, so 7,7 dp a letter at 14 sp); the test pins the decisions, not the font.
 */
class RailPlanTest {
    /** A label's width at 14 sp: 7,7 dp a letter (Archivo's semibold, mixed case). */
    private fun w(label: String) = label.length * 7.7f

    /** The cover's rail: 380 dp less the two 20 dp gutters, less the badge room kept after the last label. */
    private val cover = 380f - 2 * 20f - RailEndRoom.value

    @Test
    fun fourGermanLabelsFitTheCoverAt14sp() {
        val de = listOf("Klingel", "Töne", "Klangbilder", "Archiv").map(::w)
        val plan = planRail(de, cover)
        assertEquals(14f, plan.sizeSp)
        assertNull(plan.breakAfter)
    }

    @Test
    fun theInnerRightPaneFitsThemToo() {
        val de = listOf("Klingel", "Töne", "Klangbilder", "Archiv").map(::w)
        val inner = 409f - 2 * 24f - RailEndRoom.value
        assertEquals(RailPlan(14f, null), planRail(de, inner))
    }

    @Test
    fun aSlightlyLongSetShrinksBeforeItBreaks() {
        // 340 dp at 14 sp: too wide for the cover by a little, fits at 13 sp.
        val labels = listOf(70f, 60f, 100f, 50f)
        val plan = planRail(labels, cover)
        assertTrue(plan.sizeSp < 14f)
        assertTrue(plan.sizeSp >= 12f)
        assertNull(plan.breakAfter)
    }

    @Test
    fun aLongSetShrinksTo12spThenBreaksAfterTheSecondLabel() {
        // Russian at font scale 1,3 runs about this wide.
        val ru = listOf("Звонок", "Звуки", "Звуковые картины", "Архив").map { it.length * 7.7f * 1.3f }
        val plan = planRail(ru, cover)
        assertEquals(12f, plan.sizeSp)
        assertEquals(1, plan.breakAfter)
    }

    @Test
    fun theBrokenLinesFitAt12sp() {
        val ru = listOf("Звонок", "Звуки", "Звуковые картины", "Архив").map { it.length * 7.7f * 1.3f }
        val plan = planRail(ru, cover)
        val b = plan.breakAfter!!
        val scale = plan.sizeSp / 14f
        val first = ru.take(b + 1).sumOf { (it * scale).toDouble() } + 20.0 * b
        val second = ru.drop(b + 1).sumOf { (it * scale).toDouble() } + 20.0 * (ru.size - b - 2)
        assertTrue("first line $first", first <= cover)
        assertTrue("second line $second", second <= cover)
    }

    @Test
    fun sizesStepByWholeSp() {
        val labels = listOf(80f, 80f, 80f, 80f)
        // 320 + 60 = 380 at 14 sp; available 340 needs about 12,4 sp, so 13 is too big and 12 is the step.
        val plan = planRail(labels, 340f)
        assertEquals(12f, plan.sizeSp)
        assertNull(plan.breakAfter)
    }

    @Test
    fun twoLabelsNeverBreak() {
        val plan = planRail(listOf(300f, 300f), 200f)
        assertEquals(12f, plan.sizeSp)
        assertNull(plan.breakAfter)
    }

    @Test
    fun theGapCounts() {
        val labels = listOf(100f, 100f, 100f)
        assertEquals(RailPlan(14f, null), planRail(labels, 300f + 2 * 10f + 2f, gapDp = 10f))
        assertTrue(planRail(labels, 300f + 2 * 20f - 5f, gapDp = 20f).sizeSp < 14f)
    }

    @Test
    fun nothingToPlan() {
        assertEquals(RailPlan(14f, null), planRail(emptyList(), 100f))
    }

    @Test
    fun oneLineWithoutABreak() {
        assertEquals(listOf(listOf(0, 1, 2, 3)), railLines(listOf(50f, 50f, 50f, 50f), 300f, 20f, null))
    }

    @Test
    fun aBreakAfterTheSecondLabelGivesTwoLines() {
        assertEquals(listOf(listOf(0, 1), listOf(2, 3)), railLines(listOf(80f, 80f, 120f, 80f), 300f, 20f, 1))
    }

    @Test
    fun aRestThatStillDoesNotFitWrapsWithoutCuttingALabel() {
        // Six labels at a large font: after the forced break the rest takes as many lines as it needs.
        val lines = railLines(listOf(60f, 60f, 140f, 120f, 150f, 90f), 300f, 20f, 1)
        assertEquals(listOf(listOf(0, 1), listOf(2, 3), listOf(4, 5)), lines)
        assertEquals((0 until 6).toList(), lines.flatten())
    }

    @Test
    fun aLabelWiderThanTheRailStandsAlone() {
        assertEquals(listOf(listOf(0, 1), listOf(2), listOf(3)), railLines(listOf(60f, 60f, 400f, 50f), 300f, 20f, 1))
    }
}
