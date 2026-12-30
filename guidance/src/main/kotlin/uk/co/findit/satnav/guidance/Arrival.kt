package uk.co.findit.satnav.guidance

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.exp
import uk.co.findit.satnav.core.LatLon

/** Usual speeds by road, direction, weekday and time. Optional: guidance works without it. */
fun interface TypicalSpeeds {
    /** km/h, or null when there is no figure. [road] is the number or name; the time is UK time. */
    fun kmh(road: String, at: LatLon, headingDeg: Double, day: DayOfWeek, time: LocalTime): Double?
}

enum class RoadKind { MOTORWAY, OPEN, TOWN }

/**
 * How long this vehicle usually takes against the prediction, for each kind of road. All that is
 * stored, one for each vehicle: no speeds and no places.
 */
data class UsualTimes(
    val actualS: Map<RoadKind, Double> = emptyMap(),
    val predictedS: Map<RoadKind, Double> = emptyMap(),
) {
    /** 1.1 = takes 10% longer. Close to 1 until there is an hour or more to go by. */
    fun factor(k: RoadKind): Double = (((actualS[k] ?: 0.0) + DOUBT_S) / ((predictedS[k] ?: 0.0) + DOUBT_S)).coerceIn(0.8, 1.5)

    fun plus(k: RoadKind, actual: Double, predicted: Double): UsualTimes {
        val total = (predictedS[k] ?: 0.0) + predicted
        // Old trips slowly count for less.
        val keep = if (total > MEMORY_S) MEMORY_S / total else 1.0
        return UsualTimes(
            actualS + (k to ((actualS[k] ?: 0.0) + actual) * keep), predictedS + (k to total * keep),
        )
    }

    private companion object {
        const val DOUBT_S = 1800.0
        const val MEMORY_S = 20 * 3600.0
    }
}

/**
 * The arrival time, corrected by how the drive is really going. "Usual" is learned
 * over many trips; "today" comes from about the last 12 minutes, counts in full for the next few miles and
 * fades beyond. Each kind of road only learns from itself. Times only, never the choice of road.
 */
class ArrivalEstimator(usual: UsualTimes = UsualTimes(), private val typical: TypicalSpeeds? = null) {
    /** For the app to store when the trip ends (or now and then). */
    var learned = usual
        private set
    /** As it was at the start: today's drive is compared with this, so nothing counts twice. */
    private val before = usual

    private class Block(val fromM: Double, val toM: Double, val seconds: Double, val kind: RoadKind, val road: String?, val at: LatLon, val headingDeg: Double,
        /** The part of it, 0 to 1, whose speed was measured just now: what this vehicle usually loses is in that already. */
        val measured: Double)

    private var route: GuidanceRoute? = null
    private var blocks: List<Block> = emptyList()
    private val actual = DoubleArray(RoadKind.entries.size)
    private val predicted = DoubleArray(RoadKind.entries.size)
    private var lastMs = 0L
    /** The farthest the vehicle has come, and the time since: in a queue, unless it turns out to be a stop. Null: not known. */
    private var farthestM: Double? = null
    private var sinceS = 0.0
    /** How far it had come when it last got a little farther, the time since, and the longest such time since [farthestM]: a standstill. */
    private var restM = 0.0
    private var restS = 0.0
    private var longestRestS = 0.0
    /** It has got along the way on this trip: before that it is only being moved about, in a yard say. */
    private var underWay = false
    private var shownArrivalMs: Double? = null
    private var shownAtMs = 0L

    /** [same]: the very same way as before, with new times. [onTheWay]: it takes the place of another route on the same trip. */
    fun start(r: GuidanceRoute, same: Boolean = false, onTheWay: Boolean = false) {
        route = r
        blocks = blocks(r)
        shownArrivalMs = null
        if (same) return
        from(null)
        if (!onTheWay) underWay = false
    }

    private fun from(alongM: Double?) {
        farthestM = alongM
        sinceS = 0.0
        restM = alongM ?: 0.0
        restS = 0.0
        longestRestS = 0.0
    }

    /**
     * [counts]: on the route with a good position, and not on a green lane.
     *
     * Time is only compared once the vehicle has really got farther along the route, for the whole piece at once. So a
     * queue counts, however slowly it moves. Creeping back and forth doesn't, nor does setting off, nor a
     * piece with a single standstill of over five minutes in it: that was a stop.
     */
    fun moved(ms: Long, alongM: Double, utcMs: Long, counts: Boolean) {
        val from = farthestM
        val dt = (ms - lastMs) / 1000.0
        lastMs = ms
        if (!counts || from == null || dt <= 0 || dt > 5 || alongM < from - LOST_M) {
            from(alongM.takeIf { counts })
            return
        }
        sinceS += dt
        restS += dt
        longestRestS = maxOf(longestRestS, restS)
        if (alongM - restM >= CREEP_M) {
            restM = alongM
            restS = 0.0
        }
        if (alongM - from < PROGRESS_M) return
        val block = blockAt(alongM) ?: return
        val kind = block.kind
        val should = (secondsTo(alongM, utcMs) - secondsTo(from, utcMs)).coerceAtLeast(0.0)
        val took = sinceS
        val counted = underWay && longestRestS <= PARKED_S
        from(alongM)
        underWay = true
        if (!counted) return
        val fade = exp(-took / TODAY_S)
        for (k in actual.indices) {
            actual[k] *= fade
            predicted[k] *= fade
        }
        actual[kind.ordinal] += took
        // Put as if the usual correction had been used in full: [today] takes it off again.
        predicted[kind.ordinal] += should * usual(block) / before.factor(kind)
        // Measured traffic teaches nothing about the vehicle, and nothing of it may be stored.
        if (block.measured < 0.1) learned = learned.plus(kind, took, should)
    }

    private fun usual(b: Block) = 1 + (before.factor(b.kind) - 1) * (1 - b.measured)

    private fun today(k: RoadKind): Double {
        val expected = predicted[k.ordinal] * before.factor(k)
        return ((actual[k.ordinal] + DOUBT_S) / (expected + DOUBT_S)).coerceIn(0.7, 2.5)
    }

    /** Corrected seconds from here to a place farther along the route. */
    fun remainingS(alongM: Double, toM: Double, utcMs: Long): Double {
        var t = 0.0
        val todays = RoadKind.entries.map { today(it) }
        for (i in blockIndex(alongM) until blocks.size) {
            val b = blocks[i]
            if (b.fromM >= toM) break
            val length = b.toM - b.fromM
            val part = if (length > 0) (minOf(toM, b.toM) - maxOf(alongM, b.fromM)).coerceAtLeast(0.0) / length else 1.0
            val today = todays[b.kind.ordinal]
            val near = if (t < NEAR_S) 1.0 else exp(-(t - NEAR_S) / FADE_S)
            t += part * predicted(b, utcMs + (t * 1000).toLong()) * usual(b) * (1 + (today - 1) * near)
        }
        return t
    }

    /** What the route itself (or the table) says up to here, uncorrected. Only differences matter. */
    private fun secondsTo(m: Double, utcMs: Long): Double {
        val b = blockAt(m) ?: return 0.0
        val r = route!!
        val base = r.secondsAt(b.toM) - r.secondsAt(b.fromM)
        return r.secondsAt(b.fromM) + (r.secondsAt(m) - r.secondsAt(b.fromM)) * if (base > 0) predicted(b, utcMs) / base else 1.0
    }

    private fun predicted(b: Block, utcMs: Long): Double {
        if (typical == null || b.road == null || b.kind == RoadKind.TOWN) return b.seconds
        val then = uk(utcMs)
        val kmh = typical.kmh(b.road, b.at, b.headingDeg, then.dayOfWeek, then.toLocalTime())?.takeIf { it > 3 } ?: return b.seconds
        return (b.toM - b.fromM) * 3.6 / minOf(kmh, route!!.cruiseMph * 1.609344)
    }

    /** Arrival time to show: UK time, moving smoothly except when the route changes. */
    fun arrival(ms: Long, utcMs: Long, remainingS: Double): ZonedDateTime {
        val now = utcMs + remainingS * 1000
        val old = shownArrivalMs
        val shown = if (old == null) now else old + (now - old) * (1 - exp(-(ms - shownAtMs).coerceAtLeast(0) / 20_000.0))
        shownArrivalMs = shown
        shownAtMs = ms
        return uk(shown.toLong())
    }

    private fun blockIndex(m: Double): Int {
        var lo = 0
        var hi = blocks.lastIndex
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (blocks[mid].fromM <= m) lo = mid else hi = mid - 1
        }
        return maxOf(lo, 0)
    }

    private fun blockAt(m: Double) = blocks.getOrNull(blockIndex(m))

    /** Neighbouring roads of one kind and name together, at most 2 km, so that a long route stays quick. */
    private fun blocks(r: GuidanceRoute): List<Block> {
        val cuts = ArrayList<Triple<Double, RoadKind, String?>>() // to, kind, road
        fun add(to: Double, kind: RoadKind, road: String?) {
            val from = cuts.getOrNull(cuts.size - 2)?.first ?: 0.0
            val last = cuts.lastOrNull()
            if (last != null && last.second == kind && last.third == road && to - from < 2000) cuts[cuts.lastIndex] = Triple(to, kind, road)
            else cuts.add(Triple(to, kind, road))
        }
        if (r.roads.isNotEmpty()) for (p in r.roads) {
            val kind = when {
                p.roadClass == "motorway" -> RoadKind.MOTORWAY
                p.density > 8 && p.kmh <= 80 -> RoadKind.TOWN // as in core's RealTimes
                else -> RoadKind.OPEN
            }
            add(p.toM, kind, p.names.firstOrNull { GuidanceRoute.NUMBER.matches(it) } ?: p.names.firstOrNull())
        } else {
            // Without the roads: from the predicted speed of each half kilometre.
            var m = 0.0
            while (m < r.lengthM) {
                val to = minOf(m + 500, r.lengthM)
                val mps = (to - m) / (r.secondsAt(to) - r.secondsAt(m)).coerceAtLeast(0.1)
                add(to, if (mps < 13.5) RoadKind.TOWN else if (mps > 24) RoadKind.MOTORWAY else RoadKind.OPEN, null)
                m = to
            }
        }
        cuts.lastOrNull()?.let { cuts[cuts.lastIndex] = Triple(maxOf(it.first, r.lengthM), it.second, it.third) }
        var from = 0.0
        return cuts.map { (to, kind, road) ->
            val middle = (from + to) / 2
            Block(from, to, r.secondsAt(minOf(to, r.lengthM)) - r.secondsAt(from), kind, road, r.pointAt(middle), r.headingAt(middle), r.measuredPart(from, to)).also { from = to }
        }
    }

    companion object {
        const val PARKED_S = 300.0
        /** Positions wander by less than this. Farther back than [LOST_M] the place on the route was a mistake, or it was driven back. */
        private const val PROGRESS_M = 50.0
        /** Less than this in [PARKED_S] is standing still. */
        private const val CREEP_M = 10.0
        private const val LOST_M = 200.0
        private const val TODAY_S = 720.0
        private const val DOUBT_S = 120.0
        private const val NEAR_S = 300.0
        private const val FADE_S = 900.0
        private val LONDON = ZoneId.of("Europe/London")

        /** Counting in UTC first keeps it right over midnight and when the clocks change. */
        fun uk(utcMs: Long): ZonedDateTime = Instant.ofEpochMilli(utcMs).atZone(LONDON)
    }
}
