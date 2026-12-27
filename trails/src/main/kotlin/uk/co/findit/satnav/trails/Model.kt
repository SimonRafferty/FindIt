package uk.co.findit.satnav.trails

import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon

/** One recorded or drawn point. Time, height and accuracy are null when the file doesn't have them. */
data class TrailPoint(
    val at: LatLon, val utcMillis: Long? = null, val elevationM: Double? = null, val accuracyM: Double? = null,
)

enum class TrailOrigin { RECORDED, IMPORTED, DRAWN }

/** Part of a line to follow. [approximate]: only the general direction is known, so no exact arrow. */
class LinePart(val points: List<LatLon>, val approximate: Boolean)

/**
 * One of the user's own trails. [segments] are as recorded: never join across them.
 * [matched] is the same trail along the map's own roads and tracks, when that was worked out.
 */
data class MyTrail(
    val id: String,
    val name: String,
    val segments: List<List<TrailPoint>>,
    val origin: TrailOrigin,
    val createdMillis: Long,
    val notes: String = "",
    val tags: List<String> = emptyList(),
    /** Drive it from the last point to the first. */
    val reversed: Boolean = false,
    val color: String = "#007A42",
    /** When it was brought in or recorded on this device. */
    val addedMillis: Long = createdMillis,
    val hidden: Boolean = false,
    val matched: List<LinePart>? = null,
    val useMatched: Boolean = true,
    /** Everything else the file said, for the info screen: "type", "link", "comment", ... */
    val extra: Map<String, String> = emptyMap(),
    /** When it was last exported, for "Only new since last export". */
    val exportedMillis: Long? = null,
) {
    val lengthM: Double get() = parts().sumOf { Flat.length(it.points) }

    /** The line to drive, in the direction of travel. */
    fun parts(): List<LinePart> {
        val forward = matched?.takeIf { useMatched && it.isNotEmpty() } ?: segments.filter { it.size > 1 }.flatMap { RoadMatch.unmatched(it.map { p -> p.at }) }
        return if (reversed) forward.asReversed().map { LinePart(it.points.asReversed(), it.approximate) } else forward
    }

    /** All lines, in the direction of travel. */
    fun lines(): List<List<LatLon>> = parts().map { it.points }
}

/** A marked place that came with a set of trails. */
data class Marker(
    val id: String, val name: String, val at: LatLon, val notes: String = "", val createdMillis: Long = 0,
    val color: String = "#007A42", val size: Int = 24, val tags: List<String> = emptyList(),
)

/** What an imported file held. Tour lanes point at [trails] by their ids. */
class FileContents(
    val trails: List<MyTrail>, val markers: List<Marker> = emptyList(), val tours: List<Tour> = emptyList(),
    /** Anything that had to be left out, in words for the user. */
    val problems: List<String> = emptyList(),
)

/** The file isn't one FindIt can use. The message is fit to show. */
/** For anything that isn't a file of FindIt's at all: a photo, an app. */
const val NOT_OURS = "This isn't a file FindIt can open."

class NotALaneFile(message: String) : Exception(message)

/** Limits on files from other people: far above any real lane file, far below what would fill the memory. */
object Limits {
    const val FILE_BYTES = 25L shl 20
    const val UNPACKED_BYTES = 60L shl 20
    const val ZIP_ENTRIES = 5_000
    const val POINTS = 300_000
    const val TRAILS = 2_000
    const val MARKERS = 5_000
    const val TOURS = 500
    const val NAME = 200
    const val NOTES = 20_000
    const val TAGS = 6_000
}

/** Names and notes from files: shown on screen and used in file names, so nothing in them may do harm. */
object SafeText {
    // Control characters, and the invisible ones that turn text round or hide it.
    private fun unwanted(c: Char) = c.isISOControl() || c in '\u200B'..'\u200F' || c in '\u202A'..'\u202E' || c in '\u2060'..'\u206F' || c == '\uFEFF'

    fun name(raw: String?, otherwise: String = "Unnamed", most: Int = Limits.NAME): String =
        cut(raw.orEmpty().map { if (unwanted(it)) ' ' else it }.joinToString("").replace(Regex("\\s+"), " ").trim(), most).trim().ifEmpty { otherwise }

    fun notes(raw: String?, most: Int = Limits.NOTES): String =
        cut(raw.orEmpty().replace("\r\n", "\n").replace('\r', '\n').filter { it == '\n' || it == '\t' || !unwanted(it) }.trim(), most)

    fun tags(raw: Iterable<String>): List<String> {
        var left = Limits.TAGS
        return raw.map { name(it, "", 100) }.filter { it.isNotEmpty() }.distinct().takeWhile { left -= it.length + 1; left >= 0 }
    }

    fun color(raw: String?): String = raw?.trim()?.takeIf { Regex("#[0-9A-Fa-f]{6}").matches(it) }?.uppercase() ?: "#007A42"

    /** Safe on Android, Windows and USB sticks: no folders, no reserved names. Without the ending. */
    fun fileName(name: String): String {
        val plain = cut(name(name).map { if (it in "\\/:*?\"<>|") '-' else it }.joinToString(""), 80).trim(' ', '.').ifEmpty { "Trail" }
        return if (Regex("(?i)(con|prn|aux|nul|com\\d|lpt\\d)(\\..*)?").matches(plain)) "_$plain" else plain
    }

    /** Never cuts a character made of two halves. */
    private fun cut(s: String, most: Int): String =
        if (s.length <= most) s else s.substring(0, if (s[most - 1].isHighSurrogate()) most - 1 else most)
}

internal fun validPosition(lat: Double, lon: Double): Boolean =
    lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)

internal fun newId(): String = java.util.UUID.randomUUID().toString()
