package dev.steven.s3control.audio

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/*
 * File and stream helpers shared by the audio stores. One copy each: these decide whether a half-written slot record
 * survives a crash and how much of a foreign file is read into memory.
 */

/** Writes [bytes] to a temporary file beside [f] and renames it over [f], so a crash never leaves half a file. */
internal fun writeAtomically(f: File, bytes: ByteArray) {
    val tmp = File(f.parentFile, f.name + ".tmp")
    tmp.writeBytes(bytes)
    replaceWith(tmp, f)
}

/** [writeAtomically] for properties (`Properties.store`: escaped ASCII). */
internal fun writeProps(f: File, p: Properties) {
    val tmp = File(f.parentFile, f.name + ".tmp")
    tmp.outputStream().use { p.store(it, null) }
    replaceWith(tmp, f)
}

private fun replaceWith(tmp: File, f: File) {
    if (!tmp.renameTo(f)) {
        f.delete()
        if (!tmp.renameTo(f)) error("cannot write ${f.path}")
    }
}

/** Reads [s] to its end; null when it holds more than [maxBytes]. */
internal fun readBoundedOrNull(s: InputStream, maxBytes: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    while (true) {
        val r = s.read(buf)
        if (r < 0) break
        if (out.size() + r > maxBytes) return null
        out.write(buf, 0, r)
    }
    return out.toByteArray()
}

/** A ZIP entry name that is not UTF-8 (an older Windows ZIP with an umlaut in a file name). */
internal class ZipNameException(cause: Throwable) : IOException("ZIP entry name is not UTF-8", cause)

/**
 * The charset to read ZIP entry names with when they are not UTF-8: code page 437, the ZIP format's own default, or
 * Latin-1 where the runtime lacks it. Both decode every byte, so no name can fail.
 */
internal val ZIP_FALLBACK_NAMES: Charset = runCatching { Charset.forName("IBM437") }.getOrDefault(Charsets.ISO_8859_1)

/** `nextEntry`, with the runtime's IllegalArgumentException for an undecodable name turned into [ZipNameException]. */
internal fun ZipInputStream.nextEntryOrBadName(): ZipEntry? =
    try {
        nextEntry
    } catch (e: IllegalArgumentException) {
        throw ZipNameException(e)
    }

/**
 * Runs [read] with UTF-8 entry names and, when a name is not UTF-8 ([ZipNameException]), once more from the start
 * with [ZIP_FALLBACK_NAMES]. [read] opens the ZIP anew each time and must not keep results of a failed pass.
 */
internal fun <T> readZipWithNameFallback(read: (Charset) -> T): T =
    try {
        read(Charsets.UTF_8)
    } catch (e: ZipNameException) {
        read(ZIP_FALLBACK_NAMES)
    }
