package dev.steven.s3control

import dev.steven.s3control.audio.S6Category
import dev.steven.s3control.audio.cleanSoundName
import dev.steven.s3control.audio.legacySetFamily
import dev.steven.s3control.audio.displaySoundName
import dev.steven.s3control.audio.loadPropertiesLenient
import dev.steven.s3control.audio.repairMojibake
import dev.steven.s3control.audio.s6Category
import dev.steven.s3control.audio.s6NameSlug
import dev.steven.s3control.audio.s6ShortName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Properties

/**
 * The "S6 Â" fix (UX 1.2 section 6.12): the S6 pack's properties are UTF-8, Properties.load(InputStream) reads Latin-1.
 * Names already stored broken are repaired for display and once on disk; display strips the pack and set prefixes.
 */
class SoundNamesTest {

    @Test fun packStyleUtf8PropertiesKeepTheMiddleDot() {
        val bytes = "name=S3 Original · Nebelhorn\nsoundId=24\n".toByteArray(Charsets.UTF_8)
        assertEquals("S3 Original · Nebelhorn", loadPropertiesLenient(bytes).getProperty("name"))
        // What 1.1 did: Latin-1 reading shows the bug the owner saw.
        val broken = Properties().apply { load(bytes.inputStream()) }.getProperty("name")
        assertEquals("S3 Original Â· Nebelhorn", broken)
    }

    @Test fun yabasOwnEscapedAsciiReadsTheSame() {
        val out = ByteArrayOutputStream()
        Properties().apply { setProperty("name", "Kristall · Klingel ü Звонок") }.store(out, null)
        assertEquals("Kristall · Klingel ü Звонок", loadPropertiesLenient(out.toByteArray()).getProperty("name"))
    }

    @Test fun latin1FileFallsBack() {
        val bytes = byteArrayOf(*"name=Caf".toByteArray(Charsets.US_ASCII), 0xE9.toByte(), '\n'.code.toByte())
        assertEquals("Café", loadPropertiesLenient(bytes).getProperty("name"))
    }

    @Test fun byteOrderMarkIsDropped() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "name=Lock\n".toByteArray()
        assertEquals("Lock", loadPropertiesLenient(bytes).getProperty("name"))
    }

    @Test fun repairsBrokenNames() {
        assertEquals("S3 Original · Nebelhorn", repairMojibake("S3 Original Â· Nebelhorn"))
        assertEquals("S6 · Power2", repairMojibake("S6 Â· Power2"))
        // Broken twice.
        assertEquals("S6 · Lock", repairMojibake(repairMojibake("S6 Ã\u0082Â· Lock")))
    }

    @Test fun leavesGoodNamesAlone() {
        listOf("Café", "Ã", "Ã ", "Звонок", "Tram Zagreb", "Nebelhorn", "S6 · Lock", "Grüße").forEach {
            assertEquals(it, repairMojibake(it))
        }
    }

    @Test fun displayStripsPrefixesAndMiddleDots() {
        // A Klangbild clip of 1.1.5 shows as its family: the place part alone ("Sperrton") would read like the factory tone.
        assertEquals("Kristall", cleanSoundName("Kristall · Klingel"))
        assertEquals("Gracht", cleanSoundName("Gracht · Sperrton"))
        assertEquals("Кристалл", cleanSoundName("Кристалл · Звонок"))
        assertEquals("Power2", cleanSoundName("S6 Â· Power2"))
        assertEquals("Nebelhorn", cleanSoundName("S3 Original Â· Nebelhorn"))
        assertEquals("The Hub Chime", cleanSoundName("The Hub Chime"))
        assertFalse(cleanSoundName("A · B").contains("·"))
    }

    @Test fun packNamesGoThroughTheirTranslation() {
        val names = mapOf(R.string.s6name_lock to "Sperren", R.string.s6name_s3_nebelhorn to "Nebelhorn", R.string.s6name_power2 to "Unterstützung 2")
        val lookup: (Int) -> String? = { names[it] }
        assertEquals("Sperren", displaySoundName("S6 · Lock", "S6", lookup))
        assertEquals("Sperren", displaySoundName("S6 Â· Lock", null, lookup))
        assertEquals("Unterstützung 2", displaySoundName("S6 Â· Power2", null, lookup))
        assertEquals("Nebelhorn", displaySoundName("S3 Original Â· Nebelhorn", null, lookup))
        // Unknown pack names fall back to the cleaned short name.
        assertEquals("Bell Gong", displaySoundName("S6 · Bell Gong", "S6", lookup))
        // Everything else is only cleaned.
        assertEquals("Kristall", displaySoundName("Kristall · Klingel", "CC0", lookup))
    }

    @Test fun legacyKlangbildFamilies() {
        assertEquals("crystal", legacySetFamily("Kristall · Sperrton"))
        assertEquals("crystal", legacySetFamily("Cristallo · Campanello"))
        assertEquals("analog", legacySetFamily("Аналог · Звонок"))
        assertEquals("gracht", legacySetFamily("Canal · Bell"))
        assertEquals("gracht", legacySetFamily("Gracht Â· Klingel"))
        assertEquals(null, legacySetFamily("Kristallglas"))
        assertEquals(null, legacySetFamily("S6 · Lock"))
        assertEquals(null, legacySetFamily("The Hub Chime"))
    }

    @Test fun slugsAndCategories() {
        assertEquals("bell_ping", s6NameSlug("S6 · Bell Ping"))
        assertEquals("alarm_warning1", s6NameSlug("S6 · Alarm Warning1"))
        assertEquals("s3_nebelhorn", s6NameSlug("S3 Original · Nebelhorn"))
        assertEquals("Nebelhorn", s6ShortName("S3 Original Â· Nebelhorn"))
        assertEquals(S6Category.BELLS, s6Category("Bell Quack"))
        assertEquals(S6Category.BELLS, s6Category("S3 Original · Ping"))
        assertEquals(S6Category.CONTROLS, s6Category("Unlock Fail"))
        assertEquals(S6Category.CONTROLS, s6Category("S3 Original · Positive"))
        assertEquals(S6Category.ASSIST, s6Category("Power0"))
        assertEquals(S6Category.ASSIST, s6Category("Boost"))
        assertEquals(S6Category.SYSTEM, s6Category("Update Success"))
        assertEquals(S6Category.SYSTEM, s6Category("Welcome"))
        assertEquals(S6Category.FIND_MY, s6Category("Findmy Pair"))
        assertEquals(S6Category.NAVIGATION, s6Category("Indicator"))
        assertEquals(S6Category.ALARM, s6Category("Crash Success"))
    }
}
