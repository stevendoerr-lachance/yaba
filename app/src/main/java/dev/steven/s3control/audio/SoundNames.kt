package dev.steven.s3control.audio

import android.content.res.Resources
import dev.steven.s3control.R
import java.io.File
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.Properties

/*
 * Sound names as the owner reads them (the "S6 Â" fix, UX 1.2 section 6.12).
 *
 * The S6 pack writes its `.properties` in UTF-8; `Properties.load(InputStream)` reads ISO-8859-1, so the middle dot
 * of "S3 Original · Nebelhorn" (C2 B7) arrived as "Â·". Every properties file YABA did not write itself goes through
 * [loadPropertiesLenient]; names already stored broken are repaired by [repairMojibake] wherever they are shown, and
 * once on disk (`SoundArchive.migrateNamesIfNeeded`).
 */

/**
 * Reads a properties file whatever wrote it: strict UTF-8 first (the S6 pack, ZIP exports from other tools), then
 * ISO-8859-1 when the bytes are not valid UTF-8 (an old Java-written file with raw Latin-1). `\uXXXX` escapes (what
 * `Properties.store` writes) work either way. A leading byte order mark is dropped. Never throws.
 */
fun loadPropertiesLenient(bytes: ByteArray): Properties {
    val text = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        String(bytes, Charsets.ISO_8859_1)
    }
    return Properties().apply { runCatching { load(StringReader(text.removePrefix("﻿"))) } }
}

/** [loadPropertiesLenient] for a file; empty properties when it is missing or unreadable. */
fun loadPropertiesLenient(file: File): Properties =
    if (file.isFile) runCatching { loadPropertiesLenient(file.readBytes()) }.getOrElse { Properties() } else Properties()

/**
 * Undoes UTF-8 text that was decoded as ISO-8859-1 ("S3 Original Â· Nebelhorn" back to "S3 Original · Nebelhorn").
 * Only touches a string where "Â" or "Ã" stands before a character in U+0080..U+00BF (the fingerprint of a two-byte
 * UTF-8 sequence read as Latin-1); re-encodes it as ISO-8859-1 and decodes strict UTF-8. Keeps [s] as it is when that
 * fails, when the string holds anything beyond U+00FF, or when the result would contain U+FFFD. "Café" and a lone "Ã"
 * stay as they are.
 */
fun repairMojibake(s: String): String {
    var current = s
    // A name broken twice ("Ã‚Â·") needs two rounds; never more.
    repeat(2) {
        if (!looksBroken(current)) return current
        val bytes = ByteArray(current.length)
        for (i in current.indices) {
            val c = current[i].code
            if (c > 0xFF) return current
            bytes[i] = c.toByte()
        }
        val fixed = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            return current
        }
        if ('�' in fixed) return current
        current = fixed
    }
    return current
}

private fun looksBroken(s: String): Boolean {
    for (i in 0 until s.length - 1) {
        val c = s[i]
        if ((c == 'Â' || c == 'Ã') && s[i + 1] in '\u0080'..'¿') return true
    }
    return false
}

/** Where a sound comes from, as far as its stored name and tag tell. */
internal enum class NameOrigin { S6, S3_ORIGINAL, OTHER }

private val S6_PREFIXES = listOf("S6 · ", "S6 - ", "S6 Â· ")
private const val S3_PREFIX = "S3 Original · "

/**
 * The titles under which YABA up to 1.1.5 named the clips of a Klangbild ("Kristall · Sperrton"), in every UI language it
 * shipped in, per family id. Display strips the place part (no middle-dot strings, UX 1.2 section 0.2) and keeps the
 * family; the one-time migration `sets.v1` gives such slots their set id. Stored names stay as they are.
 */
private val SET_FAMILY_TITLES: Map<String, List<String>> = mapOf(
    "crystal" to listOf("Kristall", "Kristal", "Crystal", "Cristal", "Cristallo", "Кристалл"),
    "analog" to listOf("Analog", "Analoog", "Analogique", "Analogico", "Analogno", "Аналог"),
    "gracht" to listOf("Gracht", "Canal", "Canale", "Kanal", "Канал", "Messing", "Brass", "Laiton", "Ottone", "Mjed", "Латунь"),
)

private val SET_PREFIXES = SET_FAMILY_TITLES.values.flatten().distinct().map { "$it · " }

/** Middle dots with their spaces, and runs of white space (compiled once: display names are built per row). */
private val MIDDLE_DOT = Regex("""\s*·\s*""")
private val SPACES = Regex("""\s+""")

/**
 * The family id ("crystal", "analog", "gracht") of a clip YABA named "Kristall · Sperrton" up to 1.1.5, else null.
 * Repaired first, so "Kristall Â· Sperrton" counts too.
 */
fun legacySetFamily(name: String): String? {
    val n = repairMojibake(name).trim()
    return SET_FAMILY_TITLES.entries.firstOrNull { (_, titles) -> titles.any { n.startsWith("$it · ") } }?.key
}

internal fun nameOrigin(name: String, sourceTag: String?): NameOrigin {
    val n = repairMojibake(name)
    return when {
        sourceTag == "S3_ORIG" || n.startsWith("S3 Original") -> NameOrigin.S3_ORIGINAL
        sourceTag == "S6" || S6_PREFIXES.any { n.startsWith(it) } -> NameOrigin.S6
        else -> NameOrigin.OTHER
    }
}

/**
 * The short pack name of an S6 or S3-original sound ("S6 · Bell Ping" is "Bell Ping", "S3 Original · Nebelhorn" is
 * "Nebelhorn"), repaired first.
 */
fun s6ShortName(name: String): String {
    var n = repairMojibake(name).trim()
    S6_PREFIXES.firstOrNull { n.startsWith(it) }?.let { n = n.removePrefix(it) }
    if (n.startsWith(S3_PREFIX)) n = n.removePrefix(S3_PREFIX)
    else if (n.startsWith("S3 Original")) n = n.removePrefix("S3 Original").trimStart(' ', '·', '-')
    return n.trim()
}

/**
 * A stored name cleaned for display without resources: repaired, the S6 and S3-original prefixes gone, a Klangbild
 * clip of 1.1.5 as its family name, any middle dot left over turned into a space.
 */
fun cleanSoundName(name: String): String {
    var n = repairMojibake(name).trim()
    S6_PREFIXES.firstOrNull { n.startsWith(it) }?.let { n = n.removePrefix(it) }
    if (n.startsWith(S3_PREFIX)) n = n.removePrefix(S3_PREFIX)
    // A Klangbild clip of 1.1.5 ("Kristall · Sperrton") shows as its family, as 1.2 names them: the place part alone
    // ("Sperrton") would read like the factory tone that is gone.
    SET_PREFIXES.firstOrNull { n.startsWith(it) }?.let { return it.removeSuffix(" · ") }
    n = n.replace(MIDDLE_DOT, " ").trim()
    return n.ifEmpty { repairMojibake(name).trim() }
}

/** Resource slug of a pack sound: "Bell Ping" is "bell_ping", the S3 originals get "s3_" ("s3_nebelhorn"). */
internal fun s6NameSlug(name: String, s3Original: Boolean = nameOrigin(name, null) == NameOrigin.S3_ORIGINAL): String {
    val short = s6ShortName(name).lowercase(Locale.ROOT).replace(SPACES, "_")
    return if (s3Original) "s3_$short" else short
}

/**
 * The display name of a stored sound, with [lookup] resolving a string resource (null when it has none). S6 and
 * S3-original sounds take their `s6name_*` translation ("Bell Ping" is „Ping“, "Lock" is „Sperren“); the origin tag
 * beside the name says "S6" or "S3-Original". Everything else is [cleanSoundName].
 */
internal fun displaySoundName(name: String, sourceTag: String?, lookup: (Int) -> String?): String =
    when (nameOrigin(name, sourceTag)) {
        NameOrigin.S6 -> S6_NAMES[s6NameSlug(name, s3Original = false)]?.let(lookup) ?: s6ShortName(name)
        NameOrigin.S3_ORIGINAL -> S6_NAMES[s6NameSlug(name, s3Original = true)]?.let(lookup) ?: s6ShortName(name)
        NameOrigin.OTHER -> cleanSoundName(name)
    }

/** The name of an archived sound as the owner reads it (never "S6 Â · Power2", never a middle dot). */
fun soundDisplayName(item: ArchiveItem, res: Resources): String =
    displaySoundName(item.name, item.sourceTag) { id -> runCatching { res.getString(id) }.getOrNull() }

/** The name of any stored sound (a slot record, a plan row) as the owner reads it. */
fun soundDisplayName(name: String, sourceTag: String?, res: Resources): String =
    displaySoundName(name, sourceTag) { id -> runCatching { res.getString(id) }.getOrNull() }

/** Groups of the S6 catalog, in the order the S6-Töne page shows them. */
enum class S6Category(val labelRes: Int) {
    BELLS(R.string.s6cat_bells),
    CONTROLS(R.string.s6cat_controls),
    ASSIST(R.string.s6cat_assist),
    SYSTEM(R.string.s6cat_system),
    FIND_MY(R.string.s6cat_find_my),
    NAVIGATION(R.string.s6cat_navigation),
    ALARM(R.string.s6cat_alarm),
}

/** The category of a pack sound by its (short or full) name. */
fun s6Category(shortName: String): S6Category {
    val n = s6ShortName(shortName).lowercase(Locale.ROOT)
    return when {
        n.startsWith("bell ") || n == "nebelhorn" || n == "ping" -> S6Category.BELLS
        n.startsWith("power") || n == "boost" -> S6Category.ASSIST
        n.startsWith("findmy") -> S6Category.FIND_MY
        n.startsWith("nav ") || n == "indicator" -> S6Category.NAVIGATION
        n.startsWith("alarm") || n.startsWith("crash") -> S6Category.ALARM
        n in setOf("boot", "startup", "welcome", "shutdown", "sleep", "charging", "reset") || n.startsWith("update") ->
            S6Category.SYSTEM
        else -> S6Category.CONTROLS
    }
}

/** `s6name_<slug>` per pack sound. A static table, so resource shrinking keeps every name. */
internal val S6_NAMES: Map<String, Int> = mapOf(
    "bell_ping" to R.string.s6name_bell_ping,
    "bell_classic" to R.string.s6name_bell_classic,
    "bell_dingdong" to R.string.s6name_bell_dingdong,
    "bell_bramm" to R.string.s6name_bell_bramm,
    "bell_laser" to R.string.s6name_bell_laser,
    "bell_flash" to R.string.s6name_bell_flash,
    "bell_cat" to R.string.s6name_bell_cat,
    "bell_quack" to R.string.s6name_bell_quack,
    "positive" to R.string.s6name_positive,
    "negative" to R.string.s6name_negative,
    "setting" to R.string.s6name_setting,
    "error" to R.string.s6name_error,
    "code" to R.string.s6name_code,
    "lock" to R.string.s6name_lock,
    "unlock_fail" to R.string.s6name_unlock_fail,
    "locate" to R.string.s6name_locate,
    "power0" to R.string.s6name_power0,
    "power1" to R.string.s6name_power1,
    "power2" to R.string.s6name_power2,
    "power3" to R.string.s6name_power3,
    "power4" to R.string.s6name_power4,
    "boost" to R.string.s6name_boost,
    "boot" to R.string.s6name_boot,
    "startup" to R.string.s6name_startup,
    "welcome" to R.string.s6name_welcome,
    "shutdown" to R.string.s6name_shutdown,
    "sleep" to R.string.s6name_sleep,
    "charging" to R.string.s6name_charging,
    "reset" to R.string.s6name_reset,
    "update" to R.string.s6name_update,
    "update_success" to R.string.s6name_update_success,
    "update_fail" to R.string.s6name_update_fail,
    "findmy_pair" to R.string.s6name_findmy_pair,
    "findmy_success" to R.string.s6name_findmy_success,
    "findmy_fail" to R.string.s6name_findmy_fail,
    "findmy_enabled" to R.string.s6name_findmy_enabled,
    "findmy_disabled" to R.string.s6name_findmy_disabled,
    "alarm" to R.string.s6name_alarm,
    "alarm_warning1" to R.string.s6name_alarm_warning1,
    "alarm_warning2" to R.string.s6name_alarm_warning2,
    "nav_start" to R.string.s6name_nav_start,
    "nav_straight" to R.string.s6name_nav_straight,
    "nav_left" to R.string.s6name_nav_left,
    "nav_right" to R.string.s6name_nav_right,
    "nav_wrong" to R.string.s6name_nav_wrong,
    "nav_finish" to R.string.s6name_nav_finish,
    "indicator" to R.string.s6name_indicator,
    "crash" to R.string.s6name_crash,
    "crash_success" to R.string.s6name_crash_success,
    "s3_nebelhorn" to R.string.s6name_s3_nebelhorn,
    "s3_ping" to R.string.s6name_s3_ping,
    "s3_positive" to R.string.s6name_s3_positive,
    "s3_code" to R.string.s6name_s3_code,
)
