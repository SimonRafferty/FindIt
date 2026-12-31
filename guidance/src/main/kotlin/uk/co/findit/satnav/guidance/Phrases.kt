package uk.co.findit.satnav.guidance

import kotlin.math.roundToInt
import uk.co.findit.satnav.core.DistanceUnit
import uk.co.findit.satnav.core.Units

/** What the voice says: short, British, and spelt so that a voice reads it properly. */
class Phrases(private val unit: DistanceUnit = DistanceUnit.MILES) {

    /** "In a quarter of a mile, at the roundabout, take the third exit, A thirty." */
    fun ahead(step: Step, metres: Double, then: Step? = null): String {
        val lanes = lanes(step.lanes)?.let { " $it." }.orEmpty()
        val gap = then?.let { it.atM - step.doneM } ?: 0.0
        val after = then?.let { ", then " + (if (gap >= 90) "in ${distance(gap)}, " else "") + short(it) }.orEmpty()
        val where = when {
            step.kind == TurnKind.CROSS_ROAD -> "Crossing a road ahead"
            metres < 60 -> instruction(step).replaceFirstChar { it.uppercase() }
            else -> "In ${distance(metres)}, ${instruction(step)}"
        }
        return "$where$after.$lanes"
    }

    /**
     * On a new route, with the next turn still far off: "Continue on Mill Lane, then in half a mile, turn right onto High
     * Street." [on]: the road it is on, if that has a name. [step]: null when it is too far off to be worth saying.
     */
    fun onward(on: RoadName?, step: Step?, metres: Double): String =
        (staying(on) ?: "Keep straight on") + step?.let { ", then in ${distance(metres)}, ${instruction(it)}" }.orEmpty() + "."

    /** The part of [onward] that has to be made on the spot. */
    fun staying(on: RoadName?): String? = road(on)?.let { "Continue on ${article(on!!)}$it" }

    /** At the turn itself, in voice-only mode. */
    fun now(step: Step): String = short(step).replaceFirstChar { it.uppercase() } + "."

    private fun short(s: Step): String = when (s.kind) {
        TurnKind.ROUNDABOUT -> roundabout(s, false)
        TurnKind.EXIT_LEFT, TurnKind.EXIT_RIGHT -> "take the exit"
        TurnKind.CROSS_ROAD -> "cross the road"
        TurnKind.WAYPOINT, TurnKind.DESTINATION -> instruction(s)
        else -> action(s) + if (s.ontoLane) " onto the lane" else if (s.offLane) " onto the road" else ""
    }

    /** What to do at this turn, with its names and without the distance: a piece of [ahead] that can be made long before. */
    fun instruction(s: Step): String {
        val road = road(s.road)
        val onto = if (s.ontoLane) " onto the lane" else road?.let { " onto ${article(s.road!!)}$it" } ?: if (s.offLane) " onto the road" else ""
        return when (s.kind) {
            TurnKind.ROUNDABOUT -> roundabout(s, true) + road?.let { ", $it" }.orEmpty()
            TurnKind.EXIT_LEFT, TurnKind.EXIT_RIGHT -> {
                val at = s.junction?.let { "at junction ${words(it.drop(1))}, " }.orEmpty()
                val side = if (s.kind == TurnKind.EXIT_RIGHT) " on the right" else ""
                at + "take the exit$side" + (road ?: s.towards.firstOrNull()).let { if (it == null) "" else ", $it" }
            }
            TurnKind.KEEP_LEFT, TurnKind.KEEP_RIGHT, TurnKind.KEEP_AHEAD ->
                action(s) + (road?.let { " for ${article(s.road!!)}$it" } ?: s.towards.firstOrNull()?.let { " for $it" }.orEmpty())
            TurnKind.WAYPOINT -> if (s.ontoLane) "the lane starts " + side(s.side) else "waypoint ${letter(s.stop!!)} is " + side(s.side)
            TurnKind.DESTINATION -> if (s.short) "the route ends" else "your destination is " + side(s.side)
            TurnKind.FERRY -> "board the ferry"
            TurnKind.CROSS_ROAD -> "cross the road"
            else -> action(s) + onto
        }
    }

    private fun side(s: Side?) = when (s) {
        Side.LEFT -> "on the left"
        Side.RIGHT -> "on the right"
        null -> "ahead"
    }

    private fun action(s: Step) = when (s.kind) {
        TurnKind.LEFT -> "turn left"
        TurnKind.RIGHT -> "turn right"
        TurnKind.SLIGHT_LEFT -> "bear left"
        TurnKind.SLIGHT_RIGHT -> "bear right"
        TurnKind.SHARP_LEFT -> "turn sharp left"
        TurnKind.SHARP_RIGHT -> "turn sharp right"
        TurnKind.U_TURN -> "turn around"
        TurnKind.KEEP_LEFT -> "keep left"
        TurnKind.KEEP_RIGHT -> "keep right"
        else -> "keep straight on"
    }

    private fun roundabout(s: Step, full: Boolean): String {
        val r = s.roundabout
        val exit = r?.exit?.let { ORDINALS.getOrNull(it - 1) }?.let { "take the $it exit" } ?: when {
            r == null || r.exitAngleDeg in -45.0..45.0 -> "go straight on"
            r.exitAngleDeg < 0 -> "turn left"
            else -> "turn right"
        }
        return if (full) "at the roundabout, $exit" else "$exit at the roundabout"
    }

    /** Which lanes to be in, or null when any will do or none is known. */
    fun lanes(lanes: List<Lane>): String? {
        val good = lanes.indices.filter { lanes[it].use }
        if (good.isEmpty() || good.size == lanes.size || good.last() - good.first() != good.size - 1) return null
        val n = if (good.size == 1) "lane" else "${words(good.size)} lanes"
        return when {
            good.first() == 0 -> "Use the left $n"
            good.last() == lanes.lastIndex -> "Use the right $n"
            good.size == 1 && lanes.size == 3 -> "Use the middle lane"
            good.size == 1 -> "Use the ${ORDINALS[good[0].coerceAtMost(ORDINALS.lastIndex)]} lane from the left"
            else -> "Use the middle $n"
        }
    }

    /** Rounded the way people say it. */
    fun distance(metres: Double): String {
        if (unit == DistanceUnit.KILOMETRES) {
            if (metres < 975) return "${words((metres / 50).roundToInt().coerceAtLeast(1) * 50)} metres"
            val halves = (metres / 500).roundToInt()
            return if (halves == 2) "one kilometre" else if (halves % 2 == 0) "${words(halves / 2)} kilometres" else "${words(halves / 2)} and a half kilometres"
        }
        if (metres < 375) return "${words((metres / Units.METRES_PER_YARD / 50).roundToInt().coerceAtLeast(1) * 50)} yards"
        val quarters = (metres / Units.METRES_PER_MILE * 4).roundToInt()
        return when (quarters) {
            0, 1 -> "a quarter of a mile"
            2 -> "half a mile"
            3 -> "three quarters of a mile"
            in 4..5 -> "one mile"
            else -> "${words((quarters + 2) / 4)} miles"
        }
    }

    companion object {
        private val ORDINALS = listOf("first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth")
        private val SMALL = listOf(
            "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve", "thirteen",
            "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen",
        )
        private val TENS = listOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
        private val DIGITS = listOf("oh") + SMALL.subList(1, 10)

        fun letter(stop: Int): String = ('A' + stop % 26).toString()

        /** Whole numbers up to 999. */
        fun words(n: Int): String = when {
            n < 20 -> SMALL[n]
            n < 100 -> TENS[n / 10] + if (n % 10 > 0) "-" + SMALL[n % 10] else ""
            else -> SMALL[n / 100] + " hundred" + if (n % 100 > 0) " and " + words(n % 100) else ""
        }

        /** A junction number: "25", "21A". */
        fun words(number: String): String {
            val digits = number.takeWhile { it.isDigit() }
            val n = digits.toIntOrNull()?.takeIf { it < 1000 } ?: return number
            return (words(n) + " " + number.drop(digits.length)).trim()
        }

        /** "A30" -> "A thirty", "A303" -> "A three oh three", "A1(M)" -> "A one M", "B3181" -> "B three one eight one". */
        fun roadNumber(number: String): String {
            val motorway = number.endsWith("(M)")
            val digits = number.drop(1).takeWhile { it.isDigit() }
            val n = digits.toInt()
            val said = when {
                digits.length <= 2 -> words(n)
                n % 1000 == 0 -> words(n / 1000) + " thousand"
                digits.length == 3 && n % 100 == 0 -> words(n)
                digits.length == 3 && n % 10 == 0 -> DIGITS[digits[0] - '0'] + " " + words(n % 100)
                else -> digits.map { DIGITS[it - '0'] }.joinToString(" ")
            }
            return "${number[0]} $said" + if (motorway) " M" else ""
        }

        fun road(r: RoadName?): String? = r?.number?.let { roadNumber(it) } ?: r?.name

        fun article(r: RoadName) = if (r.number != null) "the " else ""

        /** A road given as plain text, as closures have it: any number in it is spelt out. */
        fun roadText(text: String): String =
            if (GuidanceRoute.NUMBER.matches(text)) "the " + roadNumber(text) else aloud(text)

        /** A sentence as shown on the screen, spelt so that the voice reads its road numbers properly. */
        fun aloud(text: String): String = MONEY.replace(COUNT.replace(Regex("\\b[ABM]\\d+(\\(M\\))?").replace(text) { roadNumber(it.value) }) { m ->
            words(m.groupValues[1].toInt()) + if (m.groupValues[2].isEmpty()) "" else m.groupValues[2].map { DIGITS[it - '0'] }.joinToString(" ", " point ")
        }) { m ->
            val pounds = m.groupValues[1].toInt()
            val pence = m.groupValues[2].toIntOrNull() ?: 0
            listOfNotNull(
                if (pounds > 0 || pence == 0) "${words(pounds)} pound${if (pounds == 1) "" else "s"}" else null, if (pence > 0) (if (pounds > 0) words(pence) else "${words(pence)} pence") else null,
            ).joinToString(" ")
        }

        /** Route as "root", also in re-routing. The voices say it the American way. */
        fun british(text: String): String = ROUTE.replace(AGAIN.replace(text, "$1ee-")) { m -> m.groupValues[1] + "oot" + when (m.groupValues[2]) { "e" -> ""; "es" -> "s"; else -> m.groupValues[2] } }

        private val ROUTE = Regex("\\b([Rr])out(e|es|ed|ing)\\b")
        /** They would say "ray". */
        private val AGAIN = Regex("\\b([Rr])e-?(?=rout(?:e|es|ed|ing)\\b)")

        /** The voices say a letter A on its own as in "a mile". "Eigh" has the sound of the letter; "ay" is said as "eye". */
        fun spelt(text: String): String = LETTER.replace(text, "eigh")

        private val COUNT = Regex("\\b(\\d{1,3})(?:\\.(\\d+))?(?= (minute|yard|metre|tonne))")
        private val LETTER = Regex("(?<=[Ww]aypoint )A\\b|\\bA(?= (${(SMALL.drop(1) + TENS.drop(2)).joinToString("|")}|oh)\\b)")
        private val MONEY = Regex("£(\\d{1,3})(?:\\.(\\d\\d))?")
    }
}
