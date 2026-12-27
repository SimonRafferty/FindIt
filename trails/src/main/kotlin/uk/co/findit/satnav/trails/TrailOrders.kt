package uk.co.findit.satnav.trails

import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.MonthDay
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.BaseType
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Polyline
import uk.co.findit.satnav.core.Vehicle

// The rules here decide where people may drive. They follow docs/TRAILS-CONTRACT.md, and take the
// stricter reading wherever something is missing or can't be read.

internal val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK)

/** The vehicle as lanes see it. A size that isn't known is null: never taken as fitting. */
class LaneVehicle(val goods: Boolean, val widthM: Double?, val heightM: Double?, val lengthM: Double?, val weightT: Double?) {
    companion object {
        /** Towing: the greater height and width, the total length, the train weight. */
        fun of(v: Vehicle): LaneVehicle {
            fun known(x: Double) = x.takeIf { it.isFinite() && it > 0 }
            val t = v.trailer
            // With a trailer of unknown size the whole is unknown too.
            fun both(a: Double, b: Double?, how: (Double, Double) -> Double) = known(a)?.let { x -> if (t == null) x else b?.let(::known)?.let { how(x, it) } }
            return LaneVehicle(
                v.baseType != BaseType.CAR, both(v.widthM, t?.widthM, ::maxOf), both(v.heightM, t?.heightM, ::maxOf), both(v.lengthM, t?.lengthM) { a, b -> a + b },
                known(t?.trainWeightKg ?: v.grossWeightKg)?.div(1000),
            )
        }
    }
}

/** One spell of an order. All parts optional. Clock times and weekdays count as the whole day, as in the build. */
class Spell(private val from: LocalDate?, val until: LocalDate?, private val seasonFrom: MonthDay?, private val seasonTo: MonthDay?) {
    fun covers(day: LocalDate): Boolean =
        (from == null || !day.isBefore(from)) && (until == null || !day.isAfter(until)) && (seasonFrom == null || seasonTo == null || inSeason(day, seasonFrom, seasonTo))

    companion object {
        fun parse(o: JSONObject): Spell {
            val season = o.optJSONObject("season")
            if (o.has("season") && season == null) throw JSONException("season")
            return Spell(o.date("start"), o.date("end"), season?.let { monthDay(it.getString("from")) }, season?.let { monthDay(it.getString("to")) })
        }

        private fun JSONObject.date(key: String): LocalDate? =
            if (!has(key) || isNull(key)) null else getString(key).let { if (it.length == 10) LocalDate.parse(it) else LocalDateTime.parse(it).toLocalDate() }

        fun monthDay(s: String): MonthDay = MonthDay.parse("--$s")

        /** Both ends inclusive; may run over New Year. */
        fun inSeason(day: LocalDate, from: MonthDay, to: MonthDay): Boolean {
            val d = MonthDay.from(day)
            return if (!from.isAfter(to)) d >= from && d <= to else d >= from || d <= to
        }
    }
}

/** A traffic order or council ban. */
class TrailOrder private constructor(
    val id: String, val isLimit: Boolean, val text: String, val source: String, val council: String?, val url: String?, val road: String?,
    /** Who it is for; null = everyone. */
    private val vehicles: Set<String>?,
    /** Metres and tonnes by field name: width_m, height_m, length_m, weight_t. */
    val limits: Map<String, Double>,
    /** Null: some date in it can't be read, so it counts as always in force. */
    private val spells: List<Spell>?,
    private val shapes: List<String>, val near: LatLon?, val box: DoubleArray?,
    /** Only a caution when matched by position. */
    val vague: Boolean,
    /** `placed: unplaced`: only for the list by council. */
    val unplaced: Boolean,
) {
    fun lines(): List<List<LatLon>> = shapes.map { Polyline.decode(it, 1e5) }

    val alwaysInForce: Boolean get() = spells.isNullOrEmpty()

    fun inForce(day: LocalDate): Boolean = alwaysInForce || spells!!.any { it.covers(day) }

    /** Does it shut the lane to this vehicle, on days when it is in force? */
    fun bars(v: LaneVehicle): Boolean {
        if (vehicles != null && (if (v.goods) "goods" else "car") !in vehicles) return false
        if (!isLimit) return true
        // A limit without a figure we understand is a ban.
        if (limits.isEmpty()) return true
        return limits.any { (k, limit) -> LaneLimit.of(k)?.let { it.check(limit, v) == LaneLimit.Fit.NO } ?: true }
    }

    /** Limits that matter for the vehicle but can't be checked, because its figure is missing. */
    fun unchecked(v: LaneVehicle): List<String> =
        if (!isLimit || vehicles != null && (if (v.goods) "goods" else "car") !in vehicles) emptyList()
        else limits.mapNotNull { (k, limit) -> LaneLimit.of(k)?.takeIf { it.check(limit, v) == LaneLimit.Fit.UNKNOWN }?.unsetWarning(limit) }

    /** The next day within [days] on which it starts to apply, when it doesn't on [today]. */
    fun startsWithin(today: LocalDate, days: Int): LocalDate? =
        if (inForce(today)) null else (1L..days).map { today.plusDays(it) }.firstOrNull { inForce(it) }

    /** The last day of the spell running on [today]; null when no end is in sight. */
    fun lastDay(today: LocalDate): LocalDate? {
        if (alwaysInForce || !inForce(today)) return null
        var d = today
        repeat(3 * 366) { val next = d.plusDays(1); if (!inForce(next)) return d; d = next }
        return null
    }

    /** The day it ran out for good, if it has. */
    fun ranOut(today: LocalDate): LocalDate? =
        spells?.takeIf { it.isNotEmpty() }?.map { it.until ?: return null }?.max()?.takeIf { it.isBefore(today) }

    companion object {
        /** Throws when it can't be told what or where the order is; dates that can't be read only make it stricter. */
        fun parse(o: JSONObject): TrailOrder {
            fun text(k: String) = if (o.isNull(k)) null else o.optString(k).takeIf { it.isNotEmpty() }
            val shape = o.optJSONArray("shape")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
            if (shape.any { Polyline.count(it) < 1 }) throw JSONException("damaged line in ${o.optString("id")}")
            val placed = text("placed")
            val spells = try {
                o.optJSONArray("periods")?.let { a -> (0 until a.length()).map { Spell.parse(a.getJSONObject(it)) } } ?: if (o.has("periods") && !o.isNull("periods")) null else emptyList()
            } catch (e: JSONException) { null } catch (e: DateTimeException) { null }
            val who = o.optJSONArray("vehicles")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() }
            val limits = o.optJSONObject("limits")
            return TrailOrder(
                o.getString("id"), o.getString("kind") == "limit", o.getString("text"), text("src") ?: "", text("council"), text("url"), text("road"),
                who?.takeIf { w -> w.isNotEmpty() && w.all { it in CLASSES } },
                limits?.keys()?.asSequence()?.associateWith { limits.getDouble(it) }.orEmpty(), spells, shape,
                o.optJSONArray("near")?.let { LatLon(it.getDouble(0), it.getDouble(1)) },
                o.optJSONArray("bbox")?.takeIf { it.length() == 4 }?.let { b -> DoubleArray(4) { b.getDouble(it) } } ?: boxOf(shape),
                placed == "point" || text("confidence") == "low", placed == "unplaced",
            )
        }

        private fun boxOf(shape: List<String>): DoubleArray? {
            val all = shape.flatMap { Polyline.decode(it, 1e5) }
            return if (all.isEmpty()) null else doubleArrayOf(all.minOf { it.lat }, all.minOf { it.lon }, all.maxOf { it.lat }, all.maxOf { it.lon })
        }

        private val CLASSES = setOf("car", "motorcycle", "goods")
    }
}

/** The four limits a lane or an order can carry. */
enum class LaneLimit(val key: String, private val word: String, private val unit: String, private val size: (LaneVehicle) -> Double?) {
    WIDTH("width_m", "Width", "m", { it.widthM }), HEIGHT("height_m", "Height", "m", { it.heightM }),
    LENGTH("length_m", "Length", "m", { it.lengthM }), WEIGHT("weight_t", "Weight", "t", { it.weightT });

    enum class Fit { YES, NO, UNKNOWN }

    /** Exactly at the limit is allowed, to the centimetre. */
    fun check(limit: Double, v: LaneVehicle): Fit {
        if (!limit.isFinite() || limit <= 0) return Fit.NO
        // Every vehicle FindIt is for is wider than 1.6 m, known or not.
        val has = size(v) ?: return if (this == WIDTH && limit < 1.7) Fit.NO else Fit.UNKNOWN
        return if (Math.round(has * 100) > Math.round(limit * 100)) Fit.NO else Fit.YES
    }

    fun words(limit: Double) = "$word limit ${figure(limit)} $unit"
    fun tooBig(limit: Double) = "${words(limit)}: your vehicle is over it"
    fun unsetWarning(limit: Double) = "${words(limit)}. Your vehicle's ${word.lowercase()} isn't set."

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key }
        fun figure(x: Double): String = java.math.BigDecimal.valueOf(x).stripTrailingZeros().toPlainString()
    }
}

/**
 * trail-orders.json. A file with any record that can't be read is refused as a whole: the app then
 * keeps the one it has, rather than show a lane whose ban was in the unreadable part.
 */
class OrderBook private constructor(
    val orders: Map<String, TrailOrder>, val checked: LocalDate?, val buildDate: String,
    /** For telling whether an order that is missing from the file has ended: source -> councils (null: all). */
    private val covers: Map<String, Set<String>?>,
) {
    private val cells = HashMap<Long, MutableList<TrailOrder>>()
    /** Orders too spread out to go in the grid. */
    private val wide = ArrayList<TrailOrder>()

    init {
        for (o in orders.values) {
            if (o.unplaced) continue
            val b = o.box ?: o.near?.let { doubleArrayOf(it.lat, it.lon, it.lat, it.lon) } ?: continue
            val rows = cell(b[0])..cell(b[2])
            val columns = cell(b[1])..cell(b[3])
            if (rows.count() * columns.count() > 400) { wide.add(o); continue }
            for (y in rows) for (x in columns) cells.getOrPut(key(y, x)) { ArrayList() }.add(o)
        }
    }

    private fun cell(degrees: Double) = Math.floor(degrees / CELL).toInt()
    private fun key(y: Int, x: Int) = y.toLong() shl 32 or (x.toLong() and 0xffffffffL)

    /** Placed orders in or near a box. */
    private fun around(box: uk.co.findit.satnav.core.BoundingBox): List<TrailOrder> =
        ((cell(box.minLat)..cell(box.maxLat)).flatMap { y -> (cell(box.minLon)..cell(box.maxLon)).flatMap { x -> cells[key(y, x)].orEmpty() } } + wide).distinct()

    /** An order on part of a line. The spans are metres along each line of it. */
    class Match(val order: TrailOrder, val spans: List<Pair<Int, Shapes.Span>>) { val metres get() = spans.sumOf { it.second.metres } }

    /** Contract, "Matching an order to a line". Any order on enough of the line, in force or not. */
    fun matching(lines: List<List<LatLon>>, skip: Set<String> = emptySet(), reachM: Double = 20.0): List<Match> {
        val box = Shapes.box(lines, reachM + 5) ?: return emptyList()
        val total = lines.sumOf { Flat.length(it) }
        return around(box).filter { it.id !in skip && !it.vague && it.box != null }.mapNotNull { o ->
            val b = o.box!!
            if (b[0] > box.maxLat || b[2] < box.minLat || b[1] > box.maxLon || b[3] < box.minLon) return@mapNotNull null
            val shape = o.lines()
            val near = Shapes.Near(shape, reachM)
            val spans = lines.flatMapIndexed { i, l -> Shapes.inside(l, near).map { i to it } }
            val m = spans.sumOf { it.second.metres }
            val own = shape.sumOf { Flat.length(it) }
            if (m > 0 && (m >= 150 || m >= total / 2 || m >= 60 && m >= own / 2)) Match(o, spans) else null
        }
    }

    /** Orders whose exact place isn't known, within 1 km of the line: a caution, never a closure. */
    fun possible(lines: List<List<LatLon>>, skip: Set<String> = emptySet()): List<TrailOrder> {
        val box = Shapes.box(lines, 1_000.0) ?: return emptyList()
        val near = Shapes.Near(lines, 1_000.0)
        return around(box).filter { o -> o.vague && o.id !in skip && (listOfNotNull(o.near) + o.lines().flatten()).any { near.has(it) } }
    }

    /** Has an order that this file lacks really ended? Only if the file covers where it came from. */
    fun surelyEnded(id: String, old: TrailOrder?): Boolean {
        val source = old?.source ?: if (id.startsWith("dtro:")) "D-TRO" else return false
        if (source !in covers) return false
        val councils = covers.getValue(source) ?: return source == "D-TRO"
        return old?.council != null && old.council in councils
    }

    /** "Orders last checked 23 December 2026". */
    fun checkedLine(): String = checked?.let { "Orders last checked ${it.format(DAY)}" } ?: "Orders never checked"

    /** Shown beside every lane when the orders are more than 35 days old. */
    fun ageWarning(today: LocalDate): String? {
        val days = checked?.let { ChronoUnit.DAYS.between(it, today) } ?: return "Closures may be missing."
        return if (days > 35) "The orders are $days days old. Newer closures may be missing." else null
    }

    /** Orders that couldn't be placed, for a list by council. */
    fun unplaced(): Map<String, List<TrailOrder>> = orders.values.filter { it.unplaced }.groupBy { it.council ?: "Council not given" }.toSortedMap()

    companion object {
        private const val CELL = 0.05

        fun read(input: BufferedReader): OrderBook = try {
            val head = JSONObject((input.readLine() ?: throw IOException("the lane orders file is empty")).trimEnd().let { h ->
                if (!h.endsWith("[")) throw JSONException("header")
                "$h]}"
            })
            if (head.getInt("schema") != 1) throw IOException("the lane orders are for a newer FindIt")
            val orders = LinkedHashMap<String, TrailOrder>()
            var closed = false
            while (true) {
                val line = (input.readLine() ?: break).trim()
                if (line.startsWith("]")) { closed = true; break }
                if (line.isEmpty()) continue
                TrailOrder.parse(JSONObject(line.removeSuffix(","))).let { orders[it.id] = it }
            }
            if (!closed || orders.size != head.getInt("count")) throw IOException("the lane orders file is cut short")
            fun day(k: String) = head.optString(k).takeIf { it.length >= 10 }?.let { LocalDate.parse(it.take(10)) }
            val covers = HashMap<String, Set<String>?>()
            head.optJSONArray("covers")?.let { a ->
                for (i in 0 until a.length()) a.getJSONObject(i).let { c -> covers[c.getString("src")] = c.optJSONArray("councils")?.let(::names) }
            }
            OrderBook(orders, day("orders_checked") ?: day("dtro_newest"), head.optString("build_date"), covers)
        } catch (e: JSONException) {
            throw IOException("the lane orders can't be read: ${e.message}", e)
        } catch (e: DateTimeException) {
            throw IOException("the lane orders can't be read: ${e.message}", e)
        }

        /**
         * Joins a newer file with the one in use, into [out]: orders the new one lacks, and doesn't cover,
         * are kept (contract, "When a newer orders file arrives"). Throws, changing nothing, when the new
         * file can't be read or is older. The app then reads [out] in place of the old file.
         */
        fun combine(new: File, old: File?, out: File): OrderBook {
            val fresh = new.bufferedReader().use { read(it) }
            val had = old?.takeIf { it.exists() }?.let { f -> f.bufferedReader().use { read(it) } }
            if (had != null && fresh.checked != null && had.checked != null && fresh.checked < had.checked) throw IOException("these lane orders are older than the ones in use")
            val keep = had?.orders.orEmpty().filter { (id, o) -> id !in fresh.orders && !fresh.surelyEnded(id, o) }.keys
            val text = StringBuilder()
            new.bufferedReader().use { r ->
                val head = JSONObject(r.readLine().trimEnd() + "]}")
                head.remove("records")
                text.append(head.put("count", fresh.orders.size + keep.size).toString().dropLast(1)).append(",\"records\":[\n")
                r.lineSequence().map { it.trim() }.takeWhile { !it.startsWith("]") }.filter { it.isNotEmpty() }.forEach { text.append(it.removeSuffix(",")).append(",\n") }
            }
            if (keep.isNotEmpty()) old!!.bufferedReader().use { r ->
                r.readLine()
                r.lineSequence().map { it.trim().removeSuffix(",") }.filter { it.startsWith("{") && JSONObject(it).getString("id") in keep }.forEach { text.append(it).append(",\n") }
            }
            text.append("]}\n")
            val whole = text.toString()
            val book = read(whole.reader().buffered())
            writeSafely(out, whole)
            return book
        }

        private fun names(a: JSONArray) = (0 until a.length()).map { a.getString(it) }.toSet()
    }
}
