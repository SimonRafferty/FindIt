package uk.co.findit.satnav.core

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Day/night from the sun's height at a place and time (low-precision almanac formulae). */
object Sun {
    /** Sunrise and sunset are when the sun's centre is this far below the horizon. */
    private const val SUNSET_ELEVATION_DEG = -0.833

    fun elevationDegrees(utcMillis: Long, where: LatLon): Double {
        val d = utcMillis / 86_400_000.0 - 10_957.5 // days since 2000-01-01 12:00 UTC
        val meanAnomaly = Math.toRadians(357.529 + 0.98560028 * d)
        val meanLongitude = 280.459 + 0.98564736 * d
        val eclipticLongitude =
            Math.toRadians(meanLongitude + 1.915 * sin(meanAnomaly) + 0.020 * sin(2 * meanAnomaly))
        val obliquity = Math.toRadians(23.439 - 0.00000036 * d)
        val rightAscension = atan2(cos(obliquity) * sin(eclipticLongitude), cos(eclipticLongitude))
        val declination = asin(sin(obliquity) * sin(eclipticLongitude))
        val siderealDeg = 280.46061837 + 360.98564736629 * d
        val hourAngle = Math.toRadians(siderealDeg + where.lon) - rightAscension
        val lat = Math.toRadians(where.lat)
        return Math.toDegrees(
            asin(sin(lat) * sin(declination) + cos(lat) * cos(declination) * cos(hourAngle)),
        )
    }

    fun isDaytime(utcMillis: Long, where: LatLon): Boolean =
        elevationDegrees(utcMillis, where) > SUNSET_ELEVATION_DEG
}
