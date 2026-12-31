package uk.co.findit.satnav

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import uk.co.findit.satnav.core.Fix
import uk.co.findit.satnav.core.Fixed
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.ProblemAhead
import uk.co.findit.satnav.core.SizeLimit
import uk.co.findit.satnav.core.Polyline
import uk.co.findit.satnav.core.Requests
import uk.co.findit.satnav.guidance.NarrowRoads
import uk.co.findit.satnav.guidance.Cue
import uk.co.findit.satnav.guidance.Guidance
import uk.co.findit.satnav.guidance.GuidanceRoute
import uk.co.findit.satnav.guidance.GuidanceState
import uk.co.findit.satnav.guidance.HeadingSource
import uk.co.findit.satnav.guidance.JunctionView
import uk.co.findit.satnav.guidance.Phrases
import uk.co.findit.satnav.guidance.ReplanRequest
import uk.co.findit.satnav.guidance.SoundMode
import uk.co.findit.satnav.guidance.SpeechScheduler
import uk.co.findit.satnav.trails.LaneExit
import uk.co.findit.satnav.trails.LanePace
import uk.co.findit.satnav.trails.OffRoadGuide
import uk.co.findit.satnav.trails.OffRoadView

/**
 * Connects the guidance module to the device: feeds it positions, sensors and the clock, and
 * carries out what it answers. What concerns the route goes to the [route] listener. Main thread only.
 */
class GuidanceModel(context: Context, private val scope: CoroutineScope, private val store: Store, private val log: DriveLog, private val show: (String) -> Unit) {
    interface Route {
        /** To be answered with [answer], always. */
        fun replan(request: ReplanRequest)
        /** The vehicle is back on the route it had left: no other way on is needed. */
        fun rejoined()
        fun reached(stop: Int)
        fun arrived()
        /** The lane that leads to this stop, if one does. */
        fun laneTo(stop: Int): LaneStop?
        /** The lane being driven has been given up: by a road off it, or, [turnedBack], out again where it began. */
        fun leftLane(turnedBack: Boolean)
        /** Has the vehicle, coming along [way], got onto a proper road? Null: nobody can tell. */
        suspend fun onRoad(way: List<LatLon>): Boolean?
        /** A route is being worked out: making speech waits. */
        val routing: Boolean
    }

    lateinit var route: Route
    private val speaker = Speaker(context)
    private val guidance = Guidance(speechSeconds = { speaker.seconds(it) ?: SpeechScheduler.estimate(it) }, ready = { speaker.seconds(it) != null })
    private val sensors = Sensors(context, guidance::onGyro, { if (state.position != null) guidance.onCompass(it) }, { state.position })

    /** Exact, and new several times a second while moving: for the map's camera only. */
    var state by mutableStateOf(guidance.state)
        private set
    /** The same without the position, and in steps too small to see: everything else on the screen is only drawn again when needed. */
    var shown by mutableStateOf(coarse(guidance.state))
        private set
    /** On a green lane: the arrow and what is left of it. */
    var offRoad by mutableStateOf<OffRoadView?>(null)
        private set
    private class OnLane(val stop: LaneStop, val guide: OffRoadGuide, val exit: LaneExit) {
        val unchecked = stop.unchecked.toMutableList()
    }
    private val junctionView = JunctionView()
    /** At a junction or roundabout: the map shows it close up, from above, with nothing over it. */
    var atJunction by mutableStateOf(false)
        private set
    private var onLane: OnLane? = null
    private var exitJob: Job? = null
    /** The lane last given up, and when: if there is no way on from it, it stays, and is only tried again after a while. */
    private var left: Pair<LaneStop, Long>? = null
    /** On a lane, but well away from its line: nobody has checked the way for this vehicle. */
    var strayed = false
        private set
    /** How fast lanes are driven, from the user's own recordings. */
    var pace = LanePace()

    /** The waypoint that may be left out, while that is being asked. */
    var askSkip by mutableStateOf<Int?>(null)
        private set
    private var askUntil = 0L
    private var lookedAheadMs = 0L
    private var memoryMs = 0L
    /** Whose usual times are in use. */
    private var vehicleId: String? = null

    val hasGyroscope get() = sensors.hasGyroscope
    val hasCompass get() = sensors.hasCompass
    val hasVoice get() = speaker.hasVoice
    /** Where the route has been left on this trip: new routes stay away from there. */
    val avoiding: List<Requests.Exclusion> get() = guidance.avoiding

    /** After any change of the settings, the vehicle or the installed voices. */
    fun apply(s: Settings, voices: File?, vehicle: String?) {
        speaker.use(voices, s.voice)
        guidance.unit = s.distanceUnit
        // Without a voice there are still the chimes, unless silence was chosen.
        guidance.mode = if (speaker.hasVoice || s.soundMode == SoundMode.SILENT) s.soundMode else SoundMode.CHIMES
        log.on = s.recordDrives
        if (vehicle != vehicleId) {
            keepTimes()
            vehicleId = vehicle
            guidance.useTimes(store.usualTimes(vehicle))
        }
        if (s.muted != guidance.muted) act(guidance.mute(s.muted))
    }

    /** Stores what has been learned about this vehicle's journey times. */
    fun keepTimes() {
        vehicleId?.let { store.saveUsualTimes(it, guidance.usualTimes) }
    }

    fun forgetTimes() {
        store.forgetUsualTimes()
        guidance.useTimes(store.usualTimes(vehicleId))
    }

    fun startSensors() = sensors.start()
    fun stopSensors() = sensors.stop()

    // ---- what happens ----

    fun onFix(fix: Fix) {
        act(guidance.onFix(fix))
        followLane(fix)
        if (!log.on) return
        val s = guidance.state
        log.add(
            "fix", fix.elapsedMillis, "utc" to fix.utcMillis, "lat" to six(fix.position.lat), "lon" to six(fix.position.lon), "mps" to fix.speedMps,
            "course" to fix.bearingDeg, "accuracy" to fix.accuracyM, "heading" to s.headingDeg?.toInt(), "from" to s.headingSource.name,
            "along" to s.alongM.toInt(), "off" to s.offRoute, "step" to s.step?.kind?.name, "stepM" to s.stepM.toInt(), "leftS" to shown.remainingS.toInt(),
            "speed" to Math.round(s.speedMps * 10) / 10.0, "offM" to s.offM.toInt(), "stop" to s.nextStop, "laneLeft" to s.laneLeftM?.toInt(),
        )
    }

    private fun followLane(fix: Fix) {
        val lane = if (guidance.state.laneLeftM != null) route.laneTo(guidance.state.nextStop)?.takeIf { it.parts.isNotEmpty() } else null
        // While another way on is worked out, it is still the same lane.
        if (lane == null && guidance.waiting) return
        if (lane == null) {
            onLane = null
            strayed = false
            guidance.awayFromLane = false
            offRoad = null
            return
        }
        val on = onLane?.takeIf { it.stop === lane } ?: OnLane(lane, OffRoadGuide(lane.parts, lane.meetings, pace, guidance.unit), LaneExit(lane.parts)).also { onLane = it }
        val way = on.exit.update(fix)
        strayed = on.exit.away
        guidance.awayFromLane = strayed
        val view = on.guide.update(fix, sureHeading, strayed)
        offRoad = view
        for (text in view.say) act(guidance.say(text))
        if (!view.turnedBack && on.unchecked.removeAll { view.alongM >= it.fromM }) act(guidance.say(Fixed.UNCHECKED_LANE))
        if (view.ended && view.turnedBack) return leave(on, fix, true)
        if (way == null || exitJob?.isActive == true) return
        exitJob = scope.launch {
            val road = route.onRoad(way)
            // Without the map to tell: far off, and faster than anyone drives beside a lane.
            if (onLane === on && (road == true || road == null && on.exit.surely)) leave(on, fix, false)
        }
    }

    /** Asked once; and again only after a while, if there was no way on. */
    private fun leave(on: OnLane, fix: Fix, turnedBack: Boolean) {
        if (left?.let { (stop, at) -> stop.lane === on.stop.lane && fix.elapsedMillis - at < LEAVE_AGAIN_MS } == true) return
        left = on.stop to fix.elapsedMillis
        route.leftLane(turnedBack)
    }

    /** Several times a second. */
    fun tick(elapsedMs: Long) {
        act(guidance.onTick(elapsedMs))
        if (askSkip != null && elapsedMs > askUntil) askSkip = null
        if (elapsedMs - memoryMs > 10_000) {
            memoryMs = elapsedMs
            speaker.checkMemory()
        }
        if (elapsedMs - lookedAheadMs > 1000) {
            lookedAheadMs = elapsedMs
            // The slow voices make the names of the next turns long before, but never while a route is being worked out.
            if (!speaker.slow) guidance.soon()?.let { speaker.prepare(it) }
            else if (!guidance.waiting && !route.routing) speaker.prepareNext(guidance.upcoming(TURNS_AHEAD))
        }
    }

    // ---- the route ----

    /** [begins]: a trip the driver has started or resumed, which is said. */
    fun start(r: GuidanceRoute, utcMs: Long, begins: Boolean) {
        note("route", r)
        speaker.onLate = { record("said too late", "ms" to it) }
        speaker.warmUp()
        record("voice", "used" to speaker.status?.used, "why" to speaker.status?.why)
        askSkip = null
        act(guidance.start(r, utcMs, begins))
    }

    /** Another way to the same stops: what the driver has decided on this trip still holds. */
    fun changed(r: GuidanceRoute, turnsRound: Boolean) {
        note("changed route", r)
        askSkip = null
        act(guidance.changed(r, turnsRound))
    }

    /** The same route, with its times as they are now. */
    fun retimed(r: GuidanceRoute) = act(guidance.retimed(r))

    fun answer(request: ReplanRequest, r: GuidanceRoute?, turnsRound: Boolean, shutAhead: Boolean = false) {
        if (r == null) log.add("no new route", now(), "request" to request.id) else note("new route", r, "request" to request.id, "turnsRound" to turnsRound, "shutAhead" to shutAhead)
        askSkip = null
        act(guidance.planned(request, r, turnsRound, shutAhead))
    }

    fun stop() {
        askSkip = null
        keepTimes()
        act(guidance.stop())
        speaker.rest()
        log.end()
    }

    /** The end has been reached: what is being said about it is finished. */
    private fun finish() {
        askSkip = null
        keepTimes()
        guidance.finish()
        speaker.rest()
        publish()
        log.end()
    }

    fun skip() {
        askSkip = null
        act(guidance.skipWaypoint())
    }

    /** Shown for a moment, and said unless muted. Never to be answered. */
    fun announce(text: String) = act(guidance.announce(text))

    /** Said unless muted, and not shown: for what the map shows by itself. */
    fun say(text: String) = act(guidance.say(text))

    /** Says that something pressed has been done, also while guidance is muted. */
    fun confirm(text: String) = act(guidance.confirm(text))

    /** What is being said now for hands-free speech, and who waits for the end of it. */
    private var asking: Pair<String, CompletableDeferred<Unit>>? = null

    /** Says it, after a turn or warning that is due and also when muted or without a guidance voice, and comes back when it is over. False: it wasn't said. */
    suspend fun sayAndWait(text: String): Boolean {
        val over = CompletableDeferred<Unit>()
        val aloud = Phrases.aloud(text)
        if (guidance.mode.voice) {
            asking = aloud to over
            act(guidance.confirm(text))
        } else speaker.say(aloud) { over.complete(Unit) }
        try {
            return withTimeoutOrNull(SAY_MS * DevFeed.PATIENCE) { over.await() } != null
        } catch (e: CancellationException) {
            // Only this sentence: a turn that is being said is finished.
            if (guidance.mode.voice) act(guidance.takeBack(text)) else speaker.stop()
            throw e
        } finally {
            asking = null
        }
    }

    fun chime(c: Cue.Chime) = speaker.chime(c)

    /** What is in the way on the road being driven, while there is no route on it. */
    fun ahead(problems: List<ProblemAhead>) = act(guidance.onAhead(problems))

    /** Said lately of the road ahead, without a route. */
    fun hasSaid(limit: SizeLimit): Boolean = guidance.hasSaid(limit, NarrowRoads.AGAIN_MS)

    /** Adds a line to the drive recording. */
    fun record(what: String, vararg more: Pair<String, Any?>) = log.add(what, now(), *more)

    /** Which voice is used, and why. */
    val voice: VoiceStatus? get() = speaker.status
    /** Speech or a chime can be heard, or is just coming. */
    val sounding: Boolean get() = speaker.sounding

    /** The user picks a voice in Settings: one that wasn't possible before is tried again. */
    fun voicePicked() = speaker.tryAgain()

    /** To hear a voice in Settings; one without a clip only when it is the one in use. */
    fun hear(voice: VoiceChoice) {
        if (!speaker.hear(voice)) speaker.say(Fixed.SAMPLE) {}
    }

    fun silence() = speaker.stop()

    private fun publish() {
        // At a standstill nothing may change, or the map would be drawn over and over.
        val s = guidance.state
        state = s.copy(headingDeg = s.headingDeg?.let { Math.round(it * 5) / 5.0 }, arrival = null, remainingS = 0.0, toStopS = 0.0, speedMps = 0.0, offM = 0.0)
        shown = coarse(s)
        atJunction = junctionView.update(s.step.takeIf { !s.offRoute && s.laneLeftM == null }, s.stepM, s.alongM, s.speedMps)
    }

    private fun coarse(s: GuidanceState) = s.copy(
        position = null, headingDeg = null, alongM = tens(s.alongM), stepM = if (s.stepM < 200) Math.floor(s.stepM / 3) * 3 else tens(s.stepM),
        remainingM = tens(s.remainingM), toStopM = tens(s.toStopM), remainingS = tens(s.remainingS), toStopS = tens(s.toStopS),
        arrival = s.arrival?.truncatedTo(ChronoUnit.MINUTES), steerDeg = null, laneLeftM = s.laneLeftM?.let(::tens), offLineM = null, speedMps = 0.0, offM = 0.0,
    )

    private fun tens(v: Double) = Math.round(v / 10) * 10.0

    private fun act(cues: List<Cue>) {
        publish()
        for (cue in cues) {
            when (cue) {
                is Cue.Replan -> log.add("replan", now(), "request" to cue.request.id, "why" to cue.request.reason.name, "attempts" to cue.request.attempts.size)
                else -> log.add("cue", now(), "cue" to cue.toString())
            }
            when (cue) {
                is Cue.Play -> speaker.chime(cue.chime)
                is Cue.Say -> speaker.say(cue.text, cue.shorter, cue.untilMs) {
                    guidance.speechFinished(cue.id)
                    asking?.takeIf { it.first == cue.text }?.second?.complete(Unit)
                }
                Cue.StopSpeech -> speaker.stop()
                is Cue.Show -> show(cue.text)
                is Cue.Replan -> route.replan(cue.request)
                is Cue.AskSkip -> {
                    askSkip = cue.stop
                    askUntil = now() + cue.seconds * 1000L
                }
                Cue.Rejoined -> route.rejoined()
                is Cue.WaypointReached -> route.reached(cue.stop)
                Cue.Arrived -> {
                    route.arrived()
                    finish()
                }
            }
        }
    }

    private fun note(what: String, r: GuidanceRoute, vararg more: Pair<String, Any?>) {
        if (log.on) log.add(what, now(), "line" to Polyline.encode(r.points, 1e6), "steps" to r.steps.joinToString { "${it.kind}@${it.atM.toInt()}" }, *more)
    }

    private fun now() = SystemClock.elapsedRealtime()
    private fun six(v: Double) = Math.round(v * 1e6) / 1e6

    /** The direction to turn the map to, also when only the compass knows it. */
    val mapHeading: Double? get() = state.headingDeg
    val sureHeading: Double? get() = state.headingDeg?.takeIf { state.headingSource != HeadingSource.COMPASS }
    val position: LatLon? get() = state.position

    private companion object {
        const val SAY_MS = 45_000L
        const val LEAVE_AGAIN_MS = 60_000L
        const val TURNS_AHEAD = 8
    }
}
