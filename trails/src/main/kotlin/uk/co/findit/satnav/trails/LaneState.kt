package uk.co.findit.satnav.trails

import java.time.LocalDate
import java.time.LocalDateTime
import uk.co.findit.satnav.core.LengthUnit
import uk.co.findit.satnav.core.Units

/** A row of `trail`, as far as the state of the lane depends on it. */
class LaneFacts(
    val laneId: String, val grade: Int, val heldBack: String?,
    /** By field name of an order's limits: width_m, height_m, length_m, weight_t. */
    val limits: Map<String, Double>,
    /** The narrowest width on the map; often a guess. */
    val mappedWidthM: Double?,
    val accessTimes: String?, val advice: String?, val warning: String?,
    val closurePageRead: String?, val closureNote: String?, val cautions: Int,
    /** Orders the build tied to the lane: id -> doubtful. */
    val orders: Map<String, Boolean>,
    val lines: List<List<uk.co.findit.satnav.core.LatLon>>,
)

/** As on the road signs: both, whatever the user's units are. */
private fun size(m: Double) = "${Units.formatLimit(m, LengthUnit.FEET_INCHES)} (${String.format(java.util.Locale.UK, "%.2f", m).trimEnd('0').trimEnd('.')} m)"

/** What the app may say and do about one Found lane, for one vehicle on one day. */
class LaneState(
    /** Show it and let it be driven. False: closed, held back, too small, or its state can't be worked out. */
    val offered: Boolean,
    /** Why not, when it isn't. */
    val reasons: List<String>,
    /** Orders that shut it today, with their own texts. */
    val closedBy: List<TrailOrder>,
    /** Always shown with the lane, most serious first. */
    val warnings: List<String>,
    /** The closures line: "Closures not checked", or the council list's own line with its date. */
    val closureLine: String,
    /** For the details page: why, or the orders' own notes. */
    val closureDetail: String?,
    /** "Orders last checked <date>". Always shown. */
    val ordersLine: String,
    /** The best known limits: the smallest of the map's and the orders'. */
    val limits: Map<LaneLimit, Double>,
)

object LaneRules {
    /**
     * The state of a Found lane. [known]: every order id the build tied to some lane; others in
     * [book] are newer, and are matched by position. [showUnverified]: the user's setting.
     */
    fun state(f: LaneFacts, book: OrderBook?, known: Set<String>, v: LaneVehicle, now: LocalDateTime, showUnverified: Boolean): LaneState {
        val today = now.toLocalDate()
        val reasons = ArrayList<String>()
        val warnings = ArrayList<String>()
        val closedBy = ArrayList<TrailOrder>()

        f.heldBack?.let { reasons.add(it) }
        when (f.grade) {
            1, 2 -> Unit
            3 -> if (!showUnverified) reasons.add("Unverified lanes are turned off in Settings")
            else -> reasons.add("This lane's grade isn't known to this version of FindIt")
        }

        // Limits, smallest first from whichever source.
        val limits = LinkedHashMap<LaneLimit, Double>()
        for ((k, x) in f.limits) {
            val kind = LaneLimit.of(k)
            if (kind == null) reasons.add("This lane has a limit FindIt can't read") else limits[kind] = x
        }

        if (book == null) {
            reasons.add("The file of closures is missing, so this lane can't be checked")
        } else {
            val attached = ArrayList<TrailOrder>()
            for ((id, doubtful) in f.orders) {
                val o = book.orders[id]
                when {
                    o != null && doubtful -> if (o.inForce(today)) warnings.add("Possible order near this lane: ${o.text}")
                    o != null -> attached.add(o)
                    !doubtful && !book.surelyEnded(id, null) -> reasons.add("An order on this lane can't be found, so it can't be checked")
                }
            }
            val later = book.matching(f.lines, known).map { it.order }
            for (o in attached + later) {
                // Ten minutes before midnight, tomorrow's order counts already; ten after, yesterday's still does.
                val on = setOf(now.minusMinutes(10).toLocalDate(), today, now.plusMinutes(10).toLocalDate()).any { o.inForce(it) }
                if (on) {
                    if (o.bars(v)) { closedBy.add(o); reasons.add(o.text) } else {
                        warnings.addAll(o.unchecked(v))
                        if (o.isLimit) for ((k, x) in o.limits) LaneLimit.of(k)?.let { limits[it] = minOf(x, limits[it] ?: x) }
                    }
                } else if (o.bars(v)) {
                    o.startsWithin(today, SOON_DAYS)?.let { warnings.add("Closed from ${it.format(DAY)}: ${o.text}") }
                    val ended = o.ranOut(today)
                    if (ended != null && (book.checked == null || !ended.isBefore(book.checked))) {
                        warnings.add("Was closed until ${ended.format(DAY)}. ${book.checkedLine()}, so it may have been renewed.")
                    }
                }
            }
            for (o in book.possible(f.lines, known)) if (o.inForce(today)) warnings.add("Possible order near this lane: ${o.text}")
            book.ageWarning(today)?.let { warnings.add(it) }
        }

        for ((k, x) in f.limits) {
            val kind = LaneLimit.of(k) ?: continue
            when (kind.check(x, v)) {
                LaneLimit.Fit.NO -> reasons.add(kind.tooBig(x))
                LaneLimit.Fit.UNKNOWN -> warnings.add(kind.unsetWarning(x))
                LaneLimit.Fit.YES -> Unit
            }
        }

        if (f.advice != null) warnings.add(f.advice)
        else if (f.accessTimes != null) when (AccessTimes.on(today, f.accessTimes, v)) {
            AccessTimes.Answer.BARRED -> reasons.add("The map says vehicles are barred at this time of year: ${f.accessTimes}")
            AccessTimes.Answer.UNREADABLE -> reasons.add("The map limits when this lane may be used, and FindIt can't tell when: ${f.accessTimes}")
            AccessTimes.Answer.FREE -> Unit
        }
        f.warning?.let { warnings.add(it) }
        val width = v.widthM
        if (f.mappedWidthM != null && width != null && f.mappedWidthM < width) {
            warnings.add("Mapped as about ${size(f.mappedWidthM)} wide at its narrowest. Your vehicle is ${size(width)}.")
        }
        warnings.addAll(Cautions.words(f.cautions))

        val note = f.closureNote
        val checked = f.closurePageRead != null && note != null && closedBy.isEmpty() && f.orders.values.all { it }
        val ownLine = checked || note?.startsWith("The council's list of closures was read. This lane is held back") == true
        return LaneState(
            reasons.isEmpty(), reasons.distinct(), closedBy, warnings.distinct(), if (ownLine) note!! else "Closures not checked", if (ownLine) null else note,
            book?.checkedLine() ?: "Orders never checked", limits,
        )
    }

    const val SOON_DAYS = 60
}

/** `cautions`, in the contract's words. 256, 1024 and 2048 stand for texts shown in full elsewhere. */
object Cautions {
    private val WORDS = listOf(
        128 to "Mapped as impassable", 16 to "A barrier is mapped on this lane", 8 to "Ford: check the depth",
        4096 to "Mapped mostly as a path. It may be too narrow", 64 to "May not go through", 32 to "A closure is reported near here",
        2 to "Several ways in. The right one may not be obvious", 1 to "The shortest way in passes a farm. Check you are on the right track",
        4 to "Passes a farm", 512 to "Gates: leave them as you find them",
    )
    fun words(bits: Int): List<String> = WORDS.filter { bits and it.first != 0 }.map { it.second }
}

/** A closure on part of one of the user's own trails: metres from the start, as driven. */
class ClosedStretch(val order: TrailOrder, val part: Int, val fromM: Double, val toM: Double, val wholeTrail: Boolean, private val until: LocalDate? = null) {
    val span get() = Shapes.Span(fromM, toM)
    val text: String get() = "Closed by order" + (until?.let { " until ${it.format(DAY)}" } ?: "") +
        (if (wholeTrail) "" else ", for ${miles(toM - fromM)}, starting ${miles(fromM)} along") + ": ${order.text}"

    private fun miles(m: Double) = uk.co.findit.satnav.core.Units.formatDistance(m, uk.co.findit.satnav.core.DistanceUnit.MILES)
}

/**
 * One of the user's own trails: assumed fine to drive unless an order says otherwise,
 * and never graded or held back.
 */
class MyTrailState(val closed: List<ClosedStretch>, val warnings: List<String>, val closureLine: String, val ordersLine: String) {
    val isClosed: Boolean get() = closed.isNotEmpty()
}

object MyTrailRules {
    /**
     * [days]: every day the vehicle may be on it. [rough]: the parts of [lines] of which only the general
     * direction is known. [other]: the same trail as another line, the one it came as or the one fitted to
     * the map; an order on either of them counts.
     */
    fun state(
        lines: List<List<uk.co.findit.satnav.core.LatLon>>, book: OrderBook?, v: LaneVehicle, today: LocalDate, days: Set<LocalDate> = setOf(today),
        rough: List<List<uk.co.findit.satnav.core.LatLon>> = emptyList(), other: List<List<uk.co.findit.satnav.core.LatLon>> = emptyList(),
    ): MyTrailState {
        if (book == null) return MyTrailState(emptyList(), listOf("The file of closures is missing: this trail can't be checked."), "Closures not checked", "Orders never checked")
        val warnings = ArrayList<String>()
        val closed = ArrayList<ClosedStretch>()
        val lengths = lines.map { uk.co.findit.satnav.core.Flat.length(it) }
        fun inForce(o: TrailOrder) = days.any { o.inForce(it) }
        fun shut(o: TrailOrder, spans: List<Pair<Int, Shapes.Span>>) {
            val whole = spans.sumOf { it.second.metres } >= 0.9 * lengths.sum()
            val until = days.filter { o.inForce(it) }.max().let { o.lastDay(it) }
            for ((part, some) in spans.groupBy({ it.first }, { it.second })) {
                val before = lengths.take(part).sum()
                // A trail can come past the same closure twice, with open parts in between.
                val joined = ArrayList<Shapes.Span>()
                for (s in some.sortedBy { it.fromM }) {
                    val last = joined.lastOrNull()
                    if (last != null && s.fromM - last.toM < 100) joined[joined.lastIndex] = Shapes.Span(last.fromM, maxOf(last.toM, s.toM)) else joined.add(s)
                }
                // Besides the closed stretch, the trail may just cross the same closed way elsewhere.
                val longest = joined.maxOf { it.metres }
                for (s in joined) if (s.metres >= minOf(60.0, longest)) closed.add(ClosedStretch(o, part, before + s.fromM, before + s.toM, whole, until))
            }
        }
        val matches = book.matching(lines)
        for (m in matches) {
            val o = m.order
            if (inForce(o)) {
                if (o.bars(v)) shut(o, m.spans) else warnings.addAll(o.unchecked(v))
            } else if (o.bars(v)) {
                o.startsWithin(today, LaneRules.SOON_DAYS)?.let { warnings.add("Closed from ${it.format(DAY)}: ${o.text}") }
                val ended = o.ranOut(today)
                if (ended != null && (book.checked == null || !ended.isBefore(book.checked))) {
                    warnings.add("Was closed until ${ended.format(DAY)}. ${book.checkedLine()}, so it may have been renewed.")
                }
            }
        }
        val seen = matches.map { it.order.id }.toMutableSet()
        for (m in if (other.isEmpty()) emptyList() else book.matching(other, seen)) {
            if (!inForce(m.order) || !m.order.bars(v)) continue
            seen.add(m.order.id)
            // The same stretch of the line that is driven; if it can't be found there, all of it.
            val there = m.spans.map { (i, s) -> LanePieces.line(LanePieces.cut(listOf(LinePart(other[i], false)), s.fromM, s.toM)) }.filter { it.size > 1 }
            val near = Shapes.Near(there, 60.0)
            shut(m.order, lines.flatMapIndexed { i, l -> Shapes.inside(l, near).map { i to it } }.ifEmpty { lines.indices.map { it to Shapes.Span(0.0, lengths[it]) } })
        }
        // Where only the direction is known, an order can be a good way off the line and still be on the lane.
        for (m in if (rough.isEmpty()) emptyList() else book.matching(rough, seen, ROUGH_M)) {
            if (inForce(m.order) && m.order.bars(v)) warnings.add("Possible order on this lane: ${m.order.text}. The line is only approximate here, so check.")
        }
        for (o in book.possible(lines)) if (inForce(o)) warnings.add("Possible order near this lane: ${o.text}" + (o.url?.let { " ($it)" } ?: ""))
        book.ageWarning(today)?.let { warnings.add(it) }
        return MyTrailState(closed, warnings.distinct(), "Closures not checked", book.checkedLine())
    }

    private const val ROUGH_M = 100.0
}
