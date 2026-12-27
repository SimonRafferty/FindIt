package uk.co.findit.satnav.online

import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.floor
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.OrderFile
import uk.co.findit.satnav.core.Period
import uk.co.findit.satnav.core.Polyline

/** A stretch with lanes shut: passable, but slower. Never keeps a route away for good. */
class SlowRoad(
    val text: String, val pieces: List<PlacedPiece>,
    /** How many times longer it takes, for the engine's `linear_cost_factors` and the arrival time. A rough guess: no source gives delays. */
    val factor: Double,
    private val periods: List<Period>,
) {
    fun activeAt(t: LocalDateTime): Boolean = periods.any { it.covers(t, 0) }
}

/** Live closures near a route, on our own roads. */
class LiveRoads(
    /** Closed roads, in the form the planner already uses. Null: none known. That never means "all clear". */
    val closures: OrderFile?,
    val slow: List<SlowRoad>,
    /** False: there was no time to look at everything. Ask again; what was done is remembered. */
    val complete: Boolean,
)

/**
 * Live closures and incidents. Fetching and using them are apart: [refresh] never has to finish
 * before a route is planned, and [near] only reads what is already on the device.
 */
class LiveTraffic(
    private val folder: File, private val http: Http, private val keys: KeyVault, private val schedule: Schedule,
    private val threads: ExecutorService, val feeds: List<Feed> = listOf(NationalHighways(), TrafficWales(), TfL()),
) {
    private val news = java.util.concurrent.ConcurrentHashMap<String, FeedNews>()
    private val busy = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val placed = HashMap<LiveItem, List<PlacedPiece>>()
    private var placedBuild: String? = null

    /** Ids of the sources the user has switched off: neither asked nor used. */
    @Volatile var off: Set<String> = emptySet()

    init {
        for (f in feeds) load(f)?.let { news[f.id] = it }
    }

    /**
     * Asks every source whose news is over [every] old, all at once, and waits at most [waitMs].
     * What arrives later is kept for next time. True: something new came in.
     */
    fun refresh(now: Instant, waitMs: Long = 5_000, every: Duration = EVERY): Boolean {
        val jobs = feeds.filter { f -> f.id !in off && (f.key == null || keys[f.key!!] != null) && schedule.due(f.id, every, now) && busy.add(f.id) }.map { f ->
            threads.submit<Boolean> {
                try {
                    fetch(f, now)
                } finally {
                    busy.remove(f.id)
                }
            }
        }
        val stop = System.nanoTime() + waitMs * 1_000_000
        var fresh = false
        for (j in jobs) {
            try {
                if (j.get(maxOf(0, stop - System.nanoTime()), TimeUnit.NANOSECONDS)) fresh = true
            } catch (e: java.util.concurrent.TimeoutException) {
                // It carries on by itself.
            } catch (e: java.util.concurrent.ExecutionException) {
                // Out of memory on a large answer, say. The last good news stays.
            }
        }
        return fresh
    }

    private fun fetch(f: Feed, now: Instant): Boolean = try {
        val got = f.fetch(http, f.key?.let { keys[it] }, now).withRestOf(news[f.id])
        news[f.id] = got
        schedule.good(f.id, now)
        save(f, got)
        true
    } catch (e: OnlineError) {
        schedule.failed(f.id, e, now)
        false
    } catch (e: RuntimeException) {
        // Whatever a feed sends, it must not stop the app. The last good news stays.
        schedule.failed(f.id, OnlineError(OnlineError.Kind.BAD_DATA), now)
        false
    }

    /** Not everything the source has could be fetched. */
    fun onlyPart(feed: Feed): Boolean = news[feed.id]?.complete == false

    /** Its key was changed: ask again at once. */
    fun newKey(feed: Feed) = schedule.reset(feed.id)

    /** For a "Test" button: null when it works, otherwise what is wrong. */
    fun test(feed: Feed, now: Instant): String? {
        schedule.reset(feed.id)
        fetch(feed, now)
        return schedule.status(feed.id).problem?.words
    }

    /**
     * Everything closed or slowed within about 2 km of these routes. Call it on the routing thread, with
     * [placer] made from the engine in use and [build] the tiles' own build; the engine is only asked about roads near the route. After a new
     * route has been planned with the result, ask again for that one. [stop]: something more urgent is waiting for the engine.
     */
    @Synchronized
    fun near(routes: List<List<LatLon>>, placer: RoadPlacer, build: String, now: Instant, mostMs: Long = 3_000, stop: () -> Boolean = { false }): LiveRoads {
        if (build != placedBuild) placed.clear()
        placedBuild = build
        val cells = HashSet<Long>()
        for ((a, b) in routes.flatMap { it.zipWithNext() }) {
            // Long straight roads have few points.
            val steps = 1 + (maxOf(Math.abs(a.lat - b.lat), Math.abs(a.lon - b.lon)) / CELL).toInt()
            for (i in 0..steps) around(LatLon(a.lat + (b.lat - a.lat) * i / steps, a.lon + (b.lon - a.lon) * i / steps), cells)
        }
        val current = news.filterKeys { it !in off }.values.flatMap { n -> n.items.map { it to n.asOf } }
        placed.keys.retainAll(current.mapTo(HashSet()) { it.first })
        val until = System.nanoTime() + mostMs * 1_000_000
        val records = ArrayList<JSONObject>()
        val slow = ArrayList<SlowRoad>()
        var complete = true
        for ((item, asOf) in current.sortedByDescending { it.first.closed }) {
            val periods = item.periods(asOf, now)
            if (periods.isEmpty() || item.points.none { cell(it) in cells }) continue
            val pieces = placed[item] ?: if (System.nanoTime() < until && !stop()) placer.place(item).also { placed[item] = it } else {
                complete = false
                continue
            }
            if (pieces.isEmpty()) continue // can't be placed for certain: left out and never shown
            if (item.closed) records.add(record(item, pieces, periods))
            else slow.add(SlowRoad(item.text, pieces, if (item.badlySlow) 2.0 else 1.3, periods.map { Period.parse(it) }))
        }
        return LiveRoads(if (records.isEmpty()) null else orderFile(records, build, now), slow, complete)
    }

    /** What to show in Settings: the source, and how it is doing. */
    fun status(feed: Feed): SourceStatus = schedule.status(feed.id)

    private fun save(f: Feed, n: FeedNews) {
        try {
            File(folder, "${f.id}.json").replaceWith(JSONObject().put("version", VERSION).put("asOf", n.asOf.epochSecond).put("complete", n.complete).put("items", JSONArray(n.items.map { it.toJson() })).toString())
        } catch (e: IOException) {
            // No room: the news is still in memory.
        }
    }

    private fun load(f: Feed): FeedNews? = try {
        val o = JSONObject(File(folder, "${f.id}.json").readText())
        if (o.optInt("version") != VERSION) null else FeedNews(o.getJSONArray("items").objects().map { LiveItem.fromJson(it) }, Instant.ofEpochSecond(o.getLong("asOf")), o.optBoolean("complete", true))
    } catch (e: IOException) {
        null
    } catch (e: JSONException) {
        null
    } catch (e: IndexOutOfBoundsException) {
        null // a damaged line
    }

    companion object {
        val EVERY: Duration = Duration.ofMinutes(5)
        /** The name in the header; not one of the files of the data package. */
        const val FILE = "live-closures.json"
        private const val VERSION = 1
        private const val CELL = 0.02

        private fun cell(p: LatLon, y: Int = 0, x: Int = 0) = (floor(p.lat / CELL).toLong() + y shl 32) or ((floor(p.lon / CELL).toLong() + x) and 0xffffffffL)
        private fun around(p: LatLon, into: HashSet<Long>) {
            for (y in -1..1) for (x in -1..1) into.add(cell(p, y, x))
        }

        /** One record of docs/ROUTING-DATA-CONTRACT.md. */
        internal fun record(item: LiveItem, pieces: List<PlacedPiece>, periods: List<JSONObject>): JSONObject {
            val all = pieces.flatMap { it.line }
            return JSONObject().put("id", "live:${item.source}:${item.id}").put("kind", "closure").put("src", item.source).put("text", item.text)
                .put("road", item.roads.firstOrNull()).put("applies", "any").put("periods", JSONArray(periods))
                .put("stretches", JSONArray(pieces.map { p -> JSONArray(listOf<Any>(p.way, p.at.lat, p.at.lon, p.headingDeg, p.dirs, uk.co.findit.satnav.core.Flat.length(p.line))) }))
                .put("shape", JSONArray(pieces.map { Polyline.encode(it.line, 1e5) }))
                .put("bbox", JSONArray(listOf(all.minOf { it.lat }, all.minOf { it.lon }, all.maxOf { it.lat }, all.maxOf { it.lon })))
        }

        /** Read by the planner's own reader, so nothing gets round its checks. Matched on these very tiles, so the build is theirs. */
        internal fun orderFile(records: List<JSONObject>, build: String, now: Instant): OrderFile {
            val head = JSONObject().put("schema", 1).put("file", FILE).put("osm_build", build).put("count", records.size).toString().dropLast(1) + ",\"records\":["
            val text = head + "\n" + records.joinToString(",\n") + "\n]}"
            return OrderFile.read(FILE, now.atZone(LONDON).toLocalDate(), dated = false) { text.reader().buffered() }
        }
    }
}
