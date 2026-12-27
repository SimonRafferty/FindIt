package uk.co.findit.satnav.online

import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Polyline

internal val LONDON: ZoneId = ZoneId.of("Europe/London")

/** Which traffic is affected. */
data class Travel(
    /** Both ways. */
    val both: Boolean,
    /** The compass direction the source gives in words ("southbound" is 180). */
    val bearing: Int? = null,
    /** The published line runs the way the traffic does. */
    val alongLine: Boolean = false,
) {
    companion object {
        val BOTH = Travel(true)
        private val WORDS = listOf(
            "north ?-?east" to 45, "south ?-?east" to 135, "south ?-?west" to 225, "north ?-?west" to 315,
            "north" to 0, "east" to 90, "south" to 180, "west" to 270,
        ).map { (word, bearing) -> Regex("\\b$word ?-?bound\\b", RegexOption.IGNORE_CASE) to bearing }

        /** The direction named in a text; null when it names none, or more than one. */
        fun bearingIn(text: String?): Int? {
            var left = text.orEmpty()
            val found = HashSet<Int>()
            for ((word, bearing) in WORDS) if (word.containsMatchIn(left)) {
                found.add(bearing)
                left = word.replace(left, " ")
            }
            return found.singleOrNull()
        }
    }
}

/**
 * One closure or slow stretch, the same for every source. It isn't on a road of our map yet:
 * see [RoadPlacer].
 */
data class LiveItem(
    val source: String,
    val id: String,
    /** True: the road is shut. False: it is only slower. */
    val closed: Boolean,
    /** Names and numbers of the road, as published. Empty: only a slip road can be placed without. */
    val roads: List<String>,
    val lines: List<List<LatLon>>,
    /** Where the source gives just a place. */
    val point: LatLon?,
    val travel: Travel,
    val slip: Boolean = false,
    /** At least half of the lanes are shut. */
    val badlySlow: Boolean = false,
    val start: Instant? = null,
    val end: Instant? = null,
    /** Only between these times of day, in minutes after midnight, UK time. */
    val daily: Pair<Int, Int>? = null,
    /** Only during these, when given. */
    val spells: List<Pair<Instant, Instant>> = emptyList(),
    /** Planned works; otherwise something that just happened. */
    val planned: Boolean,
    /** Plain English, ready to show. */
    val text: String,
) {
    val points: List<LatLon> get() = lines.flatten() + listOfNotNull(point)

    /**
     * When it applies, in the form of the closure files.
     * Empty: it is over, or the news is too old to count. Whatever the source says, nothing holds
     * for longer than [MOST_PLANNED] or [MOST_SUDDEN] after it was fetched.
     */
    fun periods(fetched: Instant, now: Instant): List<JSONObject> {
        if (fetched > now.plus(CLOCK_SLACK)) return emptyList()
        val last = fetched.plus(if (planned) MOST_PLANNED else MOST_SUDDEN)
        val spans = spells.ifEmpty { listOf((start ?: Instant.EPOCH) to (end ?: Instant.MAX)) }
        return spans.mapNotNull { (from, to) ->
            val until = minOf(to, last)
            if (until <= now || until <= from) return@mapNotNull null
            JSONObject().apply {
                if (from > Instant.EPOCH) put("start", from.atZone(LONDON).format(STAMP))
                put("end", until.atZone(LONDON).format(STAMP))
                daily?.let { (a, b) -> put("from", clock(a)).put("to", clock(b)) }
            }
        }
    }

    fun toJson(): JSONObject = JSONObject().put("source", source).put("id", id).put("closed", closed).put("roads", JSONArray(roads))
        .put("lines", JSONArray(lines.map { Polyline.encode(it, 1e6) })).put("both", travel.both).put("along", travel.alongLine)
        .put("slip", slip).put("badly", badlySlow).put("planned", planned).put("text", text)
        .put("spells", JSONArray(spells.map { JSONArray(listOf(it.first.epochSecond, it.second.epochSecond)) })).apply {
            point?.let { put("point", JSONArray(listOf(it.lat, it.lon))) }
            travel.bearing?.let { put("bearing", it) }
            start?.let { put("start", it.epochSecond) }
            end?.let { put("end", it.epochSecond) }
            daily?.let { put("daily", JSONArray(listOf(it.first, it.second))) }
        }

    companion object {
        /** Roadworks from a feed this old no longer count. */
        val MOST_PLANNED: Duration = Duration.ofHours(24)
        /** Accidents and other sudden closures. */
        val MOST_SUDDEN: Duration = Duration.ofHours(2)
        private val CLOCK_SLACK: Duration = Duration.ofMinutes(10)
        private val STAMP = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm")

        private fun clock(minutes: Int) = "%02d:%02d".format(java.util.Locale.ROOT, minutes / 60, minutes % 60)

        /** Our own saved copy; throws [JSONException] if it is damaged. */
        fun fromJson(o: JSONObject): LiveItem {
            fun time(key: String) = if (o.has(key)) Instant.ofEpochSecond(o.getLong(key)) else null
            val spells = o.getJSONArray("spells")
            return LiveItem(
                o.getString("source"), o.getString("id"), o.getBoolean("closed"),
                o.getJSONArray("roads").let { a -> List(a.length()) { a.getString(it) } },
                o.getJSONArray("lines").let { a -> List(a.length()) { Polyline.decode(a.getString(it), 1e6) } },
                o.optJSONArray("point")?.let { LatLon(it.getDouble(0), it.getDouble(1)) },
                Travel(o.getBoolean("both"), if (o.has("bearing")) o.getInt("bearing") else null, o.getBoolean("along")),
                o.getBoolean("slip"), o.getBoolean("badly"), time("start"), time("end"),
                o.optJSONArray("daily")?.let { it.getInt(0) to it.getInt(1) },
                List(spells.length()) { i -> spells.getJSONArray(i).let { Instant.ofEpochSecond(it.getLong(0)) to Instant.ofEpochSecond(it.getLong(1)) } },
                o.getBoolean("planned"), o.getString("text"),
            )
        }
    }
}

/** What a source had to say, and when that was true. */
class FeedNews(
    val items: List<LiveItem>, val asOf: Instant,
    /** False: the source has more than could be fetched, so what isn't here may still be so. */
    val complete: Boolean = true,
) {
    /** With what [old] news still knew and this part of the list leaves out. Its age goes on counting. */
    fun withRestOf(old: FeedNews?): FeedNews {
        if (complete || old == null) return this
        val here = items.mapTo(HashSet()) { it.id }
        val kept = old.items.filter { it.id !in here }.map { i ->
            val last = old.asOf.plus(if (i.planned) LiveItem.MOST_PLANNED else LiveItem.MOST_SUDDEN)
            i.copy(end = minOf(i.end ?: last, last))
        }
        return FeedNews(items + kept, asOf, false)
    }
}

/** One public source of closures. It always asks for the whole region it covers. */
interface Feed {
    val id: String
    val title: String
    /** Must be shown in About wherever the data is used. */
    val credit: String
    /** Null: no key needed. */
    val key: KeyName?
    fun fetch(http: Http, key: Secret?, now: Instant): FeedNews
}

/** In or near Great Britain; anything else is a mistake in the feed. */
internal fun place(lat: Double, lon: Double): LatLon? = if (lat in 49.0..61.5 && lon in -9.0..2.5) LatLon(lat, lon) else null

internal fun instant(text: String?): Instant? = try {
    text?.let { java.time.OffsetDateTime.parse(it).toInstant() }
} catch (e: java.time.DateTimeException) {
    // Some have no zone; both services say they use UTC.
    try {
        LocalDateTime.parse(text).toInstant(java.time.ZoneOffset.UTC)
    } catch (e: java.time.DateTimeException) {
        null
    }
}
