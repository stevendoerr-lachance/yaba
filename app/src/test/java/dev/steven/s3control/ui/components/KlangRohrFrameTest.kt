package dev.steven.s3control.ui.components

import dev.steven.s3control.audio.BundledBell
import dev.steven.s3control.audio.SlotChange
import dev.steven.s3control.audio.SoundPlace
import dev.steven.s3control.audio.SoundPlan
import dev.steven.s3control.audio.SoundQueueState
import dev.steven.s3control.audio.SoundSource
import dev.steven.s3control.audio.QueueStep
import dev.steven.s3control.audio.StepState
import dev.steven.s3control.ble.SoundRunState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The Klangrohr's frames (UX 1.2 section 6.2): never wider than the tube, in every state and every language. */
class KlangRohrFrameTest {
    private val res = listOf("src/main/res", "app/src/main/res").map(::File).first { it.isDirectory }
    private val locales = listOf("values", "values-de", "values-fr", "values-hr", "values-it", "values-nl", "values-ru")

    private fun newWord(locale: String): String {
        val text = File(res, "$locale/strings_sound.xml").readText()
        return Regex("""<string name="klang_matrix_new">([^<]*)</string>""").find(text)!!.groupValues[1]
    }

    private val wave = IntArray(36) { i -> listOf(8, 28, 62, 127)[i % 4] }

    private fun states(now: Long): List<KlangRohrState> = listOf(
        KlangRohrState.Idle(wave),
        KlangRohrState.Idle(null),
        KlangRohrState.Preview(wave, now - 300, 600, "Ping"),
        KlangRohrState.SetPreview("Kristall", List(6) { if (it == 5) null else wave }, 2),
        KlangRohrState.Recording(IntArray(SoundRunState.LIVE_COLUMNS) { 127 }, "Sperrton", 0.5f),
        KlangRohrState.Queue(1, 1, 0.34f, "Ping"),
        KlangRohrState.Queue(2, 6, 0.99f, "Sperren"),
        KlangRohrState.QueueDone(now),
        KlangRohrState.QueueFailed(4, 6),
    )

    @Test fun everyFrameFitsFortyColumnsInEveryLanguage() {
        locales.forEach { locale ->
            val word = newWord(locale)
            assertTrue("$locale NEU word $word", word.matches(Regex("[A-Z]{3,5}")))
            states(10_000L).forEach { s ->
                val frame = klangRohrFrame(s, 10_000L, word)
                assertTrue("$locale $s is ${frame.width} columns", frame.width <= 40)
                assertTrue("$locale $s is empty", frame.width > 0)
            }
        }
    }

    @Test fun theNewWordsAreTheLocalesExistingOnes() {
        val expected = mapOf(
            "values" to "NEW", "values-de" to "NEU", "values-nl" to "NIEUW", "values-fr" to "NEUF",
            "values-it" to "NUOVO", "values-hr" to "NOVO", "values-ru" to "NEW",
        )
        expected.forEach { (locale, word) -> assertEquals(locale, word, newWord(locale)) }
    }

    @Test fun setPreviewIsThirtyFiveColumns() {
        val frame = klangRohrFrame(KlangRohrState.SetPreview("S6", List(6) { wave }, 0), 0L, "NEU")
        assertEquals(35, frame.width)
        // The playing place shows its wave, the others a one-dot baseline, a place left alone stays empty.
        val alone = klangRohrFrame(KlangRohrState.SetPreview("S6", List(6) { if (it == 5) null else wave }, 0), 0L, "NEU")
        assertTrue(alone.columns.copyOfRange(30, 35).all { it == 0 })
        assertTrue(alone.columns.copyOfRange(6, 11).all { it == 0b0001000 })
    }

    @Test fun thePreviewRevealIsMonotonic() {
        val preview = KlangRohrState.Preview(IntArray(40) { 127 }, 1_000L, 1_000, "Ping")
        var lastLit = -1
        for (t in 900L..2_200L step 37) {
            val lit = klangRohrFrame(preview, t, "NEU").columns.count { it != 0 }
            assertTrue("lit columns went back at $t", lit >= lastLit)
            lastLit = lit
        }
        assertEquals(40, lastLit)
        assertEquals(0, klangRohrFrame(preview, 900L, "NEU").columns.count { it != 0 })
    }

    @Test fun queueFramesSayStepOrPercent() {
        val one = klangRohrFrame(KlangRohrState.Queue(1, 1, 0.34f, "Ping"), 0L, "NEU")
        val many = klangRohrFrame(KlangRohrState.Queue(2, 6, 0.5f, "Ping"), 0L, "NEU")
        assertEquals(MatrixFrame.text("34%").columns.toList(), one.columns.copyOfRange(7, 7 + MatrixFrame.text("34%").width).toList())
        assertEquals(MatrixFrame.text("2/6").columns.toList(), many.columns.copyOfRange(7, 7 + MatrixFrame.text("2/6").width).toList())
    }

    @Test fun ownsHeroOnlyWhileRecordingOrSending() {
        assertTrue(KlangRohrState.Recording(IntArray(24), "x").ownsHero)
        assertTrue(KlangRohrState.Queue(1, 2, 0f, "x").ownsHero)
        assertTrue(KlangRohrState.QueueDone(0L).ownsHero)
        assertTrue(KlangRohrState.QueueFailed(1, 2).ownsHero)
        assertTrue(!KlangRohrState.Idle(null).ownsHero)
        assertTrue(!KlangRohrState.Preview(wave, 0L, 1, "x").ownsHero)
    }

    @Test fun stateFollowsTheQueueThenThePreview() {
        val plan = SoundPlan("slot:LOCK", listOf(SlotChange(SoundPlace.LOCK, SoundSource.Bundled(BundledBell.TRAM), "Tram")))
        val steps = listOf(QueueStep(SoundPlace.LOCK, "Tram", StepState.Sending(0.4f, true)))
        val idle = KlangRohrState.Idle(null)
        val running = klangRohrState(SoundQueueState.Running(plan, steps, 0), SoundRunState(), null, null, idle, "x", 0L)
        assertEquals(KlangRohrState.Queue(1, 1, 0.4f, "Tram"), running)
        val done = SoundQueueState.Done(plan, steps, 1_000L)
        assertTrue(klangRohrState(done, SoundRunState(), null, null, idle, "x", 2_000L) is KlangRohrState.QueueDone)
        assertEquals(idle, klangRohrState(done, SoundRunState(), null, null, idle, "x", 1_000L + QUEUE_DONE_SHOW_MS + 1))
        val preview = KlangRohrState.Preview(wave, 5_000L, 500, "Ping")
        assertEquals(preview, klangRohrState(SoundQueueState.Idle, SoundRunState(), preview, null, idle, "x", 5_100L))
        assertTrue(klangRohrState(SoundQueueState.Idle, SoundRunState(running = true), preview, null, idle, "x", 5_100L) is KlangRohrState.Recording)
    }
}
