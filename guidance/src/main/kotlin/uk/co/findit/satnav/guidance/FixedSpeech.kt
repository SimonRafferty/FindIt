package uk.co.findit.satnav.guidance

import uk.co.findit.satnav.core.Dimension
import uk.co.findit.satnav.core.DistanceUnit
import uk.co.findit.satnav.core.Favourites
import uk.co.findit.satnav.core.Fixed
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.ProblemAhead
import uk.co.findit.satnav.core.RecordKind
import uk.co.findit.satnav.core.Units

/**
 * Everything guidance can say without a name in it, in pieces that fit together ("in two hundred yards", "turn left"). The
 * clips are made from this list, which is taken from the code that makes the sentences, so it can't drift from the app.
 */
object FixedSpeech {
    /** How a piece is looked up: capitals and what stands behind it don't matter. */
    fun key(text: String): String = text.trim().trimEnd('.', ',', ';').lowercase()

    /** Key to text, as it is to be spoken. */
    val all: Map<String, String> by lazy { Lister().list() }

    /**
     * [text] in as few pieces as possible, each [has] by its key, with what stands behind each ('.', ',' or a space); null
     * when a part of it is missing.
     */
    fun pieces(text: String, has: (String) -> Boolean): List<Pair<String, Char>>? {
        val words = text.split(' ', '\n').filter { it.isNotEmpty() }
        if (words.isEmpty()) return null
        // best[i]: the fewest pieces for the words from i on, and where the first of them ends.
        val best = arrayOfNulls<Pair<Int, Int>>(words.size + 1)
        best[words.size] = 0 to words.size
        fun piece(from: Int, to: Int) = key(words.subList(from, to).joinToString(" "))
        for (i in words.indices.reversed()) for (end in i + 1..words.size) {
            val rest = best[end] ?: continue
            if ((best[i]?.first ?: Int.MAX_VALUE) > rest.first + 1 && has(piece(i, end))) best[i] = rest.first + 1 to end
        }
        if (best[0] == null) return null
        val out = ArrayList<Pair<String, Char>>()
        var i = 0
        while (i < words.size) {
            val end = best[i]!!.second
            out.add(piece(i, end) to words[end - 1].last().let { if (it == '.' || it == '?') '.' else if (it == ',' || it == ';') ',' else ' ' })
            i = end
        }
        return out
    }

    /**
     * The same with nothing in it that needs a name, for when the voice hasn't made the whole of it in time: "Height limit
     * ahead, seven feet." Sentences of which nothing general can be said go. Null: nothing is left.
     */
    fun shorter(text: String): String? {
        val out = text.split(SENTENCES).filter { it.isNotBlank() }.mapNotNull { s ->
            if (known(s)) s else SHORTER.firstNotNullOfOrNull { (form, short) -> if (form.matches(s)) form.replace(s, short).takeIf(::known) else null }
        }
        return out.joinToString(" ").ifEmpty { null }
    }

    fun sentences(text: String): List<String> = text.split(SENTENCES).filter { it.isNotBlank() }

    fun known(text: String): Boolean = pieces(text) { it in all } != null

    private val SENTENCES = Regex("(?<=[.?!])\\s+|\\n")
    /** What a limit means for this vehicle: said in place of a figure that nobody has made a clip of. */
    private val MEANS = mapOf("Height" to "too low for you", "Width" to "too narrow for you", "Length" to "too short for you", "Weight" to "too heavy for you")
    private const val DISTANCE = "(, in [^,]*?)?\\.?"
    private val SHORTER = (listOf(
        "(.*limit.* ahead|Road closed ahead|Road blocked ahead|No way through ahead) on [^,]*?(,.*?)?\\.?" to "$1$2.",
        ".* ahead: .*allowed for this vehicle\\.?" to Fixed.BAN_AHEAD,
        ".* ahead: .* charge\\.?" to Fixed.CHARGE_AHEAD,
        ".* pounds?\\b.* may apply\\.?" to Fixed.MAY_CHARGE,
        "This route uses .*" to Fixed.USES_TOLL,
        "This route enters .*" to Fixed.ENTERS_ZONE,
        "Can't reach .*: going as close as possible\\.?" to Fixed.AS_CLOSE,
        "(Can't reach|There is no way by road to|There is no way on by road from the end of) .*" to Fixed.LEFT_OUT,
        "You have left .*" to Fixed.LEFT_LANE,
        "This is as close as you can get to .*" to Fixed.CLOSEST,
        "Crossing .* ahead\\.?" to Fixed.CROSSING,
        "(Turn left|Turn right) onto .*" to "$1.",
        "Straight on, along .*" to "Straight on.",
    ) + listOf("(?=.*[Ww]eight)" to "too much for you", "" to "too small for you").flatMap { (which, means) ->
        listOf(
            "$which.*limit.* and .*limit.* on this road, .*" to "Size limit on this road, $means.",
            "$which.*limit.* and .*limit.*?$DISTANCE" to "Size limit ahead, $means$1.",
        )
    } + MEANS.flatMap { (kind, means) ->
        listOf(
            "$kind limit .*on this road, (.*)" to "$kind limit on this road, $1",
            "$kind limit .*?$DISTANCE" to "$kind limit ahead, $means$1.",
        )
    }).map { Regex("^(?:${it.first})$") to it.second }

    /** Sizes as signs have them: every inch where it matters, and round metres, feet and tonnes. */
    internal val USUAL: List<Pair<Dimension, Double>> by lazy {
        fun inches(from: Int, to: Int) = (from..to).map { it * Units.METRES_PER_INCH }
        mapOf(
            Dimension.HEIGHT to inches(60, 200),
            Dimension.WIDTH to inches(60, 132),
            Dimension.LENGTH to (16..61).map { it * 12 * Units.METRES_PER_INCH } + (10..40).map { it / 2.0 },
            Dimension.WEIGHT to (2..44).map { it.toDouble() } + listOf(1.5, 2.5, 3.5, 4.5, 5.5, 6.5, 7.5, 12.5, 16.5, 17.5, 18.5, 40.5),
        ).flatMap { (d, all) -> all.map { d to it } }
    }

    /** What else is in the map data and the orders. LimitFiguresTest takes it from there, and fails while one is missing here. */
    internal val unusual: List<Pair<Dimension, Double>> by lazy {
        val file = FixedSpeech::class.java.getResourceAsStream("/$FIGURES")
        file?.bufferedReader()?.useLines { lines -> lines.filter { it.isNotBlank() && !it.startsWith("#") }.map { l -> l.split(' ').let { Dimension.valueOf(it[0]) to it[1].toDouble() } }.toList() }.orEmpty()
    }
    internal const val FIGURES = "limit-figures.txt"

    private class Lister {
        private val found = LinkedHashMap<String, String>()

        fun add(text: String) {
            for (s in Phrases.aloud(text).split(SENTENCES)) if (s.isNotBlank()) found.putIfAbsent(key(s), s.trim())
        }

        fun list(): Map<String, String> {
            fixed()
            for (unit in DistanceUnit.entries) {
                val phrases = Phrases(unit)
                distances(phrases)
                turns(phrases)
            }
            lanes()
            limits()
            money()
            return found
        }

        private fun fixed() = with(Fixed) {
            listOf(
                PROCEED, UNCHECKED_ROAD, UNCHECKED_LANE, FINDING, NO_WAY_YET, NO_WAY_ROUND_YET, NO_WAY_ROUND, NO_SHORT_WAY_ROUND, NO_WAY_FROM_LANE, NO_WAY_PAST, ROUTE_CHANGED,
                NO_WAY_THROUGH, TURN_ROUND, NEW_ROUTE, SAME_TIME, CLOSED_HERE, OFF_ROAD, ARRIVED, LANE_ENDS, CLOSEST, NOTHING_AFTER, MAY_CHARGE, MAY_BAN, ends(true), ends(false),
                LEFT_LANE, LEFT_OUT, AS_CLOSE, ENTERS_ZONE, USES_TOLL, CHARGE_AHEAD, BAN_AHEAD, CROSSING, SAMPLE,
                "Turn left, back onto the lane", "Turn right, back onto the lane", "Straight on, back onto the lane", "Back onto the lane", "Straight on",
                "Turn left onto the road", "Turn right onto the road", "Straight on, along the road", "Size limit ahead", "Size limit on this road",
            ).forEach(::add)
            MEANS.values.forEach(::add)
            for (slot in Favourites.empty.indices) add(savedAs(slot))
            for (n in 1L..90) {
                add(longer(n))
                if (n > 1) add(faster(n))
            }
            for (stop in 0 until 26) {
                add("Waypoint ${Phrases.letter(stop)} reached.")
                add("Skip waypoint ${Phrases.letter(stop)}?")
            }
        }

        private fun distances(phrases: Phrases) {
            val all = (10..12_000 step 5).map { phrases.distance(it.toDouble()) }.distinct()
            for (d in all) {
                add("In $d,")
                add("Then in $d,")
            }
        }

        private fun turns(phrases: Phrases) {
            val circles = (1..10).map { Roundabout(it, 0.0, null) } + listOf(0.0, -90.0, 90.0).map { Roundabout(null, it, null) }
            for (kind in TurnKind.entries) {
                val steps = when (kind) {
                    TurnKind.ROUNDABOUT -> circles.map { Step(kind, 0.0, 0.0, roundabout = it) }
                    TurnKind.WAYPOINT -> (listOf(null) + Side.entries).flatMap { side -> (0 until 26).map { Step(kind, 0.0, 0.0, stop = it, side = side) } + Step(kind, 0.0, 0.0, stop = 0, side = side, ontoLane = true) }
                    TurnKind.DESTINATION -> (listOf(null) + Side.entries).map { Step(kind, 0.0, 0.0, stop = 0, side = it) } + Step(kind, 0.0, 0.0, stop = 0, short = true)
                    else -> listOf(Step(kind, 0.0, 0.0), Step(kind, 0.0, 0.0, ontoLane = true), Step(kind, 0.0, 0.0, offLane = true))
                }
                for (s in steps) {
                    val now = phrases.now(s)
                    add(now)
                    add("Then ${now.replaceFirstChar { it.lowercase() }}")
                    add(phrases.ahead(s, 0.0))
                }
            }
            // In parts, so that a road's name can stand between or behind them.
            add("At the roundabout,")
        }

        private fun lanes() {
            val lane = { use: Boolean -> Lane(emptySet(), use, null) }
            for (n in 2..9) for (from in 0 until n) for (to in from until n) {
                Phrases().lanes(List(n) { lane(it in from..to) })?.let { add("$it.") }
            }
        }

        private fun limits() {
            for (kind in RecordKind.entries) for (d in Dimension.entries + null) {
                add(RoadProblem.of(problem(kind, d, null)).sentence)
                add(RoadProblem.here(problem(kind, d, null)))
            }
            add("Road blocked ahead.")
            for ((d, v) in USUAL + unusual) {
                val p = problem(RecordKind.LIMIT, d, v)
                val limit = RoadProblem.of(p).limit!!
                add("$limit.")
                val here = RoadProblem.here(p)
                add(here.substringBeforeLast(","))
                add(here.substringAfterLast(", "))
                // Two or three of them on one road.
                val both = RoadProblem.limits(listOf(p, p))
                val first = both.substringBefore(" and ")
                add(first)
                add("and " + both.substringAfter(" and "))
            }
            listOf("ahead", "on this road", "too small for you", "too much for you").forEach(::add)
        }

        private fun problem(kind: RecordKind, d: Dimension?, v: Double?) = ProblemAhead(kind, d, v, null, 0.0, LatLon(0.0, 0.0), "")

        private fun money() {
            for (n in (1..30) + listOf(35, 40, 50, 60, 70, 80, 90, 100, 120, 150, 160, 180, 200, 250, 300, 500)) add("£$n may apply.")
            for (n in 1..9) for (pence in listOf("20", "30", "40", "50", "60", "70", "80", "90")) add("£$n.$pence may apply.")
            add("£12.50 may apply.")
        }
    }
}
