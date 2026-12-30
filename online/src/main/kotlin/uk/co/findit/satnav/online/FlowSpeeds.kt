package uk.co.findit.satnav.online

import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.floor
import kotlin.math.sinh
import kotlin.math.tan
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.Edge
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon

/** A square of the map, about 6 km across in Great Britain. */
internal data class FlowTile(val x: Int, val y: Int) {
    /** From a place inside it, 0 to 1 from its west and north sides. */
    fun at(u: Double, v: Double) = LatLon(Math.toDegrees(atan(sinh(PI * (1 - 2 * (y + v) / SIDE)))), (x + u) / SIDE * 360 - 180)

    companion object {
        /** Zoom 10 needs fewer, but knows few of the smaller roads and smears short queues. */
        const val ZOOM = 12
        private const val SIDE = 1 shl ZOOM

        fun of(p: LatLon) = FlowTile(
            floor((p.lon + 180) / 360 * SIDE).toInt(), floor((1 - asinh(tan(Math.toRadians(p.lat))) / PI) / 2 * SIDE).toInt(),
        )
    }
}

/** A line with the speed of the traffic on it, drawn the way that traffic goes. */
internal class FlowLine(val points: List<LatLon>, val kmh: Double, val motorway: Boolean, val shut: Boolean)

/** TomTom's vector tiles (Mapbox's format, which is Protocol Buffers). Only what is needed is read. */
internal object FlowReader {
    /** Throws [OnlineError] for anything that can't be read. */
    fun read(bytes: ByteArray, tile: FlowTile): List<FlowLine> = try {
        val out = ArrayList<FlowLine>()
        Fields(bytes, 0, bytes.size).each { field, f -> if (field == 3) layer(f.inner(), tile, out) }
        out
    } catch (e: IndexOutOfBoundsException) {
        throw OnlineError(OnlineError.Kind.BAD_DATA)
    } catch (e: IllegalArgumentException) {
        throw OnlineError(OnlineError.Kind.BAD_DATA)
    }

    private class Fields(private val b: ByteArray, private var at: Int, private val end: Int) {
        var wire = 0
            private set
        private var from = 0
        private var to = 0
        /** A whole number, for wire type 0. */
        var number = 0L
            private set

        fun varint(): Long {
            var out = 0L
            var shift = 0
            while (true) {
                if (at >= end || shift > 63) throw IndexOutOfBoundsException()
                val c = b[at++].toInt()
                out = out or ((c and 127).toLong() shl shift)
                if (c and 128 == 0) return out
                shift += 7
            }
        }

        val more: Boolean get() = at < end

        inline fun each(use: (Int, Fields) -> Unit) {
            while (more) use(next(), this)
        }

        fun next(): Int {
            val key = varint()
            wire = (key and 7).toInt()
            when (wire) {
                0 -> number = varint()
                1 -> skip(8)
                5 -> skip(4)
                2 -> varint().let { if (it < 0 || it > end - at) throw IndexOutOfBoundsException() else skip(it.toInt()) }
                else -> throw IllegalArgumentException()
            }
            return (key ushr 3).toInt()
        }

        private fun skip(n: Int) {
            from = at
            to = at + n
            if (to > end) throw IndexOutOfBoundsException()
            at = to
        }

        fun inner() = Fields(b, from, to)
        fun text() = String(b, from, to - from, Charsets.UTF_8)
        fun real(): Double {
            var bits = 0L
            for (i in to - 1 downTo from) bits = bits shl 8 or (b[i].toLong() and 255)
            return if (to - from == 4) Float.fromBits(bits.toInt()).toDouble() else Double.fromBits(bits)
        }
        fun numbers() = ArrayList<Long>().also { while (more) it.add(varint()) }
    }

    private fun signed(n: Long) = (n ushr 1) xor -(n and 1)

    private fun value(f: Fields): Any? {
        var out: Any? = null
        f.each { field, v ->
            out = when (field) {
                1 -> v.text()
                2, 3 -> v.real()
                4, 5 -> v.number.toDouble()
                6 -> signed(v.number).toDouble()
                7 -> v.number != 0L
                else -> out
            }
        }
        return out
    }

    private fun layer(f: Fields, tile: FlowTile, out: MutableList<FlowLine>) {
        val keys = ArrayList<String>()
        val values = ArrayList<Any?>()
        val features = ArrayList<Fields>()
        var extent = 4096.0
        f.each { field, v ->
            when (field) {
                2 -> features.add(v.inner())
                3 -> keys.add(v.text())
                4 -> values.add(value(v.inner()))
                5 -> extent = v.number.toDouble()
            }
        }
        require(extent > 0)
        for (feature in features) {
            var tags = emptyList<Long>()
            var shape = emptyList<Long>()
            feature.each { field, v ->
                if (field == 2) tags = v.inner().numbers() else if (field == 4) shape = v.inner().numbers()
            }
            val said = HashMap<String, Any?>()
            for (i in 0 until tags.size - 1 step 2) said[keys[tags[i].toInt()]] = values[tags[i + 1].toInt()]
            val shut = said["road_closure"] == true
            val kmh = said["traffic_level"] as? Double ?: if (shut) 0.0 else continue
            if (!kmh.isFinite() || kmh < 0 || kmh > 250) continue
            for (line in lines(shape)) out.add(FlowLine(line.map { (x, y) -> tile.at(x / extent, y / extent) }, kmh, said["road_category"] == "motorway", shut))
        }
    }

    private fun lines(shape: List<Long>): List<List<Pair<Long, Long>>> {
        val out = ArrayList<ArrayList<Pair<Long, Long>>>()
        var x = 0L
        var y = 0L
        var i = 0
        while (i < shape.size) {
            val head = shape[i++]
            val what = (head and 7).toInt()
            if (what == 7) continue
            require(what == 1 || what == 2)
            repeat((head ushr 3).toInt()) {
                x += signed(shape[i])
                y += signed(shape[i + 1])
                i += 2
                if (what == 1) out.add(ArrayList())
                out.last().add(x to y)
            }
        }
        return out.filter { it.size > 1 }
    }
}

/** The lines of one tile, quick to search. */
internal class FlowGrid(lines: List<FlowLine>) {
    private class Piece(val a: LatLon, val b: LatLon, val headingDeg: Int, val of: FlowLine)

    private val cells = HashMap<Long, ArrayList<Piece>>()

    init {
        for (line in lines) for ((a, b) in line.points.zipWithNext()) {
            if (a == b) continue
            val piece = Piece(a, b, Flat.heading(a, b), line)
            val steps = 1 + (Flat.metres(a, b) / 50).toInt()
            val into = HashSet<Long>()
            for (i in 0..steps) into.add(cell(Flat.along(a, b, i.toDouble() / steps)))
            for (c in into) cells.getOrPut(c) { ArrayList(4) }.add(piece)
        }
    }

    /** The one line that this place on a road, driven towards [headingDeg], lies on. Null: none, or two that say different things. */
    fun at(p: LatLon, headingDeg: Int, motorway: Boolean, ramp: Boolean): FlowLine? {
        val near = ArrayList<Pair<Double, FlowLine>>()
        for (y in -1..1) for (x in -1..1) for (piece in cells[cell(p, y, x)].orEmpty()) {
            if (abs((piece.headingDeg - headingDeg + 540) % 360 - 180) > TURNED) continue
            // Beside a motorway run slip roads, and other roads run under and over it.
            if (!motorway && piece.of.motorway && !ramp) continue
            val off = Flat.nearestOn(p, piece.a, piece.b).second
            if (off <= FAR_M) near.add(off to piece.of)
        }
        val fits = if (motorway && !ramp && near.any { it.second.motorway }) near.filter { it.second.motorway } else near
        val (off, best) = fits.minByOrNull { it.first } ?: return null
        return best.takeIf { fits.none { (o, l) -> o - off < CLOSE_M && (abs(l.kmh - best.kmh) > DIFFERENT_KMH || l.shut != best.shut) } }
    }

    private fun cell(p: LatLon, y: Int = 0, x: Int = 0) =
        (floor(p.lat * 1100).toLong() + y shl 32) or ((floor(p.lon * 700).toLong() + x) and 0xffffffffL)

    private companion object {
        const val FAR_M = 15.0
        const val TURNED = 30
        /** Two lines this close to each other: it can't be told which one it is. */
        const val CLOSE_M = 4.0
        const val DIFFERENT_KMH = 15.0
    }
}

/**
 * How fast traffic moves now, from TomTom, with the user's own key. What is received is kept in memory only, and no
 * longer than TomTom says (at present a minute). Only the number of requests is stored.
 */
class FlowSpeeds(private val counter: File, private val http: Http, private val keys: KeyVault, private val schedule: Schedule, private val threads: ExecutorService) {
    private class Kept(val grid: FlowGrid, val until: Instant)

    private val kept = ConcurrentHashMap<FlowTile, Kept>()
    private val coming = ConcurrentHashMap<FlowTile, Future<*>>()
    private var month = ""
    private var count = 0

    init {
        try {
            if (counter.exists()) JSONObject(counter.readText()).let {
                month = it.getString("month")
                count = it.getInt("count")
            }
        } catch (e: IOException) {
            // Counted afresh.
        } catch (e: JSONException) {
            // The same.
        }
    }

    val status: SourceStatus get() = schedule.status(ID)
    /** Is there a key? Reading it is slow, so it is remembered. */
    val ready: Boolean get() = hasKey ?: (keys[KeyName.TOMTOM] != null).also { hasKey = it }
    @Volatile private var hasKey: Boolean? = null

    fun newKey() {
        hasKey = null
        kept.clear()
        schedule.reset(ID)
    }

    /** Requests this month, by this device. TomTom counts by the month in UTC, as far as is known. */
    @Synchronized
    fun asked(now: Instant): Int = if (month == monthOf(now)) count else 0

    @Synchronized
    private fun mayAsk(now: Instant): Boolean {
        if (month != monthOf(now)) {
            month = monthOf(now)
            count = 0
        }
        if (count >= MOST) return false
        count++
        return true
    }

    private fun monthOf(now: Instant) = now.atZone(ZoneOffset.UTC).let { "%d-%02d".format(java.util.Locale.ROOT, it.year, it.monthValue) }

    @Synchronized
    private fun saveCount() {
        try {
            counter.replaceWith(JSONObject().put("month", month).put("count", count).toString())
        } catch (e: IOException) {
            // Written again with the next.
        }
    }

    /**
     * km/h by [Edge.id] for the roads that have a speed for certain; [SHUT_KMH] where the road is shut. Waits at most [waitMs] for
     * what isn't here yet. Not for the main thread. [keepGoing] may throw, to stop the wait.
     */
    fun on(edges: List<Edge>, now: Instant, waitMs: Long, keepGoing: () -> Unit = {}): Map<Long, Double> {
        val roads = edges.filter { it.use in ROADS && it.line.size > 1 }
        val samples = roads.associateWith { samples(it.line) }
        // In the order they are driven: the nearest first, should the time or the allowance run out.
        val tiles = LinkedHashSet<FlowTile>()
        for (s in samples.values) for (p in s) tiles.add(FlowTile.of(p.at))
        kept.values.removeAll { it.until <= now }
        val missing = tiles.filter { !kept.containsKey(it) }
        if (missing.isNotEmpty() && waitMs > 0 && schedule.due(ID, Duration.ZERO, now)) fetch(missing, now, waitMs, keepGoing)
        val out = HashMap<Long, Double>()
        for ((e, s) in samples) speed(e, s)?.let { out[e.id] = it }
        return out
    }

    private fun fetch(tiles: List<FlowTile>, now: Instant, waitMs: Long, keepGoing: () -> Unit) {
        val key = keys[KeyName.TOMTOM] ?: return
        val jobs = tiles.map { t -> coming.computeIfAbsent(t) { threads.submit { get(t, key, now) } } }
        val stop = System.nanoTime() + waitMs * 1_000_000
        try {
            for (j in jobs) while (true) {
                keepGoing()
                val left = stop - System.nanoTime()
                if (left <= 0) return
                try {
                    j.get(minOf(left, 100_000_000), TimeUnit.NANOSECONDS)
                    break
                } catch (e: TimeoutException) {
                    // Round again: something more urgent may have come up.
                } catch (e: ExecutionException) {
                    break
                } catch (e: java.util.concurrent.CancellationException) {
                    break
                }
            }
        } finally {
            // What hasn't begun would come too late, and only use up the allowance.
            for (t in tiles) coming.remove(t)?.cancel(false)
            saveCount()
        }
    }

    private fun get(t: FlowTile, key: Secret, now: Instant) {
        // After one failure the rest needn't be tried.
        if (!schedule.due(ID, Duration.ZERO, now) || !mayAsk(now)) return
        try {
            val answer = http.get(Request(ADDRESS + "${FlowTile.ZOOM}/${t.x}/${t.y}.pbf?tags=$TAGS&key=${java.net.URLEncoder.encode(key.reveal(), "UTF-8")}", maxBytes = 4L shl 20, keyed = true))
            kept[t] = Kept(FlowGrid(FlowReader.read(answer.body, t)), now.plus(life(answer, now)))
            if (status.lastGood?.let { Duration.between(it, now) < Duration.ofSeconds(20) && status.failures == 0 } != true) schedule.good(ID, now)
        } catch (e: OnlineError) {
            // Nothing there: open sea, or no traffic known.
            if (e.kind == OnlineError.Kind.NOT_FOUND) kept[t] = Kept(FlowGrid(emptyList()), now.plus(LEAST)) else fail(e, now)
        } catch (e: RuntimeException) {
            fail(OnlineError(OnlineError.Kind.BAD_DATA), now)
        }
    }

    /** Six at once can fail together: that is one failure. */
    @Synchronized
    private fun fail(e: OnlineError, now: Instant) {
        if (schedule.due(ID, Duration.ZERO, now)) schedule.failed(ID, e, now)
    }

    private fun life(a: Answer, now: Instant): Duration {
        val seconds = Regex("max-age=(\\d{1,6})").find(a.header("cache-control").orEmpty())?.groupValues?.get(1)?.toLong()
        val said = seconds?.let { Duration.ofSeconds(it) } ?: try {
            a.header("expires")?.let { Duration.between(now, ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()) }
        } catch (e: DateTimeParseException) {
            null
        }
        // The device's clock may be wrong.
        return (said ?: LEAST).coerceIn(Duration.ofSeconds(10), Duration.ofMinutes(5))
    }

    /** For a "Test" button: null when it works, otherwise what is wrong. One request, for the middle of London. */
    fun test(now: Instant): String? {
        schedule.reset(ID)
        val key = keys[KeyName.TOMTOM] ?: return OnlineError.Kind.NO_KEY.words
        if (asked(now) >= MOST) return "This month's requests are used up"
        get(FlowTile.of(LatLon(51.507, -0.128)), key, now)
        saveCount()
        return schedule.status(ID).problem?.words
    }

    private class Sample(val at: LatLon, val headingDeg: Int, val metres: Double)

    private fun samples(line: List<LatLon>): List<Sample> = line.zipWithNext().flatMap { (a, b) ->
        val length = Flat.metres(a, b)
        if (length < 0.5) return@flatMap emptyList()
        val n = maxOf(1, Math.round(length / STEP_M).toInt())
        val heading = Flat.heading(a, b)
        List(n) { Sample(Flat.along(a, b, (it + 0.5) / n), heading, length / n) }
    }

    /** Null unless most of the road clearly has one: a speed on the wrong road is worse than none. */
    private fun speed(e: Edge, samples: List<Sample>): Double? {
        var all = 0.0
        var known = 0.0
        var hours = 0.0
        var shut = 0.0
        for (s in samples) {
            all += s.metres
            val line = kept[FlowTile.of(s.at)]?.grid?.at(s.at, s.headingDeg, e.roadClass == "motorway", e.use == "ramp") ?: continue
            known += s.metres
            hours += s.metres / maxOf(SHUT_KMH, line.kmh)
            if (line.shut) shut += s.metres
        }
        if (all == 0.0 || known < MOST_OF_IT * all) return null
        return if (shut > known / 2) SHUT_KMH else known / hours
    }

    companion object {
        const val ID = "tomtom"
        const val REGISTER = "https://developer.tomtom.com"
        const val CREDIT = "Traffic speeds © TomTom"
        /** Requests a month: nine tenths of what TomTom gives free with each key (200,000 in December 2026). */
        const val MOST = 180_000
        /** A road TomTom calls shut: hardly ever taken, but never the reason for having no route. */
        internal const val SHUT_KMH = 3.0
        private const val ADDRESS = "https://api.tomtom.com/traffic/map/4/tile/flow/absolute/"
        private const val TAGS = "%5Broad_category,traffic_level,road_closure%5D"
        private val LEAST: Duration = Duration.ofMinutes(1)
        private const val STEP_M = 30.0
        private const val MOST_OF_IT = 0.7
        private val ROADS = setOf("road", "ramp", "turn_channel")
    }
}
