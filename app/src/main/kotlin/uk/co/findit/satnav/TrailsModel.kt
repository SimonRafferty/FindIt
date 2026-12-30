package uk.co.findit.satnav

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import uk.co.findit.satnav.core.BoundingBox
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LaneWay
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.SearchDatabase
import uk.co.findit.satnav.core.Place
import uk.co.findit.satnav.core.RoutingRefused
import uk.co.findit.satnav.core.Units
import uk.co.findit.satnav.core.Vehicle
import uk.co.findit.satnav.core.VehicleFigures
import uk.co.findit.satnav.online.DeviceCopy
import uk.co.findit.satnav.trails.FoundLane
import uk.co.findit.satnav.trails.FoundTrails
import uk.co.findit.satnav.trails.ImportResult
import uk.co.findit.satnav.trails.ItemState
import uk.co.findit.satnav.trails.LaneCheck
import uk.co.findit.satnav.trails.LaneLimit
import uk.co.findit.satnav.trails.LanePiece
import uk.co.findit.satnav.trails.LanePieces
import uk.co.findit.satnav.trails.LaneVehicle
import uk.co.findit.satnav.trails.LinePart
import uk.co.findit.satnav.trails.MapPack
import uk.co.findit.satnav.trails.MyTrail
import uk.co.findit.satnav.trails.NotALaneFile
import uk.co.findit.satnav.trails.OrderBook
import uk.co.findit.satnav.trails.Parcel
import uk.co.findit.satnav.trails.RoadLook
import uk.co.findit.satnav.trails.RoadMatch
import uk.co.findit.satnav.trails.RoadMeeting
import uk.co.findit.satnav.trails.Shapes
import uk.co.findit.satnav.trails.SafeText
import uk.co.findit.satnav.trails.ShareChoice
import uk.co.findit.satnav.trails.Tour
import uk.co.findit.satnav.trails.TourItem
import uk.co.findit.satnav.trails.TourOrder
import uk.co.findit.satnav.trails.TourProgress
import uk.co.findit.satnav.trails.TrailOrigin
import uk.co.findit.satnav.trails.TrailQuery
import uk.co.findit.satnav.trails.TrailRecorder
import uk.co.findit.satnav.trails.TrailRef
import uk.co.findit.satnav.trails.TrailRow
import uk.co.findit.satnav.trails.Trails
import uk.co.findit.satnav.trails.android.IncomingFiles
import uk.co.findit.satnav.trails.android.RecordingService
import uk.co.findit.satnav.trails.android.ShareSheet

/** One lane, as its page shows it. */
class LanePage(
    val lane: TourItem.Lane, val title: String,
    /** The grade and what it means, for a Found lane: always at the top. */
    val warning: String?,
    /** Why it can't be driven by this vehicle now. Empty: it can. */
    val barred: List<String>,
    /** Everything else that must be seen before driving it, most serious first. */
    val warnings: List<String>, val facts: List<String>,
    /** In the direction it will be driven. */
    val lines: List<List<LatLon>>, val oneWay: Boolean,
) {
    val start: LatLon get() = lines.first().first()
    val end: LatLon get() = lines.last().last()
}

/** A tour as its page shows it. */
class TourPage(
    val tour: Tour, val progress: TourProgress?, val checks: Map<Int, LaneCheck>,
    /** Metres of each lane; null when it is no longer there. */
    val lengths: Map<Int, Double>,
    val summary: String,
    /** Items that can't be reached by road from the one before. */
    val gaps: Set<Int>,
)

/**
 * Green lanes: what there is, the user's own trails, recording and tours (plan §6f). Whether a lane may be driven comes
 * only from the trails module. That module is used on one thread; this class only touches its state on the main one.
 */
class TrailsModel(
    private val app: Application, private val scope: CoroutineScope, private val data: MapData, private val search: SearchRepository, private val router: Router,
    private val now: () -> Now, private val tell: (String) -> Unit,
    /** Lanes for another FindIt go straight to it; files for other apps by Android's share screen. */
    private val direct: (List<Parcel>) -> Unit,
) {
    class Now(val here: LatLon?, val vehicle: Vehicle?, val local: LocalDateTime, val utcMs: Long, val settings: Settings)

    private val thread = Executors.newSingleThreadExecutor { Thread(it, "trails") }.asCoroutineDispatcher()
    private var trails: Trails? = null

    var rows by mutableStateOf<List<TrailRow>>(emptyList())
        private set
    var searched by mutableStateOf(false)
        private set
    /** The lane whose page is open. */
    var page by mutableStateOf<LanePage?>(null)
        private set
    var mine by mutableStateOf<List<MyTrail>>(emptyList())
        private set
    var tours by mutableStateOf<List<Tour>>(emptyList())
        private set
    var ticked by mutableStateOf<Set<String>>(emptySet())
    /** What the last import brought, on the My trails page, and how to take it back. */
    var imported by mutableStateOf<Pair<String, ImportResult?>?>(null)
    /** Trails that mix roads and lanes, with the lanes they could be split into. */
    var splits by mutableStateOf<Map<String, List<List<LatLon>>>>(emptyMap())
        private set
    var tour by mutableStateOf<TourPage?>(null)
        private set
    var tourProgress by mutableStateOf<TourProgress?>(null)
        private set
    var busy by mutableStateOf<String?>(null)
        private set
    var recording by mutableStateOf(TrailRecorder.State.OFF)
        private set
    var recordedM by mutableStateOf(0.0)
        private set
    /** The recording just saved: "Keep recording" is offered for ten seconds. */
    var justSaved by mutableStateOf<String?>(null)
        private set
    private var savedUntil = 0L
    /** Goes up when what is drawn on the map has changed. */
    var version by mutableStateOf(0)
        private set
    var credits by mutableStateOf<List<String>>(emptyList())
        private set
    var hasLanes by mutableStateOf(false)
        private set
    val pace = uk.co.findit.satnav.trails.LanePace()

    private suspend fun <T> use(work: (Trails) -> T): T = withContext(thread) { work(trails ?: open().also { trails = it }) }

    private fun open(): Trails {
        val t = Trails(File(app.filesDir, "trails"))
        load(t)
        RecordingService.recorder = t.recorder
        RecordingService.deliver = { work ->
            scope.launch(thread) {
                val full = t.recorder.noRoom
                try {
                    work()
                } catch (e: Exception) {
                    // Never more than this one position: guidance goes on.
                    Log.w(TAG, "Recording", e)
                }
                if (t.recorder.noRoom && !full) scope.launch { tell("No room to save the recording. It goes on, but free some space soon") }
                publishRecording(t)
            }
        }
        publish(t)
        publishRecording(t)
        return t
    }

    /** The lanes and orders that are installed now. Without orders no Found lane is offered. */
    private fun load(t: Trails) {
        val old = t.found
        t.found = null
        old?.close()
        val folder = data.folder(DataPart.TRAILS)
        t.orders = try {
            folder?.let { File(it, MapData.TRAIL_ORDERS).bufferedReader().use(OrderBook::read) }
        } catch (e: Exception) {
            Log.w(TAG, "The lane orders can't be read", e)
            null
        }
        t.found = try {
            folder?.let { FoundTrails(MapData.openDatabase(File(it, MapData.TRAILS)), t.orders) }
        } catch (e: Exception) {
            Log.w(TAG, "The lanes can't be read", e)
            null
        }
        t.forgetDrawn()
        val credits = runCatching { t.found?.attributions() }.getOrNull().orEmpty()
        val has = t.found != null
        scope.launch {
            this@TrailsModel.credits = credits
            hasLanes = has
            version++
        }
    }

    /** The app is on the screen: an unfinished recording goes on. */
    fun start(mayRecord: Boolean) {
        scope.launch {
            val on = use { it.recorder.state == TrailRecorder.State.RECORDING }
            if (on && mayRecord) runCatching { RecordingService.start(app) }.onFailure { Log.w(TAG, "Recording can't go on", it) }
        }
    }

    suspend fun reload() = use { load(it) }
    suspend fun opens(): Boolean = use { it.found != null && it.orders != null }

    private fun publish(t: Trails) {
        val trails = t.store.trails.sortedByDescending { it.addedMillis }
        val tours = t.store.tours.sortedByDescending { it.createdMillis }
        val progress = t.store.progress()
        val mps = t.pace.mps
        scope.launch {
            mine = trails
            this@TrailsModel.tours = tours
            tourProgress = progress
            ticked = ticked.filter { id -> trails.any { it.id == id } }.toSet()
            pace.mps = mps
            version++
        }
    }

    /** Runs [work], shows what has changed, and says what went wrong. */
    private fun act(work: suspend (Trails) -> Unit) = scope.launch {
        try {
            use { t ->
                runBlocking { work(t) }
                publish(t)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Trails", e)
            tell(if (e is IOException) "It couldn't be saved: is there room on this device?" else "Something went wrong with this trail")
        }
    }

    // ---- the panel ----

    private var pickJob: Job? = null

    /** The nearest four. [accepts]: for "On route". */
    fun pick(headingDeg: Double?, accepts: (LatLon) -> Boolean) {
        val n = now()
        val here = n.here ?: return
        val vehicle = n.vehicle ?: return
        if (pickJob?.isActive == true) return
        val before = rows
        pickJob = scope.launch {
            rows = use {
                it.search(TrailQuery(here, LaneVehicle.of(vehicle), n.local, n.settings.ownTrails, n.settings.foundTrails, n.settings.showUnverified, headingDeg, n.settings.aheadAngle.toDouble(), 4, before, accepts))
            }
            searched = true
        }
    }

    /** For a search: those near [place], nearest first, whatever the buttons of the panel say. */
    suspend fun near(place: LatLon): List<TrailRow> {
        val n = now()
        val vehicle = n.vehicle ?: return emptyList()
        return use { it.search(TrailQuery(place, LaneVehicle.of(vehicle), n.local, showUnverified = n.settings.showUnverified, count = 20)) }
            .filter { it.distanceM < SearchDatabase.NEAR_M }
    }

    fun forgetRows() {
        pickJob?.cancel()
        rows = emptyList()
        searched = false
    }

    // ---- a lane's page ----

    fun open(row: TrailRow) = open(TourItem.Lane(row.ref, row.end == 2, row.name))

    fun open(lane: TourItem.Lane) {
        val n = now()
        val vehicle = n.vehicle ?: return
        scope.launch {
            // At once what is known; then again when the map has been looked at.
            val first = use { describe(it, lane, vehicle, n, null, checking = lane.ref is TrailRef.Mine) } ?: return@launch tell("This lane isn't there any more")
            page = first
            if (lane.ref !is TrailRef.Mine) return@launch
            val look = line(first.lane)?.let { look(lane.ref, first.lane.reverse, it) }
            if (page === first) page = use { describe(it, lane, vehicle, n, look, checking = false) }
        }
    }

    fun close() {
        page = null
    }

    fun swapEnds() {
        page?.takeIf { !it.oneWay }?.let { open(it.lane.copy(reverse = !it.lane.reverse)) }
    }

    /** The vehicle or the day has changed. */
    fun lookAgain() {
        page?.let { open(it.lane) }
        tour?.let { show(it.tour) }
        version++
    }

    private fun describe(t: Trails, asked: TourItem.Lane, vehicle: Vehicle, n: Now, look: RoadLook?, checking: Boolean): LanePage? {
        val ref = asked.ref
        val found = (ref as? TrailRef.Found)?.let { t.found?.lane(it.laneId) }
        // One-way: only the way it goes.
        val lane = if (found != null && found.oneWay != 0) asked.copy(reverse = found.oneWay == -1) else asked
        val lines = t.line(ref, lane.reverse, lane.snapshot)?.map { it.points } ?: return null
        val length = lines.sumOf { Flat.length(it) }
        val way = t.way(lane, vehicle, moments(n, byRoad(n.here, lines.first().first()), t.pace.seconds(length)), look, n.settings.showUnverified)
        fun size(m: Double) = Units.formatLimit(m, n.settings.lengthUnit)
        fun distance(m: Double) = Units.formatDistance(m, n.settings.distanceUnit)
        if (found != null) {
            val s = t.found!!.state(found, LaneVehicle.of(vehicle), n.local, showUnverified = true)
            fun limit(kind: LaneLimit, word: String, yours: Double) = s.limits[kind]?.let { "$word limit: ${size(it)}. Your vehicle: ${size(yours)}" } ?: "$word limit: not known. Your vehicle: ${size(yours)}"
            val facts = listOfNotNull(
                "${distance(found.lengthM.toDouble())} long" + if (found.oneWay != 0) ", one-way" else "",
                found.gradeReason,
                limit(LaneLimit.HEIGHT, "Height", vehicle.effectiveHeightM), limit(LaneLimit.WIDTH, "Width", LaneVehicle.of(vehicle).widthM ?: vehicle.widthM),
                found.facts.mappedWidthM?.let { "Mapped width: ${size(it)}, often a guess" },
                s.limits[LaneLimit.WEIGHT]?.let { LaneLimit.WEIGHT.words(it) }, s.limits[LaneLimit.LENGTH]?.let { LaneLimit.LENGTH.words(it) },
                found.facts.accessTimes?.let { "Seasonal: $it" } ?: "Seasonal dates: none given",
                s.closureLine, s.closureDetail, s.ordersLine,
                "Council: ${found.council}." + (found.facts.closurePageRead?.let { " Its list of closures was read on ${day(it)}." } ?: " Its list of closures hasn't been read."),
                listOfNotNull(found.surface, found.tracktype?.let { "track $it" }, found.smoothness).takeIf { it.isNotEmpty() }?.let { "Surface: ${it.joinToString(", ").replace('_', ' ')}" } ?: "Surface: not known",
                found.ref?.takeIf { it != found.title }?.let { "Reference: $it" },
                endNote(if (lane.reverse) found.end2 else found.end1, "Start"), endNote(if (lane.reverse) found.end1 else found.end2, "End"),
            ) + t.found!!.sources(found).map { src -> listOfNotNull(src.name, src.says, src.date?.let { day(it) }).joinToString(": ") }
            return LanePage(lane, found.title, "${found.grade}. ${found.gradeWarning}", way.why, s.warnings, facts, lines, found.oneWay != 0)
        }
        val own = (ref as? TrailRef.Mine)?.let { t.store.trail(it.id) }
        val state = own?.let { t.state(it, vehicle, n.local) }
        val open = way.pieces.sumOf { it.metres }
        val roads = when {
            checking -> null
            look == null || look.uncheckedM >= length - 1 -> "Its roads are not checked: the map can't tell where it meets them"
            else -> listOfNotNull(
                if (look.roadM > 0) "${distance(look.roadM)} of it is public road: FindIt finds the way there itself, with the rules for your vehicle" else null,
                if (look.gaps.isNotEmpty()) "${distance(look.gaps.sumOf { it.metres })} of it has no points: FindIt goes round by road there" else null,
                if (look.uncheckedM > 0) "Not checked against the map: ${distance(look.uncheckedM)}" else null,
            ).takeIf { it.isNotEmpty() }?.joinToString(". ")
        }
        val facts = listOfNotNull(
            "${distance(length)} long", roads,
            own?.let { (if (it.origin == TrailOrigin.RECORDED) "Recorded " else "Imported, made ") + day(it.createdMillis) },
            state?.closureLine, state?.ordersLine, own?.notes?.takeIf { it.isNotBlank() }, own?.tags?.takeIf { it.isNotEmpty() }?.joinToString(", "),
        )
        val shut = way.pieces.isEmpty() && way.why.isNotEmpty()
        val parts = if (way.why.isEmpty() || shut) emptyList() else way.why + "Only the open parts are driven, ${distance(open)} in all"
        // Until the roads are known it can't be told whether what is closed can be left out.
        val barred = if (checking && way.why.isNotEmpty()) way.why + "Checking whether the rest can be driven…" else if (shut) way.why else emptyList()
        return LanePage(
            lane, own?.name ?: asked.name, if (own == null) "Shared with you. It isn't in this device's list of lanes." else null, barred,
            (if (checking) emptyList() else parts) + way.said, facts, lines, false,
        )
    }

    private fun endNote(e: uk.co.findit.satnav.trails.LaneEnd, which: String): String? = e.note?.let { "$which: $it" } ?: if (e.connects) null else "$which: doesn't meet a road on the map"

    private fun day(iso: String): String = runCatching { java.time.LocalDate.parse(iso.take(10)).format(DAY) }.getOrDefault(iso)
    fun day(millis: Long): String = Instant.ofEpochMilli(millis).atZone(ZoneId.of("Europe/London")).format(DAY)

    // ---- for the route ----

    class Ready(
        val stops: List<Stop>, val leftOut: List<String>,
        /** What has changed since these stops were last looked at: more of a lane is closed. */
        val news: List<String>,
    )

    /** What the map says about the lanes looked at since the app began, for exactly this line. */
    private val looks = HashMap<Pair<TrailRef, Boolean>, Pair<List<LatLon>, RoadLook>>()

    /** Null: it can't be told, because there is no map or the engine failed. */
    private suspend fun look(ref: TrailRef, reverse: Boolean, line: List<LatLon>): RoadLook? {
        looks[ref to reverse]?.let { (l, look) -> if (l == line) return look }
        return router.onEngine { RoadMatch(it).look(line) }?.also { looks[ref to reverse] = line to it }
    }

    private suspend fun line(lane: TourItem.Lane): List<LatLon>? = use { t -> t.line(lane.ref, lane.reverse, lane.snapshot)?.let { LanePieces.line(it) } }?.takeIf { it.size > 1 }

    /** When the vehicle may be on a lane [away] seconds from now that takes [seconds]. Rough, so an hour more either side. */
    private fun moments(n: Now, away: Double, seconds: Double, sure: Boolean = false): List<LocalDateTime> {
        val spare = if (sure) 0.0 else ROUGH_S
        return listOf(n.local.plusSeconds(maxOf(0.0, away - spare).toLong()), n.local.plusSeconds((away + seconds + spare).toLong()))
    }

    private fun byRoad(a: LatLon?, b: LatLon) = if (a == null) 0.0 else Flat.metres(a, b) * WINDING / ROAD_MPS

    /**
     * The stops with every lane's line in place, as it may be driven when the vehicle gets there. A lane that may not be
     * driven is left out. One of the user's own trails that is closed in part, or has public roads in it, comes as several
     * pairs of stops: the way between those is planned like any other road. What is closed never comes back by itself, so
     * a trip can only lose pieces on the way.
     */
    suspend fun ready(stops: List<Stop>, vehicle: Vehicle, here: LatLon): Ready {
        val n = now()
        val left = ArrayList<String>()
        val news = ArrayList<String>()
        val out = ArrayList<Stop>()
        val items = use { t -> t.store.progress()?.let { p -> t.store.tour(p.tourId) } }?.items
        var at = here
        var away = 0.0
        for (s in stops) {
            val ls = s.lane
            if (ls == null) {
                out.add(s)
                away += byRoad(at, s.place.at)
                at = s.place.at
            }
            if (ls == null || !ls.isEnd) continue // the start comes with its end
            // The line sent along with a tour, for a lane this device doesn't have.
            val lane = ls.lane.let { l -> if (l.snapshot != null) l else (s.item?.let { items?.getOrNull(it) } as? TourItem.Lane)?.takeIf { it.ref == l.ref }?.let { l.copy(snapshot = it.snapshot) } ?: l }
            val line = line(lane)
            // Once more: without it nobody knows which of it is public road.
            val look = line?.let { look(lane.ref, lane.reverse, it) ?: if (router.hasRoads) look(lane.ref, lane.reverse, it) else null }
            val length = line?.let { Flat.length(it) } ?: 0.0
            val from = minOf(ls.piece.fromM, length)
            val to = minOf(ls.piece.toM, length)
            val whole = ls.piece === LaneStop.WHOLE
            val asked = if (line == null) emptyList() else LanePieces.line(LanePieces.cut(listOf(LinePart(line, false)), from, to))
            // Only its end is left to drive to: the vehicle is on it already.
            val onM = if (stops.first() === s && asked.size > 1) nearest(asked, here).takeIf { it.second <= ON_LANE_M }?.let { from + it.first } else null
            if (onM == null && asked.isNotEmpty()) away += byRoad(at, asked.first())
            val made = use { t ->
                val seconds = t.pace.seconds(if (onM != null) to - onM else to - from)
                val way = t.way(lane, vehicle, moments(n, away, seconds, onM != null), look, n.settings.showUnverified)
                val parts = way.line?.parts.orEmpty()
                val pieces = way.pieces.mapNotNull { p ->
                    val a = maxOf(p.fromM, from)
                    val b = minOf(p.toM, to)
                    if (b - a >= minOf(LEAST_M, to - from - 1) && b > a) LanePiece(a, b, p.shut) else null
                }
                val why = way.why.firstOrNull()
                if (!whole && pieces.isNotEmpty() && (onM ?: from).let { was -> pieces.none { it.fromM <= was + LEAST_M && it.toM >= to - LEAST_M } }) news.add("Part of ${lane.name} is left out: ${why ?: "it can't be driven now"}")
                if (pieces.isEmpty() && why == null && line != null && look != null) return@use roadStops(lane.name, line, s.item)
                if (pieces.isEmpty()) {
                    left.add("${lane.name} left out: ${why ?: "it can't be driven now"}")
                    return@use emptyList()
                }
                pieces.filter { onM == null || it.toM > onM }.flatMapIndexed { i, p ->
                    val some = LanePieces.cut(parts, p.fromM, p.toM)
                    val points = LanePieces.line(some)
                    val part = if (way.pieces.size > 1) ", part ${way.pieces.indexOfFirst { it.toM >= p.toM } + 1}" else ""
                    val say = if (look == null) emptyList() else if (lane.ref is TrailRef.Found) look.toSay(length) else look.meetings.filterIsInstance<RoadMeeting.Crossing>().filter { it.fromM > p.fromM + END_M && it.fromM < p.toM - END_M }.map { it.copy(fromM = it.fromM - p.fromM) }
                    val unchecked = when {
                        lane.ref is TrailRef.Found -> emptyList()
                        look == null -> listOf(Shapes.Span(0.0, p.metres))
                        else -> look.unchecked.map { Shapes.Span(maxOf(it.fromM - p.fromM, 0.0), minOf(it.toM - p.fromM, p.metres)) }.filter { it.metres > 0 }
                    }
                    val start = Stop(Place("${lane.name}$part: start", points.first(), shut = p.shut), lane = LaneStop(lane, false, piece = p), item = s.item)
                    val end = Stop(Place("${lane.name}$part: end", points.last(), lane = LaneWay(points, t.pace.seconds(Flat.length(points)))), lane = LaneStop(lane, true, some, say, p, unchecked), item = s.item)
                    // Where it stands on a closed stretch, or a road between two pieces, the next piece is driven to.
                    if (onM != null && i == 0 && p.fromM <= onM) listOf(end) else listOf(start, end)
                }
            }
            out.addAll(made)
            if (made.isNotEmpty()) {
                away += (to - from) / LANE_MPS
                at = made.last().place.at
            }
        }
        return Ready(out, left, news)
    }

    /** Metres along the line to where it comes nearest, and how far that is. */
    private fun nearest(line: List<LatLon>, p: LatLon): Pair<Double, Double> {
        var best = 0.0 to Double.MAX_VALUE
        var at = 0.0
        for ((a, b) in line.zipWithNext()) {
            val (t, off) = Flat.nearestOn(p, a, b)
            val step = Flat.metres(a, b)
            if (off < best.second) best = at + t * step to off
            at += step
        }
        return best
    }

    /** A trail that turns out to be all public road: driven as any route is, past a few points on the way. */
    private fun roadStops(name: String, line: List<LatLon>, item: Int?): List<Stop> {
        val length = Flat.length(line)
        val on = minOf(4, (length / 3_000).toInt())
        return listOf(Stop(Place("$name: start", line.first()), item = item)) +
            (1..on).map { Stop(Place("$name: point $it", Flat.at(line, length * it / (on + 1))), item = item) } + Stop(Place("$name: end", line.last()), item = item)
    }

    // ---- the map ----

    class Drawn(val lanes: List<Trails.MapLane>, val recording: List<List<LatLon>>)

    suspend fun onMap(box: BoundingBox): Drawn? {
        val n = now()
        val vehicle = n.vehicle ?: return null
        return use { t -> Drawn(t.onMap(box, vehicle, n.local, n.settings.showUnverified), if (t.recorder.state == TrailRecorder.State.OFF) emptyList() else t.recorder.line.filter { it.size > 1 }) }
    }

    // ---- recording ----

    private fun publishRecording(t: Trails) {
        val state = t.recorder.state
        val metres = Math.floor(t.recorder.distanceM / 10) * 10
        scope.launch {
            // The line grows on the map too.
            if (metres != recordedM || state != recording) version++
            recording = state
            recordedM = metres
        }
    }

    fun record() {
        val n = now()
        justSaved = null
        scope.launch {
            try {
                use {
                    it.recorder.start(n.utcMs)
                    publishRecording(it)
                }
                runRecorder()
            } catch (e: IOException) {
                Log.w(TAG, "Recording", e)
                tell("This can't be recorded: is there room on this device?")
            }
        }
    }

    private fun runRecorder() = try {
        RecordingService.start(app)
    } catch (e: RuntimeException) {
        Log.w(TAG, "Recording can't run", e)
        tell("Android doesn't let FindIt record now")
    }

    /** Saves at once, with no questions. */
    fun stopRecording() {
        val n = now()
        scope.launch {
            val at = use { t -> t.recorder.start }
            val streets = at?.let { search.streets(it) }.orEmpty()
            val place = at?.let { search.describe(it)?.label }
            val saved = try {
                use { t ->
                    t.stopRecording({ streets }, { place }, n.local).also {
                        publish(t)
                        publishRecording(t)
                    }
                }
            } catch (e: IOException) {
                Log.w(TAG, "Recording", e)
                tell("The recording can't be saved, so it goes on. Free some space on this device, then stop it again")
                return@launch
            }
            RecordingService.stop(app)
            if (saved == null) tell("Too short to keep") else {
                justSaved = saved.name
                savedUntil = SystemClock.elapsedRealtime() + SAVED_MS
            }
        }
    }

    fun keepRecording() {
        justSaved = null
        scope.launch {
            val on = try {
                use { t ->
                    t.recorder.keepRecording().also {
                        publish(t)
                        publishRecording(t)
                    }
                }
            } catch (e: IOException) {
                Log.w(TAG, "Recording", e)
                false
            }
            if (on) runRecorder()
        }
    }

    // ---- files ----

    /** Files from another app or the file chooser. Maps go to [maps], a copy from the user's other device to [copy]; lanes are taken in now, or when the vehicle has stopped; [lanes] follows. */
    fun receive(files: List<Uri>, moving: Boolean, maps: (Uri) -> Unit, copy: (ByteArray) -> Unit, called: String? = null, lanes: () -> Unit) {
        scope.launch {
            var kept = false
            var opened = false
            for (uri in files) try {
                val start = withContext(Dispatchers.IO) { IncomingFiles.start(app, uri) }
                val isMaps = MapPack.looksLikeOne(start)
                if (isMaps || DeviceCopy.looksLikeOne(start)) {
                    // Each has a page of its own. Lanes that came with it are taken in all the same.
                    if (opened) tell("Several files came at once: open the other maps file or copy by itself")
                    else if (isMaps) maps(uri) else copy(withContext(Dispatchers.IO) { IncomingFiles.read(app, uri) })
                    opened = true
                    continue
                }
                // At once: the right to read it can end with the other app.
                val (bytes, name) = withContext(Dispatchers.IO) { IncomingFiles.read(app, uri) to (called ?: IncomingFiles.name(app, uri)) }
                use { it.inbox.keep(bytes, name) }
                kept = true
            } catch (e: NotALaneFile) {
                failed(e.message.orEmpty())
            } catch (e: IOException) {
                failed("The file couldn't be saved: is there room on this device?")
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                // The other app decides what happens here, so anything can.
                Log.w(TAG, "Import", e)
                failed("This file can't be read")
            }
            if (opened && !kept) return@launch
            if (moving) { if (files.isNotEmpty()) tell("Saved, will import when you stop") } else takeIn()
            if (!opened) lanes() // or they would cover its page
        }
    }

    /** How much of what another device offers is new here, in words; null: nothing. */
    suspend fun newIn(name: String, bytes: ByteArray): String? {
        val (lanes, tours) = use { it.news(bytes, name, now().utcMs) }
        fun n(count: Int, one: String) = if (count == 0) null else "$count new $one${if (count == 1) "" else "s"}"
        return listOfNotNull(n(lanes, "lane"), n(tours, "tour")).joinToString(", ").ifEmpty { null }
    }

    /** Lanes from another device, which the user has agreed to. Gives what came of it; throws if they can't be read or saved. */
    suspend fun takeShared(name: String, bytes: ByteArray): String {
        val done = use { t -> t.import(bytes, name, now().utcMs).also { publish(t) } }
        withContext(Dispatchers.Main) { imported = "$name: ${done.summary}" to done }
        scope.launch { for (trail in done.trails) fit(trail) }
        return (listOf(done.summary) + done.problems).joinToString(". ")
    }

    private fun failed(why: String) {
        imported = why to null
        tell(why)
    }

    private var takingIn = false

    /** What has been waiting while the vehicle was moving. */
    suspend fun takeIn(): Boolean {
        if (takingIn) return false
        takingIn = true
        try {
            val results = use { t ->
                t.inbox.waiting().map { w ->
                    // Out of the inbox first: whatever it does, it does only once.
                    val bytes = try {
                        w.file.readBytes()
                    } catch (e: IOException) {
                        null
                    } catch (e: OutOfMemoryError) {
                        null
                    }
                    t.inbox.done(w)
                    if (bytes == null) return@map "${w.name}: this file can't be read." to null
                    try {
                        t.import(bytes, w.name, now().utcMs).let { (listOf("${w.name}: ${it.summary}") + it.problems).joinToString("\n") to it }
                    } catch (e: NotALaneFile) {
                        "${w.name}: ${e.message}" to null
                    } catch (e: IOException) {
                        Log.w(TAG, "Import", e)
                        "${w.name} couldn't be saved: is there room on this device?" to null
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "Import", e)
                        "${w.name}: this file can't be read." to null
                    }
                }.also { if (it.isNotEmpty()) publish(t) }
            }
            if (results.isEmpty()) return false
            imported = results.joinToString("\n") { it.first } to results.singleOrNull()?.second
            tell(results.joinToString("\n") { it.first })
            for (trail in results.flatMap { it.second?.trails.orEmpty() }) fit(trail)
            return true
        } catch (e: IOException) {
            Log.w(TAG, "Import", e)
            tell("The lanes couldn't be saved: is there room on this device?")
            return false
        } finally {
            takingIn = false
        }
    }

    /** A line with few points is fitted to the roads and tracks of the map, for its shape only. */
    private suspend fun fit(trail: MyTrail) {
        if (!RoadMatch.needed(trail)) return
        val r = router.onEngine { RoadMatch(it).match(trail) } ?: return
        use {
            it.keepMatch(trail.id, r)
            publish(it)
        }
        if (r.lanes.size > 1 || r.lanes.isNotEmpty() && Flat.length(r.lanes[0]) < 0.8 * trail.lengthM) splits = splits + (trail.id to r.lanes)
    }

    fun undoImport() {
        val r = imported?.second ?: return
        imported = null
        act { it.store.undo(r) }
    }

    fun split(trail: MyTrail) {
        val lanes = splits[trail.id] ?: return
        splits = splits - trail.id
        val ms = now().utcMs
        act { it.split(trail, lanes, ms) }
    }

    fun rename(id: String, name: String) = act { it.store.rename(id, name) }
    fun change(trail: MyTrail) = act { it.store.save(trail) }
    fun delete(id: String) = act { it.store.deleteTrail(id) }
    fun toursWith(id: String): Int = tours.count { t -> t.items.any { it is TourItem.Lane && it.ref == TrailRef.Mine(id) } }

    // ---- sharing ----

    private fun send(how: SendAs, make: (Trails, Now) -> Trails.Sending) {
        val n = now()
        scope.launch {
            try {
                val s = use { t -> make(t, n).also { publish(t) } }
                if (s.leftOut.isNotEmpty() || s.parcels.isEmpty()) tell((s.leftOut + listOfNotNull("Nothing was sent".takeIf { s.parcels.isEmpty() })).joinToString("\n"))
                if (s.parcels.isNotEmpty()) if (how == SendAs.FINDIT) direct(s.parcels) else ShareSheet.send(app, s.parcels)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Sharing", e)
                tell("This couldn't be shared")
            }
        }
    }

    enum class SendAs { FINDIT, MAPI, GPX }

    /** What is about to be sent, while it is being asked what goes along: a tour, or the ticked trails. */
    class ToSend(val tour: Tour?, val trails: List<MyTrail>, val how: SendAs) {
        /** The user's own trails that go, those of the tour too. */
        val recorded = trails.filter { it.origin == TrailOrigin.RECORDED }
        val timed = trails.any { t -> t.segments.any { s -> s.any { it.utcMillis != null } } }
        val stops = tour?.items.orEmpty().filterIsInstance<TourItem.Stop>().map { it.name }.distinct()
    }

    var toSend by mutableStateOf<ToSend?>(null)
        private set

    fun askToSend(how: SendAs, tour: Tour? = null) {
        val ids = tour?.items?.mapNotNull { ((it as? TourItem.Lane)?.ref as? TrailRef.Mine)?.id } ?: ticked
        toSend = ToSend(tour, mine.filter { it.id in ids }, how)
    }

    /** Null: not after all. */
    fun answerToSend(c: ShareChoice?) {
        val s = toSend ?: return
        toSend = null
        if (c == null) return
        send(s.how) { t, n ->
            val vehicle = n.vehicle ?: return@send Trails.Sending(emptyList(), emptyList())
            when {
                s.how == SendAs.GPX -> t.exportGpx(s.trails, c, n.utcMs)
                s.how == SendAs.MAPI -> t.exportMapi(if (s.tour == null) s.trails else emptyList(), listOfNotNull(s.tour), c, vehicle, n.local, n.utcMs, n.settings.showUnverified)
                s.tour != null -> t.shareTour(s.tour, c, vehicle, n.local, n.utcMs)
                else -> t.shareTrails(s.trails, c, n.local, n.utcMs)
            }
        }
    }

    fun shareApp() {
        if (SHARE_APP) runCatching { ShareSheet.sendApp(app) }.onFailure { tell("This couldn't be shared") }
    }

    // ---- tours ----

    fun show(t: Tour?) {
        if (t == null) {
            tour = null
            return
        }
        val n = now()
        val vehicle = n.vehicle ?: return
        scope.launch {
            suspend fun page(looks: Map<Int, RoadLook?>): Triple<TourPage, Map<Int, uk.co.findit.satnav.trails.LaneLine>, uk.co.findit.satnav.trails.LanePace> = use { all ->
                val lines = t.items.indices.mapNotNull { i -> all.lane(t, i)?.let { i to it } }.toMap()
                val lanes = lines.mapValues { it.value.lengthM }
                var at = n.here
                var away = 0.0
                val ways = LinkedHashMap<Int, Trails.Way>()
                t.items.forEachIndexed { i, item ->
                    val line = lines[i]
                    away += (if (item is TourItem.Stop) item.at else line?.start)?.let { byRoad(at, it) } ?: 0.0
                    if (item is TourItem.Lane) ways[i] = all.way(item, vehicle, moments(n, away, lanes[i]?.let { all.pace.seconds(it) } ?: 0.0), looks[i], n.settings.showUnverified)
                    away += lanes[i]?.let { all.pace.seconds(it) } ?: 0.0
                    at = (if (item is TourItem.Stop) item.at else line?.end) ?: at
                }
                Triple(TourPage(t, all.store.progress()?.takeIf { it.tourId == t.id }, all.check(t, ways).associateBy { it.item }, lanes, laneWords(lanes, all), emptySet()), lines, all.pace)
            }
            // Which lanes are the user's own, and so may be cut at their roads.
            val own = t.items.withIndex().mapNotNull { (i, item) -> (item as? TourItem.Lane)?.takeIf { it.ref is TrailRef.Mine }?.let { i to it } }
            val made = page(own.associate { (i, item) -> i to line(item)?.let { look(item.ref, item.reverse, it) } })
            tour = made.first
            val hops = hops(t, made.second.mapValues { it.value.start to it.value.end }, n) ?: return@launch
            if (tour !== made.first) return@launch
            val p = made.first
            val road = hops.values.filterNotNull()
            val seconds = road.sumOf { it.first } + p.lengths.values.sumOf { made.third.seconds(it) }
            tour = TourPage(
                t, p.progress, p.checks, p.lengths, "${p.summary}, ${Units.formatDistance(road.sumOf { it.second }, n.settings.distanceUnit)} by road, about ${Words.duration(seconds)}",
                hops.filterValues { it == null }.keys,
            )
        }
    }

    private fun laneWords(lanes: Map<Int, Double>, t: Trails): String = "${lanes.size} lanes, ${Units.formatDistance(lanes.values.sum(), now().settings.distanceUnit)}"

    /** Seconds and metres by road to each item from the one before it; null where there is no way. Rough: closures aren't looked at here. */
    private suspend fun hops(t: Tour, lanes: Map<Int, Pair<LatLon, LatLon>>, n: Now): Map<Int, Pair<Double, Double>?>? {
        val ends = t.items.indices.mapNotNull { i ->
            when (val item = t.items[i]) {
                is TourItem.Stop -> Triple(i, item.at, item.at)
                is TourItem.Lane -> lanes[i]?.let { Triple(i, it.first, it.second) }
            }
        }
        val from = (listOfNotNull(n.here) + ends.map { it.third }).dropLast(1)
        val to = if (n.here == null) ends.drop(1) else ends
        if (from.isEmpty() || to.isEmpty()) return null
        val table = router.times(from, to.map { it.second }, figures(n) ?: return null) ?: return null
        return to.withIndex().associate { (k, e) -> e.first to table[k][k] }
    }

    private fun figures(n: Now): VehicleFigures? = try {
        n.vehicle?.let { VehicleFigures.of(it) }
    } catch (e: RoutingRefused) {
        null
    }

    private fun keep(t: Tour) {
        act { it.store.save(t) }
        show(t)
    }

    fun newTour() {
        val items = mine.filter { it.id in ticked }.map { TourItem.Lane(TrailRef.Mine(it.id), false, it.name) }
        ticked = emptySet()
        keep(Tour(UUID.randomUUID().toString(), "Tour ${day(now().utcMs)}".let { base -> generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { n -> tours.none { it.name == n } } }, items, now().utcMs))
    }

    /** Into the tour made last, or a new one. */
    fun addToTour(lane: TourItem.Lane) {
        val last = tour?.tour ?: tours.maxByOrNull { it.createdMillis }
        if (last == null) {
            newTour(listOf(lane))
        } else {
            keep(last.copy(items = last.items + lane))
            tell("${lane.name} added to ${last.name}")
        }
    }

    fun newTour(items: List<TourItem>) = keep(Tour(UUID.randomUUID().toString(), "Tour ${day(now().utcMs)}", items, now().utcMs))

    fun edit(change: (List<TourItem>) -> List<TourItem>) {
        val t = tour?.tour ?: return
        keep(t.copy(items = change(t.items)))
    }

    fun renameTour(name: String) {
        tour?.tour?.let { keep(it.copy(name = SafeText.name(name, it.name))) }
    }

    fun deleteTour(id: String) {
        tour = null
        act { it.store.deleteTour(id) }
    }

    /** The order with the least driving by road between the lanes. Only when asked for. */
    fun suggestOrder() {
        val t = tour?.tour ?: return
        val n = now()
        val here = n.here ?: return tell("No GPS position yet")
        val figures = figures(n) ?: return
        busy = "Working out the order…"
        scope.launch {
            try {
                val finish = (t.items.last() as? TourItem.Stop)
                val moved = if (finish != null) t.items.dropLast(1) else t.items
                val places = use { all ->
                    moved.indices.map { i ->
                        when (val item = moved[i]) {
                            is TourItem.Stop -> TourOrder.Item(item.at, item.at, true)
                            is TourItem.Lane -> all.lane(t, i)?.let { l -> TourOrder.Item(l.start, l.end, (item.ref as? TrailRef.Found)?.let { all.found?.lane(it.laneId)?.oneWay } ?: 0 != 0) }
                        }
                    }
                }
                val there = places.indices.filter { places[it] != null }
                val best = withContext(Dispatchers.Default) {
                    TourOrder.suggest(here, there.map { places[it]!! }, finish?.at) { a, b ->
                        runBlocking { router.times(a, b, figures) }?.map { row -> row.map { it?.first } } ?: throw IOException("no road data")
                    }
                }
                // Lanes that are no longer there stay in the list, at the end, to be seen.
                val order = best.order.map { k -> moved[there[k]].let { if (it is TourItem.Lane && k in best.turned) it.copy(reverse = !it.reverse) else it } }
                keep(t.copy(items = order + moved.indices.filter { it !in there }.map { moved[it] } + listOfNotNull(finish)))
                if (best.unreachable) tell("Some of these can't be reached by road")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Suggest order", e)
                tell("The order can't be worked out without the road data")
            } finally {
                busy = null
            }
        }
    }

    enum class From { FIRST, NEAREST, WHERE_LEFT }

    /** The stops still to drive, for the route. [item]: start at this one. */
    fun begin(t: Tour, from: From, item: Int? = null, drive: (List<Stop>) -> Unit) {
        val n = now()
        scope.launch {
            val stops = use { all ->
                val had = all.store.progress()?.takeIf { it.tourId == t.id && it.states.size == t.items.size }
                val first = item ?: when (from) {
                    From.NEAREST -> t.items.indices.mapNotNull { i -> all.lane(t, i)?.let { l -> i to Flat.metres(n.here ?: l.start, l.start) } }.minByOrNull { it.second }?.first ?: 0
                    else -> 0
                }
                val states = if (from == From.WHERE_LEFT && item == null && had != null) had.states else t.items.indices.map { if (it < first) ItemState.SKIPPED else ItemState.TO_DO }
                val todo = t.items.indices.filter { states[it] == ItemState.TO_DO }
                all.store.saveProgress(TourProgress(t.id, states, todo.firstOrNull()))
                publish(all)
                todo.flatMap { i ->
                    when (val it = t.items[i]) {
                        is TourItem.Stop -> listOf(Stop(Place(it.name, it.at, it.detail), item = i))
                        // Its places are looked up when the route is planned.
                        is TourItem.Lane -> LatLon(0.0, 0.0).let { nowhere -> listOf(Stop(Place(it.name, nowhere), lane = LaneStop(it, false), item = i), Stop(Place(it.name, nowhere), lane = LaneStop(it, true), item = i)) }
                    }
                }
            }
            if (stops.isEmpty()) tell("Everything on this tour has been driven") else drive(stops)
        }
    }

    /** A lane that was skipped or left partway is to be driven after all. */
    fun again(t: Tour, item: Int) {
        act { all -> all.store.progress()?.takeIf { it.tourId == t.id }?.let { p -> all.store.saveProgress(p.copy(states = p.states.mapIndexed { i, s -> if (i == item) ItemState.TO_DO else s })) } }
        show(t)
    }

    /** It can't be driven through: passed over today, and noted for later tours. */
    fun blocked(t: Tour, item: Int) {
        val ref = (t.items.getOrNull(item) as? TourItem.Lane)?.ref ?: return
        val today = now().local.toLocalDate().toString()
        act { all ->
            all.store.setBlocked(ref, today)
            all.store.progress()?.takeIf { it.tourId == t.id }?.let { p -> all.store.saveProgress(p.copy(states = p.states.mapIndexed { i, s -> if (i == item) ItemState.BLOCKED else s })) }
        }
        show(t)
    }

    /** On the way: the vehicle is on this lane now. */
    fun onLane(s: Stop) = progress { p -> s.item?.let { p.copy(current = it, onLane = true) } }

    fun dealtWith(s: Stop, how: ItemState, next: Stop?) = progress { p -> s.item?.let { i -> p.copy(states = p.states.mapIndexed { k, old -> if (k == i) how else old }, current = next?.item, onLane = false) } }

    private fun progress(change: (TourProgress) -> TourProgress?) {
        act { t -> t.store.progress()?.let { p -> change(p)?.let { t.store.saveProgress(it) } } }
    }

    /** "Lane 3 of 8", for a lane of a tour. */
    fun position(s: Stop): String? {
        val i = s.item ?: return null
        val t = tours.firstOrNull { it.id == tourProgress?.tourId } ?: return null
        if (t.items.getOrNull(i) !is TourItem.Lane) return null
        return "Lane ${t.items.take(i + 1).count { it is TourItem.Lane }} of ${t.items.count { it is TourItem.Lane }}"
    }

    fun tick(elapsed: Long, stopped: Boolean, visible: Boolean, arrived: () -> Unit) {
        if (justSaved != null && elapsed > savedUntil) justSaved = null
        if (stopped && visible && elapsed - lookedAt > 3_000) {
            lookedAt = elapsed
            scope.launch { if (takeIn()) arrived() }
        }
    }

    private var lookedAt = 0L

    companion object {
        private const val TAG = "FindIt"
        private const val SAVED_MS = 10_000L
        private const val ON_LANE_M = 40.0
        /** Less than this of a lane isn't worth stopping for, or saying anything about. */
        private const val LEAST_M = 60.0
        /** A crossing this near an end is where the lane begins or finishes. */
        private const val END_M = 25.0
        /** For guessing the day a lane will be reached. */
        private const val WINDING = 1.4
        private const val ROAD_MPS = 14.0
        private const val LANE_MPS = 4.0
        private const val ROUGH_S = 3_600.0
        private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)

        /** Whether FindIt itself, and its voices, can be sent to another device. */
        const val SHARE_APP = true
    }
}
