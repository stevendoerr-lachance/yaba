package dev.steven.s3control.ble

import dev.steven.s3control.R
import dev.steven.s3control.ui.components.humanEventRes
import dev.steven.s3control.ui.components.humanEvents
import dev.steven.s3control.ui.components.isHumanEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The kinds of the Wache's lines (UX 1.2, 5.8): every [GuardLogLine] maps to exactly one kind, the raw value lines are
 * TRACE, and every kind with its own human line has that line in all seven languages.
 */
class GuardEventKindTest {

    private val arm = { o: ArmOutcome -> GuardLogLine.ArmFinished(ArmResult(o)) }

    /** One line of every subtype (and every arm outcome), with the kind it must carry. */
    private val expected: List<Pair<GuardLogLine, GuardEventKind>> =
        ArmOutcome.entries.map { o ->
            arm(o) to when (o) {
                ArmOutcome.WATCHING -> GuardEventKind.ARMED
                ArmOutcome.UNCONFIRMED -> GuardEventKind.ARMED_UNCONFIRMED
                else -> GuardEventKind.ARM_FAILED
            }
        } + listOf(
            GuardLogLine.Ignored(GuardTrigger.WHEEL) to GuardEventKind.TRACE,
            GuardLogLine.Trigger(AlarmRecord(1L, GuardTrigger.WHEEL, SirenNote.YABA, 1), emptyList()) to GuardEventKind.TRIGGER,
            GuardLogLine.Siren(3) to GuardEventKind.SIREN,
            GuardLogLine.Rearmed(2, 1) to GuardEventKind.REARMED,
            GuardLogLine.Relocked(1) to GuardEventKind.RELOCKED,
            GuardLogLine.NotLocked(0) to GuardEventKind.ISSUE,
            GuardLogLine.Held to GuardEventKind.ISSUE,
            GuardLogLine.WatchSeen(2) to GuardEventKind.TRACE,
            GuardLogLine.WatchLeft(0) to GuardEventKind.TRACE,
            GuardLogLine.Silence to GuardEventKind.SILENCE,
            GuardLogLine.Disarmed(0, 0) to GuardEventKind.ENDED,
            GuardLogLine.DisarmedOffline to GuardEventKind.ENDED,
            GuardLogLine.DisarmedUnconfirmed to GuardEventKind.ISSUE,
            GuardLogLine.Lost to GuardEventKind.LOST,
            GuardLogLine.Back(2, 1) to GuardEventKind.BACK,
            GuardLogLine.Budget to GuardEventKind.ISSUE,
            GuardLogLine.Restored to GuardEventKind.TRACE,
            GuardLogLine.SequenceFailed(SequenceKind.SIREN, "timeout") to GuardEventKind.ISSUE,
            GuardLogLine.Cancelled(SequenceKind.REARM) to GuardEventKind.TRACE,
        )

    @Test
    fun everyLogLineMapsToItsKind() {
        for ((line, kind) in expected) assertEquals("$line", kind, GuardEventKinds.of(line))
    }

    @Test
    fun everySubtypeOfTheLogLineIsCovered() {
        // Every subtype is declared inside the sealed interface; a new one without a line here fails this test.
        val declared = GuardLogLine::class.java.declaredClasses.filter { GuardLogLine::class.java.isAssignableFrom(it) }.toSet()
        val covered = expected.map { it.first.javaClass }.toSet()
        assertTrue("no subtypes found", declared.isNotEmpty())
        assertEquals(declared, covered)
    }

    @Test
    fun valueLinesAndTheArmingLineAreTrace() {
        assertEquals(GuardEventKind.TRACE, GuardEventKinds.VALUE)
        assertEquals(GuardEventKind.TRACE, GuardEventKinds.ARMING_LINE)
        assertEquals(GuardEventKind.ENDED, GuardEventKinds.BIKE_GONE)
        assertEquals(GuardEventKind.ISSUE, GuardEventKinds.INTERNAL_FAILURE)
    }

    @Test
    fun linesFromTheJournalAreTriggersOrTrace() {
        assertEquals(GuardEventKind.TRIGGER, GuardEventKinds.restored(alarm = true))
        assertEquals(GuardEventKind.TRACE, GuardEventKinds.restored(alarm = false))
        // A line written before kinds existed keeps TRACE; an alert among them still counts for people.
        assertEquals(GuardEventKind.TRACE, GuardEvent(1L, "x", alert = false).kind)
        assertTrue(isHumanEvent(GuardEvent(1L, "x", alert = true)))
        assertFalse(isHumanEvent(GuardEvent(1L, "x", alert = false)))
    }

    @Test
    fun humanLinesSkipTrace() {
        val events = listOf(
            GuardEvent(5L, "value", alert = false, kind = GuardEventKind.TRACE),
            GuardEvent(4L, "armed", alert = false, kind = GuardEventKind.ARMED),
            GuardEvent(3L, "value", alert = false),
            GuardEvent(2L, "wheel", alert = true, kind = GuardEventKind.TRIGGER),
            GuardEvent(1L, "ended", alert = false, kind = GuardEventKind.ENDED),
        )
        assertEquals(listOf(4L, 2L, 1L), humanEvents(events, 40).map { it.atMillis })
        assertEquals(listOf(4L, 2L), humanEvents(events, 2).map { it.atMillis })
    }

    /** The kinds with their own sentence, and the resource each must use. TRIGGER and ISSUE show the line's own text. */
    private val own = mapOf(
        GuardEventKind.ARMED to R.string.guard_event_armed,
        GuardEventKind.ARMED_UNCONFIRMED to R.string.guard_event_armed_unconfirmed,
        GuardEventKind.ARM_FAILED to R.string.guard_event_arm_failed,
        GuardEventKind.SIREN to R.string.guard_event_siren,
        GuardEventKind.SILENCE to R.string.guard_event_silence,
        GuardEventKind.REARMED to R.string.guard_event_rearmed,
        GuardEventKind.RELOCKED to R.string.guard_event_relocked,
        GuardEventKind.LOST to R.string.guard_event_lost,
        GuardEventKind.BACK to R.string.guard_event_back,
        GuardEventKind.ENDED to R.string.guard_event_ended,
    )

    @Test
    fun everyHumanKindHasItsOwnSentenceOrTheLinesText() {
        for (kind in GuardEventKind.entries) {
            val res = own[kind]
            if (res == null) assertNull("$kind", humanEventRes(kind)) else assertEquals("$kind", res, humanEventRes(kind))
        }
        assertEquals(setOf(GuardEventKind.TRIGGER, GuardEventKind.ISSUE, GuardEventKind.TRACE), GuardEventKind.entries.toSet() - own.keys)
    }

    private val locales = listOf("values", "values-de", "values-fr", "values-hr", "values-it", "values-nl", "values-ru")

    @Test
    fun everyHumanSentenceExistsInAllSevenLanguages() {
        val res = listOf("src/main/res", "app/src/main/res").map(::File).firstOrNull { it.isDirectory }
        assumeTrue("run from the app module", res != null)
        for (locale in locales) {
            val text = File(res, "$locale/strings_guard.xml").readText()
            for (kind in own.keys) {
                val key = "guard_event_" + kind.name.lowercase()
                val value = Regex("""<string name="$key">([^<]*)</string>""").find(text)?.groupValues?.get(1)
                assertTrue("$locale has no $key", value != null)
                assertTrue("$locale $key is empty", value!!.isNotBlank())
                // Lines, not sentences: no full stop at the end, no middle dot, no exclamation mark.
                assertFalse("$locale $key: $value", value.endsWith("."))
                assertFalse("$locale $key: $value", value.contains('·') || value.contains('!'))
            }
        }
    }
}
