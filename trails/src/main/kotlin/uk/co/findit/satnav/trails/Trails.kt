package uk.co.findit.satnav.trails

import java.io.File
import java.time.LocalDateTime
import uk.co.findit.satnav.core.BoundingBox
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.RouteEngine
import uk.co.findit.satnav.core.Vehicle

/** How one lane of a tour looks while building it. */
class LaneCheck(val item: Int, val name: String, val problems: List<String>)

/**
 * The way into this module: the user's trails, the recorder, the Found lanes and the tours, tied
 * together. Everything blocks a little and nothing is thread-safe: use it from one background thread.
 *
 * [folder] is the app's own (files/trails). [found] is null until trails.sqlite is installed; [orders]
 * is null when trail-orders.json is missing or can't be read. They stand apart because imported lanes
 * are checked against the orders even without the Found lanes.
 */
class Trails(folder: File, found: FoundTrails? = null, orders: OrderBook? = null) {
    val store = TrailStore(folder)
    val recorder = TrailRecorder(folder, store)
    val inbox = Inbox(File(folder, "inbox"))
    val pace = LanePace()

    var found: FoundTrails? = found
        set(value) { field = value; value?.orders = orders }
    var orders: OrderBook? = orders
        set(value) { field = value; found?.orders = value }

    init {
        found?.orders = orders
        store.trails.asReversed().filter { it.origin == TrailOrigin.RECORDED }.forEach(::learnFrom)
    }

    private fun learnFrom(t: MyTrail) = pace.learn(t.lengthM, LanePace.movingSeconds(t))

    /** Reads and adds a file. Throws [NotALaneFile]. Matching to the map comes after, with [match]. */
    fun import(bytes: ByteArray, fileName: String?, nowMillis: Long): ImportResult = store.add(TrailFiles.read(bytes, fileName, nowMillis))

    /** How many trails and tours of a file aren't here yet. */
    fun news(bytes: ByteArray, fileName: String?, nowMillis: Long): Pair<Int, Int> = store.news(TrailFiles.read(bytes, fileName, nowMillis))

    /** Fits a sparse trail to the map. Needs the maps; may take a second or two. */
    fun match(trail: MyTrail, engine: RouteEngine): RoadMatch.Result? {
        if (!RoadMatch.needed(trail)) return null
        return RoadMatch(engine).match(trail).also { r -> store.trail(trail.id)?.let { store.save(it.copy(matched = r.parts)) } }
    }

    /** "Split into lanes": the new trails; the day's own trail stays. */
    fun split(trail: MyTrail, lanes: List<List<LatLon>>, nowMillis: Long): List<MyTrail> = lanes.mapIndexed { i, line ->
        trail.copy(id = newId(), name = store.freeName("${SafeText.name(trail.name, most = 180)} - lane ${i + 1}"), segments = listOf(line.map { TrailPoint(it) }), addedMillis = nowMillis, matched = null, exportedMillis = null)
            .also { store.save(it) }
    }

    fun state(trail: MyTrail, v: Vehicle, now: LocalDateTime): MyTrailState = mine(trail, false, v, now.toLocalDate(), setOf(now.toLocalDate()))

    fun search(q: TrailQuery): List<TrailRow> = TrailSearch(store, found).nearest(q)

    // ---- lanes as lines to drive ----

    /** The line of a trail driven from the given end (1: its own start), or null when it no longer exists. */
    fun line(ref: TrailRef, reverse: Boolean, snapshot: LaneSnapshot? = null): List<LinePart>? {
        val parts = when (ref) {
            is TrailRef.Mine -> store.trail(ref.id)?.parts()
            is TrailRef.Found -> (found?.lane(ref.laneId)?.facts?.lines ?: snapshot?.let { listOf(it.line) })?.map { LinePart(it, false) }
        }?.takeIf { it.isNotEmpty() } ?: return null
        return if (reverse) parts.asReversed().map { LinePart(it.points.asReversed(), it.approximate) } else parts
    }

    /** What stands in the way of a lane now, and what to say about it. */
    private class Verdict(val why: List<String>, val said: List<String>, val closed: List<ClosedStretch> = emptyList())

    /** [moments]: when the vehicle may be there. Whatever holds at one of them, counts. */
    private fun verdict(item: TourItem.Lane, v: Vehicle, moments: List<LocalDateTime>, showUnverified: Boolean): Verdict {
        val today = moments.first().toLocalDate()
        store.blocked()[item.ref.id]?.let { day -> if (day == today.toString()) return Verdict(listOf("You marked this lane blocked today"), emptyList()) }
        return when (val ref = item.ref) {
            is TrailRef.Mine -> {
                val t = store.trail(ref.id) ?: return Verdict(listOf("This trail has been deleted"), emptyList())
                val s = mine(t, item.reverse, v, today, moments.map { it.toLocalDate() }.toSet())
                Verdict(emptyList(), s.warnings, s.closed)
            }
            // Whoever sent it, this device decides, by its own list and settings.
            is TrailRef.Found -> {
                val lane = found?.lane(ref.laneId) ?: return Verdict(listOf("This lane isn't in this device's list, so it can't be checked"), emptyList())
                val states = moments.map { found!!.state(lane, LaneVehicle.of(v), it, showUnverified) }
                val against = lane.oneWay == (if (item.reverse) 1 else -1)
                val grade = if (lane.facts.grade == 3) listOf(lane.gradeWarning) else emptyList()
                Verdict(states.flatMap { it.reasons }.distinct() + (if (against) listOf("This lane is one-way, the other way") else emptyList()), grade + states[0].warnings)
            }
        }
    }

    /** The orders on the line to be driven, in the direction it is driven. */
    private fun mine(t: MyTrail, reverse: Boolean, v: Vehicle, today: java.time.LocalDate, days: Set<java.time.LocalDate>): MyTrailState {
        val parts = line(TrailRef.Mine(t.id), reverse) ?: t.parts()
        val other = when {
            t.matched == null -> emptyList()
            t.useMatched -> t.segments.map { s -> s.map { it.at } }
            else -> t.matched.map { it.points }
        }.filter { it.size > 1 }
        return MyTrailRules.state(listOf(LanePieces.line(parts)), orders, LaneVehicle.of(v), today, days, parts.filter { it.approximate }.map { it.points }, other)
    }

    /** A lane to be driven: its whole line, the pieces of it that may be followed, and what to say about it. */
    class Way(
        val line: LaneLine?, val pieces: List<LanePiece>,
        /** Why there are no pieces, or not all. */
        val why: List<String>, val said: List<String>,
    )

    /**
     * [look]: what [RoadMatch.look] made of the driven line; null when that isn't known (yet). One of the
     * user's own trails is cut at its public roads and closed stretches; a Found lane goes whole or not at all.
     */
    fun way(item: TourItem.Lane, v: Vehicle, moments: List<LocalDateTime>, look: RoadLook? = null, showUnverified: Boolean = true): Way {
        val verdict = verdict(item, v, moments, showUnverified)
        val parts = line(item.ref, item.reverse, item.snapshot)
        val line = parts?.let { LaneLine(-1, item.name, it) }
        if (line == null || verdict.why.isNotEmpty()) return Way(line, emptyList(), verdict.why.ifEmpty { listOf("This lane isn't there any more") }, verdict.said)
        val whole = LanePieces.line(parts)
        val pieces = if (item.ref is TrailRef.Found) listOf(LanePiece(0.0, Flat.length(whole))) else LanePieces.open(whole, look, verdict.closed.map { it.span })
        return Way(line, pieces, verdict.closed.map { it.text }.distinct(), verdict.said)
    }

    // ---- the map ----

    class MapLane(val lines: List<List<LatLon>>, val mine: Boolean, val closed: Boolean)

    private var drawnFor: Any? = null
    private val drawn = HashMap<Long, MapLane?>()

    /** The user's trails and the Found lanes in a box: those that may be offered, and those an order has shut. */
    fun onMap(box: BoundingBox, v: Vehicle, now: LocalDateTime, showUnverified: Boolean): List<MapLane> {
        // Judging a lane takes a moment, and its answer holds for the hour.
        val key = listOf(v, now.toLocalDate(), now.hour, showUnverified)
        if (key != drawnFor) { drawn.clear(); drawnFor = key }
        val own = store.trails.filter { t -> !t.hidden && Shapes.box(t.lines())?.let { Shapes.touch(it, box) } == true }
            .map { MapLane(it.lines(), true, state(it, v, now).isClosed) }
        val lanes = found?.let { f ->
            f.idsIn(box).take(MOST_DRAWN).mapNotNull { id ->
                drawn.getOrPut(id) {
                    val lane = f.byRow(id) ?: return@getOrPut null
                    val s = f.state(lane, LaneVehicle.of(v), now, showUnverified)
                    if (s.offered || s.closedBy.isNotEmpty() && (lane.facts.grade < 3 || showUnverified)) MapLane(lane.facts.lines, false, !s.offered) else null
                }
            }
        }.orEmpty()
        return own + lanes
    }

    /** New lanes or orders are in place. */
    fun forgetDrawn() { drawnFor = null }

    /** Keeps what [RoadMatch] has made of a trail; for when the matching itself runs on another thread. */
    fun keepMatch(id: String, r: RoadMatch.Result) { store.trail(id)?.let { store.save(it.copy(matched = r.parts)) } }

    // ---- tours ----

    /** For the planning screen: what to say about each lane. [ways]: how each of them may be driven, by its place in the tour. */
    fun check(tour: Tour, ways: Map<Int, Way>): List<LaneCheck> = ways.mapNotNull { (i, w) ->
        val item = tour.items[i] as? TourItem.Lane ?: return@mapNotNull null
        val blocked = store.blocked()[item.ref.id]?.let { "You marked this lane blocked on $it" }
        val out = when {
            w.pieces.isEmpty() -> listOf("Left out: " + (w.why.firstOrNull() ?: "it can't be driven"))
            else -> w.why.map { "This part is left out. $it" }
        }
        LaneCheck(i, item.name, (listOfNotNull(blocked) + out + w.why.drop(if (w.pieces.isEmpty()) 1 else w.why.size) + w.said).distinct()).takeIf { it.problems.isNotEmpty() }
    }

    fun lane(tour: Tour, item: Int): LaneLine? = (tour.items[item] as? TourItem.Lane)?.let { l -> line(l.ref, l.reverse, l.snapshot)?.let { LaneLine(item, l.name, it) } }

    /**
     * Adds what a tour's Found lanes looked like here today, for a device that may not have them: to be seen,
     * not to be driven by. What it said about this vehicle stays here.
     */
    private fun withSnapshots(tour: Tour, v: Vehicle, now: LocalDateTime): Tour = tour.copy(items = tour.items.mapNotNull { item ->
        val ref = (item as? TourItem.Lane)?.ref as? TrailRef.Found ?: return@mapNotNull item
        val lane = found?.lane(ref.laneId) ?: return@mapNotNull item.takeIf { it.snapshot != null }
        val s = found!!.state(lane, LaneVehicle.of(v), now, showUnverified = true)
        val warnings = s.closedBy.map { it.text } + s.warnings.filter { "vehicle" !in it.lowercase() } + s.closureLine
        item.copy(snapshot = LaneSnapshot(lane.title, lane.facts.lines.flatten(), lane.facts.grade, "${lane.grade}. ${lane.gradeWarning}", warnings, "${now.toLocalDate().format(DAY)}. ${s.ordersLine}"))
    })

    // ---- export and sharing ----

    /** Something to send, and what had to be left out of it. [parcels] is empty when nothing is left. */
    class Sending(val parcels: List<Parcel>, val leftOut: List<String>)

    private fun ownOf(tour: Tour) = tour.items.mapNotNull { ((it as? TourItem.Lane)?.ref as? TrailRef.Mine)?.let { r -> store.trail(r.id) } }.distinctBy { it.id }

    /** The trails as they go out, by the ids they have here. */
    private fun outgoing(trails: List<MyTrail>, c: ShareChoice, nowMillis: Long, leftOut: MutableList<String>): Map<String, MyTrail> {
        var n = 0
        return trails.mapNotNull { t ->
            val out = Privacy.trail(t, c, if (t.origin == TrailOrigin.RECORDED) ++n else 0, nowMillis)
            if (out == null) leftOut.add("${t.name} is left out: without its two ends there is nothing left of it")
            out?.let { t.id to it }
        }.toMap()
    }

    /** One FindIt file with a tour and the user's own trails in it, or just trails. */
    fun shareTour(tour: Tour, c: ShareChoice, v: Vehicle, now: LocalDateTime, nowMillis: Long): Sending {
        val left = ArrayList<String>()
        val own = outgoing(ownOf(tour), c, nowMillis, left)
        val full = Privacy.tour(withSnapshots(tour, v, now), c, own, nowMillis)
        if (full.items.none { it is TourItem.Lane }) return Sending(emptyList(), left)
        return Sending(listOf(Parcel.of(ShareFile.fileName(tour.name, now), ShareFile.MIME, tour.name, ShareFile.write(own.values.toList(), tours = listOf(full), nowMillis = nowMillis))), left)
    }

    fun shareTrails(trails: List<MyTrail>, c: ShareChoice, now: LocalDateTime, nowMillis: Long): Sending {
        val left = ArrayList<String>()
        val out = outgoing(trails, c, nowMillis, left).values.toList()
        if (out.isEmpty()) return Sending(emptyList(), left)
        val title = if (out.size == 1) out[0].name else "${out.size} lanes"
        return Sending(listOf(Parcel.of(ShareFile.fileName(title, now), ShareFile.MIME, title, ShareFile.write(out, nowMillis = nowMillis))), left)
    }

    /**
     * One MaPi file. A tour's Found lanes go as trails, with their grade in the notes; its other stops go as markers.
     * MaPi files can't carry what stands in the way of a lane, so one that isn't offered here now doesn't go at all.
     */
    fun exportMapi(trails: List<MyTrail>, tours: List<Tour>, c: ShareChoice, v: Vehicle, now: LocalDateTime, nowMillis: Long, showUnverified: Boolean): Sending {
        val left = ArrayList<String>()
        val all = LinkedHashMap(outgoing((trails + tours.flatMap(::ownOf)).distinctBy { it.id }, c, nowMillis, left))
        val stops = ArrayList<Marker>()
        for (t in tours) for (item in t.items) when (item) {
            is TourItem.Stop -> if (c.stops) stops.add(Marker(newId(), item.name, item.at, "Stop on ${t.name}", nowMillis))
            is TourItem.Lane -> if (item.ref is TrailRef.Found && item.ref.id !in all) {
                val l = found?.lane(item.ref.id)
                if (l == null || !found!!.state(l, LaneVehicle.of(v), now, showUnverified).offered) left.add("${item.name} is left out: it can't be driven now, and a MaPi file can't say so")
                else all[item.ref.id] = MyTrail(newId(), l.title, l.facts.lines.map { p -> p.map { TrailPoint(it) } }, TrailOrigin.DRAWN, nowMillis, "${l.grade}. ${l.gradeWarning}" + (l.facts.warning?.let { "\n$it" } ?: ""))
            }
        }
        // A lane that doesn't go can't stay in the tour either.
        val whole = tours.map { t ->
            t.copy(items = t.items.mapNotNull { i -> if (i is TourItem.Lane) all[i.ref.id]?.let { i.copy(ref = TrailRef.Mine(it.id), name = it.name) } else null })
        }.filter { it.items.isNotEmpty() }
        if (all.isEmpty()) return Sending(emptyList(), left)
        store.markExported(trails.map { it.id }, nowMillis)
        val title = tours.singleOrNull()?.name ?: "${all.size} lanes"
        return Sending(listOf(Parcel.of(MapiFile.fileName(now), MapiFile.MIME, title, MapiFile.write(all.values.toList(), stops, whole))), left)
    }

    /** One GPX file for each. */
    fun exportGpx(trails: List<MyTrail>, c: ShareChoice, nowMillis: Long): Sending {
        val used = HashSet<String>()
        val left = ArrayList<String>()
        val out = outgoing(trails, c, nowMillis, left)
        store.markExported(out.keys, nowMillis)
        return Sending(out.values.map { t ->
            val base = SafeText.fileName(t.name)
            val name = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { used.add(it.lowercase()) }
            Parcel.of("$name.gpx", "application/gpx+xml", t.name, GpxFile.write(t))
        }, left)
    }

    /** "Only new since last export". */
    fun notExported(): List<MyTrail> = store.trails.filter { (it.exportedMillis ?: -1) < it.addedMillis }

    /** Saves the recording, or throws and goes on with it; the name comes from the roads near its start (see [TrailNames]). */
    fun stopRecording(streets: (LatLon) -> List<Pair<String, Double>>, place: (LatLon) -> String?, started: LocalDateTime): MyTrail? {
        val name = recorder.start?.let { TrailNames.forStart(streets(it), place(it), started) } ?: "Recording"
        return recorder.stop(name)?.also(::learnFrom)
    }

    private companion object { const val MOST_DRAWN = 600 }
}
