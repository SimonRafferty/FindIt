package uk.co.findit.satnav.core

import java.io.BufferedReader
import java.io.FileNotFoundException
import java.io.IOException
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.floor
import org.json.JSONException
import org.json.JSONObject

// Closures, orders and warnings: a port of pipeline/routing/appdata.py.

/** British wall-clock time some seconds later. Adding straight to the clock is an hour out across a clock change. */
fun localAfter(t: LocalDateTime, seconds: Double): LocalDateTime =
    t.atZone(LONDON).withZoneSameInstant(ZoneOffset.UTC).plusNanos((seconds * 1e9).toLong()).withZoneSameInstant(LONDON).toLocalDateTime()

private val LONDON = ZoneId.of("Europe/London")

/** When a rule applies (contract, "Periods"). Every part is optional. */
data class Period(
    val start: LocalDateTime?,
    val end: LocalDateTime?,
    val days: String?,
    val fromMinute: Int,
    val toMinute: Int,
) {
    /** True if [t] is inside, with the edges widened by [slackMinutes] (narrowed if it is negative). */
    fun covers(t: LocalDateTime, slackMinutes: Long): Boolean {
        if (start != null && t.plusMinutes(slackMinutes).isBefore(start)) return false
        if (end != null && t.minusMinutes(slackMinutes).isAfter(end)) return false
        for (shift in -1L..1L) { // today's period, yesterday's past midnight, tomorrow's within the slack
            val day: LocalDate = t.toLocalDate().minusDays(shift)
            if (days != null && day.dayOfWeek.value.toString() !in days) continue
            val from = day.atStartOfDay().plusMinutes(fromMinute.toLong())
            var to = day.atStartOfDay().plusMinutes(toMinute.toLong())
            if (!to.isAfter(from)) to = to.plusDays(1)
            if (!t.isBefore(from.minusMinutes(slackMinutes)) && !t.isAfter(to.plusMinutes(slackMinutes))) return true
        }
        return false
    }

    companion object {
        /** Throws when a part of it can't be read. */
        fun parse(o: JSONObject): Period {
            val days = o.text("days")
            if (days != null && days.any { it !in '1'..'7' }) throw JSONException("days $days")
            return Period(o.text("start")?.let { time(it) }, o.text("end")?.let { time(it) }, days, minutes(o.text("from") ?: "00:00"), minutes(o.text("to") ?: "24:00"))
        }

        private fun time(s: String): LocalDateTime = if (s.length == 10) LocalDate.parse(s).atStartOfDay() else LocalDateTime.parse(s)

        private fun minutes(s: String): Int {
            val m = s.substring(0, 2).toInt() * 60 + s.substring(3).toInt()
            return if (m in 0..24 * 60) m else throw JSONException("time of day $s")
        }
    }
}

internal fun JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

enum class RecordKind(val key: String) {
    CLOSURE("closure"), LIMIT("limit"), ACCESS("access"),
    UNKNOWN_LIMIT("unknown_limit"), UNKNOWN_CONDITION("unknown_condition"), SUSPECT_LIMIT("suspect_limit"), FORD("ford"),
    /** A council withdrew it with most of its others: no proof that the road is open. */
    NOTICE_REMOVED("notice_removed");

    /** These keep a route away; the others only warn. */
    val bars: Boolean get() = this == CLOSURE || this == LIMIT || this == ACCESS
}

/** One piece of road between two junctions. [dirs]: 1 barred along [headingDeg], 2 against it, 3 both. */
class Stretch(
    val record: RoadRecord, val way: Long, val at: LatLon, val headingDeg: Int, val dirs: Int, val lengthM: Double, private val shape: String,
) {
    /** Unpacked each time: thousands are loaded, a few are looked at. */
    fun line(): List<LatLon> = Polyline.decode(shape, 1e5)
}

/** One closure, order or warning. */
class RoadRecord(
    val id: String,
    val kind: RecordKind,
    val text: String,
    val road: String?,
    private val applies: String,
    val limits: Map<Dimension, Double>,
    private val throughOnly: Boolean,
    val zone: Int?,
    private val periods: List<Period>,
    private val suspended: List<Period>,
    /** For records without an exact road: the line as published. */
    private val published: List<String>,
    /** South, west, north, east. */
    val box: DoubleArray,
    /** What a limit without a trustworthy figure is about. */
    val limitType: Dimension? = null,
) {
    var stretches: List<Stretch> = emptyList()
        private set

    val hasLimits: Boolean get() = limits.isNotEmpty()

    /** Does the rule concern this vehicle at all? A limit applies only when the vehicle is over it. */
    fun binds(v: VehicleFigures): Boolean {
        if (applies == "hgv" && v.type != BaseType.HGV || applies == "goods" && !v.isGoods) return false
        return !hasLimits || limits.any { (d, limit) -> v.over(d, limit) }
    }

    fun activeAt(t: LocalDateTime): Boolean {
        val on = periods.isEmpty() || periods.any { it.covers(t, SLACK_MINUTES) }
        // A suspension only helps when it surely covers the moment, so its edges are narrowed.
        return on && suspended.none { it.covers(t, -SLACK_MINUTES) }
    }

    /** May its roads be used to reach a stop? Never when it limits height or length. */
    val accessOnly: Boolean get() = throughOnly && limits.keys.all { it == Dimension.WEIGHT || it == Dimension.WIDTH }

    fun publishedLines(): List<List<LatLon>> = published.map { Polyline.decode(it, 1e5) }

    companion object {
        const val SLACK_MINUTES = 10L

        private val APPLIES = setOf("any", "goods", "hgv")

        private fun number(v: Any?): Double =
            (v as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: throw JSONException("not a number: $v")

        /**
         * Throws when a field is missing or can't be read: the record is then left out, and the file
         * counts as not checked. Something newer that is well formed but unknown here (a kind, who it
         * applies to, a limit) becomes a warning with the record's own text.
         */
        fun parse(o: JSONObject, placed: Boolean): RoadRecord {
            val text = o.get("text") as? String
            if (text.isNullOrEmpty() || o.get("kind") !is String) throw JSONException("no text or kind")
            val shapes = o.getJSONArray("shape").let { a -> List(a.length()) { a.getString(it) } }
            if (shapes.isEmpty() || shapes.any { Polyline.count(it) < if (placed) 2 else 1 }) throw JSONException("shape")
            val box = o.getJSONArray("bbox").let { b -> if (b.length() == 4) DoubleArray(4) { number(b.get(it)) } else throw JSONException("bbox") }

            val figures = o.optJSONObject("limits")?.let { l -> l.keys().asSequence().associateWith { number(l.get(it)) } }
            val kind = RecordKind.entries.firstOrNull { it.key == o.getString("kind") }
            if (figures.isNullOrEmpty() && (o.has("limits") || kind == RecordKind.LIMIT) || figures.orEmpty().values.any { it <= 0 }) throw JSONException("limits")
            val limits = Dimension.entries.filter { it.recordKey in figures.orEmpty() }.associateWith { figures!!.getValue(it.recordKey) }
            val applies = o.text("applies") ?: "any"
            val limitsKnown = limits.size == figures.orEmpty().size
            val known = kind != null && applies in APPLIES && limitsKnown

            fun periods(key: String) = if (o.isNull(key)) emptyList() else o.getJSONArray(key).let { a -> List(a.length()) { Period.parse(a.getJSONObject(it)) } }
            val record = RoadRecord(
                id = o.optString("id"), kind = if (known) kind!! else RecordKind.UNKNOWN_CONDITION, text = text, road = o.text("road"),
                applies = if (known) applies else "any", limits = if (limitsKnown) limits else emptyMap(),
                throughOnly = known && o.optBoolean("through_only"), zone = if (o.has("zone")) o.getInt("zone") else null,
                periods = periods("periods"), suspended = periods("suspended"), published = if (placed) emptyList() else shapes, box = box,
                limitType = o.text("limit_type")?.let { t -> Dimension.entries.firstOrNull { it.recordKey == t } },
            )
            if (placed) {
                val rows = o.getJSONArray("stretches")
                // One line for each stretch: anything else is an old format, or damage.
                if (shapes.size != rows.length()) throw JSONException("${rows.length()} stretches, ${shapes.size} shapes")
                record.stretches = List(rows.length()) { i ->
                    val s = rows.getJSONArray(i)
                    val v = DoubleArray(6) { number(s.get(it)) }
                    if (v[4] != 1.0 && v[4] != 2.0 && v[4] != 3.0) throw JSONException("dirs ${v[4]}")
                    Stretch(record, s.getLong(0), LatLon(v[1], v[2]), v[3].toInt(), v[4].toInt(), v[5], shapes[i])
                }
            }
            return record
        }
    }
}

/**
 * One of the five files of records, and whether it can be trusted. A file that can't still gives
 * every record that could be read: a few closures are better than none, but the driver is told.
 */
class OrderFile private constructor(
    val records: List<RoadRecord>, val osmBuild: String?, val newest: LocalDate?, val state: State, val why: String,
    /** Every record in it was read, whatever its age. */
    val whole: Boolean,
    /** Its newest order counts for its age. */
    private val dated: Boolean = false,
) {
    enum class State { OK, OLD, NOT_CHECKED }

    /** The same file, its age judged on another day: the date is often known better once there is GPS. */
    fun on(today: LocalDate): OrderFile {
        fun judged(state: State, why: String) = OrderFile(records, osmBuild, newest, state, why, whole, dated)
        if (!dated || !whole || records.isEmpty()) return this
        val age = newest?.let { ChronoUnit.DAYS.between(it, today) } ?: return judged(State.NOT_CHECKED, "no date")
        return when {
            age < -1 -> judged(State.NOT_CHECKED, "dated in the future") // or the device's clock is wrong
            age > TOO_OLD_DAYS -> judged(State.OLD, "newest order $age days old")
            else -> judged(State.OK, "")
        }
    }

    /**
     * May this file take the place of [old]? Null, or why not: going by what is in the files, whatever the package says of
     * itself. [latest]: for a file from someone else, the last day its orders can be from.
     */
    fun notInPlaceOf(old: OrderFile?, latest: LocalDate?): String? = when {
        newest == null -> "it has no date".takeIf { latest != null || old?.newest != null }
        latest != null && newest > latest -> "it is dated in the future"
        old?.newest != null && newest < old.newest -> "it is older than what is in use"
        else -> null
    }

    companion object {
        /** Older traffic orders are still used, but the driver is told every time. */
        const val TOO_OLD_DAYS = 14L

        /** [name]: which of the five it must be, as its header says. [dated]: the file's newest order counts (not for warnings.json, which comes with the tiles). */
        fun read(name: String, today: LocalDate, dated: Boolean = true, open: () -> BufferedReader): OrderFile {
            val placed = "unmatched" !in name
            val records = ArrayList<RoadRecord>()
            var osmBuild: String? = null
            var newest: LocalDate? = null
            fun bad(why: String, whole: Boolean = false) = OrderFile(records, osmBuild, newest, State.NOT_CHECKED, why, whole)
            val reader = try {
                open()
            } catch (e: FileNotFoundException) {
                return bad("missing")
            } catch (e: IOException) {
                return bad("unreadable")
            }
            reader.use {
                val head = try {
                    JSONObject((reader.readLine() ?: return bad("no header")) + "]}")
                } catch (e: JSONException) {
                    return bad("no header")
                } catch (e: IOException) {
                    return bad("unreadable")
                }
                if (head.optInt("schema") != 1) return bad("made for another version of the app")
                // Closures saved as orders would be used wrongly without a word.
                if (head.text("file") != name) return bad("it is another file")
                osmBuild = head.text("osm_build")
                newest = head.text("dtro_newest")?.let { text ->
                    try {
                        LocalDate.parse(text.take(10))
                    } catch (e: DateTimeException) {
                        null
                    }
                }
                val count = head.optInt("count", -1)
                var read = 0
                var damaged = false
                var last = ""
                try {
                    while (true) {
                        val line = reader.readLine()?.trim() ?: break
                        last = line
                        if (line.isEmpty() || line == "]}") continue
                        try {
                            records.add(RoadRecord.parse(JSONObject(line.removeSuffix(",")), placed))
                            read++
                        } catch (e: JSONException) {
                            damaged = true
                        } catch (e: DateTimeException) {
                            damaged = true
                        } catch (e: IndexOutOfBoundsException) {
                            damaged = true
                        } catch (e: NumberFormatException) {
                            damaged = true
                        }
                    }
                } catch (e: IOException) {
                    damaged = true // the packed file is cut short or spoilt
                }
                if (damaged || last != "]}" || read != count) return bad("damaged: $read of $count records")
                if (read == 0) return bad("empty", whole = true)
                return OrderFile(records, osmBuild, newest, State.OK, "", true, dated).on(today)
            }
        }
    }
}

/** What must be said about the closure and order files. */
class DataMessages(
    /** Files that are missing or damaged: said with every plan. "No data" is never "clear". */
    val unchecked: List<String>,
    /** Files that are used but over 14 days old: once a day is enough. */
    val ages: List<String>,
) {
    val all: List<String> get() = unchecked + ages
}

/** Everything the planner needs besides the engine, with the messages the driver must see on every plan. */
class RoutingRules(
    private val closures: OrderFile, private val orders: OrderFile,
    private val unplacedClosures: OrderFile, private val unplacedOrders: OrderFile, private val warnings: OrderFile,
    /** The map build of the tiles, or null when it isn't known. */
    tilesBuild: String?,
    /** Pieces the tile build cut ways into, or null when the list is lost. */
    splits: Map<Long, Long>?,
    val tiles: TileRules,
) {
    val splits: Map<Long, Long> = splits.orEmpty()
    // Part of the tile set is lost: nothing can be matched by id, so every record is placed by position.
    private val build = tilesBuild.takeIf { splits != null }
    var messages: DataMessages = messages { it }
        private set
    val book = RecordBook(listOf(closures, orders), build) { it.bars }

    /** From the internet, for the roads being looked at. It can only add closures, and only ones placed on these very tiles. */
    var live: LiveRules? = null
        set(value) {
            field = value
            book.also = value?.closures?.takeIf { build != null && it.osmBuild == build }?.let { f -> RecordBook(listOf(f), build) { it.bars } }
        }
    val placedWarnings = RecordBook(listOf(warnings, orders), build) { !it.bars }
    val unplaced: List<RoadRecord> = unplacedClosures.records + unplacedOrders.records

    /** Roads closed at [t] to this vehicle, inside a box of south, west, north, east: for drawing. [live] must be near it already. */
    fun closedIn(box: DoubleArray, v: VehicleFigures, t: LocalDateTime): List<List<LatLon>> =
        (closures.records + live?.closures?.records.orEmpty()).filter { r ->
            r.kind == RecordKind.CLOSURE && r.box[0] <= box[2] && r.box[2] >= box[0] && r.box[1] <= box[3] && r.box[3] >= box[1] && r.binds(v) && r.activeAt(t)
        }.flatMap { r -> r.stretches.map { it.line() } }

    /**
     * Limits that aren't in the tiles, inside a box of south, west, north, east: orders in force at [t], and those whose
     * figure is unknown or doubtful. Only ones whose road is certain on these very tiles.
     */
    fun signsIn(box: DoubleArray, v: VehicleFigures, t: LocalDateTime): List<RoadSign> = RoadSign.thinned(
        (orders.records + warnings.records).filter { r -> r.box[0] <= box[2] && r.box[2] >= box[0] && r.box[1] <= box[3] && r.box[3] >= box[1] && r.activeAt(t) }.flatMap { r ->
            val doubtful = r.kind == RecordKind.UNKNOWN_LIMIT || r.kind == RecordKind.SUSPECT_LIMIT
            val limits: List<Pair<Dimension, Double?>> = when {
                r.kind == RecordKind.LIMIT -> r.limits.toList()
                doubtful -> r.limits.toList().ifEmpty { listOfNotNull(r.limitType?.let { it to null }) }
                else -> emptyList()
            }
            // An order for lorries only is no limit for a car, however heavy.
            val binds = doubtful || r.binds(v)
            val placed = r.stretches.filter { placedWarnings.sameBuild(it) && book.sameBuild(it) }
            // Doubtful ones can go on for miles: once is enough.
            val shown = if (doubtful) listOfNotNull(placed.maxByOrNull { it.lengthM }) else placed
            limits.flatMap { (d, value) -> shown.map { RoadSign(d, value, it.at, doubtful, binds, binds) } }
        },
    )

    /** Judges the age of the files afresh. */
    fun setToday(today: LocalDate) {
        messages = messages { it.on(today) }
    }

    private fun messages(judged: (OrderFile) -> OrderFile): DataMessages {
        val said = ArrayList<String>()
        val ages = ArrayList<String>()
        fun say(file: OrderFile, what: String) = judged(file).let {
            if (it.state == OrderFile.State.NOT_CHECKED) said.add("$what not checked (${it.why})")
            if (it.state == OrderFile.State.OLD && file !== unplacedClosures && file !== unplacedOrders) ages.add("$what last updated ${it.newest!!.format(DAY)}")
        }
        say(closures, "Closures")
        say(orders, "Timed bans and goods limits")
        say(unplacedClosures, "Some closures")
        say(unplacedOrders, "Some limits")
        say(warnings, "Limits without a figure")
        if (build == null) said.add("Map data incomplete: closures matched by position only")
        return DataMessages(said, ages)
    }

    private companion object {
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK)
    }
}

/** Records found by place, through a coarse grid. */
class RecordBook(files: List<OrderFile>, tilesBuild: String?, wanted: (RecordKind) -> Boolean) {
    private val grid = HashMap<Long, ArrayList<Stretch>>()
    private val otherBuild = HashSet<RoadRecord>()
    /** How far a stretch was found from where its record says; null when it wasn't found. */
    private val moved = HashMap<Stretch, LatLon?>()
    /** More records, that come and go. Made for the same tiles. */
    internal var also: RecordBook? = null

    init {
        for (f in files) for (r in f.records) {
            if (!wanted(r.kind)) continue
            if (tilesBuild == null || f.osmBuild != tilesBuild) otherBuild.add(r)
            for (s in r.stretches) {
                val cells = HashSet<Long>(4)
                for (p in s.line()) cells.add(cell(p))
                cells.add(cell(s.at))
                for (c in cells) grid.getOrPut(c) { ArrayList(4) }.add(s)
            }
        }
    }

    fun sameBuild(s: Stretch): Boolean = s.record !in otherBuild
    fun lookedFor(s: Stretch): Boolean = s in moved

    private fun shifted(p: LatLon, by: LatLon?) = if (by == null) p else LatLon(p.lat + by.lat, p.lon + by.lon)
    fun line(s: Stretch): List<LatLon> = moved[s].let { by -> if (by == null) s.line() else s.line().map { shifted(it, by) } }
    fun point(s: Stretch): LatLon = shifted(s.at, moved[s])

    /** Every stretch with some part within about 2 km of [p]. */
    fun near(p: LatLon): Set<Stretch> {
        val out = LinkedHashSet<Stretch>()
        for (y in -1..1) for (x in -1..1) grid[cell(row(p) + y, column(p) + x)]?.let { out.addAll(it) }
        also?.let { out.addAll(it.near(p)) }
        return out
    }

    /**
     * Is this stretch's point on its own road in these tiles? Only looked up when the records were
     * made for another map build; if the road has moved a little, the stretch moves with it. False:
     * the road can't be told, so nothing may be closed, and the driver is warned instead.
     */
    fun place(s: Stretch, find: (Stretch) -> LatLon?): Boolean {
        if (sameBuild(s)) return true
        if (s !in moved) moved[s] = find(s)?.let { LatLon(it.lat - s.at.lat, it.lon - s.at.lon) }
        return moved[s] != null
    }

    companion object {
        private const val CELL = 0.02
        private fun row(p: LatLon) = floor(p.lat / CELL).toInt()
        private fun column(p: LatLon) = floor(p.lon / CELL).toInt()
        private fun cell(row: Int, column: Int) = row.toLong() shl 32 or (column.toLong() and 0xffffffffL)
        fun cell(p: LatLon) = cell(row(p), column(p))
    }
}

/** Street names reduced to comparable words: "St. Ann's Rd" becomes "st anns road". */
internal fun roadName(name: String?): String {
    val words = name.orEmpty().lowercase().replace(Regex("['\u2019`]"), "").replace("&", " and ").replace(Regex("[^a-z0-9 ]"), " ")
        .split(' ').filter { it.isNotEmpty() }
    // "St" at the start is Saint, elsewhere it is Street.
    return words.mapIndexed { i, w -> if (i == 0 && (w == "st" || w == "saint")) "st" else SHORT[w] ?: w }.joinToString(" ")
}

private val SHORT = mapOf(
    "rd" to "road", "st" to "street", "ave" to "avenue", "av" to "avenue", "ln" to "lane", "dr" to "drive", "cl" to "close",
    "cres" to "crescent", "pl" to "place", "sq" to "square", "ct" to "court", "tce" to "terrace", "ter" to "terrace",
    "gdns" to "gardens", "gdn" to "garden", "hwy" to "highway", "pk" to "park", "gr" to "grove", "gro" to "grove",
    "saint" to "st", "mt" to "mount", "nth" to "north", "sth" to "south",
)
