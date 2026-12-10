package dev.steven.s3control

import dev.steven.s3control.audio.BundledS6
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The pack catalog read as UTF-8 (the "S6 Â" fix). The ZIP is built here and holds no audio at all. */
class BundledS6CatalogTest {

    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            entries.forEach { (name, text) ->
                z.putNextEntry(ZipEntry(name))
                z.write(text.toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun namesStayUtf8() {
        val bytes = zip(
            "entries/4d9895a1.properties" to "name=S6 · Lock\nsoundId=12\nsourceTag=S6\nseconds=0.6741\nbytes=60000\n",
            "entries/b97aa41f.properties" to "name=S3 Original · Nebelhorn\nsoundId=24\nsourceTag=S3_ORIG\nseconds=3.0\n",
            "entries/d5147029.properties" to "name=S3 Original · Ping\nsoundId=24\nsourceTag=S3_ORIG\nseconds=2.1\n",
        )
        val catalog = BundledS6.parseCatalog(bytes.inputStream())
        assertEquals(3, catalog.size)
        val lock = catalog.first { it.id == "4d9895a1" }
        assertEquals("S6 · Lock", lock.name)
        assertEquals("Lock", lock.shortName)
        assertEquals(0x0C, lock.soundId)
        assertEquals("S6", lock.sourceTag)
        assertEquals(0x4d9895a1L, lock.crc)
        val foghorn = catalog.first { it.id == "b97aa41f" }
        assertEquals("S3 Original · Nebelhorn", foghorn.name)
        assertTrue(foghorn.s3Original)
        assertTrue(foghorn.isBell)
        assertEquals("🚢", foghorn.emoji)
        // The bells come first, Nebelhorn before Ping.
        assertEquals(listOf("b97aa41f", "d5147029", "4d9895a1"), catalog.map { it.id })
        catalog.forEach { assertTrue(it.name, !it.name.contains("Â")) }
    }

    @Test fun anOldLatin1PackIsRepaired() {
        // A pack written by a tool that stored the broken name: repaired while reading.
        val bytes = zip("entries/8cd8f13e.properties" to "name=S6 Â· Power2\n")
        val s = BundledS6.parseCatalog(bytes.inputStream()).single()
        assertEquals("S6 · Power2", s.name)
        assertEquals("Power2", s.shortName)
    }
}
