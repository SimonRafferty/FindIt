package uk.co.findit.satnav.core

import ch.poole.openinghoursparser.DateRange
import ch.poole.openinghoursparser.DateWithOffset
import ch.poole.openinghoursparser.Holiday
import ch.poole.openinghoursparser.OpeningHoursParser
import ch.poole.openinghoursparser.Rule
import ch.poole.openinghoursparser.RuleModifier
import ch.poole.openinghoursparser.TimeSpan
import ch.poole.openinghoursparser.YearRange
import java.io.StringReader
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Month
import java.time.MonthDay
import java.time.temporal.TemporalAdjusters

enum class OpenState { OPEN, CLOSED, UNKNOWN }

/**
 * Evaluates an OSM `opening_hours` string at a local date and time. Parsing is by the
 * OpeningHoursParser library. Anything this evaluator doesn't fully understand (seasons, weeks,
 * sunrise times, …) gives UNKNOWN, never CLOSED: a place is only left out of a list when it is
 * *known* to be closed.
 *
 * On a bank holiday only hours that name it count ("PH 10:00-16:00", "Dec 25 off"): the ordinary ones
 * would show a place as open that may well be shut. "24/7" stays open, except on Christmas Day: then only hours for that
 * very day ("Dec 25 10:00-14:00") make a place open. "PH 10:00-16:00" is about bank holidays in general, and doesn't.
 */
object OpeningHours {
    private const val DAY = 24 * 60
    /** How long after an open end ("+") the hours stay unknown. */
    private const val PAST_MIDNIGHT = 6 * 60
    private const val FEW_DAYS = 14
    private val cache = HashMap<String, List<Rule>?>()

    fun stateAt(raw: String?, local: LocalDateTime): OpenState = stateAt(raw, local, asOrdinary = false)

    /** Would [raw] tell, if [local] weren't on or just after a bank holiday? */
    fun mayDifferToday(raw: String?, local: LocalDateTime): Boolean =
        holidayKinds(local.toLocalDate()).any { it } && stateAt(raw, local) == OpenState.UNKNOWN && stateAt(raw, local, asOrdinary = true) != OpenState.UNKNOWN

    /** [asOrdinary]: as if there were no bank holidays. */
    private fun stateAt(raw: String?, local: LocalDateTime, asOrdinary: Boolean): OpenState {
        if (raw.isNullOrBlank()) return OpenState.UNKNOWN
        val rules = parse(raw) ?: return OpenState.UNKNOWN
        val minute = local.hour * 60 + local.minute
        fun kinds(date: LocalDate) = if (asOrdinary) listOf(false) else holidayKinds(date)
        val today = local.toLocalDate()
        val before = today.minusDays(1)
        // Which nation a place is in isn't known: where only one of them has the day off, both must come to the same.
        val states = kinds(today).flatMap { now -> kinds(before).map { then -> state(daySchedule(rules, today, now), daySchedule(rules, before, then), minute) } }
        return states.distinct().singleOrNull() ?: OpenState.UNKNOWN
    }

    private fun state(today: Schedule?, yesterday: Schedule?, minute: Int): OpenState = when {
        today == null -> OpenState.UNKNOWN
        today.openAt(minute) -> OpenState.OPEN
        // Hours that run past midnight belong to yesterday's rule. A day nobody knows about matters until the early morning.
        yesterday == null -> if (minute < PAST_MIDNIGHT || today.uncertainAt(minute)) OpenState.UNKNOWN else OpenState.CLOSED
        yesterday.openAt(minute + DAY) -> OpenState.OPEN
        today.uncertainAt(minute) || yesterday.uncertainAt(minute + DAY) -> OpenState.UNKNOWN
        else -> OpenState.CLOSED
    }

    /** When a place that is open at [local] shuts, if it is known to within [minutes] from then. Null: it doesn't, or nobody knows. */
    fun shutsWithin(raw: String?, local: LocalDateTime, minutes: Int): LocalDateTime? {
        if (stateAt(raw, local) != OpenState.OPEN) return null
        val start = local.withSecond(0).withNano(0)
        // Half a day ahead is far more than any drive to a place on the list.
        val end = (1..minutes.coerceAtMost(DAY / 2)).map { start.plusMinutes(it.toLong()) }.firstOrNull { stateAt(raw, it) != OpenState.OPEN } ?: return null
        // On the eve of a holiday the day's own hours still end when they do, also at midnight.
        return end.takeIf { stateAt(raw, it) == OpenState.CLOSED || stateAt(raw, it, asOrdinary = true) == OpenState.CLOSED }
    }

    private val ONE_DAY = Regex("(Mo|Tu|We|Th|Fr|Sa|Su) (.+)")

    /** "Mo 06:00-22:00; Tu 06:00-22:00; ..." is Fuel Finder's way: days in a row with the same hours are written as one. */
    fun brief(raw: String): String {
        val parts = raw.split("; ")
        val out = ArrayList<Triple<String, String, String>>() // first day, last day, hours
        for (p in parts) {
            val m = ONE_DAY.matchEntire(p)
            val day = m?.groupValues?.get(1).orEmpty()
            val hours = m?.groupValues?.get(2) ?: p
            val last = out.lastOrNull()
            if (day.isNotEmpty() && last != null && last.first.isNotEmpty() && last.third == hours) out[out.lastIndex] = last.copy(second = day)
            else out.add(Triple(day, day, hours))
        }
        return out.joinToString("; ") { (a, b, hours) -> if (a.isEmpty()) hours else if (a == b) "$a $hours" else "$a-$b $hours" }
    }

    @Synchronized
    private fun parse(raw: String): List<Rule>? = cache.getOrPut(raw) {
        // The parser is strict first, then lenient; both throw on real rubbish.
        try {
            OpeningHoursParser(StringReader(raw)).rules(false)
        } catch (e: Exception) {
            null
        } catch (e: Error) { // the generated tokeniser throws TokenMgrError
            null
        }
    }

    /** Minute ranges from the start of one day; end may run past 24:00. */
    private class Schedule {
        var open = mutableListOf<IntRange>()
        var unknown = mutableListOf<IntRange>()
        fun openAt(minute: Int) = open.any { minute in it }
        fun uncertainAt(minute: Int) = unknown.any { minute in it }
        fun clear() {
            open.clear()
            unknown.clear()
        }
    }

    /** Null when a rule can't be evaluated for this date, or when it is a [holiday] that the rules don't name. */
    private fun daySchedule(rules: List<Rule>, date: LocalDate, holiday: Boolean): Schedule? {
        val schedule = Schedule()
        var named = false
        // What is said about the holiday itself counts for more than the ordinary week, wherever it stands in the text.
        // A season's hours are ordinary ones, but a place that is shut for the season is so on its holidays too.
        val inOrder = if (holiday) rules.sortedBy { if (!it.dates.isNullOrEmpty() && (!isSeason(it) || closes(it))) 2 else if (!it.holidays.isNullOrEmpty()) 1 else 0 } else rules
        val christmas = holiday && isChristmas(date)
        for (rule in inOrder) {
            if (rule.isFallBack) return null
            if (!rule.years.isNullOrEmpty() || !rule.weeks.isNullOrEmpty()) return null
            val dates = rule.dates.orEmpty().map { span(it) ?: return null }
            val holidays = rule.holidays.orEmpty()
            if (holidays.any { it.type != Holiday.Type.PH || it.offset != 0 }) return null
            val days = rule.days.orEmpty()
            if (days.any { !it.nths.isNullOrEmpty() || it.offset != 0 }) return null
            val onDate = dates.firstOrNull { (from, to) -> MonthDay.from(date).let { if (from <= to) it in from..to else it >= from || it <= to } }
            if (dates.isNotEmpty() && onDate == null) continue
            val asHoliday = holiday && holidays.isNotEmpty()
            val applies = asHoliday || (days.isEmpty() && holidays.isEmpty()) || days.any {
                val first = it.startDay.ordinal
                val last = it.endDay?.ordinal ?: first
                val today = date.dayOfWeek.value - 1 // Monday = 0, as in WeekDay
                if (first <= last) today in first..last else today >= first || today <= last
            }
            if (!applies) continue
            // "Apr 1-Oct 31" is a season: it says nothing about a holiday in it.
            val forTheDay = onDate != null && days(onDate) <= FEW_DAYS
            if (christmas) {
                if (onDate == null && !asHoliday) continue
                // Hours taken away from a day whose hours aren't known.
                if (closes(rule) && !rule.times.isNullOrEmpty()) return null
                // Open only by a rule for that single day: "Dec 20-Jan 2 08:00-18:00" may well have forgotten it.
                if (!closes(rule) && (onDate == null || days(onDate) > 1)) {
                    named = false
                    continue
                }
                named = true
            }
            if (asHoliday || forTheDay) named = true
            if (!apply(rule, schedule)) return null
        }
        if (holiday && !named && (isChristmas(date) || !neverShuts(rules))) return null
        return schedule
    }

    private fun isChristmas(date: LocalDate) = date.month == Month.DECEMBER && date.dayOfMonth == 25

    private fun closes(rule: Rule) = rule.modifier?.modifier.let { it == RuleModifier.Modifier.CLOSED || it == RuleModifier.Modifier.OFF }

    private fun isSeason(rule: Rule) = rule.dates.orEmpty().any { d -> span(d)?.let { days(it) > FEW_DAYS } == true }

    /** Open day and night, all week and all year, however it is written; a few days with hours of their own don't count. */
    private fun neverShuts(rules: List<Rule>) = rules.none(::isSeason) && (0L..6L).all { day ->
        daySchedule(rules.filter { it.dates.isNullOrEmpty() }, LocalDate.of(2024, 1, 8).plusDays(day), holiday = false)?.let { s -> (0 until DAY).all(s::openAt) } == true
    }

    /** Only plain days of the year, such as "Dec 25", "Dec 24-26" (no second month) and "Dec 24-Jan 2". Null for anything else. */
    private fun span(r: DateRange): Pair<MonthDay, MonthDay>? {
        fun plain(d: DateWithOffset): Boolean =
            d.year == YearRange.UNDEFINED_YEAR && d.varDate == null && d.nthWeekDay == null && !d.isOpenEnded && d.dayOffset == 0 && d.weekDayOffset == null && d.day in 1..31
        if (r.interval > 0 || !plain(r.startDate) || r.startDate.month == null) return null
        val from = r.startDate
        val to = r.endDate ?: from
        if (!plain(to)) return null
        return runCatching { MonthDay.of(from.month.ordinal + 1, from.day) to MonthDay.of((to.month ?: from.month).ordinal + 1, to.day) }.getOrNull()
    }

    private fun days(span: Pair<MonthDay, MonthDay>): Int = Math.floorMod(span.second.atYear(2024).dayOfYear - span.first.atYear(2024).dayOfYear, 366) + 1

    private fun apply(rule: Rule, schedule: Schedule): Boolean {
        val modifier = rule.modifier?.modifier
        val closed = closes(rule)
        // A bare comment ("by appointment") says nothing about the hours.
        val unsure = modifier == RuleModifier.Modifier.UNKNOWN ||
            (modifier == null && (rule.modifier?.comment != null || rule.comment != null))
        val times = rule.times.orEmpty()
        val spans = mutableListOf<IntRange>()
        val openEnded = mutableListOf<IntRange>()
        if (times.isEmpty()) spans.add(0 until DAY)
        // "Closed 00:00-06:00" takes hours away from the day; it doesn't replace the whole day.
        val replaces = !rule.isAdditive && !(closed && times.isNotEmpty())
        for (time in times) {
            if (time.startEvent != null || time.endEvent != null) return false
            val start = time.start
            if (start == TimeSpan.UNDEFINED_TIME) return false
            var end = time.end
            if (end == TimeSpan.UNDEFINED_TIME) {
                if (!time.isOpenEnded) return false // a point in time, not a range
                openEnded.add(start until DAY + PAST_MIDNIGHT) // "18:00+" may well run past midnight
                continue
            }
            if (end <= start) end += DAY
            spans.add(start until end)
            if (time.isOpenEnded) openEnded.add(end until maxOf(DAY, end + PAST_MIDNIGHT))
        }
        // A normal rule replaces the day; an additive (",") rule adds to it.
        if (replaces) schedule.clear()
        when {
            closed -> {
                schedule.open = subtract(schedule.open, spans)
                schedule.unknown = subtract(schedule.unknown, spans)
            }
            unsure -> schedule.unknown.addAll(spans + openEnded)
            else -> {
                schedule.open.addAll(spans)
                schedule.unknown.addAll(openEnded)
            }
        }
        return true
    }

    private fun subtract(from: List<IntRange>, remove: List<IntRange>): MutableList<IntRange> {
        var result = from
        for (cut in remove) {
            result = result.flatMap {
                listOf(it.first..minOf(it.last, cut.first - 1), maxOf(it.first, cut.last + 1)..it.last)
                    .filter { part -> !part.isEmpty() }
            }
        }
        return result.toMutableList()
    }

    /**
     * What [date] may be for a place somewhere in Great Britain: a bank holiday (true), an ordinary day (false), or either,
     * because it isn't one everywhere. Worked out, so it holds for any year; a holiday given once, by proclamation, isn't in it.
     */
    fun holidayKinds(date: LocalDate): List<Boolean> {
        val england = date in englandAndWales(date.year)
        val scotland = date in scotland(date.year)
        val dayItself = MonthDay.from(date) in FIXED // at a weekend the day off comes later, but many keep to the day
        return when {
            isChristmas(date) || england && scotland -> listOf(true)
            england || scotland || dayItself -> listOf(true, false)
            else -> listOf(false)
        }
    }

    private val FIXED = setOf(MonthDay.of(1, 1), MonthDay.of(1, 2), MonthDay.of(11, 30), MonthDay.of(12, 25), MonthDay.of(12, 26))

    private fun englandAndWales(year: Int): Set<LocalDate> =
        daysOff(LocalDate.of(year, 1, 1)) + daysOff(LocalDate.of(year, 12, 25), LocalDate.of(year, 12, 26)) + easterSunday(year).let { setOf(it.minusDays(2), it.plusDays(1)) } +
            setOf(monday(year, Month.MAY, false), monday(year, Month.MAY, true), monday(year, Month.AUGUST, true))

    private fun scotland(year: Int): Set<LocalDate> =
        daysOff(LocalDate.of(year, 1, 1), LocalDate.of(year, 1, 2)) + daysOff(LocalDate.of(year, 11, 30)) + daysOff(LocalDate.of(year, 12, 25), LocalDate.of(year, 12, 26)) +
            setOf(easterSunday(year).minusDays(2), monday(year, Month.MAY, false), monday(year, Month.MAY, true), monday(year, Month.AUGUST, false))

    /** The days off for holidays that follow each other: one at a weekend moves to the next working day that isn't one already. */
    private fun daysOff(vararg holidays: LocalDate): Set<LocalDate> {
        val (weekend, week) = holidays.partition { it.dayOfWeek >= DayOfWeek.SATURDAY }
        val out = week.toMutableSet()
        for (day in weekend) out += generateSequence(day) { it.plusDays(1) }.first { it.dayOfWeek < DayOfWeek.SATURDAY && it !in out }
        return out
    }

    private fun monday(year: Int, month: Month, last: Boolean): LocalDate =
        LocalDate.of(year, month, 1).with(if (last) TemporalAdjusters.lastInMonth(DayOfWeek.MONDAY) else TemporalAdjusters.firstInMonth(DayOfWeek.MONDAY))

    /** Anonymous Gregorian algorithm. */
    private fun easterSunday(year: Int): LocalDate {
        val a = year % 19
        val b = year / 100
        val c = year % 100
        val h = (19 * a + b - b / 4 - (b - (b + 8) / 25 + 1) / 3 + 15) % 30
        val l = (32 + 2 * (b % 4) + 2 * (c / 4) - h - c % 4) % 7
        val m = (a + 11 * h + 22 * l) / 451
        val n = h + l - 7 * m + 114
        return LocalDate.of(year, n / 31, n % 31 + 1)
    }
}
