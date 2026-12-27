package uk.co.findit.satnav.zones

import java.io.File
import java.io.IOException
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.BaseType
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Polyline

// A port of pipeline/zones/evaluate.py. The two must give the same answers (test_evaluate.py).
// Only the result NONE means "no charge": anything missing, damaged or not understood is UNKNOWN.

const val ZONES_UNKNOWN = "Zone rules unknown. Check before you go."

internal const val PARKED = " (may apply while parked)"

internal val LONDON: ZoneId = ZoneId.of("Europe/London")

/** The margin around a stay, the same as for timed closures. */
private const val SLACK_SECONDS = 600L

enum class ZoneResult(val key: String, internal val severity: Int) {
    NONE("none", 0), CHARGE("charge", 1), CHECK("check", 1), BAN("ban", 2), UNKNOWN("unknown", 3)
}

data class ZoneAnswer(
    val result: ZoneResult,
    /** Always what is shown. */
    val text: String,
    /** The most it can cost; null = no charge, or the amount isn't confirmed (never zero). */
    val pence: Int? = null,
    val name: String = "",
    val pay: String = "",
    /** For the log, never shown: why the result is unknown. */
    val why: String = "",
)

/** One piece of road that leads into a zone, or a tolled or filtered road. [dirs]: 1 along [headingDeg], 2 against it, 3 both. */
class GateStretch(val way: Long, val at: LatLon, val headingDeg: Int, val dirs: Int, val lengthM: Double, private val shape: String) {
    fun line(): List<LatLon> = Polyline.decode(shape, 1e5)
}

/** A place: its outline (empty for tolls and filters) and the roads that lead in. */
class ZoneArea(
    val id: String,
    /** Inside = inside an odd number of these. */
    val rings: List<List<LatLon>>,
    val gate: List<GateStretch>,
) {
    fun contains(p: LatLon): Boolean {
        var inside = false
        for (ring in rings) for (i in ring.indices) {
            val a = ring[i]
            val b = ring[(i + 1) % ring.size]
            if ((a.lat > p.lat) != (b.lat > p.lat) && p.lon < a.lon + (p.lat - a.lat) / (b.lat - a.lat) * (b.lon - a.lon)) inside = !inside
        }
        return inside
    }
}

/** For a scheme with no open boundary (Portsmouth): a stop within [metres] of [at] is all that can be told. */
data class Near(val at: LatLon, val metres: Double)

/** One set of rules. [rules] and the other JSON are read when evaluated, as the Python does. */
class ZoneScheme internal constructor(
    val id: String,
    val name: String,
    val spoken: String,
    /** For colours only, never for logic. */
    val kind: String,
    val areaId: String?,
    /** "zone", "always" or "tolls". */
    val avoid: String,
    val near: Near?,
    internal val json: JSONObject,
) {
    /** A toll is paid for each crossing; everything else once for each charging day. */
    val isToll: Boolean get() = avoid == "tolls"

    /** A vehicle left there and not driven owes nothing. False = its page doesn't say. */
    val parkedFree: Boolean get() = json.optString("parked") == "free"

    /** When these rules were read from the scheme's own pages. */
    val read: LocalDate? get() = json.optString("read").takeIf { it.isNotEmpty() }?.let { LocalDate.parse(it) }

    /** "Mon-Fri 07:00-18:00; Sat, Sun and bank holidays 12:00-18:00" */
    val hours: String get() {
        val periods = json.optionalArray("periods")?.objects()?.takeIf { it.isNotEmpty() } ?: return "All day, every day"
        return periods.joinToString("; ") { p ->
            days(if (p.has("days")) p.string("days") else "12345678") + " " + (if (p.has("from")) p.string("from") else "00:00") + "-" + if (p.has("to")) p.string("to") else "24:00"
        }
    }

    private fun days(d: String): String {
        if ("1234567".all { it in d }) return "Every day"
        val names = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        val out = ArrayList<String>()
        var i = 1
        while (i <= 7) {
            var last = i
            if ('0' + i in d) {
                while (last < 7 && '0' + (last + 1) in d) last++
                if (last - i >= 2) out.add("${names[i - 1]}-${names[last - 1]}") else (i..last).forEach { out.add(names[it - 1]) }
            }
            i = last + 1
        }
        if ('8' in d) out.add("bank holidays")
        return if (out.size > 1) out.dropLast(1).joinToString(", ") + " and " + out.last() else out.joinToString()
    }

    /**
     * Should the planner shut this scheme's gate? Anything but "no charge" counts, including "unknown".
     * Tolls only when the driver chose "Avoid tolls". An `avoid` this app doesn't know counts as "zone".
     */
    fun shouldAvoid(answer: ZoneAnswer, avoidTolls: Boolean): Boolean = answer.result != ZoneResult.NONE && (!isToll || avoidTolls)
}

/** zones.json. When it can't be trusted [fault] says why, there are no schemes and every answer is "unknown". */
class ZoneBook private constructor(
    val schemes: Map<String, ZoneScheme>,
    val areas: Map<String, ZoneArea>,
    /** The map build the gates were made for. */
    val osmBuild: String,
    /** For the app's credits page. */
    val attribution: List<String>,
    private val rulesRead: String,
    private val validUntil: String,
    private val bankHolidays: Set<String>,
    val fault: String,
) {
    /**
     * [arrive], [leave]: British wall-clock time at the edge of the zone ([leave]: when the route is out
     * of it, or the end of the day for a stop inside). When the clocks go back, the hour that happens
     * twice is read so that the stay is as long as it can be. [parkedUntil]: the vehicle is driven from
     * [arrive] to [leave], then stands there until this time.
     */
    fun evaluate(schemeId: String, v: ZoneVehicle, arrive: LocalDateTime, leave: LocalDateTime = arrive, today: LocalDate = LocalDate.now(LONDON),
        parkedUntil: LocalDateTime? = null): ZoneAnswer =
        evaluate(schemeId, v, arrive.atZone(LONDON).withEarlierOffsetAtOverlap(), leave.atZone(LONDON).withLaterOffsetAtOverlap(), today,
            parkedUntil?.atZone(LONDON)?.withLaterOffsetAtOverlap())

    fun evaluate(schemeId: String, v: ZoneVehicle, arrive: ZonedDateTime, leave: ZonedDateTime, today: LocalDate, parkedUntil: ZonedDateTime? = null): ZoneAnswer {
        if (fault.isNotEmpty()) return unknown(fault)
        val s = schemes[schemeId] ?: return unknown("no such zone: $schemeId")
        val from = arrive.withZoneSameInstant(LONDON)
        val to = leave.withZoneSameInstant(LONDON)
        val stands = parkedUntil?.withZoneSameInstant(LONDON)
        return understood(s) {
            for (day in listOf(today, from.toLocalDate(), to.toLocalDate(), (stands ?: to).toLocalDate())) {
                if (day.toString() !in rulesRead..validUntil) return@understood unknown("out of date", s)
            }
            require(!to.plusSeconds(SLACK_SECONDS).isBefore(from.minusSeconds(SLACK_SECONDS))) { "leaves before it arrives" }
            fun inForce(a: ZonedDateTime, b: ZonedDateTime) =
                periodDays(s, a.minusSeconds(SLACK_SECONDS), b.plusSeconds(SLACK_SECONDS), countEdge = true).isNotEmpty()
            val free = ZoneAnswer(ZoneResult.NONE, "No charge at this time")
            val answer = when {
                inForce(from, to) -> worst(s, v, from.toLocalDate())
                // Only standing there while it runs: nothing to pay where the scheme's own page says so, else it may apply.
                stands == null || s.parkedFree || !inForce(to, stands) -> free
                else -> worst(s, v, from.toLocalDate()).let {
                    if (it.result == ZoneResult.NONE) it else it.copy(result = ZoneResult.CHECK, text = it.text + PARKED)
                }
            }
            answer.copy(name = s.name, pay = s.json.optString("pay"))
        }
    }

    /**
     * The charging days a stay touches: the date each period begins, so that a period past midnight is one
     * day. For counting daily charges, the stay is not widened unless only the margin brings it in.
     */
    internal fun chargingDays(s: ZoneScheme, from: ZonedDateTime, to: ZonedDateTime): List<LocalDate> =
        periodDays(s, from, to, countEdge = false).ifEmpty {
            periodDays(s, from.minusSeconds(SLACK_SECONDS), to.plusSeconds(SLACK_SECONDS), countEdge = true)
        }

    /** What the rules say on [day], whatever the hour. For the charge of each day of a longer stay. */
    internal fun onDay(s: ZoneScheme, v: ZoneVehicle, day: LocalDate): ZoneAnswer = understood(s) { worst(s, v, day) }

    private inline fun understood(s: ZoneScheme, work: () -> ZoneAnswer): ZoneAnswer = try {
        work()
    } catch (e: JSONException) {
        unknown("not understood: $e", s)
    } catch (e: IllegalArgumentException) {
        unknown("not understood: $e", s)
    } catch (e: DateTimeException) {
        unknown("not understood: $e", s)
    }

    private fun unknown(why: String, s: ZoneScheme? = null) =
        ZoneAnswer(ZoneResult.UNKNOWN, ZONES_UNKNOWN, name = s?.name.orEmpty(), why = why)

    // ---- when ----

    /** Days (left out when "off") whose period touches from..to. [countEdge]: ending exactly at [from] counts. */
    private fun periodDays(s: ZoneScheme, from: ZonedDateTime, to: ZonedDateTime, countEdge: Boolean): List<LocalDate> {
        val off = s.json.optionalArray("off")?.strings().orEmpty().toSet()
        val holidays = s.json.has("holidays") && s.json.boolean("holidays")
        val periods = s.json.optionalArray("periods")?.objects()?.takeIf { it.isNotEmpty() } ?: listOf(JSONObject())
        val found = ArrayList<LocalDate>()
        var day = from.toLocalDate().minusDays(1)
        while (!day.isAfter(to.toLocalDate())) {
            val iso = day.toString()
            val weekday = if (holidays && iso in bankHolidays) "8" else day.dayOfWeek.value.toString()
            val runs = iso !in off && periods.any { p ->
                val first = minutes(p, "from", "00:00")
                var last = minutes(p, "to", "24:00")
                if (last <= first) last += 24 * 60
                // Wall-clock times turned into moments, so that the nights the clocks change come out right.
                val begin = day.atStartOfDay().plusMinutes(first).atZone(LONDON).withEarlierOffsetAtOverlap()
                val end = day.atStartOfDay().plusMinutes(last).atZone(LONDON).withLaterOffsetAtOverlap()
                val days = if (p.has("days")) p.string("days") else "12345678"
                weekday in days && !begin.isAfter(to) && (end.isAfter(from) || countEdge && end.isEqual(from))
            }
            if (runs) found.add(day)
            day = day.plusDays(1)
        }
        return found
    }

    private fun minutes(p: JSONObject, key: String, otherwise: String): Long {
        val text = if (p.has(key)) p.string(key) else otherwise
        require(text.length == 5 && text[2] == ':') { "time $text" }
        return text.substring(0, 2).toLong() * 60 + text.substring(3).toLong()
    }

    // ---- who ----

    private fun worst(s: ZoneScheme, v: ZoneVehicle, day: LocalDate): ZoneAnswer {
        val got = classesOf(v).map { decide(s, v, it, day) }
        var worst = got.maxWith(compareBy<ZoneAnswer>({ it.result.severity }, { it.pence ?: 0 }))
        if (got.map { it.result to it.pence }.toSet().size > 1) {
            worst = worst.copy(result = ZoneResult.CHECK, text = worst.text + " (depends on the body type)")
        }
        return worst.copy(name = s.name, pay = s.json.optString("pay"))
    }

    private fun decide(s: ZoneScheme, v: ZoneVehicle, cls: String, day: LocalDate): ZoneAnswer {
        for (e in s.json.optionalArray("exempt")?.objects().orEmpty()) {
            if (exempt(e, v, day)) return ZoneAnswer(ZoneResult.NONE, e.string("text"))
        }
        val fuel = v.fuel!!.name.lowercase() // classesOf has checked it
        for (r in s.json.getJSONArray("rules").objects()) {
            require(r.keyList().all { it in RULE_KEYS }) { "rule ${r.keyList()}" }
            val result = ZoneResult.entries.firstOrNull { it != ZoneResult.UNKNOWN && it.key == r.string("result") }
            requireNotNull(result) { "result ${r.get("result")}" }
            val under = if (r.has("under")) r.getJSONObject("under") else null
            val fits = r.getJSONArray("classes").strings().contains(cls) &&
                (under == null || under.has(fuel) && (v.euro ?: 0) < under.whole(fuel)) &&
                (!r.has("towing") || v.towing == r.boolean("towing")) &&
                day.toString() >= (if (r.has("from")) r.string("from") else "") &&
                day.toString() <= (if (r.has("until")) r.string("until") else "9999")
            if (fits) return ZoneAnswer(result, r.string("text"), if (r.has("pence")) r.whole("pence") else null)
        }
        throw IllegalArgumentException("no rule for $cls")
    }

    /** The class, or both possible ones when the body type of a "car" was never asked. */
    private fun classesOf(v: ZoneVehicle): List<String> {
        requireNotNull(v.fuel) { "fuel not known" }
        val heavy = v.type == BaseType.HGV || v.weightKg > 3500 && (v.type == BaseType.COMMERCIAL || v.motorhome)
        return when {
            v.motorhome -> listOf(if (heavy) "motorhome_heavy" else "motorhome")
            v.type != BaseType.CAR -> listOf(if (heavy) "hgv" else "van")
            v.utility == true -> listOf("utility")
            v.utility == false -> listOf("car")
            else -> listOf("car", "utility")
        }
    }

    private fun exempt(e: JSONObject, v: ZoneVehicle, day: LocalDate): Boolean {
        require(e.keyList().all { it in EXEMPT_KEYS } && e.length() >= 2) { "exemption ${e.keyList()}" }
        val reg = v.firstRegistered
        if (e.has("historic_tax") && e.boolean("historic_tax") && !v.historicTax) return false
        if (e.has("original") && e.boolean("original") && !v.original) return false
        if (e.has("first_reg_before") && (reg == null || reg.toString() >= e.string("first_reg_before"))) return false
        if (e.has("age_years")) {
            if (reg == null) return false
            // Year, month, day compared as they stand: 29 February is old enough on 1 March.
            val year = reg.year + e.whole("age_years")
            if (compareValuesBy(Triple(year, reg.monthValue, reg.dayOfMonth), Triple(day.year, day.monthValue, day.dayOfMonth),
                    { it.first }, { it.second }, { it.third }) > 0) return false
        }
        return true
    }

    companion object {
        private const val SCHEMA = 1
        private val RULE_KEYS = setOf("classes", "result", "text", "pence", "under", "towing", "from", "until")
        private val EXEMPT_KEYS = setOf("text", "historic_tax", "original", "age_years", "first_reg_before")

        private fun broken(why: String) = ZoneBook(emptyMap(), emptyMap(), "", emptyList(), "", "", emptySet(), why)

        /** A missing, damaged, cut-short or newer file gives a book that answers "unknown" to everything. */
        fun load(file: File): ZoneBook = try {
            read(file.readText())
        } catch (e: IOException) {
            broken("unreadable: $e")
        }

        /** [text]: the whole of zones.json. */
        fun read(text: String): ZoneBook = try {
            parse(text)
        } catch (e: JSONException) {
            broken("unreadable: $e")
        } catch (e: IllegalArgumentException) {
            broken("unreadable: $e")
        } catch (e: DateTimeException) {
            broken("unreadable: $e")
        } catch (e: IndexOutOfBoundsException) {
            broken("unreadable: $e") // a damaged polyline
        }

        private fun parse(text: String): ZoneBook {
            require(text.trimEnd().endsWith("]}")) { "cut short" }
            val doc = JSONObject(text)
            val records = doc.getJSONArray("records").objects()
            require(doc.whole("schema") == SCHEMA && doc.string("file") == "zones.json" && doc.whole("count") == records.size) { "wrong version or cut short" }
            val rulesRead = LocalDate.parse(doc.string("rules_read")).toString()
            val validUntil = LocalDate.parse(doc.string("valid_until")).toString()
            val holidays = doc.getJSONArray("bank_holidays").strings()
            require(holidays.isNotEmpty()) { "no bank holidays" }

            // A damaged outline or gate would hide a zone without a word, so it spoils the whole file.
            val areas = records.filter { it.string("rec") == "area" }.map { area(it) }.associateBy { it.id }
            val schemes = records.filter { it.string("rec") == "scheme" }.map { o ->
                val areaId = if (o.isNull("area")) null else o.string("area")
                val near = o.optionalArray("near")?.let { Near(LatLon(it.number(0), it.number(1)), it.number(2)) }
                require(if (areaId != null) areaId in areas else near != null) { "no place for ${o.string("id")}" }
                ZoneScheme(o.string("id"), o.string("name"), o.string("spoken"), o.string("kind"), areaId, o.string("avoid"), near, o)
            }.associateBy { it.id }
            require(schemes.isNotEmpty()) { "no zones" }
            return ZoneBook(
                schemes, areas, doc.string("osm_build"), doc.getJSONArray("attribution").strings(), rulesRead, validUntil, holidays.toSet(), "",
            )
        }

        private fun area(o: JSONObject): ZoneArea {
            val rings = o.optionalArray("rings")?.strings().orEmpty().map { text ->
                require(Polyline.count(text) >= 3) { "ring" }
                Polyline.decode(text, 1e5)
            }
            val gate = o.getJSONObject("gate")
            val rows = gate.getJSONArray("stretches")
            val shapes = gate.getJSONArray("shape").strings()
            require(rows.length() > 0 && rows.length() == shapes.size) { "gate of ${o.string("id")}" }
            val stretches = shapes.mapIndexed { i, shape ->
                require(Polyline.count(shape) >= 2) { "shape" }
                val r = rows.getJSONArray(i)
                val dirs = r.number(4).toInt()
                require(dirs in 1..3) { "dirs $dirs" }
                GateStretch(r.number(0).toLong(), LatLon(r.number(1), r.number(2)), r.number(3).toInt(), dirs, r.number(5), shape)
            }
            return ZoneArea(o.string("id"), rings, stretches)
        }
    }
}

// Strict reading: org.json's own getters turn "12" into 12 and 5 into "5".
private fun JSONObject.string(key: String): String = get(key) as? String ?: throw JSONException("$key is not text")
private fun JSONObject.boolean(key: String): Boolean = get(key) as? Boolean ?: throw JSONException("$key is not true or false")
private fun JSONObject.whole(key: String): Int = (get(key) as? Number)?.toInt() ?: throw JSONException("$key is not a number")
private fun JSONObject.optionalArray(key: String): JSONArray? = if (isNull(key)) null else getJSONArray(key)
private fun JSONObject.keyList(): List<String> = keys().asSequence().toList()
private fun JSONArray.number(i: Int): Double = (get(i) as? Number)?.toDouble() ?: throw JSONException("item $i is not a number")
private fun JSONArray.strings(): List<String> = (0 until length()).map { get(it) as? String ?: throw JSONException("item $it is not text") }
private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
