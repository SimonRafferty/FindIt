package uk.co.findit.satnav.guidance

import java.time.ZonedDateTime
import kotlin.math.abs
import kotlin.math.roundToInt
import uk.co.findit.satnav.core.Dimension
import uk.co.findit.satnav.core.DistanceUnit
import uk.co.findit.satnav.core.Fix
import uk.co.findit.satnav.core.Fixed
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.MotionState
import uk.co.findit.satnav.core.MotionTracker
import uk.co.findit.satnav.core.ProblemAhead
import uk.co.findit.satnav.core.RecordKind
import uk.co.findit.satnav.core.SizeLimit
import uk.co.findit.satnav.core.Requests
import uk.co.findit.satnav.core.Route

/** Something the app must do now. */
sealed class Cue {
    /** [LISTEN]: speak now. [DEAF]: no longer listening. */
    enum class Chime { SINGLE, DOUBLE, SOFT, LISTEN, DEAF }
    data class Play(val chime: Chime) : Cue()
    /** Say it, then call [Guidance.speechFinished] with [id]. [shorter]: the same without names, for when the voice hasn't got it ready.
     * [untilMs]: it must have begun by then, or not be said at all: after that it would still be going on at the turn, or be wrong. */
    data class Say(val id: Int, val text: String, val shorter: String? = null, val untilMs: Long? = null) : Cue()
    /** Muted: stop the voice at once. */
    data object StopSpeech : Cue()
    /** A line on the map that goes away by itself. Never a button. */
    data class Show(val text: String) : Cue()
    /** Plan this, then call [Guidance.planned]. Replaces any earlier request. */
    data class Replan(val request: ReplanRequest) : Cue()
    /** Show a big "Skip" button for [seconds]; pressed: [Guidance.skipWaypoint]. Not pressed: nothing to do. */
    data class AskSkip(val stop: Int, val seconds: Int) : Cue()
    data class WaypointReached(val stop: Int) : Cue()
    /** Back on the route that it had left. An answer to a [Replan] because of that is no longer wanted. */
    data object Rejoined : Cue()
    data object Arrived : Cue()
}

/** For the screen. Distances in metres. */
data class GuidanceState(
    /** Where to draw the vehicle: on the road when on the route, moving smoothly between fixes. */
    val position: LatLon?,
    val headingDeg: Double?, val headingSource: HeadingSource,
    /** No GPS: the position is worked out. Draw the vehicle faded. */
    val estimating: Boolean = false,
    /** Off the route, or waiting for a new one: no turn is shown. */
    val offRoute: Boolean = false,
    val step: Step? = null, val stepM: Double = 0.0,
    /** The one after, when it follows closely. */
    val then: Step? = null,
    val remainingM: Double = 0.0, val remainingS: Double = 0.0,
    /** UK time. */
    val arrival: ZonedDateTime? = null,
    /** Index into the trip's stops, and the way to go to it. */
    val nextStop: Int = 0, val toStopM: Double = 0.0, val toStopS: Double = 0.0,
    val alongM: Double = 0.0,
    /** On a green lane: which way to steer for the line (0 ahead, positive right), and what is left of the lane. */
    val steerDeg: Double? = null, val laneLeftM: Double? = null, val offLineM: Double? = null,
    /** Set when there is no way round a problem: offer the usual choices, without covering the map. */
    val noWayRound: RoadProblem? = null,
    val arrived: Boolean = false,
    /** What it goes by, for the drive recording. */
    val speedMps: Double = 0.0, val offM: Double = 0.0,
)

/**
 * Turns positions into guidance. One object for the whole app; use it from one thread. Everything
 * returns [Cue]s, in the order to act on them; [state] is for drawing.
 */
class Guidance(
    unit: DistanceUnit = DistanceUnit.MILES,
    usual: UsualTimes = UsualTimes(),
    private val typical: TypicalSpeeds? = null,
    /** Seconds the voice takes for a text; the default reckons 2.5 words a second. */
    speechSeconds: (String) -> Double = SpeechScheduler::estimate,
    /** Can the voice say this at once, names and all? */
    private val ready: (String) -> Boolean = { true },
) {
    var mode = SoundMode.CHIMES_AND_VOICE
    var muted = false
        private set
    /** For the app to store, for this vehicle. */
    val usualTimes: UsualTimes get() = arrival.learned
    /** Miles and yards or kilometres, on the way too. */
    var unit: DistanceUnit = unit
        set(value) {
            if (field != value) phrases = Phrases(value)
            field = value
        }

    private var phrases = Phrases(unit)
    private val speech = SpeechScheduler(speechSeconds)
    private val motion = MotionTracker()
    private val heading = HeadingFusion()
    private var arrival = ArrivalEstimator(usual, typical)
    private val decisions = Decisions()
    private var cues = ArrayList<Cue>()

    private var route: GuidanceRoute? = null
    private var tracker: RouteTracker? = null
    /** Index into route.steps of the next one. */
    private var next = 0
    private var chimes = ChimePoints()
    private var spoken = HashSet<Step>()
    /** Those said once more just before the turn, or left out there: see [lastCall]. */
    private var called = HashSet<Step>()
    /** The turn whose own instruction was the last to be said, and when that is over. */
    private var saidFor: Step? = null
    private var saidUntilMs = 0L
    /** The leg being driven. */
    private var leg = 0
    /** Positions in a row that were on the lane ahead, and going its way. */
    private var laneFixes = 0
    private var arrived = false

    private var fix: Fix? = null
    private var nowMs = 0L
    private var speed = 0.0
    private var smoothSpeed = 0.0
    /** The voice waits until a chime is over. */
    private var chimeUntilMs = 0L
    private var estimating = false
    /** Turns may have been passed over on an estimated position alone: see [backTo]. */
    private var guessed = false
    private var tripFrom: LatLon? = null
    private var underWay = false
    private val leaveM: Double get() = route?.leaveM ?: 35.0
    private val nearness: Double get() = route?.nearness ?: 1.0
    /** Slower than this, m/s, the vehicle hardly moves. */
    private val leastMps: Double get() = if (nearness < 0.5) 0.5 else 1.0

    private var requests = 0
    private var pending: ReplanRequest? = null
    private var pendingSinceMs = 0L
    private var pendingRemainingS = 0.0
    private var pendingToStopS = 0.0
    /** No answer to the last request: when and where to try again. */
    private var retryMs: Long? = null
    private var turningRound = false
    /** Answers in a row that came too late to be of use. */
    private var again = 0
    private var saidTurnMs: Long? = null
    /** Since when it is to be said how the new route goes on, after the vehicle has left the old one: see [onward]. */
    private var onwardMs: Long? = null
    private val askedSkip = HashSet<Int>()

    private var problems: List<RoadProblem> = emptyList()
    /** Problems already dealt with, or on the route when it was chosen: the route takes them into account. */
    private val known = HashSet<String>()
    private var checkedMs = 0L
    private var noWayRound: RoadProblem? = null
    /** The vehicle has left the route, and hasn't come back to it or got another. Until then nothing on that route concerns it. */
    private var strayed = false
    /** On a green lane, but well away from its line: see LaneExit. */
    var awayFromLane = false
    /** What has been said of the road ahead, one for each limit and approach. */
    private class Told(p: ProblemAhead, val saidMs: Long) {
        val kind = p.kind
        val dimension = p.dimension
        val limit = p.limit
        /** Its pieces: metres to each when last seen, and [drivenM] then. */
        val pieces = HashMap<String, Pair<Double, Double>>()
        /** At the last look: was the vehicle on it, and by [drivenM], where does it end as far as was seen? */
        var on = false
        var endM = 0.0
        /** The roads its pieces are on. */
        var roads = emptySet<String>()
        /** Said from far off, and not yet again near it. */
        var far = p.metres > FAR_M

        fun same(p: ProblemAhead) = kind == p.kind && dimension == p.dimension && limit == p.limit
    }
    private val saidAhead = ArrayList<Told>()
    /** What was ahead at the last look, with [drivenM] and the time then. Null while a route is followed. */
    private var lastAhead: Triple<List<ProblemAhead>, Double, Long>? = null
    /** All the way the vehicle has driven. */
    private var drivenM = 0.0

    val state: GuidanceState get() = makeState()
    /** Does what the route says next hold for the vehicle? */
    private val onIt: Boolean get() = !strayed && !(onLane && awayFromLane)
    /** Another way on is being worked out. */
    val waiting: Boolean get() = pending != null

    // ---- the route ----

    /**
     * A route the driver has chosen, with GPS time. Forgets the decisions of the trip before. [begins]: says so, unless
     * something more useful is due.
     */
    fun start(r: GuidanceRoute, utcMs: Long, begins: Boolean = false): List<Cue> = collect {
        decisions.clear()
        known.clear()
        askedSkip.clear()
        spoken.clear()
        speech.clear()
        pending = null
        retryMs = null
        noWayRound = null
        saidTurnMs = null
        tripFrom = fix?.position
        underWay = false
        turningRound = false
        adopt(r, utcMs, onTheWay = false)
        if (begins && !muted && mode.voice) speech.offerExtra(nowMs, Fixed.PROCEED)
    }

    /** Another vehicle is in use, with its own [usual] times. Before [start]. */
    fun useTimes(usual: UsualTimes) {
        arrival = ArrivalEstimator(usual, typical)
        route?.let { arrival.start(it) }
    }

    /**
     * Another route to the same stops, not asked for by [Cue.Replan]: a closure has begun, say. The
     * driver's decisions on this trip still hold.
     */
    fun changed(r: GuidanceRoute, turnsRound: Boolean = false): List<Cue> = collect {
        pending = null
        pendingSinceMs = nowMs
        retryMs = null
        noWayRound = null
        turningRound = turnsRound
        // Whoever brings such a route says so, with the reason.
        if (turnsRound) saidTurnMs = nowMs
        adopt(r, utcNow())
    }

    /** The very same route with new times: a delay on it has been reported, or is over. */
    fun retimed(r: GuidanceRoute): List<Cue> = collect {
        if (route?.points?.size != r.points.size) return@collect
        route = r
        arrival.start(r, same = true)
    }

    /** Roads to stay away from in such a route: where the driver has left the route on this trip. */
    val avoiding: List<Requests.Exclusion> get() = decisions.everything

    /** After [Cue.Arrived]: the route goes, but what is being said is finished. */
    fun finish() {
        route = null
        tracker = null
        pending = null
        retryMs = null
        noWayRound = null
    }

    /** Something the driver should know now: shown, and said when nothing else is. */
    fun announce(text: String): List<Cue> = collect {
        cues.add(Cue.Show(text))
        speak { Phrases.aloud(text) }
        guide()
    }

    /** Only said, not shown: from the off-road guide, which has its own part of the screen. */
    fun say(text: String): List<Cue> = collect {
        speak { Phrases.aloud(text) }
        guide()
    }

    /** The route is cancelled. */
    fun stop(): List<Cue> = collect {
        route = null
        tracker = null
        pending = null
        retryMs = null
        noWayRound = null
        arrived = false
        decisions.clear()
        silence()
    }

    /** [onTheWay]: instead of another one on the same trip. */
    private fun adopt(r: GuidanceRoute, utcMs: Long, onTheWay: Boolean = true) {
        lastAhead = null
        strayed = false
        awayFromLane = false
        onwardMs = null
        route = r
        tracker = RouteTracker(r, fix?.position)
        next = 0
        leg = 0
        chimes = ChimePoints(nearness)
        spoken.clear()
        laneFixes = 0
        guessed = false
        arrived = false
        arrival.start(r, onTheWay = onTheWay)
        // What is on the route now, the planner has allowed or could not avoid.
        problems.filter { onRoute(it, r, 0.0, utcMs) }.forEach { known.add(it.id) }
    }

    /** The answer to [request]: null when there is no route at all. Answers to older requests are ignored. [shutAhead]: the road ahead of the vehicle really is shut. */
    fun planned(request: ReplanRequest, answer: GuidanceRoute?, turnsRound: Boolean, shutAhead: Boolean = false): List<Cue> = collect {
        if (request.id != pending?.id) return@collect
        pending = null
        val problem = request.problem
        if (answer == null) {
            tracker?.reset()
            if (problem != null) {
                noWayRound = problem
                known.add(problem.id)
                if (underWay) tell("${problem.sentence} ${Fixed.NO_WAY_ROUND}")
            }
            // Also when it has left the route while a way round something was worked out.
            if (request.reason != Reason.PROBLEM || strayed) retryMs = nowMs + RETRY_MS
            return@collect
        }
        retryMs = null
        noWayRound = null
        val utc = utcNow()
        adopt(answer, utc)
        turningRound = turnsRound
        // Worked out for where the vehicle was: when it has driven past the first turn meanwhile, ask again from here.
        if (!turnsRound && answer.laneOn(0) == null && again < MOST_AGAIN && speed > 3 && fix?.let { offStart(answer, it.position) > 35 } == true) {
            again++
            strayed = true
            val (left, toStop) = pendingRemainingS to pendingToStopS
            request(request.reason, problem, request.firstStop)
            pendingRemainingS = left
            pendingToStopS = toStop
            return@collect
        }
        again = 0
        // A soft chime, and how it goes on from here.
        if (request.reason == Reason.LEFT_ROUTE) {
            chime(Cue.Chime.SOFT)
            if (!turnsRound) onwardMs = nowMs
        }
        if (problem != null) {
            known.add(problem.id)
            if (underWay) {
                val minutes = ((arrival.remainingS(0.0, answer.lengthM, utc) - pendingRemainingS) / 60).roundToInt()
                val change = when {
                    minutes >= 1 -> Fixed.longer(minutes.coerceAtMost(999).toLong())
                    minutes <= -1 -> Fixed.NEW_ROUTE
                    else -> Fixed.SAME_TIME
                }
                tell("${problem.sentence} $change" + if (turnsRound) " ${Fixed.TURN_ROUND}" else "")
            }
        }
        if (turnsRound && problem == null && (saidTurnMs?.let { nowMs - it > 180_000 } != false)) {
            saidTurnMs = nowMs
            tell(if (shutAhead) "${Fixed.NO_WAY_THROUGH} ${Fixed.TURN_ROUND}" else Fixed.TURN_ROUND)
        }
        if (request.reason == Reason.LEFT_ROUTE && answer.route.legs.size > 1 && answer.firstStop !in askedSkip) {
            val extra = arrival.remainingS(0.0, answer.legEnds[0], utc) - pendingToStopS
            if (turnsRound || extra > MISSED_S) {
                askedSkip.add(answer.firstStop)
                cues.add(Cue.AskSkip(answer.firstStop, 10))
                val stop = answer.firstStop
                speak { if (nextStop() == stop) "Skip waypoint ${Phrases.letter(stop)}?" else null }
            }
        }
    }

    /** How far along the route this leg can bring the vehicle: a lane may be joined partway, but not at its very end. */
    private fun GuidanceRoute.reachOf(leg: Int): Double = laneOn(leg + 1)?.let { it.toM - minOf(30.0, (it.toM - it.fromM) / 3) } ?: legEnds[leg]

    /** Metres from the first part of a route. */
    private fun offStart(r: GuidanceRoute, p: LatLon): Double = Flat.project(p, r.points.take(r.indexAt(1500.0) + 2)).offM

    /** The driver pressed Skip, or on a lane Leave lane. A lane goes as a whole: its start and its end are one thing to the driver. */
    fun skipWaypoint(): List<Cue> = collect {
        val r = route ?: return@collect
        val stops = if (r.laneOn(leg + 1) != null) 2 else 1
        if (leg + stops > r.legEnds.lastIndex) return@collect
        // It is being worked out already: let it finish.
        if (pending?.reason == Reason.SKIPPED && pending?.firstStop == nextStop() + stops) return@collect
        request(Reason.SKIPPED, null, nextStop() + stops)
    }

    private val onLane: Boolean get() = route?.laneOn(leg) != null

    private fun nextStop() = (route?.firstStop ?: 0) + leg

    // ---- sounds ----

    /** Unmuted, it says again what still matters: first a limit ahead, then what to do next. */
    fun mute(on: Boolean): List<Cue> = collect {
        val was = muted
        muted = on
        if (on) silence() else if (was && mode.voice) {
            warningAgain()?.let { speech.offerFirst(nowMs, it) }
            turnAgain()
            guide()
        }
    }

    /** The limit or closure that is still in front of the vehicle, with the distance as it is when it is said. */
    private fun warningAgain(): (() -> String?)? {
        val r = route
        noWayRound?.let { p -> if (r != null && !arrived && onIt && onRoute(p, r, along(), utcNow())) return { Phrases.aloud("${p.sentence} ${Fixed.NO_WAY_ROUND}") } }
        val (list, at, ms) = lastAhead ?: return null
        if (nowMs - ms > AHEAD_OLD_MS) return null
        return {
            val driven = drivenM - at
            val left = list.filter { it.untilM > driven }.map { ProblemAhead(it.kind, it.dimension, it.limit, it.road, maxOf(0.0, it.metres - driven), it.at, it.key, it.untilM - driven) }
            left.firstOrNull()?.let { p -> Phrases.aloud(warning(listOf(p) + left.drop(1).filter { together(p, it) })) }
        }
    }

    /** The instruction for the next turn, also at a standstill and when it has been said before. */
    private fun turnAgain() {
        val r = route ?: return
        val s = toCome(r) ?: return
        if (arrived || pending != null || !onIt || onLane && !s.offLane) return
        val then = followsClosely(r, s)
        // Said now. One that is still far off is said again when it is due, as ever.
        if (s.atM - along() <= talkM(s, then)) spoken.add(s)
        speech.offerTurn(nowMs) {
            if (!onIt || r !== route || toCome(r) !== s) return@offerTurn null
            val d = s.atM - along()
            (if (d > 0) fitting(s, d, then) else null) ?: SpeechScheduler.Words(phrases.now(s), null, inTime(phrases.now(s), d))
        }
    }

    /** The next step, but not a stop that counts as reached though it is still a little ahead. */
    private fun toCome(r: GuidanceRoute): Step? = r.steps.drop(next).firstOrNull { s -> s.stop.let { it == null || it >= nextStop() } }

    /** An answer to something pressed: said although guidance is muted, but after a turn or warning that is due. */
    fun confirm(text: String): List<Cue> = collect {
        if (mode.voice) speech.offer(nowMs) { Phrases.aloud(text) }
        guide()
    }

    /** What [confirm] was given isn't to be said any more, or no further. */
    fun takeBack(text: String): List<Cue> = collect {
        if (speech.drop(Phrases.aloud(text))) cues.add(Cue.StopSpeech)
    }

    fun speechFinished(id: Int) = speech.finished(id)

    private fun silence() {
        speech.stop()
        cues.add(Cue.StopSpeech)
    }

    private fun chime(c: Cue.Chime) {
        // The voice is timed to end before them, but when it doesn't they sound all the same: they say how far it is.
        if (!muted && mode.chimes) {
            cues.add(Cue.Play(c))
            chimeUntilMs = nowMs + CHIME_MS
        }
    }

    private fun speak(text: () -> String?) {
        if (!muted && mode.voice) speech.offer(nowMs, text)
    }

    /** Shown and said. Muted: only shown. */
    private fun tell(text: String) {
        cues.add(Cue.Show(text))
        speak { Phrases.aloud(text) }
    }

    // ---- sensors ----

    /** [rightDegPerS]: turn rate about the vertical (gyroscope projected on gravity), positive to the right. */
    fun onGyro(elapsedMs: Long, rightDegPerS: Double) = heading.gyro(elapsedMs, rightDegPerS)

    /** Degrees from true north. Used only while nothing better is known. */
    fun onCompass(deg: Double) = heading.compass(deg)

    /** New closures and limits for this vehicle: the whole list each time. Ones off the route change nothing. */
    fun onProblems(list: List<RoadProblem>): List<Cue> = collect {
        problems = list
        checkProblems()
    }

    /**
     * What is in this vehicle's way on the road being driven while it follows no route: everything each time, nearest
     * first. Said with the distance, limits at the same place in one sentence, and each once in one approach: after the vehicle has been elsewhere it
     * is said again, but never to one that waits in front of it.
     */
    fun onAhead(list: List<ProblemAhead>): List<Cue> = collect {
        if (onLane || route != null && !arrived && pending == null && !strayed && (tracker?.offM ?: 0.0) <= leaveM) {
            lastAhead = null
            return@collect
        }
        lastAhead = Triple(list, drivenM, nowMs)
        // One limit can lie on several pieces of a road, end to end.
        val before = ArrayList<Pair<ProblemAhead, Told>>()
        val fresh = ArrayList<ProblemAhead>()
        for (p in list) {
            val told = before.lastOrNull { (q, t) -> t.same(p) && p.metres <= maxOf(q.metres, q.untilM) + JOINED_M }?.second
                ?: saidAhead.firstOrNull { t -> t.pieces[p.key]?.let { !anew(it, p) } == true }
                // The vehicle has been on it since the last look, and on the same road it goes on. (Another street with the same figure is said.)
                ?: saidAhead.firstOrNull { t -> t.on && t.same(p) && p.road in t.roads && drivenM + p.metres <= t.endM + JOINED_M }
                ?: Told(p, nowMs).takeIf { fresh.isEmpty() || together(fresh[0], p) }?.also { entry ->
                    fresh.add(p)
                    saidAhead.forEach { it.pieces.remove(p.key) }
                    saidAhead.removeAll { it.pieces.isEmpty() }
                    saidAhead.add(entry)
                    if (saidAhead.size > MOST_SAID) saidAhead.removeAt(0)
                }
                ?: continue // at the next look
            told.pieces[p.key] = p.metres to drivenM
            before.add(p to told)
        }
        for (t in saidAhead) {
            val seen = before.filter { it.second === t }.map { it.first }
            t.on = seen.any { it.metres < ON_IT_M }
            t.endM = drivenM + (seen.maxOfOrNull { it.untilM } ?: 0.0)
            t.roads = seen.mapNotNull { it.road }.toSet()
        }
        if (fresh.isNotEmpty()) {
            tell(warning(fresh))
        } else {
            // Once more near it, briefly, if it was said from far off.
            val near = saidAhead.mapNotNull { t -> before.firstOrNull { it.second === t }?.first?.takeIf { t.far && it.metres <= NEAR_M }?.let { t to it } }
            if (near.isNotEmpty()) {
                near.forEach { it.first.far = false }
                val again = near.map { it.second }
                val metres = again.minOf { it.metres }
                tell(if (metres < ON_IT_M) RoadProblem.here(again) else "${RoadProblem.reminder(again)}, in ${phrases.distance(metres)}.")
            }
        }
        guide()
    }

    /** Has [onAhead] said this limit in the last [withinMs]? The route that comes next needn't repeat it. */
    fun hasSaid(l: SizeLimit, withinMs: Long): Boolean = saidAhead.any { t ->
        t.dimension == l.dimension && t.limit == l.limit && (l.key in t.pieces || l.road != null && l.road in t.roads) && nowMs - t.saidMs < withinMs
    }

    private fun warning(all: List<ProblemAhead>): String =
        if (all[0].metres < ON_IT_M) RoadProblem.here(all) else "${RoadProblem.ahead(all).dropLast(1)}, in ${phrases.distance(all[0].metres)}."

    /** Two limits on the same stretch of road. The vehicle on the [first] now will come to the other before that one ends. */
    private fun together(first: ProblemAhead, p: ProblemAhead): Boolean =
        first.kind == RecordKind.LIMIT && p.kind == RecordKind.LIMIT && p.metres <= maxOf(first.metres + JOINED_M, if (first.metres < ON_IT_M) first.untilM else 0.0)

    /** Has the vehicle driven farther since it was last seen than straight towards it? Then it has been away. */
    private fun anew(seen: Pair<Double, Double>, p: ProblemAhead): Boolean {
        val (metres, at) = seen
        val on = metres < ON_IT_M && p.metres < ON_IT_M
        return drivenM - at - (metres - p.metres) > if (on) ON_IT_LONG_M else AWAY_M
    }

    fun onFix(f: Fix): List<Cue> = collect {
        val before = fix
        // Older or very poor fixes are no better than none: carry on as in a tunnel.
        if (before != null && f.elapsedMillis <= before.elapsedMillis) return@collect
        if ((f.accuracyM ?: 0.0) > POOR_M && route != null) {
            advance(f.elapsedMillis)
            return@collect
        }
        motion.update(f)
        // Standing still the positions wander, which is no way driven.
        if (before != null && motion.state != MotionState.STOPPED) drivenM += Flat.metres(before.position, f.position)
        nowMs = maxOf(nowMs, f.elapsedMillis)
        fix = f
        estimating = false
        speed = motion.speedMps ?: 0.0
        val dt = ((f.elapsedMillis - (before?.elapsedMillis ?: f.elapsedMillis)) / 1000.0).coerceIn(0.0, 3.0)
        smoothSpeed += (speed - smoothSpeed) * if (before == null) 1.0 else dt / (dt + 1.5)
        val stopped = motion.state == MotionState.STOPPED
        val course = f.bearingDeg ?: heading.headingDeg
        val r = route
        val t = tracker
        val left = if (r != null && t != null && !arrived) t.update(f, speed, course, r.reachOf(leg), onLane, strayed) else null
        // On a lane the map's line isn't to be believed: GPS and gyroscope only.
        val road = if (r != null && t != null && t.sure && !onLane) r.headingAt(t.alongM, maxOf(4.0, speed)) else null
        if (guessed && r != null && t != null && t.offM <= r.leaveM) backTo(r, t)
        if (strayed && r != null && t != null && t.back) rejoined(r, t)
        heading.fix(f.elapsedMillis, f.position, speed, f.bearingDeg, f.accuracyM, stopped, road)
        if (speed > 2) decisions.at(f.position, course)
        if (r == null || t == null || arrived) return@collect

        val from = tripFrom ?: f.position.also { tripFrom = it }
        if (Flat.metres(from, f.position) > UNDER_WAY_M) underWay = true
        arrival.moved(f.elapsedMillis, t.alongM, f.utcMillis, t.sure && !onLane && pending == null)
        if (reachedStop(r, t, f, stopped)) return@collect
        if (t.joined || onLane) turningRound = false
        if (left != null) leftRoute(r, t, f, left)
        retryMs?.let {
            if (nowMs >= it && pending == null && !onLane && (strayed || t.offM > r.leaveM) && speed > leastMps) request(Reason.LEFT_ROUTE, null)
        }
        if (nowMs - checkedMs > CHECK_MS) checkProblems()
        guide()
    }

    /**
     * The first good position after a gap. Until then the vehicle was thought to go on at its last speed;
     * if it was slower, turns still ahead of it have been passed over: back to the first of them.
     */
    private fun backTo(r: GuidanceRoute, t: RouteTracker) {
        guessed = false
        val first = r.steps.indexOfFirst { it.doneM > t.alongM }
        if (first < 0 || first >= next) return
        next = first
        chimes = ChimePoints(nearness)
        spoken.removeAll(r.steps.drop(first).toSet())
        called.removeAll(r.steps.drop(first).toSet())
    }

    /** Back on the route after having left it: its next turn is the first one ahead. */
    private fun rejoined(r: GuidanceRoute, t: RouteTracker) {
        strayed = false
        guessed = false
        lastAhead = null
        retryMs = null
        next = r.steps.indexOfFirst { it.doneM > t.alongM }.let { if (it < 0) r.steps.lastIndex else it }
        chimes = ChimePoints(nearness)
        // One said before the vehicle left is said again; not a stop that has been reached.
        spoken.removeAll(r.steps.drop(next).filter { it.stop == null }.toSet())
        called.removeAll(r.steps.drop(next).toSet())
        if (pending?.reason == Reason.LEFT_ROUTE) pending = null
        cues.add(Cue.Rejoined)
    }

    /** Call several times a second: moves the position on between fixes and through tunnels, and times the sounds. */
    fun onTick(elapsedMs: Long): List<Cue> = collect { advance(elapsedMs) }

    private fun advance(ms: Long) {
        if (ms <= nowMs) return
        nowMs = ms
        motion.tick(ms)
        val f = fix ?: return
        estimating = route != null && ms - f.elapsedMillis > LOST_MS && speed > 1 && tracker?.joined == true && pending == null && !strayed
        if (estimating) guessed = true
        guide()
    }

    /** Metres along the route at this moment. */
    private fun along(): Double {
        val r = route ?: return 0.0
        val t = tracker!!
        val f = fix ?: return 0.0
        if (speed < 0.5 || t.offM > leaveM || turningRound) return t.alongM
        val age = (nowMs - f.elapsedMillis) / 1000.0
        // Without fixes it carries on at the last speed, as far as a long tunnel; never to the end.
        val most = if (estimating) 900.0 else LOST_MS / 1000.0
        return minOf(t.alongM + speed * age.coerceIn(0.0, most), maxOf(t.alongM, r.lengthM - 30))
    }

    private fun utcNow(): Long = fix?.let { it.utcMillis + (nowMs - it.elapsedMillis) } ?: 0L

    // ---- what to do now ----

    private fun guide() {
        val r = route
        if (r != null && !arrived && pending == null && onIt) turns(r)
        val quiet = if (r == null || arrived || pending != null || !onIt || turningRound || next >= r.steps.size) Double.MAX_VALUE else {
            val d = r.steps[next].atM - along()
            // Until the next chime, or until the next instruction has to begin.
            val chime = if (mode.chimes) chimes.nextInM(d, smoothSpeed) else null
            val talk = if (r.steps[next] in spoken) null else d - talkM(r.steps[next], null)
            val last = if (r.steps[next] in called || !hasLastCall(r.steps[next])) null else d - LAST_CALL_S * smoothSpeed
            listOfNotNull(chime, talk, last).minOrNull()?.let { if (smoothSpeed < leastMps) Double.MAX_VALUE else maxOf(0.0, it) / smoothSpeed } ?: Double.MAX_VALUE
        }
        // Muted, nothing is put in line but the answer to something pressed.
        if (mode.voice && nowMs >= chimeUntilMs) speech.next(nowMs, quiet)?.let { cues.add(it) }
    }

    /** How far before a turn the voice must begin, to have finished before the first chime. */
    private fun talkM(s: Step, then: Step?): Double {
        val usual = if (nearness < 0.5) 75.0 else if (nearness < 1) 130.0 else if (smoothSpeed < 7) 200.0 else if (smoothSpeed < 15.7) 400.0 else if (smoothSpeed < 24.6) 800.0 else 1600.0
        val seconds = speech.duration(phrases.ahead(s, usual, then))
        return maxOf(usual, 200 * nearness * ChimePoints.scaleAt(smoothSpeed) + (seconds + 1.5) * smoothSpeed)
    }

    /**
     * After the vehicle has left the route: where the new one goes, unless the next instruction is due anyway. It waits a little for the voice to make the names. True: it has just been put in line.
     */
    private fun onward(r: GuidanceRoute, at: Double): Boolean {
        val since = onwardMs ?: return false
        val s = r.steps.drop(next).firstOrNull { it.kind != TurnKind.CROSS_ROAD }
        if (s == null || s in spoken || muted || !mode.voice || onLane || s.atM - at <= talkM(s, null)) {
            onwardMs = null
            return false
        }
        if (speech.busy(nowMs) || smoothSpeed < leastMps) return false
        fun text(along: Double, named: Boolean): String {
            val d = s.atM - along
            return phrases.onward(if (named) r.nameAt(along + 10) else null, (if (named) s else s.unnamed()).takeIf { d < WORTH_SAYING_M }, d)
        }
        if (!ready(text(at, true)) && nowMs - since < NAMES_WAIT_MS) return false
        onwardMs = null
        // When its own time comes before this is over, it has been said.
        if (s.atM - at < talkM(s, null) + speech.duration(text(at, true)) * smoothSpeed) spoken.add(s)
        speech.offerTurn(nowMs) { if (onIt && r === route && s.atM > along()) along().let { SpeechScheduler.Words(text(it, true), text(it, false)) } else null }
        return true
    }

    private fun turns(r: GuidanceRoute) {
        // First it has to turn round: a turn said now would be taken for one ahead.
        if (turningRound) return
        val at = along()
        while (next < r.steps.size && (at >= r.steps[next].doneM && (r.steps[next].kind != TurnKind.DESTINATION))) {
            next++
            chimes = ChimePoints(nearness)
        }
        val s = r.steps.getOrNull(next) ?: return
        // The off-road guide says where the lane ends.
        if (onLane && !s.offLane) return
        val d = s.atM - at
        if (d <= 0) return // on the roundabout
        val due = if (hasLastCall(s)) chimes.update(d, smoothSpeed) else null
        if (due != null) {
            chime(if (due == ChimePoints.Due.SINGLE) Cue.Chime.SINGLE else Cue.Chime.DOUBLE)
        }
        lastCall(r, s, d)
        if (onward(r, at)) return
        if (s in spoken || smoothSpeed < leastMps) return
        var then = followsClosely(r, s)
        if (d > talkM(s, then)) return
        if (speech.busy(nowMs)) return // looked at again as soon as the voice is free
        if (!fits(s, d, then)) then = null
        spoken.add(s)
        if (muted || !mode.voice || fitting(s, d, then) == null) return
        speech.offerTurn(nowMs) {
            val left = s.atM - along()
            // Once it has been found to fit, it is said, also if it had to wait a little.
            if (!onIt || r !== route || r.steps.getOrNull(next) !== s || left <= 0) return@offerTurn null
            // The second turn counts as said only if it is still in the sentence: it may have waited for a chime.
            if (then != null && fits(s, left, then)) spoken.add(then)
            (fitting(s, left, then) ?: words(s.unnamed(), left, null)).also {
                saidFor = s
                saidUntilMs = nowMs + (speech.duration(it.text) * 1000).toLong()
            }
        }
    }

    /** Turns that have chimes, and are said once more just before them: not a stop, which has words of its own. */
    private fun hasLastCall(s: Step) = (s.stop == null || s.ontoLane) && s.kind != TurnKind.CROSS_ROAD

    /**
     * "Turn left." once more, [LAST_CALL_S] before the turn at the speed of this moment. Also for the second
     * of two turns said together. Not when the whole instruction has only just been said.
     */
    private fun lastCall(r: GuidanceRoute, s: Step, metres: Double) {
        if (s !in spoken || s in called || !hasLastCall(s) || speed < leastMps || metres > maxOf(LAST_CALL_S * speed, if (nearness < 0.5) ON_FOOT_M else 0.0)) return
        called.add(s)
        if (muted || !mode.voice || (saidFor === s && nowMs < saidUntilMs + JUST_SAID_MS)) return
        val text = phrases.now(s)
        speech.offerTurn(nowMs) {
            val left = if (onIt && r === route && r.steps.getOrNull(next) === s) s.atM - along() else 0.0
            val spare = left / maxOf(speed, leastMps) - speech.duration(text)
            // It may have had to wait for a chime or another sentence: over the turn itself it is of no use.
            if (left <= 0 || spare < -OVER_S) null else SpeechScheduler.Words(text, null, spare.coerceIn(LEAST_LATE_S, MOST_LATE_S))
        }
    }

    /** Can it be said before the turn? */
    private fun fits(s: Step, metres: Double, then: Step?) = speech.duration(phrases.ahead(s, metres, then)) * smoothSpeed < metres + 5

    private fun words(s: Step, metres: Double, then: Step?) = phrases.ahead(s, metres, then).let { SpeechScheduler.Words(it, phrases.ahead(s.unnamed(), metres, then?.unnamed()), inTime(it, metres)) }

    /** Seconds in which this must begin, to be over at the turn and for its distance still to be about right. */
    private fun inTime(text: String, metres: Double): Double? =
        if (smoothSpeed < leastMps) null else (metres / smoothSpeed - speech.duration(text)).coerceIn(LEAST_LATE_S, MOST_LATE_S)

    /** The instruction, without its names when there is no time for them; null when there is no time at all. */
    private fun fitting(s: Step, metres: Double, then: Step?): SpeechScheduler.Words? = when {
        fits(s, metres, then) -> words(s, metres, then)
        then != null && fits(s, metres, null) -> words(s, metres, null)
        fits(s.unnamed(), metres, null) -> words(s.unnamed(), metres, null)
        else -> null
    }

    /**
     * What will probably be said next, if that is within so many seconds: the voice can have it ready.
     * Null: nothing to prepare.
     */
    fun soon(withinS: Double = 45.0): String? {
        val r = route ?: return null
        if (muted || !mode.voice || arrived || pending != null || !onIt || smoothSpeed < leastMps) return null
        val at = along()
        val k = (next until r.steps.size).firstOrNull { r.steps[it] !in spoken } ?: return null
        val s = r.steps[k]
        // It can't be said before the turn in front of it is over.
        val room = s.atM - maxOf(at, if (k > next) r.steps[k - 1].doneM else at)
        val then = followsClosely(r, s)
        val from = minOf(room, talkM(s, then))
        if (from <= 0 || (s.atM - at - from) / smoothSpeed > withinS) return null
        return fitting(s, from, then)?.text
    }

    /** What to do at the next turns not yet announced, nearest first: what the voice can make long before, also at a standstill. */
    fun upcoming(most: Int): List<String> {
        val r = route ?: return emptyList()
        if (muted || !mode.voice || arrived || pending != null || !onIt) return emptyList()
        val steps = r.steps.asSequence().drop(next).filter { it !in spoken && it.kind != TurnKind.CROSS_ROAD }.take(most).map { phrases.instruction(it) }
        return (listOfNotNull(if (onwardMs != null) phrases.staying(r.nameAt(along() + 10)) else null) + steps + listOfNotNull(r.endText?.let(Phrases::aloud))).toList()
    }

    /** The turn after [s], when there won't be time to announce it separately. */
    private fun followsClosely(r: GuidanceRoute, s: Step): Step? {
        if (s.stop != null) return null
        val n = r.steps.getOrNull(r.steps.indexOf(s) + 1)?.takeIf { it.kind != TurnKind.CROSS_ROAD } ?: return null
        val gap = n.atM - s.doneM
        val pace = smoothSpeed.coerceIn(6.0 * nearness, 13.0)
        return n.takeIf { gap < maxOf(150 * nearness, speech.duration(phrases.ahead(n, gap)) * pace + 40 * nearness) }
    }

    /** True when the trip has ended. */
    private fun reachedStop(r: GuidanceRoute, t: RouteTracker, f: Fix, stopped: Boolean): Boolean {
        val end = r.legEnds[leg]
        val away = Flat.metres(f.position, r.pointAt(end))
        val near = end - t.alongM
        val last = leg == r.legEnds.lastIndex
        val c = r.closeness
        val toLane = r.laneOn(leg + 1) != null
        // Driving past the end of a lane isn't driving onto it: the vehicle must be on it, and going its way.
        val going = heading.headingDeg
        // A lane can be shorter than the way between two positions: beyond its end it has been driven too.
        val begun = r.laneOn(leg + 1)?.let { minOf(8.0, (it.toM - it.fromM) / 3) } ?: 0.0
        laneFixes = if (toLane && speed > 0.5 && t.alongM > end + begun && t.offM < 25 && going != null && Flat.angle(going, r.headingAt(t.alongM)) < 50) laneFixes + 1 else 0
        val reached = if (toLane) laneFixes >= 2 else if (onLane && !last) (near < 15 && t.offM < 60) || near < -30
        // At the end of a last lane, or beyond it, also when GPS was away just there: a lane has no "off the route" to notice it.
        else if (last && onLane) (near < 25 && t.offM < 60) || near < 1 || (stopped && away < 60 && near < 200)
        else if (last) (near < 25 * c && t.offM < 40) || (stopped && away < 60 * c && near < 200 * c)
        else (t.joined && away < 50 * c && near < 150 * c) || (stopped && away < 150 * c && near < 400 * c) || near < -30 * c
        if (!reached || pending != null) return false
        if (last) {
            arrived = true
            underWay = false
            decisions.clear()
            speech.clear()
            speak { Phrases.aloud(r.endText ?: Fixed.ARRIVED) }
            cues.add(Cue.Arrived)
            guide()
            return true
        }
        val stop = nextStop()
        val offLane = onLane
        leg++
        if (offLane) {
            // Said by the off-road guide, before it.
            t.rejoin()
            cues.add(Cue.WaypointReached(stop))
            return false
        }
        if (toLane) {
            strayed = false
            laneFixes = 0
            chime(Cue.Chime.SOFT)
            cues.add(Cue.WaypointReached(stop))
            r.steps.firstOrNull { it.stop == stop }?.let { spoken.add(it) }
            speak { Fixed.OFF_ROAD }
            return false
        }
        if (stopped || t.offM > 20) t.rejoin()
        chime(Cue.Chime.SOFT)
        cues.add(Cue.WaypointReached(stop))
        r.steps.firstOrNull { it.stop == stop }?.let { spoken.add(it) }
        speak { "Waypoint ${Phrases.letter(stop)} reached." }
        return false
    }

    // ---- leaving the route ----

    private fun leftRoute(r: GuidanceRoute, t: RouteTracker, f: Fix, how: RouteTracker.Left) {
        // Parking near the stop isn't leaving the route.
        val parking = how == RouteTracker.Left.OFF && Flat.metres(f.position, r.pointAt(r.legEnds[leg])) < r.parkingM
        if (pending != null) {
            if (!parking) strayed = true
            t.reset()
            return
        }
        if (parking) return
        if (turningRound) {
            // Asked to turn round, and still going on: only look again after a while.
            if (nowMs - pendingSinceMs < 15_000) return
        } else if (t.joined && !r.turnsAnywhere) {
            val back = how == RouteTracker.Left.TURNED_BACK
            // Slowly off the road is more likely a filling station or a car park than another way.
            decisions.left(r, t.junctionM(back), t.trail.toList(), back, r.legEnds[leg], detour = back || speed > SLOWLY)
        }
        strayed = true
        request(Reason.LEFT_ROUTE, null)
    }

    private fun request(reason: Reason, problem: RoadProblem?, firstStop: Int = nextStop()) {
        val f = fix ?: return
        val r = route ?: return
        val at = along()
        val utc = utcNow()
        // A skip or problem that is already being dealt with must not bring the old stop back.
        val stop = maxOf(firstStop, pending?.firstStop ?: 0)
        pendingRemainingS = arrival.remainingS(at, r.lengthM, utc)
        pendingToStopS = arrival.remainingS(at, r.legEnds[leg], utc)
        pendingSinceMs = nowMs
        retryMs = null
        tracker?.reset()
        val direction = heading.headingDeg?.takeIf { motion.state == MotionState.MOVING && heading.source != HeadingSource.COMPASS }
        val facing = heading.headingDeg?.takeIf { heading.source != HeadingSource.COMPASS }
        // Closures that are in force on the way stay shut whatever is tried.
        val shut = problem?.let { listOf(Requests.Exclusion(it.middle, it.barredHeadingDeg?.toInt()?.rem(360))) }.orEmpty()
        val here = if (estimating) r.pointAt(at) else f.position
        val made = ReplanRequest(++requests, reason, here, stop, if (r.turnsAnywhere) ReplanRequest.leadingOn(here, direction ?: facing, shut) else decisions.attempts(direction, shut, pendingRemainingS + ReplanRequest.FAR_ROUND_S), problem, facing, r.goOnS)
        pending = made
        cues.add(Cue.Replan(made))
    }

    // ---- problems on the way ----

    private fun onRoute(p: RoadProblem, r: GuidanceRoute, fromM: Double, utcMs: Long): Boolean {
        val at = p.middle
        var k = r.indexAt(fromM)
        while (k < r.points.size - 1) {
            val a = r.points[k]
            val b = r.points[k + 1]
            // A quick look first: most of the route is nowhere near.
            if (abs(a.lat - at.lat) < 0.03 && Flat.nearestOn(at, a, b).second < ON_ROAD_M && Flat.metres(a, b) > 0.5) {
                val m = r.metres[k] + Flat.nearestOn(at, a, b).first * (r.metres[k + 1] - r.metres[k])
                val direction = Geo.bearingDegrees(a, b)
                val along = Flat.project(at, p.line).headingDeg.toDouble().let { Flat.angle(it, direction) }.let { it < 40 || it > 140 }
                val barred = p.barredHeadingDeg?.let { Flat.angle(it, direction) < 90 } != false
                if (m > fromM && along && barred) {
                    val then = ArrivalEstimator.uk(utcMs + (arrival.remainingS(fromM, m, utcMs) * 1000).toLong())
                    if (p.inForce(then.toLocalDateTime())) return true
                }
            }
            k++
        }
        return false
    }

    private fun checkProblems() {
        checkedMs = nowMs
        val r = route ?: return
        if (fix == null || arrived) return
        val utc = utcNow()
        val at = along()
        // Off the route the road ahead is looked at instead: see onAhead.
        if (pending != null || strayed || (tracker?.offM ?: 0.0) > leaveM) return
        for (p in problems) {
            if (p.id in known) continue
            if (!onRoute(p, r, at + 20, utc)) continue
            known.add(p.id)
            request(Reason.PROBLEM, p)
            return
        }
    }

    // ---- for the screen ----

    private fun makeState(): GuidanceState {
        val r = route
        val t = tracker
        val f = fix
        if (r == null || t == null) return GuidanceState(f?.position, heading.headingDeg, heading.source)
        val at = along()
        val off = pending != null || strayed || (t.joined && t.offM > leaveM && !onLane)
        val utc = utcNow()
        val remaining = if (arrived) 0.0 else arrival.remainingS(at, r.lengthM, utc)
        val step = r.steps.getOrNull(next).takeIf { !off && !arrived }
        val lane = r.laneOn(leg)?.takeIf { !off }
        val direction = if (estimating) r.headingAt(at) else heading.headingDeg
        val then = step?.let { s -> r.steps.getOrNull(next + 1)?.takeIf { it.atM - s.doneM < THEN_M } }
        // The arrow aims at the line 4 s ahead, 10 to 40 m, and less past a sharp bend (plan §6f).
        val aim = r.pointAt((at + (speed * 4).coerceIn(10.0, 40.0)).coerceAtMost(r.lengthM))
        return GuidanceState(
            if (!off && !arrived && t.offM < 20 && lane == null) r.pointAt(at) else f?.position,
            direction, if (estimating) HeadingSource.ROAD else heading.source, estimating, off,
            step, step?.let { (it.atM - at).coerceAtLeast(0.0) } ?: 0.0, then,
            if (arrived) 0.0 else r.lengthM - at, remaining,
            if (f == null || arrived) null else arrival.arrival(nowMs, utc, remaining),
            nextStop(), (r.legEnds[leg] - at).coerceAtLeast(0.0), arrival.remainingS(at, r.legEnds[leg], utc), at,
            if (lane != null && direction != null && f != null) Geo.relativeDegrees(Geo.bearingDegrees(f.position, aim), direction) else null,
            lane?.let { (it.toM - at).coerceAtLeast(0.0) }, lane?.let { t.offM }?.takeIf { it > 15 }, noWayRound, arrived, speed, t.offM,
        )
    }

    private inline fun collect(work: () -> Unit): List<Cue> {
        cues = ArrayList()
        work()
        return cues
    }

    private companion object {
        /** Longer than any of the chimes. */
        const val CHIME_MS = 900L
        const val POOR_M = 60.0
        /** So late an instruction may begin at most, and so late it always may. */
        const val MOST_LATE_S = 2.5
        const val LEAST_LATE_S = 0.4
        /** So long the names in [onward] are waited for. */
        const val NAMES_WAIT_MS = 6000L
        /** A turn further off isn't mentioned in it. */
        const val WORTH_SAYING_M = 8000.0
        /** "Turn left." begins so long before the turn. */
        const val LAST_CALL_S = 3.0
        /** On foot positions are out by more than is walked in that time. */
        const val ON_FOOT_M = 10.0
        /** So much of it may still be said at the turn. */
        const val OVER_S = 0.5
        const val JUST_SAID_MS = 3_000L
        /** m/s */
        const val SLOWLY = 3.5
        const val LOST_MS = 2500L
        const val RETRY_MS = 15_000L
        const val CHECK_MS = 30_000L
        /** The road ahead is looked at every few seconds: older than this, it says nothing any more. */
        const val AHEAD_OLD_MS = 15_000L
        /** Nothing is said about problems before the vehicle has gone this far. */
        const val UNDER_WAY_M = 100.0
        const val MOST_AGAIN = 2
        /** A missed waypoint costs more than this extra: ask whether to skip it. */
        const val MISSED_S = 300.0
        const val ON_ROAD_M = 12.0
        const val ON_IT_M = 20.0
        const val JOINED_M = 100.0
        const val AWAY_M = 100.0
        const val ON_IT_LONG_M = 1000.0
        /** A limit said from farther than FAR_M is said once more within NEAR_M. */
        const val FAR_M = 500.0
        const val NEAR_M = 300.0
        const val MOST_SAID = 50
        const val THEN_M = 200.0
    }
}
