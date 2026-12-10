package dev.steven.s3control.ui.screens

import dev.steven.s3control.audio.ArchiveKind
import dev.steven.s3control.audio.BellSlotRecord
import dev.steven.s3control.audio.retiredBellId
import dev.steven.s3control.audio.soundEmoji
import dev.steven.s3control.audio.BundledBell
import dev.steven.s3control.ble.BellTone
import dev.steven.s3control.ble.SOUNDS
import dev.steven.s3control.ui.components.padLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The owner asked for an emoji on every bell tone tile, sound pad and bundled bell row (after his first ride test), and
 * since 1.2 on every sound row in Klang (place, candidate, archive, plan rows and Klangbild cells; UX 1.2 rule 2.4).
 * BRAND bans emoji and names these three as its one exception (Don't 8). A brand pass that strips them fails here:
 * the data (every tone, sound and bell has one) and the UI path (each control takes a non-null emoji and draws it
 * with [dev.steven.s3control.ui.components.SoundEmoji], and the screens hand it the sound's own). The regression the
 * owner saw was in the UI, the data never went away.
 */
class SoundEmojiTest {

    @Test fun everyBellToneHasAnEmoji() {
        BellTone.entries.forEach { assertTrue("$it has no emoji", it.emoji.isNotBlank()) }
    }

    @Test fun everySoundOnTheBoardHasAnEmoji() {
        SOUNDS.forEach { assertTrue("sound 0x${it.id.toString(16)} has no emoji", it.emoji.isNotBlank()) }
    }

    /** A tone tile and its pad sit on one screen: the same sound shows the same picture, and no two sounds share one. */
    @Test fun oneEmojiPerSound() {
        BellTone.entries.forEach { tone ->
            assertEquals("$tone", SOUNDS.first { it.id == tone.code }.emoji, tone.emoji)
        }
        val shared = SOUNDS.groupBy { it.emoji }.filterValues { it.size > 1 }.keys
        assertTrue("emoji used by more than one sound: $shared", shared.isEmpty())
    }

    @Test fun everyBundledBellHasAnEmoji() {
        BundledBell.entries.forEach { assertTrue("$it has no emoji", it.emoji.isNotBlank()) }
    }

    private fun slot(bundledId: String?) = BellSlotRecord(
        name = "x",
        bundledId = bundledId,
        seconds = 1f,
        wave = null,
        sentAt = 0L,
    )

    @Test fun fixedTonesKeepTheirOwnEmoji() {
        val withBell = slot(BundledBell.UFO.name)
        BellTone.entries.filter { it != BellTone.FOGHORN }.forEach { tone ->
            assertEquals(tone.emoji, toneEmoji(tone, null))
            assertEquals(tone.emoji, toneEmoji(tone, withBell))
        }
        assertEquals(BellTone.FOGHORN.emoji, toneEmoji(BellTone.FOGHORN, null))
    }

    @Test fun slotWithABundledBellShowsThatBellsEmoji() {
        assertEquals(BundledBell.TRAM.emoji, toneEmoji(BellTone.FOGHORN, slot(BundledBell.TRAM.name)))
        assertEquals(BundledBell.UFO.emoji, toneEmoji(BellTone.FOGHORN, slot(BundledBell.UFO.name)))
    }

    @Test fun slotWithOwnFileOrUnknownBellKeepsTheFoghornEmoji() {
        assertEquals(BellTone.FOGHORN.emoji, toneEmoji(BellTone.FOGHORN, slot(null)))
        assertEquals(BellTone.FOGHORN.emoji, toneEmoji(BellTone.FOGHORN, slot("GONE_IN_AN_UPDATE")))
    }

    // --- Retired bundled bells ("The Hub Chime" showed a generic icon, UX 1.2 section 6.14) ---------------------

    @Test fun retiredBellsKeepTheirOldEmoji() {
        assertEquals("🔞", toneEmoji(BellTone.FOGHORN, slot("HUB")))
        assertEquals("💥", toneEmoji(BellTone.FOGHORN, slot("ORIGINAL_LOUD")))
        assertEquals("🔞", soundEmoji("HUB", 0x18, ArchiveKind.SENT, null, "The Hub Chime"))
        assertEquals("💥", soundEmoji("ORIGINAL_LOUD", 0x18, ArchiveKind.SENT, null, "Original laut"))
        // an own file of that name, imported without the old id, keeps the emoji too
        assertEquals("🔞", soundEmoji(null, null, ArchiveKind.IMPORTED, null, "The Hub Chime"))
        assertEquals("HUB", retiredBellId(" the hub chime "))
        assertEquals(null, retiredBellId("Glasklang"))
    }

    @Test fun theResolverOrder() {
        // A bundled bell by id first.
        assertEquals(BundledBell.TRAM.emoji, soundEmoji(BundledBell.TRAM.name, 0x18, ArchiveKind.SENT, "S6", "S6 · Lock"))
        // An S6 sound by tag or by its (repaired) name, never the foghorn's ship.
        assertEquals("🔒", soundEmoji(null, 0x18, ArchiveKind.SENT, "S6", "S6 · Lock"))
        assertEquals("🎛️", soundEmoji(null, 0x18, ArchiveKind.SENT, null, "S6 Â· Power2"))
        assertEquals("🚢", soundEmoji(null, 0x18, ArchiveKind.IMPORTED, "S3_ORIG", "S3 Original · Nebelhorn"))
        // Then the bike's own sound by id, then a speaker.
        assertEquals(SOUNDS.first { it.id == 0x0C }.emoji, soundEmoji(null, 0x0C, ArchiveKind.RECORDED, null, "Sperrton"))
        assertEquals("🔊", soundEmoji(null, null, ArchiveKind.IMPORTED, null, "file"))
        assertEquals("🔊", soundEmoji("SOMETHING_NEW", null, null, null, "x"))
    }

    // --- The UI path ------------------------------------------------------------------------------

    private val sourceRoot: File = listOf("src/main/java/dev/steven/s3control", "app/src/main/java/dev/steven/s3control")
        .map(::File).first { it.isDirectory }

    private fun source(path: String) = File(sourceRoot, path).readText()

    /** A function's parameter list and body in [text]: balanced from "fun [name](" to its closing brace. */
    private fun function(text: String, name: String): Pair<String, String> {
        val start = text.indexOf("fun $name(")
        assertTrue("fun $name not found", start >= 0)
        val open = start + "fun $name".length
        val close = matching(text, open, '(', ')')
        val brace = text.indexOf('{', close)
        return text.substring(open, close + 1) to text.substring(brace, matching(text, brace, '{', '}') + 1)
    }

    private fun matching(text: String, from: Int, open: Char, close: Char): Int {
        var depth = 0
        for (i in from until text.length) {
            when (text[i]) {
                open -> depth++
                close -> if (--depth == 0) return i
            }
        }
        error("unbalanced $open$close from $from")
    }

    @Test fun everyControlTakesAndDrawsItsEmoji() {
        listOf(
            "ui/components/SoundBits.kt" to "BellToneTile",
            "ui/components/Controls.kt" to "SoundPad",
        ).forEach { (file, name) ->
            val (params, body) = function(source(file), name)
            assertTrue("$name must take a non-null emoji", Regex("""\bemoji:\s*String\s*,""").containsMatchIn(params))
            assertTrue("$name must draw its emoji with SoundEmoji", Regex("""\bSoundEmoji\(\s*emoji\b""").containsMatchIn(body))
        }
    }

    /** The 1.2 sound rows: each draws the emoji of what it shows with SoundEmoji (never a blank, never an icon pack). */
    @Test fun everySoundRowDrawsItsEmoji() {
        listOf(
            "ui/components/PlaceBits.kt" to "PlaceRow",
            "ui/components/TonwahlBits.kt" to "CandidateRow",
            "ui/components/ArchiveListBits.kt" to "ArchiveRow",
            "ui/components/KlangbildBits.kt" to "KlangbildCell",
            "ui/components/PlanSheetBits.kt" to "PlanRowView",
        ).forEach { (file, name) ->
            val (_, body) = function(source(file), name)
            assertTrue("$name must draw an emoji with SoundEmoji", Regex("""\bSoundEmoji\(""").containsMatchIn(body))
        }
        // A candidate carries a non-null emoji of its own.
        assertTrue(Regex("""class Candidate\([^)]*\bval emoji:\s*String\s*,""").containsMatchIn(source("ui/components/TonwahlBits.kt")))
    }

    @Test fun soundEmojiDrawsTheEmoji() {
        val (_, body) = function(source("ui/components/SoundBits.kt"), "SoundEmoji")
        assertTrue("SoundEmoji must draw its text", Regex("""\bText\(\s*emoji\b""").containsMatchIn(body))
    }

    @Test fun theScreensPassEachSoundsOwnEmoji() {
        val screen = source("ui/screens/SoundScreen.kt")
        assertTrue("bell tiles", Regex("""emoji\s*=\s*toneEmoji\(""").containsMatchIn(screen))
        val pads = source("ui/components/AllSoundsBits.kt")
        // A pad shows what its place holds (a YABA sound's emoji), else the sound's own: never a blank.
        assertTrue("sound pads", Regex("""emoji\s*=\s*held\?\.let\(::placeEmoji\)\s*\?:\s*sound\.emoji\b""").containsMatchIn(pads))
        val chooser = source("ui/components/TonwahlBits.kt")
        assertTrue("bundled bell rows", Regex("""emoji\s*=\s*b\.emoji\b""").containsMatchIn(chooser))
    }

    // --- Pad labels break between words -----------------------------------------------------------------

    @Test fun padLabelMakesTheHyphenABreak() {
        assertEquals("Entsperr-\u200BCountdown", padLabel("Entsperr-Countdown"))
        assertEquals("Klingel", padLabel("Klingel"))
    }

    @Test fun aLineMayEndOnlyBetweenWords() {
        val label = padLabel("Entsperr-Countdown")
        assertTrue(endsCleanly(label, "Entsperr-\u200B".length))
        assertFalse(endsCleanly(label, "Entsperr-\u200BCountdo".length))
        assertTrue(endsCleanly("Dringender Pfiff", "Dringender ".length))
        assertFalse(endsCleanly("Dringender Pfiff", "Dringen".length))
    }
}
