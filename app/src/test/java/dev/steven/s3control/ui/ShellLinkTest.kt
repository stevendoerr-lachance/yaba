package dev.steven.s3control.ui

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * The links inside a tab ([ShellLinks], [ShellLink.query]): a posted link waits for its own tab only, is taken once, a
 * newer one replaces it, a stale one is dropped, and the query is read the way the tabs write it.
 */
class ShellLinkTest {
    private var now = 1_000_000L

    @Before
    fun setUp() {
        ShellLinks.clock = { now }
        ShellLinks.clear()
    }

    @After
    fun tearDown() {
        ShellLinks.clear()
        ShellLinks.clock = System::currentTimeMillis
    }

    @Test
    fun postedLinkWaitsAsPending() {
        val link = ShellLink(Destination.SOUND, LinkPaths.SOUND_TONES)
        ShellLinks.post(link)
        assertEquals(link, ShellLinks.pending.value)
    }

    @Test
    fun onlyItsOwnTabTakesALink() {
        val link = ShellLink(Destination.SOUND, LinkPaths.SOUND_SLOT + "LOCK")
        ShellLinks.post(link)
        assertNull(ShellLinks.consume(Destination.RIDE))
        assertNull(ShellLinks.consume(Destination.DIAGNOSIS))
        assertNull(ShellLinks.consume(Destination.BIKE))
        // Another tab's look leaves it where it is.
        assertEquals(link, ShellLinks.pending.value)
        assertEquals(link, ShellLinks.consume(Destination.SOUND))
    }

    @Test
    fun aLinkIsTakenOnce() {
        ShellLinks.post(ShellLink(Destination.DIAGNOSIS, LinkPaths.DIAG_EVENTS))
        assertEquals(LinkPaths.DIAG_EVENTS, ShellLinks.consume(Destination.DIAGNOSIS)?.path)
        assertNull(ShellLinks.consume(Destination.DIAGNOSIS))
        assertNull(ShellLinks.pending.value)
    }

    @Test
    fun aNewerLinkReplacesTheWaitingOne() {
        ShellLinks.post(ShellLink(Destination.SOUND, LinkPaths.SOUND_BELL))
        ShellLinks.post(ShellLink(Destination.BIKE, LinkPaths.BIKE_STAGE))
        assertNull(ShellLinks.consume(Destination.SOUND))
        assertEquals(LinkPaths.BIKE_STAGE, ShellLinks.consume(Destination.BIKE)?.path)
    }

    @Test
    fun theSameLinkTwiceCountsTwice() {
        val link = ShellLink(Destination.RIDE, LinkPaths.RIDE_GUARD_ARM)
        ShellLinks.post(link)
        assertEquals(link, ShellLinks.consume(Destination.RIDE))
        ShellLinks.post(link)
        assertEquals(link, ShellLinks.consume(Destination.RIDE))
    }

    @Test
    fun aStaleLinkIsDropped() {
        ShellLinks.post(ShellLink(Destination.SOUND, LinkPaths.SOUND_ARCHIVE))
        now += 31_000L
        assertNull(ShellLinks.consume(Destination.SOUND))
        assertNull(ShellLinks.pending.value)
    }

    @Test
    fun aLinkWithinHalfAMinuteStillCounts() {
        ShellLinks.post(ShellLink(Destination.SOUND, LinkPaths.SOUND_ARCHIVE))
        now += 29_000L
        assertEquals(LinkPaths.SOUND_ARCHIVE, ShellLinks.consume(Destination.SOUND)?.path)
    }

    @Test
    fun staleOnlyAfterHalfAMinuteAndOnlyWithALinkWaiting() {
        assertEquals(false, ShellLinks.isStale())
        ShellLinks.post(ShellLink(Destination.SOUND, LinkPaths.SOUND_ARCHIVE))
        now += 29_000L
        assertEquals(false, ShellLinks.isStale())
        now += 2_000L
        assertEquals(true, ShellLinks.isStale())
        ShellLinks.clear()
        assertEquals(false, ShellLinks.isStale())
    }

    @Test
    fun aTabsRootLinkIsItsBareName() {
        assertEquals(ShellLink(Destination.RIDE, LinkPaths.RIDE_ROOT), tabRoot(Destination.RIDE))
        assertEquals(ShellLink(Destination.SOUND, LinkPaths.SOUND_ROOT), tabRoot(Destination.SOUND))
        assertEquals(ShellLink(Destination.DIAGNOSIS, LinkPaths.DIAG_ROOT), tabRoot(Destination.DIAGNOSIS))
        assertEquals(ShellLink(Destination.BIKE, LinkPaths.BIKE_ROOT), tabRoot(Destination.BIKE))
    }

    @Test
    fun queryIsReadKeyByKey() {
        val link = ShellLink(Destination.SOUND, LinkPaths.SOUND_SLOT + "LOCK?pick=s6:lock&step=overwrite")
        assertEquals("s6:lock", link.query("pick"))
        assertEquals("overwrite", link.query("step"))
        assertNull(link.query("arrival"))
        assertEquals("sound/slot/LOCK", link.route)
    }

    @Test
    fun queryKeepsColonsAndEqualsInTheValue() {
        val link = ShellLink(Destination.SOUND, "sound/slot/BELL?pick=archive:ab=cd")
        assertEquals("archive:ab=cd", link.query("pick"))
    }

    @Test
    fun noQueryNoValues() {
        val link = ShellLink(Destination.BIKE, LinkPaths.BIKE_STAGE)
        assertNull(link.query("exploded"))
        assertEquals(LinkPaths.BIKE_STAGE, link.route)
    }

    @Test
    fun flagsWithoutValueReadAsEmpty() {
        val link = ShellLink(Destination.BIKE, LinkPaths.BIKE_STAGE + "?exploded=1&arrival")
        assertEquals("1", link.query("exploded"))
        assertEquals("", link.query("arrival"))
    }

    @Test
    fun aKeyIsNotMatchedByItsPrefix() {
        val link = ShellLink(Destination.SOUND, "sound/plan/s6?picks=3")
        assertNull(link.query("pick"))
        assertEquals("3", link.query("picks"))
    }

    @Test
    fun slotAndPlanPathsEndInASlash() {
        // The tabs append the place or plan id directly.
        assertEquals('/', LinkPaths.SOUND_SLOT.last())
        assertEquals('/', LinkPaths.SOUND_PLAN.last())
    }

    @Test
    fun everyPathStartsWithItsTab() {
        val byTab = mapOf(
            "sound/" to listOf(
                LinkPaths.SOUND_BELL, LinkPaths.SOUND_TONES, LinkPaths.SOUND_SETS, LinkPaths.SOUND_ARCHIVE,
                LinkPaths.SOUND_ALL, LinkPaths.SOUND_S6, LinkPaths.SOUND_SLOT, LinkPaths.SOUND_PLAN,
            ),
            "ride/" to listOf(LinkPaths.RIDE_GUARD_ARM, LinkPaths.RIDE_LIGHT, LinkPaths.RIDE_ASSIST, LinkPaths.RIDE_SHIFT, LinkPaths.RIDE_HISTORY),
            "diagnosis/" to listOf(
                LinkPaths.DIAG_FAULT, LinkPaths.DIAG_LIVE, LinkPaths.DIAG_EVENTS, LinkPaths.DIAG_LOGGER,
                LinkPaths.DIAG_LOOKUP, LinkPaths.DIAG_BIKE_LOG, LinkPaths.DIAG_RAW,
            ),
            "bike/" to listOf(
                LinkPaths.BIKE_STAGE, LinkPaths.BIKE_EXPERIMENTS, LinkPaths.BIKE_CODE, LinkPaths.BIKE_SHARE,
                LinkPaths.BIKE_ABOUT, LinkPaths.BIKE_COCKPIT,
            ),
        )
        byTab.forEach { (prefix, paths) -> paths.forEach { assertEquals(it, true, it.startsWith(prefix)) } }
        val all = byTab.values.flatten()
        assertEquals("no path twice", all.size, all.toSet().size)
    }
}
