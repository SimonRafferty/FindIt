package uk.co.findit.satnav.core

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/** The time to go by, and what the driver should know about it, if anything. */
class ClockReading(
    val utcMillis: Long,
    /** False when no clock gave a possible date: timed closures can't be relied on then. */
    val sure: Boolean,
    val note: String? = null,
)

/**
 * Which clock to believe. GPS comes first, but an old receiver can be almost twenty years out (its
 * week number starts again), and a head unit's own clock can say anything. A date before the
 * installed data was made, or years after it, is impossible.
 */
object Clock {
    /** [gps] and [device]: UTC milliseconds; [gps] is null before the first fix. [built]: the newest installed data. */
    fun read(gps: Long?, device: Long, built: LocalDate?): ClockReading {
        // Without any data there is nothing to compare with, nor a closure to get wrong.
        if (built == null) return ClockReading(gps ?: device, true)
        val from = built.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() - DAY_MS
        fun possible(t: Long) = t in from..from + MOST_YEARS * 365 * DAY_MS
        return when {
            gps != null && possible(gps) -> ClockReading(
                gps, true,
                "The GPS and this device give different dates. Closures are checked for ${day(gps)}.".takeIf { possible(device) && abs(gps - device) > DAY_MS },
            )
            possible(device) -> ClockReading(device, true, gps?.let { "The GPS gives an impossible date. Closures are checked for ${day(device)}, by this device's clock." })
            else -> {
                // The day the data was made is nearer the truth than either; the time of day may still be right.
                val t = gps ?: device
                val guess = built.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() + Math.floorMod(t, DAY_MS)
                ClockReading(guess, false, "The date isn't known. Timed closures are checked for ${day(guess)} and may be wrong.")
            }
        }
    }

    private fun day(t: Long) = DAY.format(Instant.ofEpochMilli(t).atZone(ZoneOffset.UTC))

    private val DAY = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK)
    private val DAY_MS = Duration.ofDays(1).toMillis()
    private const val MOST_YEARS = 5
}
