package uk.co.findit.satnav.trails

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import java.time.LocalDateTime
import uk.co.findit.satnav.core.BoundingBox
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Polyline

/** One end of a lane: 1 or 2. */
class LaneEnd(val which: Int, val at: LatLon, val meets: Int, val connects: Boolean, val note: String?)

/** A lane from trails.sqlite. */
class FoundLane(
    val rowId: Long, val name: String?, val ref: String?, val council: String, val nation: String, val councilPage: String?, val kind: Int, val gradeReason: String,
    val lengthM: Int, val surface: String?, val tracktype: String?, val smoothness: String?,
    /** 1: only end 1 to end 2; -1: the other way; 0: either. */
    val oneWay: Int, val end1: LaneEnd, val end2: LaneEnd, val sources: Int, val newestSource: String?, val facts: LaneFacts,
) {
    val title: String get() = name ?: ref ?: "Unnamed lane"
    val grade: String get() = when (facts.grade) { 1 -> "Confirmed"; 2 -> "Possible"; else -> "Unverified" }
    /** "?" for Possible, a stronger one for Unverified. */
    val mark: String get() = when (facts.grade) { 1 -> ""; 2 -> "?"; else -> "??" }
    /** The line at the top of the info screen. */
    val gradeWarning: String get() = when (facts.grade) {
        1 -> "Check the signs on the ground."
        2 -> "Not confirmed as a public right of way for vehicles. Do your own research before driving it."
        else -> "Not confirmed as a public right of way for vehicles. Do your own research before driving it. It may be private."
    }
}

class LaneSource(val name: String, val says: String?, val effect: Int, val ref: String?, val link: String?, val date: String?)
class WayIn(val end: Int, val lengthM: Int, val passesFarm: Boolean, val uses: String?, val lines: List<List<LatLon>>)

/**
 * The Found lanes, read-only. [orders]: null when that file is missing or
 * damaged, and then no lane is offered. Not thread-safe: use from one thread at a time.
 */
class FoundTrails(private val db: SQLiteConnection, var orders: OrderBook?) : AutoCloseable {
    val meta: Map<String, String> = rows("SELECT key,value FROM meta") { it.getText(0) to it.getText(1) }.toMap()

    init { require(meta["schema_version"] == "1") { "Unsupported trails version ${meta["schema_version"]}" } }

    /** Every order the build knew how to tie to a lane. Anything else is matched by position. */
    private val known: Set<String> = rows("SELECT DISTINCT order_id FROM trail_order") { it.getText(0) }.toHashSet()

    private fun <T> rows(sql: String, vararg args: Any, read: (SQLiteStatement) -> T): List<T> = db.prepare(sql).use { s ->
        args.forEachIndexed { i, a -> if (a is Long) s.bindLong(i + 1, a) else s.bindText(i + 1, a.toString()) }
        buildList { while (s.step()) add(read(s)) }
    }

    /** For the credits screen. */
    fun attributions(): List<String> = (listOfNotNull(meta["attribution"]) + rows("SELECT DISTINCT attribution FROM source WHERE attribution IS NOT NULL ORDER BY 1") { it.getText(0) }).distinct()

    fun lane(laneId: String): FoundLane? = load("t.lane_id=?", laneId)

    private fun load(where: String, arg: Any): FoundLane? {
        val lane = rows("SELECT $COLUMNS FROM trail t JOIN council c ON c.id=t.council_id WHERE $where", arg) { s ->
            fun text(i: Int) = if (s.isNull(i)) null else s.getText(i)
            fun number(i: Int) = if (s.isNull(i)) null else s.getDouble(i)
            fun int(i: Int) = s.getLong(i).toInt()
            fun end(which: Int, i: Int) = LaneEnd(which, LatLon(s.getLong(i) / 1e5, s.getLong(i + 1) / 1e5), int(i + 2), s.getLong(i + 3) == 1L, text(i + 4))
            val orders = rows("SELECT order_id,doubtful FROM trail_order WHERE trail_id=?", s.getLong(0)) { it.getText(0) to (it.getLong(1) != 0L) }.toMap()
            FoundLane(
                s.getLong(0), text(2), text(3), s.getText(4), s.getText(5), text(6), int(7), s.getText(9), int(10), text(11), text(12), text(13), int(20), end(1, 22), end(2, 27), int(35), text(36),
                LaneFacts(
                    s.getText(1), int(8), text(34),
                    listOf("width_m" to number(15), "height_m" to number(16), "weight_t" to number(17), "length_m" to number(18)).mapNotNull { (k, v) -> v?.let { k to it } }.toMap(),
                    number(14), text(19), text(38), text(37), text(32), text(33), int(21), orders, s.getText(39).lines().map { Polyline.decode(it, 1e5) },
                ),
            )
        }
        return lane.firstOrNull()
    }

    fun state(lane: FoundLane, v: LaneVehicle, now: LocalDateTime, showUnverified: Boolean): LaneState =
        LaneRules.state(lane.facts, orders, known, v, now, showUnverified)

    /** Lane ends in a box, by the same grid as search.sqlite: (row number of the lane, end). */
    private fun endsIn(box: BoundingBox): List<Pair<Long, Int>> {
        val columns = column(box.minLon)..column(box.maxLon)
        return (row(box.minLat)..row(box.maxLat)).flatMap { y ->
            rows("SELECT trail_id,which FROM trail_cell WHERE cell BETWEEN ? AND ?", y * 10_000 + columns.first, y * 10_000 + columns.last) { it.getLong(0) to it.getLong(1).toInt() }
        }
    }

    internal fun idsIn(box: BoundingBox): List<Long> = endsIn(box).map { it.first }.distinct()
    internal fun byRow(id: Long): FoundLane? = load("t.id=?", id)

    private fun row(lat: Double) = Math.floorDiv(Math.round(lat * 1e5), 1000L)
    private fun column(lon: Double) = Math.floorDiv(Math.round(lon * 1e5) + 1_000_000L, 1500L)

    /** Lanes with an end in the box that may be shown, for drawing on the map. */
    fun inBox(box: BoundingBox, v: LaneVehicle, now: LocalDateTime, showUnverified: Boolean, most: Int = 300): List<FoundLane> =
        endsIn(box).map { it.first }.distinct().take(most * 3).mapNotNull { load("t.id=?", it) }.filter { state(it, v, now, showUnverified).offered }.take(most)

    /**
     * The nearest lanes that may be offered, each once, by the end that [pick] chooses (null: neither
     * end will do). The circle widens until enough are found, up to [REACH_M].
     */
    fun nearest(
        here: LatLon, count: Int, v: LaneVehicle, now: LocalDateTime, showUnverified: Boolean, skip: (FoundLane) -> Boolean = { false }, pick: (FoundLane) -> LaneEnd?,
    ): List<Pair<FoundLane, LaneEnd>> {
        val out = ArrayList<Pair<FoundLane, LaneEnd>>()
        val seen = HashSet<Long>()
        for (radius in listOf(5_000.0, 15_000.0, 40_000.0, REACH_M)) {
            for ((id, _) in endsIn(Geo.boxAround(here, radius))) {
                if (!seen.add(id)) continue
                val lane = load("t.id=?", id) ?: continue
                if (lane.lengthM < SHORT_M || skip(lane)) continue
                val end = pick(lane) ?: continue
                if (state(lane, v, now, showUnverified).offered) out.add(lane to end)
            }
            // Only those inside the circle are sure to be nearer than any not looked at yet.
            if (out.count { Flat.metres(here, it.second.at) <= radius } >= count) break
        }
        return out.sortedBy { Flat.metres(here, it.second.at) }.take(count)
    }

    fun sources(lane: FoundLane): List<LaneSource> = rows(
        "SELECT s.name,t.says,t.effect,t.ref,t.link,t.source_date FROM trail_source t JOIN source s ON s.id=t.source_id WHERE t.trail_id=? ORDER BY t.effect DESC", lane.rowId,
    ) { s ->
        fun text(i: Int) = if (s.isNull(i)) null else s.getText(i)
        LaneSource(s.getText(0), text(1), s.getLong(2).toInt(), text(3), text(4), text(5))
    }

    /** Ways in from a public road, shortest first, for ends that don't meet one. Never pick for the driver. */
    fun waysIn(lane: FoundLane): List<WayIn> = rows(
        "SELECT which,length_m,passes_farm,uses,shape FROM trail_way_in WHERE trail_id=? ORDER BY which,n", lane.rowId,
    ) { s -> WayIn(s.getLong(0).toInt(), s.getLong(1).toInt(), s.getLong(2) != 0L, if (s.isNull(3)) null else s.getText(3), s.getText(4).lines().filter { it.isNotEmpty() }.map { Polyline.decode(it, 1e5) }) }

    /** Listed lanes that carry on from an end. */
    fun next(lane: FoundLane, end: Int): List<FoundLane> =
        rows("SELECT next_id FROM trail_next WHERE trail_id=? AND which=?", lane.rowId, end.toLong()) { it.getLong(0) }.mapNotNull { load("t.id=?", it) }

    override fun close() = db.close()

    companion object {
        const val REACH_M = 100_000.0
        /** Council stubs beside a road: drawn, but not listed. */
        const val SHORT_M = 30
        private const val COLUMNS = "t.id,t.lane_id,t.name,t.ref,c.name,c.nation,c.closure_page,t.kind,t.grade,t.grade_reason,t.length_m,t.surface,t.tracktype,t.smoothness," +
            "t.width_m,t.max_width_m,t.max_height_m,t.max_weight_t,t.max_length_m,t.access_times,t.oneway,t.cautions," +
            "t.lat1,t.lon1,t.meets1,t.connects1,t.note1,t.lat2,t.lon2,t.meets2,t.connects2,t.note2," +
            "t.closure_page_read,t.closure_note,t.held_back,t.sources,t.newest_source,t.warning,t.advice,t.shape"
    }
}

/** A row of the Trails panel. */
class TrailRow(
    val ref: TrailRef, val name: String, val mark: String, val caution: Boolean,
    /** Where the lane starts from this end, straight-line distance and bearing to it. */
    val at: LatLon, val distanceM: Double, val bearingDeg: Double, val lengthM: Double,
    /** Which end (1 or 2); the lane is driven from it. Pass the rows back as `before` next time. */
    val end: Int,
    /** One of the user's own, with an order on it. Shown, with the warning. */
    val closed: Boolean,
)

class TrailQuery(
    val here: LatLon, val vehicle: LaneVehicle, val now: LocalDateTime, val mine: Boolean = true, val found: Boolean = true, val showUnverified: Boolean = false,
    /** Only ends within [halfAngleDeg] of this heading. Null: any direction. */
    val headingDeg: Double? = null, val halfAngleDeg: Double = 60.0, val count: Int = 4,
    /** The rows shown now: a lane keeps its end until the other is clearly nearer. */
    val before: List<TrailRow> = emptyList(),
    /** For "On route": is this place near the rest of the route? */
    val accepts: (LatLon) -> Boolean = { true },
)

/** The Trails panel: the user's own and Found lanes together, each lane once. */
class TrailSearch(private val store: TrailStore, private val found: FoundTrails?) {
    fun nearest(q: TrailQuery): List<TrailRow> {
        val shown = q.before.associate { it.ref to it.end }
        fun usable(p: LatLon) = q.accepts(p) && (q.headingDeg == null || Math.abs(Geo.relativeDegrees(Geo.bearingDegrees(q.here, p), q.headingDeg)) <= q.halfAngleDeg)
        fun end(ref: TrailRef, a: LatLon, b: LatLon, oneWay: Int): Int? {
            val can = listOf(1 to a, 2 to b).filter { (n, p) -> usable(p) && (oneWay == 0 || n == (if (oneWay == 1) 1 else 2)) }
            val nearest = can.minByOrNull { Flat.metres(q.here, it.second) } ?: return null
            val now = can.firstOrNull { it.first == shown[ref] } ?: return nearest.first
            val gain = Flat.metres(q.here, now.second) - Flat.metres(q.here, nearest.second)
            return if (gain > maxOf(100.0, 0.2 * Flat.metres(q.here, now.second))) nearest.first else now.first
        }
        fun row(ref: TrailRef, name: String, mark: String, caution: Boolean, at: LatLon, length: Double, which: Int, closed: Boolean) =
            TrailRow(ref, name, mark, caution, at, Flat.metres(q.here, at), Geo.bearingDegrees(q.here, at), length, which, closed)

        val own = store.trails.filter { !it.hidden }
        val rows = ArrayList<TrailRow>()
        if (q.mine) for (t in own) {
            val lines = t.lines()
            if (lines.isEmpty()) continue
            val a = lines.first().first()
            val b = lines.last().last()
            val which = end(TrailRef.Mine(t.id), a, b, 0) ?: continue
            rows.add(row(TrailRef.Mine(t.id), t.name, "", false, if (which == 1) a else b, t.lengthM, which, false))
        }
        val best = rows.sortedBy { it.distanceM }.take(q.count).map { r ->
            val t = store.trail(r.ref.id)!!
            val closed = MyTrailRules.state(t.lines(), found?.orders, q.vehicle, q.now.toLocalDate()).isClosed
            row(r.ref, r.name, "", false, r.at, r.lengthM, r.end, closed)
        }
        if (!q.found || found == null) return best
        // A lane that is both is listed once, as the user's own.
        val boxes = own.map { it to Shapes.box(it.lines(), 25.0) }
        fun isOwn(l: FoundLane): Boolean {
            if (!q.mine) return false
            val box = Shapes.box(l.facts.lines) ?: return false
            return boxes.any { (t, b) -> b != null && Shapes.touch(b, box) && Shapes.share(l.facts.lines, t.lines(), 25.0) >= 0.8 }
        }
        val others = found.nearest(q.here, q.count, q.vehicle, q.now, q.showUnverified, ::isOwn) { l ->
            when (end(TrailRef.Found(l.facts.laneId), l.end1.at, l.end2.at, l.oneWay)) { 1 -> l.end1; 2 -> l.end2; else -> null }
        }.map { (l, e) -> row(TrailRef.Found(l.facts.laneId), l.title, l.mark, l.facts.cautions and FARM != 0, e.at, l.lengthM.toDouble(), e.which, false) }
        return (best + others).sortedBy { it.distanceM }.take(q.count)
    }

    private companion object { const val FARM = 1 or 2 or 4 }
}
