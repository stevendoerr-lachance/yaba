package dev.steven.s3control.audio

import android.content.Context
import java.io.File
import java.util.Properties

/**
 * The owner's own files in a private build: every `.wav` or `.vms` under `assets/own_sounds/` (packaged from
 * `dist/s6-pack/assets/own_sounds/`, so only with `-Pyaba.private=true`) is put into the archive once, under its file
 * name. A public build has no such folder and this does nothing. A file is adopted once per name and size: a sound the
 * owner deleted from the archive does not come back at the next start.
 */
object OwnSounds {
    private const val DIR = "own_sounds"

    fun adoptIfNeeded(context: Context, archive: SoundArchive) {
        val assets = context.applicationContext.assets
        val names = runCatching { assets.list(DIR) }.getOrNull().orEmpty()
            .filter { it.endsWith(".wav", ignoreCase = true) || it.endsWith(".vms", ignoreCase = true) }
        if (names.isEmpty()) return
        val marker = File(archive.root, "own.v1")
        val done = Properties().apply { if (marker.isFile) runCatching { marker.inputStream().use { load(it) } } }
        var changed = false
        for (file in names.sorted()) {
            val bytes = runCatching { assets.open("$DIR/$file").use { it.readBytes() } }.getOrNull() ?: continue
            val stamp = bytes.size.toString()
            if (done.getProperty(file) == stamp) continue
            val stem = file.substringBeforeLast('.')
            val sound = (if (VmSound.hasMagic(bytes)) bytes else SoundImport.tryWrapOrResampleWav(bytes)) ?: continue
            val stored = runCatching {
                archive.store(bytes = sound, name = stem, kind = ArchiveKind.IMPORTED, bundledId = retiredBellId(stem))
            }.isSuccess
            if (stored) {
                done.setProperty(file, stamp)
                changed = true
            }
        }
        if (changed) runCatching {
            archive.root.mkdirs()
            marker.outputStream().use { done.store(it, null) }
        }
    }
}
