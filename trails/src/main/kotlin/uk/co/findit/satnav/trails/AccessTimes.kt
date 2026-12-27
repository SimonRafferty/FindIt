package uk.co.findit.satnav.trails

import java.time.LocalDate
import java.time.Month
import java.time.MonthDay

/**
 * OpenStreetMap's conditional access text on a lane ("no @ (Oct 1-Apr 30)"). A second guard: the build
 * has already held back what it found (contract, "What to show by default", rule 4). Anything that
 * can't be read, or that names times of day, bars the lane.
 */
object AccessTimes {
    enum class Answer { FREE, BARRED, UNREADABLE }

    fun on(day: LocalDate, text: String, vehicle: LaneVehicle): Answer {
        val clauses = split(text) ?: return Answer.UNREADABLE
        if (clauses.isEmpty()) return Answer.UNREADABLE
        val answers = clauses.map { clause(it, day, vehicle) }
        // The later clause normally wins in OSM. Taking the strictest needs no trust in the order.
        return if (Answer.BARRED in answers) Answer.BARRED else if (Answer.UNREADABLE in answers) Answer.UNREADABLE else Answer.FREE
    }

    /** At ";" outside brackets; null when the brackets don't match. */
    private fun split(text: String): List<String>? {
        val out = arrayListOf(StringBuilder())
        var depth = 0
        for (c in text) {
            if (c == '(') depth++
            if (c == ')' && --depth < 0) return null
            if (c == ';' && depth == 0) out.add(StringBuilder()) else out.last().append(c)
        }
        return if (depth != 0) null else out.map { it.toString().trim() }.filter { it.isNotEmpty() }
    }

    private fun clause(text: String, day: LocalDate, v: LaneVehicle): Answer {
        val value = text.substringBefore('@', "").trim().lowercase()
        if (value.isEmpty() || !value.all { it.isLetter() || it == '_' }) return Answer.UNREADABLE
        var condition = text.substringAfter('@').trim()
        if (condition.startsWith("(") && condition.endsWith(")")) condition = condition.substring(1, condition.length - 1)
        // Parts joined by AND must all hold, so one that surely doesn't settles it.
        val parts = condition.split(Regex("(?i)\\s+and\\s+")).map { holds(it.trim(), day, v) }
        return when {
            parts.any { it == false } -> Answer.FREE
            value == "yes" -> if (parts.all { it == true }) Answer.FREE else Answer.UNREADABLE
            parts.all { it == true } -> Answer.BARRED
            else -> Answer.UNREADABLE
        }
    }

    /** True or false when it is certain, else null. */
    private fun holds(part: String, day: LocalDate, v: LaneVehicle): Boolean? {
        WEIGHT.matchEntire(part)?.let { m ->
            val limit = m.groupValues[2].toDoubleOrNull() ?: return null
            // An unknown weight counts as over: it bars rather than fits.
            val has = v.weightT ?: return true
            return when (m.groupValues[1]) { ">" -> has > limit; ">=" -> has >= limit; else -> null }
        }
        SEASON.matchEntire(part)?.let { m ->
            val (d1, m1, d1b, d2, m2, d2b) = m.destructured
            val from = date(m1, d1.ifEmpty { d1b }, false) ?: return null
            val to = date(m2, d2.ifEmpty { d2b }, true) ?: return null
            return Spell.inSeason(day, from, to)
        }
        return null
    }

    private fun date(month: String, day: String, last: Boolean): MonthDay? {
        val m = Month.entries.first { it.name.startsWith(month.uppercase().take(3)) }
        val d = if (day.isEmpty()) (if (last) m.maxLength() else 1) else day.toInt()
        return if (d in 1..m.maxLength()) MonthDay.of(m, d) else null
    }

    private const val MONTH = "(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t|tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)"
    private val SEASON = Regex("(?i)(?:(\\d{1,2})\\s*)?$MONTH\\s*(\\d{1,2})?\\s*-\\s*(?:(\\d{1,2})\\s*)?$MONTH\\s*(\\d{1,2})?")
    private val WEIGHT = Regex("(?i)(?:max)?weight\\s*(>=|>|<=|<|=)\\s*(\\d+(?:\\.\\d+)?)\\s*t?")
}
