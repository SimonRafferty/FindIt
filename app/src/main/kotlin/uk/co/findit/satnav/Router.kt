package uk.co.findit.satnav

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.valhalla.valhalla.Valhalla
import com.valhalla.valhalla.ValhallaException
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONArray
import org.json.JSONObject
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.core.Edge
import uk.co.findit.satnav.core.EitherPlanner
import uk.co.findit.satnav.core.EngineError
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.ClosestPoint
import uk.co.findit.satnav.core.Trip
import uk.co.findit.satnav.core.Route
import uk.co.findit.satnav.core.Review
import uk.co.findit.satnav.core.Requests
import uk.co.findit.satnav.core.PathPlanner
import uk.co.findit.satnav.core.PlanResult
import uk.co.findit.satnav.core.Place
import uk.co.findit.satnav.core.LimitedEngine
import uk.co.findit.satnav.core.LaneTrips
import uk.co.findit.satnav.core.InForce
import uk.co.findit.satnav.core.LivePlanner
import uk.co.findit.satnav.core.LiveRules
import uk.co.findit.satnav.core.LiveSource
import uk.co.findit.satnav.core.Look
import uk.co.findit.satnav.core.OrderFile
import uk.co.findit.satnav.core.RoadSign
import uk.co.findit.satnav.core.RoadView
import uk.co.findit.satnav.core.WorkLimit
import uk.co.findit.satnav.core.RoadAnswer
import uk.co.findit.satnav.core.RoadCheck
import uk.co.findit.satnav.core.RoadWay
import uk.co.findit.satnav.core.RouteEngine
import uk.co.findit.satnav.core.RouteOptions
import uk.co.findit.satnav.core.RoutePlanner
import uk.co.findit.satnav.core.RoutingRefused
import uk.co.findit.satnav.core.RoutingRules
import uk.co.findit.satnav.core.SlowStretch
import uk.co.findit.satnav.core.SpeedSource
import uk.co.findit.satnav.core.TileRules
import uk.co.findit.satnav.core.TripPlanner
import uk.co.findit.satnav.core.Vehicle
import uk.co.findit.satnav.core.VehicleFigures
import uk.co.findit.satnav.core.ZonePlanner
import uk.co.findit.satnav.online.FlowSpeeds
import uk.co.findit.satnav.online.LiveRoads
import uk.co.findit.satnav.online.LiveTraffic
import uk.co.findit.satnav.online.RoadPlacer
import uk.co.findit.satnav.zones.ZoneAdvice
import uk.co.findit.satnav.zones.ZoneBook

/**
 * The routing engine on its own thread, with the closures and orders that go with it.
 * [traffic]: what the device already has from the internet; null while there is nothing to use.
 */
class Router(
    private val data: MapData, private val configDir: File, private val today: () -> LocalDate,
    private val traffic: () -> LiveTraffic?, private val utcNow: () -> Instant,
    /** Measured traffic; null while there is no key, or no connection. */
    private val flow: () -> FlowSpeeds? = { null },
    /** There was no time to look at every live closure near a route: look again soon. */
    private val onUnfinished: () -> Unit = {},
    /** The road ahead has been looked at, for whoever asked with [watch]. Called on the routing thread. */
    private val onView: (Look, RoadView) -> Unit = { _, _ -> },
) {
    // The engine needs a deep stack, and must only be used by one thread at a time.
    private val thread = Executors.newSingleThreadExecutor { Thread(null, it, "routing", 16L shl 20) }.asCoroutineDispatcher()
    private var engine: Valhalla? = null
    private var rules: RoutingRules? = null
    /** The map build of the tiles, when the list of split ways that belongs to it is there too. */
    private var build: String? = null
    /** Requests that are waiting for the engine, or using it. */
    private val wanted = AtomicInteger()
    private var unfinished = false
    /** The day the age of the closures was last judged for. */
    private var judgedOn: LocalDate? = null

    /** What there is, and what couldn't be checked: always shown, never taken for granted. */
    class Closures(val text: String, val messages: List<String>)

    var closures by mutableStateOf<Closures?>(null)
        private set

    /** Routes tried so far for the present request: many, where closed or restricted roads are in the way. */
    var tries by mutableIntStateOf(0)
        private set

    private val calls = object : RouteEngine {
        override fun route(request: String) = call { it.routeRaw(request) }
        override fun traceAttributes(request: String) = call { it.traceAttributesRaw(request) }
        override fun matrix(request: String) = call { it.matrixRaw(request) }

        private fun call(use: (Valhalla) -> String): String {
            val answer = try {
                use(engine!!)
            } catch (e: ValhallaException) {
                throw EngineError(codeOf(e.message.orEmpty()), e.message.orEmpty())
            }
            // An error can also come back as an ordinary answer.
            if (answer.startsWith("{\"code\"") || answer.startsWith("{\"error")) {
                val o = JSONObject(answer)
                throw EngineError(o.optInt("code", o.optInt("error_code")), answer.take(200))
            }
            return answer
        }
    }

    private fun codeOf(text: String): Int =
        Regex("\\b(1[0-9]{2}|2[0-9]{2}|3[0-9]{2}|4[0-9]{2}|5[0-9]{2})\\b").find(text)?.value?.toInt()
            ?: if ("No path" in text) 442 else if ("No suitable edges" in text) 171 else 0

    /**
     * What one request may cost at most, however hard it is. [extraMs]: the part of it for what only makes a good route
     * better. The 47 reference trips take at most a few dozen calls each.
     */
    enum class Budget(val ms: Long, val calls: Int, val extraMs: Long) {
        PLAN(120_000, 2_000, 10_000),
        /** The driver is waiting for it on the road. */
        ON_THE_WAY(60_000, 600, 10_000),
        /** Unseen, for something better than the route being followed. */
        BETTER(30_000, 400, 10_000),
        /** Several car parks, each shown as soon as it is found. */
        PARKING(300_000, 5_000, 10_000);

        companion object {
            const val MOST_PATIENCE = 4
        }
    }

    /** Set while the vehicle drives without a route that leads it: then the road ahead is looked at every few seconds, also in the middle of other work. */
    @Volatile
    var watch: Look? = null
    /** The last look that told anything. */
    @Volatile
    var seen: Pair<Look, RoadView>? = null
        private set
    /** When that was. */
    @Volatile
    var seenAt = 0L
        private set
    @Volatile
    private var lookAt = 0L
    /** Calls to the engine for the last request. */
    @Volatile
    var spent = 0
        private set

    val lookIsDue: Boolean get() = watch != null && hasRoads && SystemClock.elapsedRealtime() >= lookAt

    /** Only looks along the road ahead, when that is due. With [now] the next work begins with it. */
    suspend fun look() = plan(Budget.ON_THE_WAY) { }
    fun lookFirst() {
        lookAt = 0
    }

    private fun glance(planner: TripPlanner, rules: RoutingRules, limit: WorkLimit) {
        val look = watch ?: return
        if (!lookIsDue) return
        val began = SystemClock.elapsedRealtime()
        val before = rules.live
        limit.aside {
            try {
                planner.ahead(look)?.let {
                    if (it.problems.isNotEmpty()) Log.i(TAG, "Ahead, seen in ${SystemClock.elapsedRealtime() - began} ms: " + it.problems.joinToString { p -> "${p.kind} ${p.metres.toInt()} m" })
                    seen = look to it
                    seenAt = SystemClock.elapsedRealtime()
                    onView(look, it)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "The road ahead can't be looked at", e)
            } finally {
                rules.live = before
            }
        }
        // On a slow device the route must not wait for it all the time.
        val now = SystemClock.elapsedRealtime()
        lookAt = now + maxOf(LOOK_MS, 4 * (now - began))
    }

    /**
     * Runs [work] on the routing thread. Cancelling the coroutine stops it at the next engine call. [patience]: that many
     * times the usual time and calls, for a device or a trip that has shown to need more; never more than [Budget.MOST_PATIENCE].
     */
    suspend fun <T> plan(budget: Budget = Budget.PLAN, patience: Int = 1, traffic: Long = if (budget == Budget.PLAN) FLOW_MINUTES else FLOW_DRIVING, work: (TripPlanner) -> T): T {
        wanted.incrementAndGet()
        try {
            return planned(budget, patience, traffic, work)
        } finally {
            wanted.decrementAndGet()
        }
    }

    private suspend fun <T> planned(budget: Budget, patience: Int, traffic: Long, work: (TripPlanner) -> T): T = withContext(thread) {
        val job = currentCoroutineContext()
        job.ensureActive()
        val limit = WorkLimit()
        try {
            tries = 0
            unfinished = false
            // Without the maps a lane can still be followed.
            if (data.folder(DataPart.ROUTING) == null) return@withContext work(LaneTrips(NoRoads))
            val rules = open()
            patience.coerceIn(1, Budget.MOST_PATIENCE).let { limit.begin(budget.ms * it, budget.calls * it, budget.extraMs) }
            val engine = LimitedEngine(calls, limit)
            var live: TripPlanner? = null
            val planner = RoutePlanner(engine, rules) {
                job.ensureActive()
                tries++
                live?.let { glance(it, rules, limit) }
            }
            // On the way what isn't placed yet can wait for the next look.
            val roads = LivePlanner(planner, rules, limit, speeds(budget, traffic) { job.ensureActive() }, source(rules, engine, if (budget == Budget.ON_THE_WAY) 1 else 4) { job.ensureActive() })
            live = roads
            glance(roads, rules, limit)
            work(LaneTrips(EitherPlanner(ZonePlanner(roads, zones(), limit), PathPlanner(engine, rules.splits) { job.ensureActive() }))).also { if (unfinished) onUnfinished() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RoutingRefused) {
            throw e
        } catch (e: EngineError) {
            Log.w(TAG, "Routing failed", e)
            throw RoutingRefused("The routing engine failed (${e.code}), so there is no route.")
        } catch (e: Exception) {
            // Not only RuntimeException: Android's JSONException isn't one. An answer that can't be understood can't be checked either.
            Log.e(TAG, "Routing went wrong", e)
            throw RoutingRefused("Something went wrong while working out the route, so there is no route.")
        } finally {
            spent = limit.calls
        }
    }

    private var zoneRules: ZoneAdvice? = null

    /** On the routing thread only. Null: there is no zone data here, which is said with every route. */
    private fun zones(): ZoneAdvice? {
        zoneRules?.let { return it }
        val file = data.folder(DataPart.ZONES)?.let { File(it, MapData.ZONES) } ?: return null
        val began = System.nanoTime()
        // A damaged file gives a book that says so.
        val book = ZoneBook.load(file)
        Log.i(TAG, "Zones: ${book.schemes.size} in ${(System.nanoTime() - began) / 1_000_000} ms ${book.fault}")
        zoneCredits = book.attribution
        return ZoneAdvice(book).also { zoneRules = it }
    }

    var zoneCredits by mutableStateOf(emptyList<String>())
        private set

    /** The zones to tint on the map. */
    suspend fun tints(vehicle: Vehicle, local: LocalDateTime): List<ZoneAdvice.Tint> = withContext(thread) {
        try {
            if (!vehicle.baseType.motor) emptyList() else zones()?.tints(vehicle, local).orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Zones can't be drawn", e)
            emptyList()
        }
    }

    suspend fun reloadZones() = withContext(thread) { zoneRules = null }
    suspend fun zonesOpen(): Boolean = withContext(thread) { zones()?.message == null }

    val hasRoads: Boolean get() = data.folder(DataPart.ROUTING) != null

    /** For matching lines to the map, which says nothing about who may drive there. Null: there are no roads, or it failed. */
    suspend fun <T> onEngine(work: (RouteEngine) -> T): T? = withContext(thread) {
        if (!hasRoads) return@withContext null
        val job = currentCoroutineContext()
        job.ensureActive()
        try {
            open()
            work(calls)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Matching to the map failed", e)
            null
        }
    }

    /** Rough driving seconds and metres from every place in one list to every one in the other, for planning a tour. Null: no way. */
    suspend fun times(from: List<LatLon>, to: List<LatLon>, figures: VehicleFigures): List<List<Pair<Double, Double>?>>? = onEngine { engine ->
        fun places(p: List<LatLon>) = JSONArray(p.map { Requests.point(it).put("search_filter", JSONObject().put("exclude_restricted", true)) })
        val answer = engine.matrix(
            JSONObject().put("sources", places(from)).put("targets", places(to)).put("costing", figures.costing)
                .put("costing_options", Requests.costingOptions(figures)).put("units", "kilometers").toString(),
        )
        val rows = JSONObject(answer).getJSONArray("sources_to_targets")
        from.indices.map { i -> rows.getJSONArray(i).let { row -> to.indices.map { k -> row.optJSONObject(k)?.takeIf { !it.isNull("time") && !it.isNull("distance") }?.let { it.getDouble("time") to it.getDouble("distance") * 1000 } } } }
    }

    /**
     * Road distances to a few [places], for the Nearest-4 list. Null: not now, because a route is being worked out or the
     * roads aren't open yet. The table can't be told of closures and orders. [anyBefore]: from here another place could be reached.
     */
    suspend fun roads(from: LatLon, heading: Double?, places: List<LatLon>, figures: VehicleFigures, options: RouteOptions, anyBefore: Boolean): Map<LatLon, RoadAnswer>? = withContext(thread) {
        fun failed() = places.associateWith { RoadAnswer.Failed(from, SystemClock.elapsedRealtime()) }
        if (!hasRoads) return@withContext failed()
        if (engine == null || rules == null || wanted.get() > 0) return@withContext null
        var gaveUp = false
        val found = RoadCheck.answers(places, from, SystemClock.elapsedRealtime(), anyBefore) { asked, wide ->
            if (wanted.get() > 0) {
                gaveUp = true
                return@answers null
            }
            try {
                val end = { p: LatLon -> Requests.point(p).put("search_filter", JSONObject().put("exclude_restricted", true)) }
                // The start may be cut off as well (a car park whose way out isn't mapped): that mustn't be held against the places.
                val start = end(from).apply { if (wide) put("radius", WIDE_M) else heading?.let { put("heading", ((it % 360 + 360) % 360).toInt()).put("heading_tolerance", 45) } }
                val answer = calls.matrix(
                    JSONObject().put("sources", JSONArray(listOf(start)))
                        .put("targets", JSONArray(asked.map { p -> end(p).apply { if (wide) put("radius", WIDE_M) } }))
                        .put("costing", figures.costing).put("costing_options", Requests.costingOptions(figures, options)).put("units", "kilometers").toString(),
                )
                val row = JSONObject(answer).getJSONArray("sources_to_targets").getJSONArray(0)
                asked.indices.map { i -> row.getJSONObject(i).takeIf { !it.isNull("time") && !it.isNull("distance") }?.let { RoadWay(it.getDouble("distance") * 1000, it.getDouble("time")) } }
            } catch (e: EngineError) {
                // "No road near" can mean one of them only; nothing is made of it.
                Log.i(TAG, "Road distances failed (${e.code})")
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { // the engine's library, too, on a damaged tile
                Log.w(TAG, "Road distances failed", e)
                null
            }
        }
        found.takeIf { !gaveUp }
    }

    /** Speeds measured just now. The only thing here that waits for the internet, and the less the more urgent the route is. */
    private fun speeds(budget: Budget, minutes: Long, keepGoing: () -> Unit): SpeedSource? {
        val flow = flow() ?: return null
        val until = SystemClock.elapsedRealtime() + if (budget == Budget.ON_THE_WAY) FLOW_SOON_MS else FLOW_MS
        return object : SpeedSource {
            override fun until(): LocalDateTime = LocalDateTime.ofInstant(utcNow(), LONDON).plusMinutes(minutes)
            // One wait for the whole request, however many routes are tried.
            override fun on(edges: List<Edge>) = flow.on(edges, utcNow(), maxOf(0, until - SystemClock.elapsedRealtime()), keepGoing)
        }
    }

    /** Live closures and slow roads on these very tiles. Nothing here waits for the internet. */
    private fun source(rules: RoutingRules, engine: RouteEngine, more: Int, keepGoing: () -> Unit): LiveSource? {
        val live = traffic() ?: return null
        val tiles = build ?: return null
        val placer = RoadPlacer(engine, rules.splits)
        return LiveSource { routes ->
            var found = live.near(routes, placer, tiles, utcNow())
            // Placing is done once for each closure; the first time near a city it can take a few rounds.
            for (i in 1..more) if (!found.complete) {
                keepGoing()
                found = live.near(routes, placer, tiles, utcNow())
            }
            unfinished = !found.complete
            rulesFrom(found)
        }
    }

    private fun rulesFrom(found: LiveRoads): LiveRules? {
        val slow = found.slow.flatMap { s -> s.pieces.map { SlowStretch(it.at, it.headingDeg, it.dirs, it.line, s.factor, activeAt = s::activeAt) } }
        return if (found.closures == null && slow.isEmpty()) null else LiveRules(found.closures, slow)
    }

    /** Lines to draw on the map: closed now to this vehicle, and passable but slower. */
    class Roads(
        val closed: List<List<LatLon>>, val slow: List<List<LatLon>>,
        /** False: there wasn't time for all of them. Ask again. */
        val complete: Boolean,
    )

    /** What is closed or slow inside a box of south, west, north, east. Null while the road data isn't open yet. */
    suspend fun closedIn(box: DoubleArray, figures: VehicleFigures, local: LocalDateTime): Roads? = withContext(thread) {
        val rules = rules?.takeIf { engine != null && wanted.get() == 0 } ?: return@withContext null
        val before = rules.live
        try {
            // A line up and down the box is near everything in it.
            val rows = maxOf(1, Math.ceil((box[2] - box[0]) / 0.02).toInt())
            val sweep = (0..rows).flatMap { i ->
                val lat = box[0] + (box[2] - box[0]) * i / rows
                listOf(LatLon(lat, box[1]), LatLon(lat, box[3])).let { if (i % 2 == 0) it else it.reversed() }
            }
            val live = traffic()
            // A picture must never keep a route waiting: a moment's work, and the rest next time.
            val found = build?.let { live?.near(listOf(sweep), RoadPlacer(calls, rules.splits), it, utcNow(), DRAW_MS) { wanted.get() > 0 } }
            rules.live = found?.let { rulesFrom(it) }
            Roads(rules.closedIn(box, figures, local), rules.live?.slow.orEmpty().filter { it.activeAt(local) }.map { it.line }, found?.complete != false)
        } catch (e: Exception) {
            Log.w(TAG, "Closures can't be drawn", e)
            null
        } finally {
            rules.live = before
        }
    }

    /** Limits to draw that aren't in the map tiles. Null while the road data isn't open yet, or a route is being worked out. */
    suspend fun signsIn(box: DoubleArray, figures: VehicleFigures, local: LocalDateTime): List<RoadSign>? = withContext(thread) {
        rules?.takeIf { wanted.get() == 0 }?.signsIn(box, figures, local)
    }

    /** New data has just been put in: can it be opened? */
    suspend fun opens(): Boolean = withContext(thread) {
        try {
            open()
            true
        } catch (e: RoutingRefused) {
            false
        }
    }

    /** Opens everything ahead of the first request, which is otherwise slower. */
    suspend fun warmUp() = withContext(thread) {
        try {
            open()
        } catch (e: RoutingRefused) {
            // Said again when a route is asked for.
        }
        Unit
    }

    /** New routing data or closures: opened afresh at the next request. */
    suspend fun reload() = withContext(thread) {
        engine?.close()
        engine = null
        rules = null
        closures = null
    }

    /**
     * Throws if there are no roads to plan on. Anything else that is missing, damaged or old is no
     * reason to refuse: the driver is told what couldn't be checked, with every route.
     */
    private fun open(): RoutingRules {
        val today = today()
        rules?.takeIf { engine != null }?.let {
            if (today != judgedOn) judge(it, today)
            return it
        }
        try {
            return read(today).also { judge(it, today) }
        } catch (e: RoutingRefused) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "The road data can't be read", e)
            throw RoutingRefused(TileRules.DAMAGED)
        }
    }

    private fun judge(rules: RoutingRules, today: LocalDate) {
        rules.setToday(today)
        judgedOn = today
        this.rules = rules
        closures = Closures(
            "$counted England only.",
            // The date is always there to be seen; when it is old, a message already gives it.
            rules.messages.all + listOfNotNull(newest?.takeIf { rules.messages.ages.isEmpty() }?.let { "Newest order: ${it.format(DAY)}" }),
        )
    }

    private var counted = ""
    private var newest: LocalDate? = null

    private fun read(today: LocalDate): RoutingRules {
        val roads = data.folder(DataPart.ROUTING) ?: throw RoutingRefused("There is no road data. Import it in Settings, Import and share.")
        val orders = data.folder(DataPart.CLOSURES)
        val began = System.nanoTime()
        try {
            if (engine == null) engine = Valhalla(writeConfig(roads))
        } catch (e: Exception) {
            Log.w(TAG, "The routing engine can't open its data", e)
            throw RoutingRefused(TileRules.DAMAGED)
        }
        val tiles = json(File(roads, "tiles.json"))?.optString("osm_build")?.takeIf { it.isNotEmpty() }
        val splits = json(File(roads, "way-splits.json"))?.let { o ->
            HashMap<Long, Long>(o.length() * 2).apply { for (k in o.keys()) put(k.toLong(), o.getLong(k)) }
        }
        build = tiles.takeIf { splits != null }
        fun order(name: String) = OrderFile.read(name.removeSuffix(".gz"), today) {
            MapData.gunzip(File(orders ?: throw FileNotFoundException(), name))
        }
        val closed = order(MapData.CLOSURES)
        val limits = order(MapData.ORDERS)
        val opened = RoutingRules(
            closed, limits, order(MapData.UNPLACED), order(MapData.UNPLACED_ORDERS),
            OrderFile.read("warnings.json", today, dated = false) { File(roads, "warnings.json").bufferedReader() },
            tiles, splits,
            TileRules { level, tile ->
                File(roads, "tiles/" + TileRules.path(level, tile)).takeIf { it.isFile }?.let { GZIPInputStream(FileInputStream(it), 1 shl 16) }
            },
        )
        Log.i(TAG, "Routing opened in ${(System.nanoTime() - began) / 1_000_000} ms: ${closed.records.size + limits.records.size} records, ${opened.messages.all}")
        counted = "${closed.records.size} closures, ${limits.records.size} timed bans and limits."
        newest = closed.newest
        return opened
    }

    /** Null when it is missing or damaged. */
    private fun json(file: File): JSONObject? = try {
        JSONObject(file.readText())
    } catch (e: IOException) {
        null
    } catch (e: JSONException) {
        null
    }

    private fun writeConfig(roads: File): String {
        val config = JSONObject(File(roads, "valhalla.android.json").readText())
        config.getJSONObject("mjolnir").apply {
            remove("tile_extract") // it would be used instead of the folder
            put("tile_dir", File(roads, "tiles").path)
            // Unpacked tiles live in ordinary memory: drop the oldest beyond this.
            put("max_cache_size", CACHE_BYTES).put("use_lru_mem_cache", true)
        }
        // Every route is checked road by road from end to end, however long it is.
        config.getJSONObject("service_limits").getJSONObject("trace").put("max_distance", 5e6).put("max_shape", 750_000)
        return File(configDir, "valhalla.json").apply { writeText(config.toString()) }.path
    }

    /** Before the maps have arrived: lanes only. */
    private object NoRoads : TripPlanner {
        override fun plan(trip: Trip): PlanResult = throw RoutingRefused("There is no road data. Import it in Settings, Import and share.")
        override fun nowInForce(trip: Trip, route: Route, alongM: Double, nextStop: Int, known: Set<String>): InForce? = null
        override fun ahead(look: Look): RoadView? = null
        override fun review(trip: Trip, current: PlanResult.Planned, alongM: Double, nextStop: Int) = Review(current.route, null, 0.0)
        override fun closest(trip: Trip, failed: PlanResult.Unreachable, streets: (LatLon, Double) -> List<Place>): ClosestPoint? = null
    }

    companion object {
        /** So much of a new route is looked at for traffic. Farther ahead, today's queue may be gone. */
        const val FLOW_MINUTES = 60L
        private const val TAG = "FindIt"
        private const val DRAW_MS = 200L
        /** Longest wait for measured speeds: in all for one request, and when the driver is waiting on the road. */
        private const val FLOW_MS = 6_000L
        private const val FLOW_SOON_MS = 1_500L
        /** On the way only what is reached soon. */
        const val FLOW_DRIVING = 30L
        private val LONDON: java.time.ZoneId = java.time.ZoneId.of("Europe/London")
        /** So near to a place any road will do, as for a route: RoutePlanner.ISOLATED_M. */
        private const val WIDE_M = 400
        private const val LOOK_MS = 4_000L
        private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK)
        private const val CACHE_BYTES = 128L shl 20
    }
}
