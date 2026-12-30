package uk.co.findit.satnav

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.LocalDateTime
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.co.findit.satnav.core.ClosestPoint
import uk.co.findit.satnav.core.Fix
import uk.co.findit.satnav.core.Fixed
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.Found
import uk.co.findit.satnav.core.InForce
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Lead
import uk.co.findit.satnav.core.Look
import uk.co.findit.satnav.core.MotionState
import uk.co.findit.satnav.core.ParkNearby
import uk.co.findit.satnav.core.Place
import uk.co.findit.satnav.core.PlanResult
import uk.co.findit.satnav.core.ProblemAhead
import uk.co.findit.satnav.core.RecentPlaces
import uk.co.findit.satnav.core.RecordKind
import uk.co.findit.satnav.core.Route
import uk.co.findit.satnav.core.RouteNote
import uk.co.findit.satnav.core.RouteOptions
import uk.co.findit.satnav.core.Requests
import uk.co.findit.satnav.core.RoadView
import uk.co.findit.satnav.core.RoutingRefused
import uk.co.findit.satnav.core.SizeLimit
import uk.co.findit.satnav.core.TookTooLong
import uk.co.findit.satnav.core.Trip
import uk.co.findit.satnav.core.Vehicle
import uk.co.findit.satnav.core.VehicleFigures
import uk.co.findit.satnav.core.ZoneKind
import uk.co.findit.satnav.core.ZoneMeeting
import uk.co.findit.satnav.core.ZonePlanner
import uk.co.findit.satnav.core.planOpening
import uk.co.findit.satnav.guidance.GuidanceRoute
import uk.co.findit.satnav.guidance.GuidanceState
import uk.co.findit.satnav.guidance.ManoeuvreDetail
import uk.co.findit.satnav.guidance.NarrowRoad
import uk.co.findit.satnav.guidance.NarrowRoads
import uk.co.findit.satnav.guidance.Reason
import uk.co.findit.satnav.guidance.ReplanRequest
import uk.co.findit.satnav.guidance.RoadPiece
import uk.co.findit.satnav.guidance.RoadProblem
import uk.co.findit.satnav.guidance.StreetToStop
import uk.co.findit.satnav.guidance.Swap
import uk.co.findit.satnav.trails.ItemState
import uk.co.findit.satnav.trails.LanePiece
import uk.co.findit.satnav.trails.LinePart
import uk.co.findit.satnav.trails.RoadMatch
import uk.co.findit.satnav.trails.RoadMeeting
import uk.co.findit.satnav.trails.Shapes
import uk.co.findit.satnav.trails.TourItem

/** A stop of the trip. */
data class Stop(
    val place: Place,
    /** What the user asked for, when the vehicle is only going close to it. */
    val instead: Place? = null,
    /** Set on the two stops of a green lane, its start and its end: they come and go together. */
    val lane: LaneStop? = null,
    /** Which item of the tour being driven it belongs to. */
    val item: Int? = null,
    /** The driver has chosen to stop short of this street, though the vehicle may use it to get there. */
    val street: StreetToStop? = null,
) {
    val wanted: Place get() = instead ?: place

    /** Going all the way after all. */
    fun allTheWay() = copy(place = wanted, instead = null, street = null)
}

/** One end of a green lane. Its line and whether it may be driven are looked up afresh for every plan, never remembered. */
class LaneStop(
    val lane: TourItem.Lane, val isEnd: Boolean,
    /** The lane's line as driven, and where it meets proper roads: on the end stop, once looked up. */
    val parts: List<LinePart> = emptyList(), val meetings: List<RoadMeeting> = emptyList(),
    /** The stretch of the lane between the two stops, in metres along it. All of it until that has been looked up. */
    val piece: LanePiece = WHOLE,
    /** On the end stop: stretches from the start of this piece on whose roads nobody could compare with the map. */
    val unchecked: List<Shapes.Span> = emptyList(),
) {
    /** The other end of the same stretch, or this one. */
    fun goesWith(o: LaneStop?) = o != null && o.lane === lane && o.piece.fromM == piece.fromM

    companion object {
        val WHOLE = LanePiece(0.0, Double.MAX_VALUE)
    }
}

/** The stops still ahead, and the size limits the driver has said may be passed: all that is needed to plan again. */
data class SavedTrip(
    val stops: List<Stop>,
    val allowed: Set<String>,
    /** The vehicle's figures all this was agreed for. */
    val figures: String,
) {
    /** For another vehicle, or other sizes, nothing the driver agreed to holds: only where they want to go. */
    fun checkedFor(now: VehicleFigures): SavedTrip =
        if (now.toString() == figures) this else SavedTrip(stops.map { it.allTheWay() }, emptySet(), now.toString())
}

/** A warning at one place on the route, and how far along it is; [toM]: where what it is about ends. */
class PlacedWarning(val text: String, val at: LatLon, val alongM: Double, val toM: Double = alongM)

/** A quicker way than [of], the route being driven, for the driver to say yes or no to. */
class Quicker(
    val minutes: Long, internal val planned: PlanResult.Planned, internal val guidance: GuidanceRoute, internal val trip: Trip, internal val of: ActiveRoute, internal val nextStop: Int,
    /** Both are the same road for so far from [fromM] along the old one. */
    internal val sharedM: Double, internal val fromM: Double,
)

class ActiveRoute(
    planned: PlanResult.Planned, guidance: GuidanceRoute,
    /** All stops of this trip, also those behind, so that a waypoint keeps its letter. */
    val stops: List<Stop>,
    /** Which of them the first leg leads to. */
    val first: Int,
    val allowed: Set<String>, val figures: VehicleFigures, notes: List<RouteNote>,
    /** Limits the driver chose to pass, and a text for each of [PlanResult.Planned.narrow]: they are shown on the way. */
    passes: List<RouteNote>, narrowTexts: List<String>,
    /** What couldn't be checked at all. */
    unchecked: List<String>,
    /** Keys of the closures and orders the route may meet, or that have been dealt with. */
    var known: Set<String>,
) {
    var planned = planned
        private set
    /** New whenever the times are, so that the map draws the queues afresh. */
    var guidance by mutableStateOf(guidance)
        private set
    val route: Route get() = planned.route

    /** The same roads, with their times as things are now. */
    fun retimed(route: Route, guidance: GuidanceRoute) {
        planned = planned.with(route)
        this.guidance = guidance
    }

    /** The queues on it as they were measured last, each a line. */
    fun queues(): List<List<LatLon>> = guidance.queues().map { guidance.between(it.fromM, it.toM) }

    /** For the route page: null when there is nothing worth saying. */
    fun trafficText(): String? {
        val minutes = Math.round(route.slowedS / 60)
        return if (minutes < 2 || route.legs.all { it.measured.isEmpty() }) null else "Traffic adds about $minutes minutes (speeds from TomTom)"
    }

    /** For whoever looks at the route page. A restriction whose road isn't known is of no use there either. */
    var listed: List<String> =
        unchecked + planned.zones.lines + Words.different((passes + notes.filter { it.roadKnown && !it.stopsShort }).map { it.text })
        private set

    /** A zone begins to charge on the way, and there is no short way round it. */
    fun nowCharges(text: String) {
        if (text !in listed) listed = listOf(text) + listed
    }

    /** Closures ahead for which it has been said that there is no way round yet. */
    val lookingFor = HashSet<String>()
    /** What the driver has been told about it. */
    var said: List<String> = emptyList()
    /** Where the route doesn't go all the way, and why: shown wherever the route is. */
    val stopsShort: List<String> = notes.filter { it.stopsShort }.map { it.text }
    /** Streets the vehicle is too wide for but may use. */
    val narrow: List<NarrowRoad> = planned.narrow.map { l -> alongTo(l.at).let { NarrowRoad(l, it, it + l.lengthM) } }
    /** Said on the map while close ahead, and on such a street. */
    var warnings: List<PlacedWarning> = passes.mapNotNull { n -> n.at?.let { placed(n.text, it) } } +
        narrow.zip(narrowTexts) { road, text -> PlacedWarning(text, road.limit.at, road.fromM, road.toM) }
        private set

    fun warn(text: String, at: LatLon) {
        warnings = warnings + placed(text, at)
    }

    private fun placed(text: String, at: LatLon) = PlacedWarning(text, at, alongTo(at))

    private fun alongTo(at: LatLon): Double {
        var along = 0.0
        var best = Double.MAX_VALUE
        var found = 0.0
        route.points.zipWithNext { a, b ->
            val (t, off) = Flat.nearestOn(at, a, b)
            val step = Flat.metres(a, b)
            if (off < best) {
                best = off
                found = along + t * step
            }
            along += step
        }
        return found
    }
}

/** The four rows of "Park nearby", filled in as each car park is confirmed. */
data class ParkList(
    val near: Place,
    val rows: List<Found> = emptyList(),
    val done: Boolean = false,
    /** Set when it was opened because a stop can't be reached: the car park then takes that stop's place. */
    val instead: Stuck? = null,
)

/** A stop that is reached only along a street that the vehicle is too wide for but may use: the driver may rather stop before it. */
class ShortOffer(val at: Int, val stop: Stop, val street: StreetToStop, val result: PlanResult.Unreachable, val trip: Trip)

/** A stop the vehicle was only taken close to, now behind it. Should the driver go into its [street] after all, guidance goes on from there. */
private class Beyond(val stops: List<Stop>, val at: Int, val allowed: Set<String>, val figures: VehicleFigures, val atMs: Long) {
    val stop: Stop get() = stops[at]
    val street: StreetToStop get() = stop.street!!
}

/** [from]: the stops as they were; [wasBehind]: the one concerned had been reached already, as far as was intended. */
private class TurnedIn(val from: Beyond, val wasBehind: Boolean)

private class ShortOf {
    /** The last stop that the vehicle was only taken close to. For an hour, and while it is near. */
    var beyond: Beyond? = null
    /** The street the driver went into after all, for when they come out again without having got there. */
    var turnedIn: TurnedIn? = null
    /** So many tries in a row to find the way on from inside the street came to nothing. */
    var noWayIn = 0
    /** Where in the vehicle's track the driver last went into such a street: what was before doesn't tell whether they are out again. */
    var wentInFrom = 0L
}

/** A stop that can't be reached, and what can be done about it. */
class Stuck(
    val trip: Trip,
    val stops: List<Stop>,
    val result: PlanResult.Unreachable,
    /** Towing, and the vehicle would fit without its trailer. */
    val fitsAlone: Boolean,
    val vehicle: Vehicle,
    val why: Why,
) {
    /** It is where the vehicle stands that is the trouble, not where it is going. */
    val atStart: Boolean get() = result.stop < 0
    val at: Int get() = maxOf(result.stop, 0)
    val stop: Stop get() = stops[at]
    val isWaypoint: Boolean get() = !atStart && at < stops.lastIndex
}

/** A route that stops short of where it was asked to go: only followed once the driver has agreed. */
class ShortRoute(
    val planned: PlanResult.Planned, val guidance: GuidanceRoute, val trip: Trip, val stops: List<Stop>, val why: Why, val offer: Stuck?,
) {
    val texts: List<String> get() = planned.notes.filter { it.stopsShort }.map { it.text }
}

/** Why a route is being planned: decides what happens to the old one, and what is remembered. */
enum class Why {
    /** From the planning screen or a car park: the user is stopped, or has just chosen it. */
    CHOSEN,
    /** "Go" on a Nearest-4 place: the old route carries on until the user decides. */
    GO,
    /** "Destination" on a recent or Nearest-4 place while a route is running: can be undone. */
    REPLACED,
    /** Resume, or after a restart. */
    RESUMED,
    /** The vehicle or the route options changed: the old route no longer holds. */
    CHANGED,
    /** Something has come into force on the road ahead. */
    RECHECKED,
    /** The driver has left the route, or a waypoint out: quietly another way on. */
    REROUTED,
}

/**
 * The route: planning it, following it, and what to do when there is none. Everything slow runs on
 * the routing thread; this class only touches its state on the main one.
 */
class TripModel(
    private val scope: CoroutineScope,
    private val store: Store,
    private val router: Router,
    private val search: SearchRepository,
    private val pois: PoiRepository,
    private val guide: GuidanceModel,
    private val lanes: TrailsModel,
    /** Asks the driver, aloud or only on the screen, and tells the answer: null when there was none. False: nobody can see or hear it. */
    private val ask: (String, (Boolean?) -> Unit) -> Boolean,
    private val now: () -> Now,
) : GuidanceModel.Route {
    /** What the rest of the app knows at this moment. */
    class Now(
        val fix: Fix?, val heading: Double?, val motion: MotionState, val vehicle: Vehicle?, val local: LocalDateTime,
        /** GPS time, in milliseconds. */
        val utcMs: Long,
        val options: RouteOptions, val say: (String) -> Unit, val dropTrailer: () -> Unit,
        /** Set when the date had to be guessed, or the clocks disagree. */
        val clockNote: String?,
    )

    var active by mutableStateOf<ActiveRoute?>(null)
        private set
    /** Where on it the vehicle is. */
    val progress: GuidanceState? get() = guide.shown.takeIf { active != null }
    /** The vehicle has left the route, and no way on from there has been found yet. */
    var lost by mutableStateOf(false)
        private set
    /** Cancelled, or left from before a restart: the Resume button plans it again. */
    var saved by mutableStateOf<SavedTrip?>(null)
        private set
    /** Routes tried so far for [working]. */
    val tries get() = router.tries
    /** What is being worked out, for the progress strip with its Cancel button. */
    var working by mutableStateOf<String?>(null)
        private set
    var stuck by mutableStateOf<Stuck?>(null)
        private set
    /** "Close as possible" has an answer to agree to. */
    var closest by mutableStateOf<ClosestPoint?>(null)
        private set
    /** Waiting for the driver's Go or Cancel. */
    var short by mutableStateOf<ShortRoute?>(null)
        private set
    var parking by mutableStateOf<ParkList?>(null)
        private set
    /** The Park nearby list is what the panel shows. */
    var parkingOpen by mutableStateOf(false)
        private set
    var recents by mutableStateOf(store.recents)
        private set
    /** The route just replaced by "Destination", for ten seconds. */
    var undo by mutableStateOf<Undo?>(null)
        private set
    /** While driving to the closest point: the large Continue button. */
    var closeInstead by mutableStateOf<Stuck?>(null)
        private set

    class Undo(val active: ActiveRoute?, val route: SavedTrip?, val saved: SavedTrip?, val recents: List<Place>)

    private var undoUntil = 0L
    private var job: Job? = null
    private var checkJob: Job? = null
    private var replanJob: Job? = null
    private var checkedAt = 0L
    /** When the route was last compared with what traffic makes of the alternatives. */
    private var reviewedAt = 0L
    /** Metres along the route after which a choice about a closure on it is out of date. */
    private var stuckUntilM = 0.0
    private var lookJob: Job? = null
    /** Where the vehicle has just been, about [TRAIL_M] of it: which road is it on? */
    private val trail = ArrayDeque<LatLon>()
    /** The same for the last [CAME_M]: a vehicle on a road that is too narrow for it goes back the way it came. Kept nowhere else. */
    private val came = ArrayDeque<LatLon>()
    /** How many places have ever been added to it. */
    private var cameCount = 0L
    /** Seconds the last new route on the way took: the vehicle drives on for as long. */
    private var tookS = 8.0
    /** It has been said that no way on has been found yet. Until there is one, not again. */
    private var saidLooking = false
    /** Zones on the route that the driver knows of: seen on the first route, or said. */
    private val knownZones = HashSet<String>()
    /** The lane already said to have been left. */
    private var saidLeft: TourItem.Lane? = null
    private var parkJob: Job? = null
    /** A choice from the strip is shown in full, because the driver asked for that while stopped. */
    var readingAll by mutableStateOf(false)
        private set
    private var resumeAtFix = false
    /** The request being worked out: made again if the vehicle or options change meanwhile. */
    private var pending: Pending? = null

    private class Pending(val stops: List<Stop>, val allowed: Set<String>, val why: Why, val figures: VehicleFigures)

    init {
        guide.route = this
        store.trip?.let {
            saved = it
            resumeAtFix = store.tripActive
        }
    }

    val remaining: SavedTrip?
        get() = active?.let { SavedTrip(it.stops.drop(progress?.nextStop ?: it.first), it.allowed, it.figures.toString()) }

    // ---- asking for a route ----

    /** A new destination, with [waypoints] on the way. Replaces the route. */
    fun setDestination(place: Place, waypoints: List<Place> = emptyList()) =
        request(whole(waypoints.map { asBefore(it) } + Stop(place)), emptySet(), Why.CHOSEN)

    /** The planning screen knows a stop only by its place. One that is there already keeps what it was, a lane above all. */
    private fun asBefore(w: Place): Stop =
        (remaining ?: saved)?.stops?.firstOrNull { it.wanted.at == w.at && it.wanted.name == w.name } ?: Stop(w)

    /** Without the half of a lane whose other half has been taken out. Only the very first stop may be an end alone: that lane is being driven. */
    private fun whole(stops: List<Stop>): List<Stop> = stops.filterIndexed { i, s ->
        when {
            s.lane == null -> true
            s.lane.isEnd -> if (i == 0) remaining?.stops?.firstOrNull()?.lane?.isEnd == true else stops[i - 1].lane.let { it != null && !it.isEnd }
            else -> stops.getOrNull(i + 1)?.lane?.isEnd == true
        }
    }

    /** Is there another green lane still to come on the route? Then [lane] can go before it or after it. */
    fun otherLanes(lane: TourItem.Lane): Boolean = remaining?.stops.orEmpty().any { it.lane != null && !it.lane.isEnd && it.lane.lane.ref != lane.ref }

    /**
     * Proceed on a lane's page. With a route it comes next, after a lane that is being driven; or [last], after the other lanes.
     * An ordinary destination stays the end. A lane that is on the route already is moved, not driven twice.
     */
    fun driveLane(lane: TourItem.Lane, start: LatLon, end: LatLon, last: Boolean = false) {
        val r = remaining
        val new = laneStops(lane, start, end, null)
        if (r == null) return request(new, emptySet(), Why.GO)
        // A lane being driven is finished first.
        val driving = if (r.stops.first().lane?.isEnd == true) 1 else 0
        val rest = r.stops.drop(driving).filter { it.lane?.lane?.ref != lane.ref }
        val before = if (last) rest.indexOfLast { it.lane != null } + 1 else 0
        request(r.stops.take(driving) + rest.take(before) + new + rest.drop(before), r.allowed, Why.GO)
    }

    fun laneStops(lane: TourItem.Lane, start: LatLon, end: LatLon, item: Int?) = listOf(
        Stop(Place("${lane.name}: start", start), lane = LaneStop(lane, false), item = item), Stop(Place("${lane.name}: end", end), lane = LaneStop(lane, true), item = item),
    )

    /** A tour, from wherever it is to go on. */
    fun driveTour(stops: List<Stop>) = request(stops, emptySet(), Why.CHOSEN)

    /** The planning screen's "Update route": the same destination, other waypoints. */
    fun updateWaypoints(waypoints: List<Place>) {
        val r = remaining ?: return
        val end = r.stops.last()
        // Stops that were already replaced by "close as possible" or a car park keep that. What was added goes before the lane
        // that is the destination, not between its two ends.
        val (startOfEnd, before) = waypoints.map { asBefore(it) }.partition { end.lane?.isEnd == true && it.lane?.isEnd == false && it.lane.goesWith(end.lane) }
        val stops = whole(before + startOfEnd + end)
        if (stops.isEmpty()) noRoute() else request(stops, r.allowed, Why.CHOSEN)
    }

    /** Are these the two ends of one green lane of the trip? */
    fun sameLane(start: Place, end: Place): Boolean {
        val from = asBefore(start).lane ?: return false
        val to = asBefore(end).lane ?: return false
        return !from.isEnd && to.isEnd && from.goesWith(to)
    }

    /** Nothing is left to drive to. */
    private fun noRoute() {
        stopWorking()
        saved = null
        undo = null
        clear()
    }

    /** "Go" on a place: the destination, or with a route the next waypoint. */
    fun go(place: Place) {
        val r = remaining
        if (r == null) request(listOf(Stop(place)), emptySet(), Why.GO) else request(listOf(Stop(place)) + r.stops, r.allowed, Why.GO)
    }

    /** "Destination" while a route is running: takes its place, with ten seconds to undo it. */
    fun goInstead(place: Place) = request(listOf(Stop(place)), emptySet(), if (active == null) Why.GO else Why.REPLACED)

    fun resume() {
        val figures = figures(now()) ?: return
        saved?.checkedFor(figures)?.let { request(it.stops, it.allowed, Why.RESUMED) }
    }

    /** The vehicle or route options changed: whatever was, or is being, worked out has to be done again. */
    fun replan() {
        val p = pending
        val r = remaining
        val figures = figures(now())
        if (figures == null) {
            stopWorking()
            clearStuck()
            if (active != null) stopFollowing()
            return
        }
        when {
            p != null -> SavedTrip(p.stops, p.allowed, p.figures.toString()).checkedFor(figures).let {
                if (active != null) stopFollowing()
                request(it.stops, it.allowed, p.why)
            }
            r != null -> r.checkedFor(figures).let { request(it.stops, it.allowed, Why.CHANGED) }
            else -> {
                stopWorking()
                clearStuck()
            }
        }
    }

    /** The route no longer holds; Resume plans it again. */
    private fun stopFollowing() {
        saved = remaining
        clear()
    }

    /** The driver has left the route and asks for one from here. */
    fun fromHere() {
        remaining?.let { request(it.stops, it.allowed, Why.RESUMED) }
    }

    /** The vehicle's sizes, or null (having said why) if one is missing: then nothing can be planned. */
    private fun figures(n: Now): VehicleFigures? = try {
        n.vehicle?.let { VehicleFigures.of(it) }
    } catch (e: RoutingRefused) {
        n.say(e.message.orEmpty())
        null
    }

    /**
     * [unasked]: another way on that the driver didn't ask for. Only then does the street of a stop that is behind stay shut:
     * whoever chooses a place in it wants to go there.
     */
    private fun trip(n: Now, stops: List<Stop>, allowed: Set<String>, figures: VehicleFigures, unasked: Boolean = false): Trip {
        val moving = n.motion == MotionState.MOVING
        // The place before such a street is so close to it that a route could come through it from the other side.
        val streets = stops.mapNotNull { it.street } + listOfNotNull(shortOf.beyond?.takeIf { unasked && active != null }?.street)
        // On its way in to this very stop it isn't led back out: the stop's own street may well be another one of the same estate.
        val inside = wentIn != null && stops.first().wanted.at == wentIn
        return Trip(
            n.fix!!.position, stops.map { it.place }, figures, n.local, n.options,
            if (moving) n.heading else null, allowed, n.vehicle?.cruiseMph ?: Vehicle.DEFAULT_CRUISE_MPH, vehicle = n.vehicle, came = if (inside) emptyList() else came.toList(),
            shut = streets.map { Requests.Exclusion(it.shutAt) },
        )
    }

    /** Which of [stops] end before a street: only for these does it stay shut when nothing else would do. */
    private fun shortOnes(stops: List<Stop>) = stops.indices.filter { stops[it].street != null }.toSet()

    /** Why no route can start from here: there is no position, or the vehicle may be somewhere else by now. */
    private fun noPosition(n: Now): String? {
        val fix = n.fix ?: return "No GPS position yet"
        val age = SystemClock.elapsedRealtime() - fix.elapsedMillis
        return "GPS signal lost".takeIf { age > if ((fix.speedMps ?: WALKING_MPS) >= WALKING_MPS) OLD_MOVING_MS else OLD_STANDING_MS }
    }

    /** [offer]: the stop this route only goes close to, for the large Continue button. */
    private fun request(asked: List<Stop>, allowed: Set<String>, why: Why, offer: Stuck? = null) {
        val n = now()
        val vehicle = n.vehicle ?: return
        noPosition(n)?.let {
            n.say("$it: can't plan a route")
            if (why == Why.CHANGED) stopFollowing()
            return
        }
        val figures = figures(n) ?: return
        clearStuck()
        // The old route was worked out for something else: it must not be followed meanwhile.
        if (why == Why.CHANGED) stopFollowing()
        run("Working out the route…", Pending(asked, allowed, why, figures)) {
            val (stops, said) = usable(asked, vehicle, n.fix!!.position)
            if (stops.isEmpty()) {
                // What was being driven to, or along, has been closed.
                if (active == null || why == Why.RECHECKED) saved = null
                if (why == Why.RECHECKED) clear()
                keep()
                said?.let { announce(it) }
                return@run
            }
            said?.let { announce(it) }
            val alone = if (vehicle.isTowing) VehicleFigures.of(vehicle.copy(trailer = null)) else null
            var fitsAlone = false
            var guidance: GuidanceRoute? = null
            val trip = trip(n, stops, allowed, figures).let { it.copy(stops = pois.marked(it.stops)) }
            val began = SystemClock.elapsedRealtime()
            val result = router.plan { planner ->
                planner.planOpening(trip, shortOnes(stops)).also { r ->
                    if (r is PlanResult.Planned) guidance = guidanceRoute(r, stops, 0, trip.cruiseMph, trip.figures.type.nearness)
                    // Only offered if it is true: planned with the vehicle's own figures.
                    if (r is PlanResult.Unreachable && alone != null && r.sizeCause) {
                        fitsAlone = planner.plan(trip.copy(figures = alone)) is PlanResult.Planned
                    }
                }
            }
            Log.i(TAG, "Route planned in ${SystemClock.elapsedRealtime() - began} ms: " + when (result) {
                is PlanResult.Planned -> "${result.route.metres.toInt()} m, ${result.notes.size} notes"
                is PlanResult.Unreachable -> "unreachable (${result.reason.key}, ${result.limits.size} limits)"
            })
            record(why.name, began, (result as? PlanResult.Planned)?.route)
            when (result) {
                is PlanResult.Planned -> {
                    val route = ShortRoute(result, guidance!!, trip, stops, why, offer)
                    // Whoever has just chosen the place decides whether that will do. A route that is only being
                    // worked out again starts at once, and says so on the map.
                    if (route.texts.isNotEmpty() && why in ASKED_FOR) short = route else start(route)
                }
                is PlanResult.Unreachable -> unreachable(Stuck(trip, stops, result, fitsAlone, vehicle, why))
            }
        }
    }

    /** The stops with every lane that may be driven now, by this vehicle, and what to say about what is left out. */
    private suspend fun usable(stops: List<Stop>, vehicle: Vehicle, here: LatLon): Pair<List<Stop>, String?> {
        if (stops.none { it.lane != null }) return stops to null
        val ready = lanes.ready(stops, vehicle, here)
        var said = ready.leftOut + ready.news
        var out = ready.stops
        val first = out.firstOrNull { it.lane?.isEnd == true }
        if (!router.hasRoads && first != null) {
            // Before the maps have arrived the arrow alone leads to the lane and along it.
            out = listOf(first)
            said = said + "Directions by road need the maps. The arrow leads to the lane and along it."
        }
        return out to said.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    /** What guidance needs of a planned route. Slow for a long one: on the routing thread. */
    private fun guidanceRoute(p: PlanResult.Planned, stops: List<Stop>, first: Int, cruiseMph: Double, nearness: Double): GuidanceRoute {
        var from = 0.0
        val laneLegs = p.route.legs.indices.filter { stops[first + it].lane?.isEnd == true }.toSet()
        val roads = p.route.legs.flatMapIndexed { i, leg ->
            val to = from + Flat.length(leg.points)
            val pieces = if (i in laneLegs) listOf(RoadPiece(from, to, emptyList(), "service_other", "track", "dirt", leg.metres / leg.seconds.coerceAtLeast(1.0) * 3.6)) else RoadPiece.of(leg.edges, from)
            pieces.also { from = to }
        }
        val details = p.route.legs.map { leg -> leg.answer?.let { ManoeuvreDetail.parse(it).first() }.orEmpty() }
        val end = stops.last()
        val there = end.instead == null && (p.notes.none { it.stopsShort } || Flat.metres(p.route.end, end.place.at) <= SHORT_M)
        return GuidanceRoute(p.route, details, roads, laneLegs, first, cruiseMph, if (end.lane != null) Fixed.LANE_ENDS else if (there) null else "This is as close as you can get to ${end.wanted.name}.", nearness)
    }

    private fun run(label: String, asked: Pending? = null, work: suspend () -> Unit) {
        job?.cancel()
        checkJob?.cancel()
        dropReplan()
        working = label
        pending = asked
        // Started only once it is noted as [job]: work that ends at once would else never be seen to have ended.
        val started = scope.launch(start = CoroutineStart.LAZY) {
            val mine = this.coroutineContext[Job]
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RoutingRefused) {
                now().say(e.message.orEmpty())
            } catch (e: Exception) {
                Log.e(TAG, "Planning went wrong", e)
                now().say("Something went wrong while working out the route, so there is no route.")
            } finally {
                if (job === mine) {
                    working = null
                    pending = null
                }
            }
        }
        job = started
        started.start()
    }

    /** Stops whatever is being worked out. The old route, if it still holds, carries on. */
    fun stopWorking() {
        job?.cancel()
        working = null
        pending = null
    }

    /** The same by the driver's hand: a route that was being taken up again after a restart isn't taken up at the next one. */
    fun stopAsked() {
        stopWorking()
        if (active == null) store.tripActive = false
    }

    private fun start(r: ShortRoute) {
        begin(r.planned, r.guidance, r.trip, r.stops, 0, r.why)
        closeInstead = r.offer
    }

    /** "Go" on a route that stops short. */
    fun acceptShort() {
        short?.let { start(it) }
    }

    /** Cancel: the old route, if there is one, carries on. */
    fun leaveShort() {
        short = null
    }

    private fun begin(planned: PlanResult.Planned, guidance: GuidanceRoute, trip: Trip, stops: List<Stop>, first: Int, why: Why, request: ReplanRequest? = null, turnsRound: Boolean = false, shutAhead: Boolean = false) {
        val n = now()
        val old = active
        // Choices about something the driver has asked for meanwhile stay; those about the old way are over.
        if (why != Why.REROUTED || stuck?.why == Why.RECHECKED) clearStuck()
        val said = ArrayList<String>()
        if (why == Why.REPLACED) {
            undo = Undo(active, remaining, saved, recents)
            undoUntil = SystemClock.elapsedRealtime() + UNDO_MS
            said.add("New route: ${stops.last().wanted.name}")
        } else {
            undo = null
        }
        val passed = planned.passes.map { RouteNote("You chose to pass: ${Words.limit(it, store.loadSettings())}", it.at) }
        val narrow = planned.narrow.map { "${Words.limit(it, store.loadSettings()).replaceFirstChar { c -> c.uppercase() }}: too narrow for you" }
        val unchecked = planned.messages.unchecked + listOfNotNull(n.clockNote)
        val fresh = ActiveRoute(planned, guidance, stops, first, trip.allowed, trip.figures, planned.notes, passed, narrow, unchecked, planned.met)
        // Nothing is said about a route that has been checked. Said, but never to be answered: that it
        // couldn't be checked, or that it stops short when nobody was asked about it.
        if (why !in ASKED_FOR) said.addAll(fresh.stopsShort)
        said.addAll(unchecked)
        // Another way on: only what wasn't so before.
        if (why == Why.REROUTED || why == Why.RECHECKED) said.removeAll(old?.said.orEmpty().toSet())
        fresh.said = fresh.stopsShort + unchecked
        if (said.isNotEmpty()) n.say(said.joinToString("\n"))
        checkedAt = SystemClock.elapsedRealtime()
        reviewedAt = checkedAt
        saved = null
        lost = false
        saidLooking = false
        saidUnchecked = false
        if (why != Why.REROUTED && why != Why.RECHECKED) {
            // They are listed with the route.
            knownZones.clear()
            planned.zones.meetings.mapTo(knownZones) { it.id }
            saidLeft = null
            shortOf = ShortOf()
        }
        active = fresh
        if (request?.reason == Reason.SKIPPED && old != null) {
            for (i in (progress?.nextStop ?: first) until first) lanes.dealtWith(stops[i], if (stops[i].lane?.isEnd == true && i == progress?.nextStop) ItemState.LEFT else ItemState.SKIPPED, stops.getOrNull(first))
        }
        when {
            request != null -> guide.answer(request, guidance, turnsRound, shutAhead)
            why == Why.RECHECKED -> guide.changed(guidance, turnsRound)
            else -> guide.start(guidance, n.utcMs, begins = why in BEGINS)
        }
        keep()
        // Only final destinations are remembered, and as what was asked for.
        if (stops.last().lane == null && (why == Why.CHOSEN || why == Why.REPLACED || (why == Why.GO && stops.size == 1))) {
            recents = RecentPlaces.add(recents, stops.last().wanted)
            store.recents = recents
        }
    }

    /** No route is followed any more. */
    private fun clear() {
        active = null
        shortOf = ShortOf()
        closeInstead = null
        lost = false
        dropReplan()
        guide.stop()
        keep()
    }

    /** Remembered across a restart, active or cancelled. */
    private fun keep() {
        val r = remaining
        store.trip = r ?: saved
        store.tripActive = r != null
    }

    // ---- following it ----

    fun onFix() {
        val elapsed = SystemClock.elapsedRealtime()
        // Whoever stands so long after stopping short of a place has been there: driving off, they aren't on their way to it.
        // A gap in the positions counts as standing, too.
        shortOf.beyond?.let { if (elapsed - maxOf(it.atMs, movedAt) > STOOD_MS) shortOf.beyond = null }
        if (now().motion == MotionState.MOVING) movedAt = elapsed
        now().fix?.let { f ->
            // Not while it stands: the positions wander.
            if (came.isEmpty() || now().motion == MotionState.MOVING && Flat.metres(came.last(), f.position) >= CAME_STEP_M) {
                if (came.isNotEmpty() && Flat.metres(came.last(), f.position) > JUMP_M) came.clear()
                came.addLast(f.position)
                cameCount++
                while (came.size > CAME_M / CAME_STEP_M) came.removeFirst()
            }
            if (trail.isEmpty() || Flat.metres(trail.last(), f.position) >= TRAIL_STEP_M) trail.addLast(f.position)
            while (trail.size > TRAIL_M / TRAIL_STEP_M) trail.removeFirst()
            // After a gap in the positions nobody knows which road it came by.
            if (trail.size > 1 && Flat.metres(trail[trail.size - 2], trail.last()) > JUMP_M) trail.last().let { trail.clear(); trail.add(it) }
        }
        watchRoad()
        noteStreet()
        if (!comesOut()) goesIn()
        if (resumeAtFix) {
            resumeAtFix = false
            resume()
        }
    }

    override fun reached(stop: Int) {
        val a = active ?: return
        val s = a.stops[stop]
        isBehind(a, stop)
        if (s.lane == null) now().say("Reached ${s.wanted.name}")
        val next = a.stops.getOrNull(stop + 1)
        if (s.lane?.isEnd == false) lanes.onLane(s)
        // A lane that is driven in pieces is done after the last of them.
        else if (s.item == null || next?.item != s.item) lanes.dealtWith(s, ItemState.DRIVEN, next)
        keep()
    }

    override fun laneTo(stop: Int): LaneStop? = active?.stops?.getOrNull(stop)?.lane?.takeIf { it.isEnd }

    override fun leftLane(turnedBack: Boolean) {
        val s = nextStop?.lane?.takeIf { it.isEnd } ?: return
        val ends = progress?.nextStop == active?.stops?.lastIndex
        val again = saidLeft === s.lane
        leaving = true
        skipWaypoint()
        leaving = false
        if (!again && (!turnedBack || ends)) announce("You have left ${s.lane.name}." + if (ends) " ${Fixed.NOTHING_AFTER}" else "")
    }

    /** The lane is being left by driving off it, not with the button. */
    private var leaving = false

    override suspend fun onRoad(way: List<LatLon>): Boolean? = router.onEngine { RoadMatch(it).onRoad(way) }

    override fun arrived() {
        val a = active ?: return
        now().say(a.guidance.endText ?: "You have arrived")
        lanes.dealtWith(a.stops.last(), ItemState.DRIVEN, null)
        isBehind(a, a.stops.lastIndex)
        // Not clear(): guidance is still saying so.
        saved = null
        active = null
        closeInstead = null
        dropReplan()
        keep()
    }

    /** Places about every half mile along what is left of the route. */
    fun roadAhead(): List<LatLon> {
        val points = active?.route?.points ?: return emptyList()
        var left = progress?.alongM ?: 0.0
        val out = ArrayList<LatLon>()
        points.zipWithNext { a, b ->
            left -= Flat.metres(a, b)
            if (left < 0) {
                out.add(b)
                left = 800.0
            }
        }
        return out + points.last()
    }

    /** What the vehicle is driving to, or along. */
    val nextStop: Stop? get() = active?.let { a -> progress?.let { a.stops.getOrNull(it.nextStop) } }

    /** "Skip": leaves out the waypoint being driven to. A lane goes as a whole, also partway along it ("Leave lane"). */
    fun skipWaypoint() {
        val a = active ?: return
        val i = progress?.nextStop ?: return
        val s = a.stops.getOrNull(i) ?: return
        val last = if (s.lane?.isEnd == false) i + 1 else i
        if (s.lane == null || last < a.stops.lastIndex) return guide.skip()
        // Nothing comes after it.
        lanes.dealtWith(s, if (s.lane.isEnd) ItemState.LEFT else ItemState.SKIPPED, null)
        noRoute()
    }

    /**
     * Another way on is worked out unseen, while the driver drives on: first the quickest one that breaks no rule, from
     * where the vehicle will be by then. What could be better about it is looked for afterwards.
     */
    private var patience = 1
    /** It has been said that nobody has checked the road the vehicle is on. Until there is a route, not again. */
    private var saidUnchecked = false

    override fun replan(request: ReplanRequest) {
        replanJob?.cancel()
        replanFor = null
        val a = active
        val n = now()
        // In the street of its stop there is nothing to turn back for: the way on from there is being worked out.
        if (a != null && (comesOut() || goesIn())) return guide.answer(request, null, false)
        // The driver has just asked for another route, which will take this one's place.
        if (a == null || working != null || n.vehicle == null || n.fix == null) return guide.answer(request, null, false)
        checkJob?.cancel()
        // There is one routing engine, and this is urgent: the search for car parks goes on afterwards.
        parkJob?.cancel()
        replanFor = request
        val base = trip(n, a.stops.drop(request.firstStop), a.allowed, a.figures, unasked = true).copy(start = request.from, keepOut = a.planned.zones.shut, quick = true)
        watchRoad()
        val looking = router.watch?.takeIf { Flat.metres(it.at, request.from) < SAME_PLACE_M }
        router.lookFirst()
        val mps = n.fix.speedMps ?: 0.0
        val quietly = leaving && saidLeft === a.stops.getOrNull(request.firstStop - 1)?.lane?.lane
        if (leaving) saidLeft = a.stops.getOrNull(request.firstStop - 1)?.lane?.lane
        replanJob = scope.launch {
            val began = SystemClock.elapsedRealtime()
            // Of several tries it may be an earlier one that is chosen.
            val plans = ArrayList<PlanResult.Planned>()
            var planned: PlanResult.Planned? = null
            var guidance: GuidanceRoute? = null
            var tooLong = false
            /** So for a try that found no way at all. One that was found but turns round proves nothing: the destination may just lie behind. */
            var shutAhead = false
            var tooLow: SizeLimit? = null
            // Is this very road limited? That can't wait for a route. When it takes too long, or the road isn't certain, the driver must look.
            fun judged() = router.seenAt >= began || !a.figures.type.motor
            val warn = launch {
                delay(JUDGED_MS)
                if (!judged() && !saidUnchecked && !quietly) {
                    saidUnchecked = true
                    announce(Fixed.UNCHECKED_ROAD)
                }
            }
            val choice = try {
                val stops = pois.marked(base.stops)
                router.plan(Router.Budget.ON_THE_WAY, patience) { planner ->
                    val road = router.seen?.takeIf { it.first === looking }?.second
                    // Never past something it may not pass: there must be a way off the road before that.
                    val lead = road?.let {
                        val free = minOf(it.problems.firstOrNull()?.metres ?: Double.MAX_VALUE, planner.clearM(base, it.line))
                        Lead.of(it.line, mps, tookS * SLOWER, free / 2)
                    }
                    // Every attempt keeps to the same limits, closures and orders, and to what the driver has agreed to pass.
                    request.choose { way ->
                        val trip = base.copy(stops = stops, heading = way.headingDeg, exclusions = way.exclusions, mayTurn = way.mayTurnRound)
                        val got = planner.planOpening(lead?.before(trip) ?: trip, shortOnes(a.stops.drop(request.firstStop)))
                        if (got is PlanResult.Unreachable) {
                            shutAhead = shutAhead || got.shutAhead
                            tooLow = got.tooLow ?: tooLow
                        }
                        planned = (got as? PlanResult.Planned)?.let { lead?.joined(it) ?: it }
                        planned?.also { plans.add(it) }?.route
                    }?.also { chosen ->
                        planned = plans.first { it.route === chosen.route }
                        guidance = guidanceRoute(planned!!, a.stops, request.firstStop, base.cruiseMph, base.figures.type.nearness)
                    }
                }
            } catch (e: RoutingRefused) {
                tooLong = e is TookTooLong
                null
            } finally {
                warn.cancel()
            }
            tookS = ((SystemClock.elapsedRealtime() - began) / 1000.0).coerceIn(3.0, 60.0 * Router.Budget.MOST_PATIENCE)
            Log.i(TAG, "Way on (${request.reason}) in ${tookS.toInt()} s, ${router.spent} calls: ${choice?.route?.metres?.toInt() ?: if (tooLong) "too long" else "none"}")
            record(request.reason.name, began, choice?.route, "request" to request.id, "tooLong" to tooLong)
            replanFor = null
            // The same time again would be too short again. There is still a limit.
            patience = if (tooLong) minOf(2 * patience, Router.Budget.MOST_PATIENCE) else 1
            if (choice == null) {
                lost = request.reason == Reason.LEFT_ROUTE
                if (request.reason == Reason.SKIPPED) {
                    if (!quietly) announce(if (a.stops.getOrNull(request.firstStop - 1)?.lane != null) Fixed.NO_WAY_FROM_LANE else Fixed.NO_WAY_PAST)
                } else if (tooLow != null) {
                    turnFrom(tooLow!!)
                } else if (!saidLooking) {
                    saidLooking = true
                    val watch = !judged() && !saidUnchecked
                    if (watch) saidUnchecked = true
                    announce(Fixed.NO_WAY_YET + if (watch) " ${Fixed.UNCHECKED_ROAD}" else "")
                }
                guide.answer(request, null, false)
            } else {
                val offer = closeInstead
                begin(planned!!, guidance!!, base, a.stops, request.firstStop, Why.REROUTED, request, choice.turnsRound, shutAhead || planned!!.shutAhead)
                closeInstead = offer
                // Not when guidance has at once asked again, because the vehicle is somewhere else by now.
                if (!replanning) checkJob = scope.launch { improve() }
            }
            parking?.takeIf { !it.done && replanFor == null }?.let { lookForParking(it.near, it.instead) }
        }
    }

    override fun rejoined() {
        lost = false
        saidLooking = false
        saidUnchecked = false
        if (replanFor?.reason != Reason.LEFT_ROUTE) return
        replanJob?.cancel()
        replanFor = null
        parking?.takeIf { !it.done }?.let { lookForParking(it.near, it.instead) }
    }

    /**
     * The route being followed was the first one found. Is there one that keeps out of a zone it goes through, or is
     * clearly faster, and just as good for the vehicle? Looked for unseen, for a limited time, and only taken while the
     * vehicle is still on the part that both have.
     */
    private suspend fun improve() {
        val a = active ?: return
        val p = progress ?: return
        val n = now()
        val fix = n.fix ?: return
        if (noPosition(n) != null || n.vehicle == null || p.offRoute || p.laneLeftM != null || p.toStopM < 2 * CLEAR_M) return
        val fromM = guide.state.alongM
        val mps = fix.speedMps ?: 0.0
        val old = a.guidance
        val lead = Lead.of(old.between(fromM, old.lengthM), mps, tookS * SLOWER, p.toStopM - CLEAR_M)
        val trip = trip(n, a.stops.drop(p.nextStop), a.allowed, a.figures, unasked = true).copy(
            start = old.pointAt(fromM), heading = old.headingAt(fromM), keepOut = a.planned.zones.shut, exclusions = guide.avoiding, mayTurn = false,
        )
        val began = SystemClock.elapsedRealtime()
        var guidance: GuidanceRoute? = null
        var sharedM = 0.0
        val better = try {
            val stops = pois.marked(trip.stops)
            router.plan(Router.Budget.BETTER, traffic = Router.FLOW_MINUTES) { planner ->
                val asked = trip.copy(stops = stops)
                (planner.plan(lead?.before(asked) ?: asked) as? PlanResult.Planned)?.let { lead?.joined(it) ?: it }
                    ?.takeIf { ZonePlanner.improves(it, a.planned, fromM, trip.options) && !ReplanRequest.turnsRound(it.route, trip.heading) }
                    ?.also {
                        guidance = guidanceRoute(it, a.stops, p.nextStop, trip.cruiseMph, trip.figures.type.nearness)
                        sharedM = Swap.sharedM(it.route.points, old.between(fromM, minOf(fromM + SHARED_M, old.lengthM)))
                    }
            }
        } catch (e: RoutingRefused) {
            null
        }
        record("BETTER", began, better?.route)
        if (better == null || active !== a || progress?.nextStop != p.nextStop || working != null || replanning || progress?.offRoute == true) return
        val drivenM = guide.state.alongM - fromM
        if (!Swap.fits(sharedM, drivenM + mps * 3)) return
        val otherTurn = Swap.changesTurn(sharedM, drivenM + guide.state.stepM, minOf(SHARED_M, old.lengthM - fromM))
        val saves = a.route.secondsFrom(fromM) - better.route.seconds
        Log.i(TAG, "Better way: saves ${saves.toInt()} s, ${better.zones.meetings.size} zones")
        val offer = closeInstead
        begin(better, guidance!!, trip, a.stops, p.nextStop, Why.RECHECKED)
        closeInstead = offer
        if (saves >= 90) announce(Fixed.faster(Math.round(saves / 60)))
        else if (otherTurn) announce(Fixed.ROUTE_CHANGED)
    }

    /** For the drive recording: how long it took, and how much work it was. */
    private fun record(why: String, began: Long, found: Route?, vararg more: Pair<String, Any?>) =
        guide.record("planned", "why" to why, "ms" to SystemClock.elapsedRealtime() - began, "calls" to router.spent, "tries" to router.tries, "metres" to found?.metres?.toInt(), *more)

    /**
     * Without a route that leads it (none at all, or off it, or while another is worked out) nobody has checked the road
     * for this vehicle: then the router looks along it for limits and closures. Guidance says so once, with nothing to
     * press.
     */
    private fun watchRoad() {
        val n = now()
        val fix = n.fix
        val heading = guide.sureHeading
        val mps = fix?.speedMps ?: 0.0
        val led = active != null && !replanning && progress?.offRoute != true && !guide.strayed
        val figures = if (led || mps < DRIVING_MPS || n.vehicle?.baseType?.motor == false) null else sizes(n.vehicle)
        router.watch = if (fix == null || heading == null || figures == null || trail.size < 2 || noPosition(n) != null) null
        else Look(fix.position, heading, trail.toList(), (mps * LOOK_S).coerceIn(LOOK_LEAST_M, LOOK_MOST_M), figures, n.local)
    }

    private var sized: Pair<Vehicle, VehicleFigures?>? = null

    /** The vehicle's sizes, without a word when one is missing: that is said when a route is asked for. */
    private fun sizes(v: Vehicle?): VehicleFigures? {
        if (v == null) return null
        sized?.let { if (it.first == v) return it.second }
        return runCatching { VehicleFigures.of(v) }.getOrNull().also { sized = v to it }
    }

    /** What the router saw. A limit the driver chose to pass on this trip needs no warning. */
    fun sawAhead(view: RoadView) {
        if (router.watch == null) return
        val allowed = active?.allowed.orEmpty()
        val here = guide.position?.let(view::from) ?: return
        guide.ahead(here.problems.filter { it.key !in allowed })
        goesIn(here.problems)
    }

    private fun lookAhead() {
        if (!router.lookIsDue || replanning || working != null || lookJob?.isActive == true) return
        lookJob = scope.launch {
            try {
                router.look()
            } catch (e: RoutingRefused) {
                // Only a warning: a route has its own checks.
            }
        }
    }

    /** A new route has to go into a charging zone that the driver hasn't heard of: said once, as soon as it is certain that there is nothing better, or it comes close. */
    private fun tellZones() {
        val a = active ?: return
        val here = progress?.takeIf { !it.offRoute }?.alongM ?: return
        val new = a.planned.zones.meetings.filter { it.id !in knownZones && it.kind != ZoneKind.BAN && it.alongM > here }
        if (new.isEmpty() || checkJob?.isActive == true && new.first().alongM - here > ZONE_NEAR_M) return
        for (z in new) if (knownZones.add(z.id)) announce(Words.enters(z))
    }

    private val narrowRoads = NarrowRoads()

    /**
     * The route goes into a street that is too narrow for the vehicle but which it may use, for access or to get out of it:
     * said once on the way there, or on it, the figure included, with nothing to press.
     */
    private fun tellNarrow(elapsed: Long) {
        val a = active ?: return
        val p = progress?.takeIf { !it.offRoute } ?: return
        for (road in narrowRoads.due(a.narrow, p.alongM, now().fix?.speedMps, elapsed, guide::hasSaid)) {
            val limit = road.limit
            val ahead = ProblemAhead(RecordKind.LIMIT, limit.dimension, limit.limit, limit.road, maxOf(0.0, road.fromM - p.alongM), limit.at, limit.key)
            guide.say(if (ahead.metres < NARROW_ON_M) RoadProblem.here(ahead) else RoadProblem.of(ahead).sentence)
        }
    }

    private var saidLow: Pair<String, Long>? = null

    /** The vehicle stands on a road that is too low for it: never led on past the limit. Said again only after a while. */
    private fun turnFrom(limit: SizeLimit) {
        val now = SystemClock.elapsedRealtime()
        if (saidLow?.let { it.first == limit.key && now - it.second < NarrowRoads.AGAIN_MS } == true) return
        saidLow = limit.key to now
        announce("${RoadProblem.here(ProblemAhead(RecordKind.LIMIT, limit.dimension, limit.limit, limit.road, 0.0, limit.at, limit.key))} ${Fixed.TURN_ROUND}")
    }

    /** Parked, or given up, with the app out of sight: guidance ends, and Resume takes it up again. */
    fun pause() {
        if (active == null) return
        stopWorking()
        stopFollowing()
    }

    /** The request being worked out: guidance waits until it is answered. */
    private var replanFor by mutableStateOf<ReplanRequest?>(null)
    /** Another way on is being worked out. */
    val replanning: Boolean get() = replanFor != null
    override val routing: Boolean get() = replanning || working != null || checkJob?.isActive == true

    private fun dropReplan() {
        replanJob?.cancel()
        replanFor?.let {
            replanFor = null
            guide.answer(it, null, false)
        }
    }

    /** The next warning, or limit the driver chose to pass, while it is close ahead. None off the route: it isn't on that road any more. */
    fun warningAhead(): PlacedWarning? {
        val along = progress?.takeIf { !it.offRoute }?.alongM ?: return null
        // The next one, before that of the street the vehicle is on already.
        return active?.warnings?.filter { along in it.alongM - WARNING_M..it.toM + 20 }?.minByOrNull { if (it.alongM + 20 < along) WARNING_M else it.alongM - along }
    }

    fun tick(elapsed: Long) {
        // Whatever changed the vehicle, a route worked out for other sizes is never followed.
        val route = active
        if (route != null && route.figures != figures(now())) replan()
        if (undo != null && elapsed > undoUntil) undo = null
        quicker?.let { if (active !== it.of || progress?.offRoute == true) quicker = null else if (elapsed > quickerUntil) leaveQuicker() }
        // The place the choice was about is behind: there is nothing left to choose.
        if (stuck?.why == Why.RECHECKED && !parkingOpen && (progress?.alongM ?: 0.0) > stuckUntilM) leaveStuck(all = true)
        lookAhead()
        tellZones()
        tellNarrow(elapsed)
        if (elapsed - checkedAt > RECHECK_MS) recheck(elapsed)
        if (elapsed - lanesCheckedAt > RECHECK_MS) recheckLanes(elapsed)
    }

    private var lanesCheckedAt = 0L

    /** May the lanes still be driven, also the one the vehicle is on? An order can start at midnight, or the user may have deleted one. */
    private fun recheckLanes(elapsed: Long) {
        lanesCheckedAt = elapsed
        val a = active ?: return
        val p = progress ?: return
        val stops = a.stops.drop(p.nextStop)
        val n = now()
        val vehicle = n.vehicle ?: return
        val here = n.fix?.position ?: return
        if (working != null || stops.none { it.lane != null }) return
        scope.launch {
            val ready = lanes.ready(stops, vehicle, here)
            // Planning again leaves them out, and says so.
            if ((ready.leftOut + ready.news).isNotEmpty() && active === a && progress?.nextStop == p.nextStop && working == null) request(stops, a.allowed, Why.RECHECKED)
        }
    }

    // ---- as time passes ----

    /** Something new from the internet: the road ahead is looked at again at once. */
    fun trafficNews() {
        checkedAt = 0
        reviewedAt = 0
    }

    /**
     * Every few minutes, and so at once after a long stop: has a closure or an order come into force
     * on the road ahead? Then there is a new route, with one sentence to say why. Runs unseen, and
     * gives way to anything the driver asks for.
     */
    private fun recheck(elapsed: Long) {
        val a = active ?: return
        val p = progress ?: return
        if (!mayCheck(working != null || short != null, stuck?.why, p.offRoute) || checkJob?.isActive == true) return
        val n = now()
        val vehicle = n.vehicle ?: return
        if (noPosition(n) != null) return
        checkedAt = elapsed
        val stops = a.stops.drop(p.nextStop)
        val trip = trip(n, stops, a.allowed, a.figures, unasked = true).copy(keepOut = a.planned.zones.shut)
        val mps = n.fix?.speedMps ?: 0.0
        /** The vehicle may have reached a stop, or the driver changed something, in the meantime. */
        fun stillHolds() = active === a && progress?.nextStop == p.nextStop && working == null
        val review = elapsed - reviewedAt > REVIEW_MS
        checkJob = scope.launch {
            var ahead: InForce? = null
            try {
                val found = router.plan(Router.Budget.BETTER) { it.nowInForce(trip, a.route, p.alongM, p.nextStop - a.first, a.known) }
                if (found == null) {
                    if (review) review(a, trip, p.alongM, p.nextStop, ::stillHolds)
                    return@launch
                }
                ahead = found
                Log.i(TAG, "Now in force on the road ahead: ${found.kind.key}")
                val quick = trip.copy(stops = pois.marked(stops.map { it.place }), quick = true)
                var guidance: GuidanceRoute? = null
                val fromM = guide.state.alongM
                val old = a.guidance
                val began = SystemClock.elapsedRealtime()
                var asked = quick
                val result = router.plan(Router.Budget.ON_THE_WAY, patience) { planner ->
                    // From where the vehicle will be by then, still before whatever it is.
                    val rest = old.between(fromM, old.lengthM)
                    val lead = if (p.laneLeftM != null) null else Lead.of(rest, mps, tookS * SLOWER, minOf(Flat.project(found.at, rest).alongM / 2, p.toStopM - CLEAR_M))
                    if (lead != null) asked = lead.before(quick)
                    // Still away from where the driver has left the route, unless that leaves no way.
                    val avoiding = guide.avoiding
                    val away = if (avoiding.isEmpty()) null else planner.plan(asked.copy(exclusions = avoiding)) as? PlanResult.Planned
                    (away ?: planner.planOpening(asked, shortOnes(stops))).let { if (it is PlanResult.Planned && lead != null) lead.joined(it) else it }
                        .also { if (it is PlanResult.Planned) guidance = guidanceRoute(it, a.stops, p.nextStop, asked.cruiseMph, asked.figures.type.nearness) }
                }
                tookS = ((SystemClock.elapsedRealtime() - began) / 1000.0).coerceIn(3.0, 60.0 * Router.Budget.MOST_PATIENCE)
                patience = 1
                record("IN_FORCE", began, (result as? PlanResult.Planned)?.route)
                if (!stillHolds()) {
                    checkedAt = 0 // again, with things as they are now
                    return@launch
                }
                val before = progress?.remainingS ?: 0.0 // corrected by how the drive is going, like the new figure
                a.known += found.key
                when (result) {
                    is PlanResult.Planned -> {
                        // There is no other way, and this one is allowed (out of a closure, say): nothing changes.
                        if (found.key in result.met) {
                            found.zone?.let {
                                a.nowCharges(it.text)
                                knownZones.add(it.id)
                                announce("${Words.ahead(found)}. ${Fixed.NO_SHORT_WAY_ROUND}")
                            }
                            return@launch
                        }
                        val offer = closeInstead
                        val turns = ReplanRequest.turnsRound(result.route, guide.sureHeading)
                        begin(result, guidance!!, trip, a.stops, p.nextStop, Why.RECHECKED, turnsRound = turns)
                        closeInstead = offer
                        val news = Words.newRoute(found, (progress?.remainingS ?: before) - before) + if (turns) " ${Fixed.TURN_ROUND}" else ""
                        announce((listOf(news) + active?.stopsShort.orEmpty()).joinToString("\n"))
                        improve()
                    }
                    is PlanResult.Unreachable -> {
                        // The old route stays on the map; what to do about it waits until there is a moment for it.
                        a.warn(Words.ahead(found), found.at)
                        announce("${Words.ahead(found)}. ${Fixed.NO_WAY_ROUND}")
                        // A lane is skipped with its own button; near it, or a car park, is no use.
                        if (result.stop >= 0 && stops[result.stop].lane == null) {
                            val s = Stuck(asked, stops, result, false, vehicle, Why.RECHECKED)
                            stuck = s
                            stuckUntilM = a.warnings.last().alongM + PASSED_M
                            lookForParking(s.stop.wanted, s)
                        }
                    }
                }
            } catch (e: TookTooLong) {
                // Unseen work that came to nothing, unless the road ahead is closed: then it goes on from the next position.
                val found = ahead ?: return@launch
                // With more time, but the engine has other work too, and must cool down.
                patience = minOf(2 * patience, Router.Budget.MOST_PATIENCE)
                checkedAt = SystemClock.elapsedRealtime() - RECHECK_MS + PAUSE_MS
                if (a.lookingFor.add(found.key)) announce("${Words.ahead(found)}. ${Fixed.NO_WAY_ROUND_YET}")
            } catch (e: RoutingRefused) {
                now().say(e.message.orEmpty())
            }
        }
    }

    /**
     * Nothing is closed ahead. Has traffic changed the times, or is there a way now that saves five minutes or
     * more and is just as good for the vehicle? Then the driver is asked.
     */
    private suspend fun review(a: ActiveRoute, trip: Trip, alongM: Double, nextStop: Int, stillHolds: () -> Boolean) {
        val elapsed = SystemClock.elapsedRealtime()
        reviewedAt = elapsed
        val stops = pois.marked(trip.stops)
        val away = guide.avoiding
        val heading = guide.sureHeading.takeIf { trip.heading != null }
        val mps = now().fix?.speedMps ?: 0.0
        val toStopM = progress?.toStopM ?: return
        val old = a.guidance
        var guidance: GuidanceRoute? = null
        var quicker: Quicker? = null
        router.plan(Router.Budget.BETTER) { planner ->
            planner.review(trip.copy(stops = stops, heading = heading, exclusions = away), a.planned, alongM, nextStop - a.first).also { r ->
                if (abs(r.route.slowedS - a.route.slowedS) > 30) guidance = guidanceRoute(a.planned.with(r.route), a.stops, a.first, trip.cruiseMph, trip.figures.type.nearness)
                val better = r.better ?: return@also
                if (elapsed - refusedAt < REFUSED_MS && r.savesS < refusedS + QUICKER_S) return@also
                // By the time there is an answer the vehicle is farther on: they must part only after that.
                val near = old.between(alongM, minOf(alongM + SHARED_M, old.lengthM))
                var way: PlanResult.Planned? = better
                if (Swap.sharedM(better.route.points, near) < mps * ANSWER_S) {
                    val lead = Lead.of(old.between(alongM, old.lengthM), mps, ANSWER_S, toStopM - CLEAR_M)
                    val later = lead?.before(trip.copy(stops = stops, heading = heading, exclusions = away, mayTurn = false))
                    way = later?.let { planner.plan(it) as? PlanResult.Planned }?.let { lead.joined(it) }?.takeIf { ZonePlanner.improves(it, a.planned.with(r.route), alongM, trip.options) }
                }
                val saves = r.route.secondsFrom(alongM) - (way ?: return@also).route.seconds
                if (saves >= QUICKER_S) quicker = Quicker((saves / 60).toLong(), way, guidanceRoute(way, a.stops, nextStop, trip.cruiseMph, trip.figures.type.nearness), trip, a, nextStop, Swap.sharedM(way.route.points, near), alongM)
            }
        }
        if (!stillHolds()) return
        guidance?.let {
            a.retimed(it.route, it)
            guide.retimed(it)
        }
        quicker?.let { offer(it) }
    }

    /** A quicker way the driver is being asked about. */
    var quicker by mutableStateOf<Quicker?>(null)
        private set
    private var quickerUntil = 0L
    /** What was refused last, or not answered, and when: it isn't asked again for a while, unless there is much more to gain. */
    private var refusedS = 0.0
    @Volatile private var refusedAt = -REFUSED_MS

    private fun offer(q: Quicker) {
        if (quicker != null || !Swap.fits(q.sharedM, guide.state.alongM - q.fromM)) return
        Log.i(TAG, "Quicker way: saves ${q.minutes} min")
        val why = if (q.of.guidance.queues().any { it.toM > q.fromM }) "Congestion ahead." else "There is a quicker way."
        val saves = if (q.minutes > 60) "Re-routing can save more than an hour." else "Re-routing can save ${q.minutes} minutes."
        val heard = ask("$why $saves Would you like me to re-route?") { yes -> if (quicker === q) if (yes == true) takeQuicker() else leaveQuicker(said = yes == false) }
        if (!heard) return
        quicker = q
        quickerUntil = SystemClock.elapsedRealtime() + QUICKER_MS
    }

    fun takeQuicker() {
        val q = quicker ?: return
        quicker = null
        if (active !== q.of || progress?.nextStop != q.nextStop || working != null || progress?.offRoute == true) return
        if (!Swap.fits(q.sharedM, guide.state.alongM - q.fromM + 2 * (now().fix?.speedMps ?: 0.0))) {
            announce("It's too late for that turn. I'll look again.")
            trafficNews()
            return
        }
        // The hand on the screen, or the conversation, may have taken the time of a check that is running.
        checkJob?.cancel()
        val offer = closeInstead
        begin(q.planned, q.guidance, q.trip, q.of.stops, q.nextStop, Why.RECHECKED)
        closeInstead = offer
        announce("Re-routing.")
    }

    fun leaveQuicker(said: Boolean = false) {
        val q = quicker ?: return
        quicker = null
        refusedS = q.minutes * 60.0
        refusedAt = SystemClock.elapsedRealtime()
        if (said) announce("OK, staying on this route.")
    }

    /** Something new on the way, in one sentence: shown for a moment, and said unless muted. Never to be answered. */
    private fun announce(text: String) = guide.announce(text)

    fun cancelRoute() {
        // Cancel has just taken Undo's place: a touch meant for Undo mustn't throw the route away.
        if (undoUntil > 0 && SystemClock.elapsedRealtime() - undoUntil in 0..UNDO_SETTLE_MS) return
        stopWorking()
        saved = remaining ?: return
        undo = null
        clear()
    }

    fun undoRecent() {
        val u = undo ?: return
        stopWorking()
        clearStuck()
        undo = null
        saved = u.saved
        recents = u.recents
        store.recents = recents
        val old = u.active
        val route = u.route
        when {
            old == null || route == null -> clear()
            // Past one of its stops the old route can't simply be taken up again.
            route.stops.size < old.stops.size - old.first -> request(route.stops, route.allowed, Why.RESUMED)
            else -> {
                active = old
                guide.start(old.guidance, now().utcMs, begins = false)
                keep()
            }
        }
    }

    // ---- short of a narrow street ----

    /** All that follows from having stopped short of a street; over as one, with the route it belongs to. In memory only. */
    private var shortOf = ShortOf()
    private var goInJob: Job? = null
    /** The stop to whose narrow street, or into whose estate, the vehicle has gone in; until it is somewhere else. */
    private var wentIn: LatLon? = null
    /** When the vehicle last moved. */
    private var movedAt = 0L
    /** The narrow street at the end of the way to the next stop, for a route that goes all the way. */
    private var streetAhead: Triple<ActiveRoute, Int, StreetToStop?>? = null

    /** Notes when the vehicle goes in along the route itself. */
    private fun noteStreet() {
        val here = now().fix?.position ?: return
        wentIn?.let { if (Flat.metres(here, it) > BEYOND_M) wentIn = null }
        val a = active ?: return
        val next = progress?.nextStop ?: return
        val stop = a.stops.getOrNull(next) ?: return
        if (a.narrow.isEmpty() || stop.instead != null || stop.lane != null || wentIn == stop.wanted.at) return
        val known = streetAhead?.takeIf { it.first === a && it.second == next } ?: run {
            val startM = a.route.legs.take(next - a.first).sumOf { Flat.length(it.points) }
            val endM = startM + Flat.length(a.route.legs[next - a.first].points)
            Triple(a, next, StreetToStop.at(a.narrow, startM, endM, a.guidance::between)?.first).also { streetAhead = it }
        }
        if (known.third?.entered(came.toList()) == true && Flat.metres(here, stop.wanted.at) <= BEYOND_M) wentIn = stop.wanted.at
    }
    private var goInAgain = 0L

    /** The first stop still ahead whose street the driver could stay out of. */
    fun shortOffer(): ShortOffer? {
        val a = active ?: return null
        val p = progress ?: return null
        if (p.offRoute || working != null || now().fix == null) return null
        var startM = 0.0
        a.route.legs.forEachIndexed { leg, l ->
            val endM = startM + Flat.length(l.points)
            val at = a.first + leg
            val stop = a.stops[at]
            if (at >= p.nextStop && stop.lane == null && stop.instead == null) {
                val (street, fromM) = StreetToStop.at(a.narrow, maxOf(startM, p.alongM), endM, a.guidance::between) ?: (null to 0.0)
                if (street != null) {
                    val rest = a.stops.drop(p.nextStop)
                    val trip = trip(now(), rest, a.allowed, a.figures)
                    return ShortOffer(at - p.nextStop, stop, street, a.planned.shortOf(trip, at - p.nextStop, leg, fromM - startM, street.shutAt), trip)
                }
            }
            startM = endM
        }
        return null
    }

    /** "As close as possible" on the route page. The present route holds until there is one that ends before the street. */
    fun stopShort() {
        if (now().vehicle == null || now().fix == null) return
        val o = shortOffer() ?: return
        val stops = remaining?.stops ?: return
        clearStuck()
        run("Looking for the closest place to stop…") {
            val found = router.plan { it.closest(o.trip, o.result) { at, radius -> search.streetPointsBlocking(at, radius) } }
            if (found == null) return@run now().say("There is nowhere near it that this vehicle can stop")
            val near = Stop(near(o.stop, found), instead = o.stop.wanted, item = o.stop.item, street = o.street)
            request(stops.mapIndexed { i, s -> if (i == o.at) near else s }, o.trip.allowed, Why.CHOSEN)
        }
    }

    /** The same stop, once chosen: the driver may think again. */
    val shortStop: Stop? get() = active?.let { a -> a.stops.drop(progress?.nextStop ?: a.first).firstOrNull { it.street != null } }

    /** "All the way" on the route page. */
    fun goAllTheWay() {
        val r = remaining ?: return
        val s = shortStop ?: return
        request(r.stops.map { if (it === s) it.allTheWay() else it }, r.allowed, Why.CHOSEN)
    }

    private fun isBehind(a: ActiveRoute, stop: Int) {
        shortOf.beyond = if (a.stops[stop].street == null) null else Beyond(a.stops, stop, a.allowed, a.figures, SystemClock.elapsedRealtime())
    }

    /**
     * Has the driver gone into the street that the route stays out of? Then guidance goes on to the real place, from where
     * the vehicle is, without a question. True while that holds: nothing leads back out of it meanwhile.
     */
    private fun goesIn(seen: List<ProblemAhead> = emptyList()): Boolean {
        val n = now()
        val here = n.fix?.position ?: return false
        val a = active
        val next = a?.let { progress?.nextStop ?: it.first }
        val b = if (a != null && next != null && a.stops.getOrNull(next)?.street != null) Beyond(a.stops, next, a.allowed, a.figures, 0) else shortOf.beyond ?: return false
        val elapsed = SystemClock.elapsedRealtime()
        if (Flat.metres(here, b.stop.wanted.at) > BEYOND_M || b === shortOf.beyond && elapsed - b.atMs > BEYOND_MS || sizes(n.vehicle) != b.figures) {
            if (b === shortOf.beyond) shortOf.beyond = null
            return false
        }
        if (n.motion != MotionState.MOVING) return false
        if (!b.street.entered(came.toList()) && !b.street.isOn(seen)) {
            // The look along the road comes in between: only the vehicle's own track tells that it is out again.
            if (b.street.left(cameSinceIn())) shortOf.noWayIn = 0
            return false
        }
        // Something further in is in the way. The usual search for a way on takes over: better out again than nothing.
        if (shortOf.noWayIn >= TRIES_IN) return false
        wentIn = b.stop.wanted.at
        // Whatever the driver has asked for comes first.
        if (goInJob?.isActive != true && working == null && elapsed >= goInAgain && noPosition(n) == null) goIn(n, b)
        return true
    }

    private fun cameSinceIn(): List<LatLon> = came.takeLast((cameCount - shortOf.wentInFrom).toInt())

    private fun goIn(n: Now, b: Beyond) {
        shortOf.wentInFrom = cameCount - b.street.now(came.toList())
        val behind = b === shortOf.beyond
        leadOn(n, b, b.stops.mapIndexed { i, s -> if (i == b.at) s.allTheWay() else s }, b.at, "Into the street after all") { found ->
            if (found) {
                shortOf.noWayIn = 0
                shortOf.beyond = null
                shortOf.turnedIn = TurnedIn(b, behind)
            } else if (++shortOf.noWayIn == TRIES_IN) {
                wentIn = null
                lost = active != null
                saidLooking = true
                announce(Fixed.NO_WAY_YET)
            }
        }
    }

    /**
     * The driver went into the street, and has come out of it the same way without reaching the place: too tight, perhaps.
     * Then it is as they had chosen before. True while that is so and being worked out.
     */
    private fun comesOut(): Boolean {
        val t = shortOf.turnedIn ?: return false
        val a = active
        val at = t.from.at
        // Reached, or something else is being driven to.
        if (a == null || a.stops.getOrNull(at)?.let { it.street == null && it.wanted.at == t.from.stop.wanted.at } != true || (progress?.nextStop ?: a.first) > at) {
            shortOf.turnedIn = null
            return false
        }
        if (!t.from.street.left(cameSinceIn())) return false
        wentIn = null
        val next = if (t.wasBehind) at + 1 else at
        if (next > t.from.stops.lastIndex) {
            saved = null
            clear()
            shortOf.beyond = t.from
            return true
        }
        val n = now()
        if (goInJob?.isActive != true && working == null && SystemClock.elapsedRealtime() >= goInAgain && noPosition(n) == null) {
            leadOn(n, t.from, t.from.stops, next, "Out of the street again") { found ->
                if (found) {
                    shortOf.turnedIn = null
                    if (t.wasBehind) shortOf.beyond = t.from
                }
            }
        }
        return true
    }

    /** Unseen: the way on from here to [stops], of which [next] comes first. [done] is told whether there is one and it is being followed. */
    private fun leadOn(n: Now, b: Beyond, stops: List<Stop>, next: Int, what: String, done: (found: Boolean) -> Unit) {
        val before = active
        val trip = trip(n, stops.drop(next), b.allowed, b.figures).copy(quick = true)
        goInAgain = SystemClock.elapsedRealtime() + PAUSE_MS
        dropReplan()
        goInJob = scope.launch {
            val began = SystemClock.elapsedRealtime()
            var guidance: GuidanceRoute? = null
            val got = try {
                val marked = pois.marked(trip.stops)
                router.plan(Router.Budget.ON_THE_WAY) { planner ->
                    (planner.planOpening(trip.copy(stops = marked), shortOnes(stops.drop(next))) as? PlanResult.Planned)?.also { guidance = guidanceRoute(it, stops, next, trip.cruiseMph, trip.figures.type.nearness) }
                }
            } catch (e: RoutingRefused) {
                null // tried again shortly, while the vehicle is still there
            }
            Log.i(TAG, "$what: ${got?.route?.metres?.toInt() ?: "no route"}")
            record("WENT_IN", began, got?.route)
            if (active !== before || working != null) return@launch
            if (got != null) begin(got, guidance!!, trip, stops, next, Why.REROUTED)
            done(got != null)
        }
    }

    // ---- when there is no way there ----

    private fun unreachable(s: Stuck) {
        val moving = now().motion == MotionState.MOVING
        // For a lane there is nothing to choose: near it, or a car park, is no use. The same when there is no road on from its end.
        val at = s.stops.getOrNull(s.at)?.takeIf { !s.atStart }
        val lane = at?.lane ?: s.stops.getOrNull(s.at - 1)?.lane?.takeIf { it.isEnd && !s.atStart }
        if (lane != null) {
            val name = lane.lane.name
            announce(if (at?.lane != null) "There is no way by road to $name for this vehicle: left out" else "There is no way on by road from the end of $name: left out")
            val rest = s.stops.filter { !lane.goesWith(it.lane) }
            if (at?.lane != null || at?.item != null) lanes.dealtWith(s.stops.first { lane.goesWith(it.lane) }, ItemState.SKIPPED, rest.firstOrNull())
            if (rest.isEmpty()) {
                if (active == null) saved = null
                keep()
            } else request(rest, s.trip.allowed, s.why)
            return
        }
        if (s.atStart) {
            // Neither another place to stop nor a car park helps.
            s.result.tooLow?.let { turnFrom(it) }
            if (!moving) stuck = s else if (s.result.tooLow == null) announce(Words.cantReach(s, store.loadSettings()).first())
            return
        }
        // The buttons on a place and the planning screen are answered by the person who just pressed them. Otherwise,
        // the driver shouldn't have to answer anything (plan §5.6).
        if (moving && s.why !in ASKED_FOR) {
            if (s.isWaypoint) {
                // Left out, and said so.
                announce("Can't reach ${s.stop.wanted.name}: left out")
                request(s.stops.filterIndexed { i, _ -> i != s.at }, s.trip.allowed, s.why)
            } else {
                stuck = s
                findClosest(goAtOnce = true)
            }
            return
        }
        stuck = s
        // Ready by the time "Park nearby" is pressed, and greys it if there are none.
        lookForParking(s.stop.wanted, s)
    }

    /** "Continue": passes only the limits that are in the way, on this trip only. */
    fun continueAnyway() {
        val s = stuck ?: closeInstead?.takeIf { it.fitsAlone } ?: return
        if (s.fitsAlone) {
            now().dropTrailer()
            request(s.stops, s.trip.allowed, s.why)
        } else if (s.result.canContinue) {
            request(s.stops, s.trip.allowed + s.result.limits.map { it.key }, s.why)
        }
    }

    /** "Continue anyway" while going to the closest point: which limits that means is shown first. */
    fun askContinue() {
        stuck = closeInstead
    }

    fun readAll() {
        readingAll = true
    }

    fun skipStop() {
        val s = stuck ?: return
        request(s.stops.filterIndexed { i, _ -> i != s.at }, s.trip.allowed, s.why)
    }

    /** Back: nothing changes, except that a route which no longer holds stays cancelled. */
    fun leaveStuck(all: Boolean = false) {
        val wasOpen = closest != null
        closest = null
        if (wasOpen && !all) return
        val offer = closeInstead
        clearStuck()
        closeInstead = offer
    }

    fun closeAsPossible() = findClosest(goAtOnce = false)

    private fun findClosest(goAtOnce: Boolean) {
        val s = stuck ?: return
        parkJob?.cancel()
        run("Looking for the closest place to stop…") {
            val found = router.plan { it.closest(s.trip, s.result) { at, radius -> search.streetPointsBlocking(at, radius) } }
            when {
                found == null -> now().say("There is nowhere near it that this vehicle can stop")
                goAtOnce -> {
                    announce("Can't reach ${s.stop.wanted.name}: going as close as possible")
                    goClosest(s, found, offer = s)
                }
                else -> closest = found
            }
        }
    }

    fun acceptClosest() {
        val s = stuck ?: return
        closest?.let { goClosest(s, it) }
    }

    private fun goClosest(s: Stuck, c: ClosestPoint, offer: Stuck? = null) {
        request(s.stops.mapIndexed { i, stop -> if (i == s.at) Stop(near(stop, c), instead = stop.wanted) else stop }, s.trip.allowed, s.why, offer)
    }

    private fun near(stop: Stop, c: ClosestPoint) = Place("Near ${stop.wanted.name}", c.at, c.road)

    private fun clearStuck() {
        stuck = null
        readingAll = false
        closest = null
        closeInstead = null
        short = null
        closeParking()
    }

    // ---- park nearby ----

    /** From a place's details page. */
    fun parkNear(place: Place) {
        lookForParking(place, null)
        parkingOpen = true
    }

    /** From the "can't reach" choices, where the search has already begun, or while going to the closest point. */
    fun openParking() {
        closeInstead?.let { lookForParking(it.stop.wanted, it) }
        parkingOpen = true
    }

    fun closeParking() {
        parkingOpen = false
        if (stuck == null) {
            parkJob?.cancel()
            parking = null
        }
    }

    private fun lookForParking(place: Place, instead: Stuck?) {
        parkJob?.cancel()
        val n = now()
        val vehicle = n.vehicle ?: return
        val list = ParkList(place, instead = instead)
        parking = list
        noPosition(n)?.let {
            parking = list.copy(done = true)
            n.say("$it: can't check the way to a car park")
            return
        }
        val base = trip(n, listOf(Stop(place)), emptySet(), figures(n) ?: return)
        parkJob = scope.launch {
            val candidates = pois.parkingNear(place.at, vehicle, n.local)
            var refused: String? = null
            try {
                router.plan(Router.Budget.PARKING) { planner ->
                    ParkNearby.confirm(candidates, {}, { c ->
                        // It must be possible to drive in, not only to stop outside.
                        val way = planner.plan(base.copy(stops = listOf(Place("", c.poi.position, driveIn = true))))
                        way is PlanResult.Planned && way.notes.none { it.stopsShort }
                    }) { c -> scope.launch { parking = parking?.takeIf { it.near == place }?.let { it.copy(rows = it.rows + c) } } }
                }
            } catch (e: TookTooLong) {
                // The ones found so far are good.
            } catch (e: RoutingRefused) {
                refused = e.message // nothing can be checked, so nothing is listed
            }
            refused?.let { n.say(it) }
            scope.launch { parking = parking?.takeIf { it.near == place }?.copy(done = true) }
        }
    }

    /** "Go" on one of those car parks. */
    fun goToPark(found: Found, instead: Boolean = false) {
        val list = parking ?: return
        val place = Place(found.poi.name ?: "Car park near ${list.near.name}", found.poi.position)
        val s = list.instead
        closeParking()
        if (s == null) (if (instead) goInstead(place) else go(place))
        else request(s.stops.mapIndexed { i, stop -> if (i == s.at) Stop(place, instead = stop.wanted) else stop }, s.trip.allowed, s.why)
    }

    // ---- previous destinations ----

    fun forget(place: Place) {
        recents = recents - place
        store.recents = recents
    }

    fun forgetAll() {
        recents = emptyList()
        store.recents = recents
        saved = null
        keep()
    }

    companion object {
        /**
         * May the road ahead be checked for new closures? Not while the driver's own question is open, but a choice that
         * such a check itself has put up never stops the next one: nobody has to answer it.
         */
        fun mayCheck(busy: Boolean, waiting: Why?, offRoute: Boolean) = !busy && !offRoute && (waiting == null || waiting == Why.RECHECKED)

        private const val TAG = "FindIt"
        private const val UNDO_MS = 10_000L
        private const val UNDO_SETTLE_MS = 1_500L
        private const val RECHECK_MS = 180_000L
        private const val REVIEW_MS = 290_000L
        /** On the way another route is only offered when it saves this much. */
        private const val QUICKER_S = 300.0
        /** The question, and the time to answer it: how far on the vehicle will be, and how long it stays on the screen. */
        private const val ANSWER_S = 30.0
        private const val QUICKER_MS = 40_000L
        private const val REFUSED_MS = 900_000L
        /** A position this old is no longer where the vehicle is: soon when it was moving, later when it stood still. */
        private const val OLD_MOVING_MS = 30_000L
        private const val OLD_STANDING_MS = 600_000L
        private const val WALKING_MPS = 1.0
        /** Closer than this to the place counts as being there. */
        private const val SHORT_M = 50.0
        /** Someone has just pressed a button for this very place. */
        /** Then guidance says that it starts. */
        private val BEGINS = setOf(Why.CHOSEN, Why.GO, Why.REPLACED, Why.RESUMED)
        private val ASKED_FOR = setOf(Why.CHOSEN, Why.GO, Why.REPLACED)
        private const val WARNING_M = 500.0
        /** This close, the vehicle is as good as on the narrow street. */
        private const val NARROW_ON_M = 20.0
        private const val PASSED_M = 100.0
        /** So near to a stop behind it, and for so long, the vehicle may still be on its way there. */
        private const val BEYOND_M = 2_000.0
        private const val BEYOND_MS = 3_600_000L
        /** Standing for so long after stopping short of a place: the driver has walked there. */
        private const val STOOD_MS = 300_000L
        private const val TRIES_IN = 2
        private const val DRIVING_MPS = 3.0
        /** Without a route the road ahead is watched for as far as is driven in so many seconds: time to turn off it. */
        private const val LOOK_S = 45.0
        private const val LOOK_LEAST_M = 800.0
        private const val LOOK_MOST_M = 1_600.0
        private const val TRAIL_M = 120
        private const val TRAIL_STEP_M = 8
        private const val JUMP_M = 150.0
        private const val CAME_M = 3000
        private const val CAME_STEP_M = 15
        private const val SAME_PLACE_M = 30.0
        /** So long after a wrong turn the road should have been looked at. */
        private const val JUDGED_MS = 10_000L
        private const val PAUSE_MS = 15_000L
        /** The next search may take somewhat longer than the last. */
        private const val SLOWER = 1.3
        /** Room to be left before a stop or a junction. */
        private const val CLEAR_M = 100.0
        /** So far a better route is compared with the old one. */
        private const val SHARED_M = 5_000.0
        private const val ZONE_NEAR_M = 1_600.0
    }
}
