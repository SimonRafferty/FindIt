package uk.co.findit.satnav.core

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class LatLon(val lat: Double, val lon: Double)

/** Latitude/longitude rectangle. No antimeridian handling: the data covers Great Britain only. */
data class BoundingBox(val minLat: Double, val maxLat: Double, val minLon: Double, val maxLon: Double)

/** Spherical-earth geometry. Accurate to about 0.3 %, plenty for "how far and which way". */
object Geo {
    private const val EARTH_RADIUS_M = 6_371_008.8

    fun distanceMetres(a: LatLon, b: LatLon): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val h = sin(dLat / 2).let { it * it } +
            cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLon / 2).let { it * it }
        return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(h)))
    }

    /** Initial great-circle bearing from [a] to [b], degrees clockwise from true north, 0..360. */
    fun bearingDegrees(a: LatLon, b: LatLon): Double {
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return normalise(Math.toDegrees(atan2(y, x)))
    }

    fun normalise(degrees: Double): Double = ((degrees % 360) + 360) % 360

    /** Signed turn from [heading] to [bearing]: -180..180, positive is to the right. */
    fun relativeDegrees(bearing: Double, heading: Double): Double = normalise(bearing - heading + 180) - 180

    /**
     * A box holding every point within [radiusM] whose bearing is within [halfAngleDeg] of
     * [headingDeg]: much smaller than the whole circle, so an "Ahead" search reads fewer places.
     */
    fun sectorBox(centre: LatLon, radiusM: Double, headingDeg: Double, halfAngleDeg: Double): BoundingBox {
        // A few degrees and 2 % to spare for the difference between flat and great-circle geometry.
        val half = halfAngleDeg + 3
        val dLat = Math.toDegrees(radiusM * 1.02 / EARTH_RADIUS_M)
        val dLon = dLat / cos(Math.toRadians(minOf(89.0, Math.abs(centre.lat) + dLat)))
        val edges = listOf(headingDeg - half, headingDeg + half, headingDeg) +
            listOf(0.0, 90.0, 180.0, 270.0).filter { Math.abs(relativeDegrees(it, headingDeg)) <= half }
        var minY = 0.0
        var maxY = 0.0
        var minX = 0.0
        var maxX = 0.0
        for (edge in edges) {
            val y = cos(Math.toRadians(edge))
            val x = sin(Math.toRadians(edge))
            minY = minOf(minY, y)
            maxY = maxOf(maxY, y)
            minX = minOf(minX, x)
            maxX = maxOf(maxX, x)
        }
        // A kilometre of margin keeps very small searches safe.
        val pad = 0.01
        return BoundingBox(
            centre.lat + minY * dLat - pad, centre.lat + maxY * dLat + pad,
            centre.lon + minX * dLon - pad, centre.lon + maxX * dLon + pad,
        )
    }

    /** A box wholly inside the circle: everything in it has already been searched. */
    fun boxInside(centre: LatLon, radiusM: Double): BoundingBox {
        val dLat = Math.toDegrees(radiusM * 0.7 / EARTH_RADIUS_M)
        val dLon = dLat / cos(Math.toRadians(maxOf(0.0, Math.abs(centre.lat) - dLat)))
        return BoundingBox(centre.lat - dLat, centre.lat + dLat, centre.lon - dLon, centre.lon + dLon)
    }

    fun boxAround(centre: LatLon, radiusM: Double): BoundingBox {
        val dLat = Math.toDegrees(radiusM / EARTH_RADIUS_M)
        // Use the latitude furthest from the equator so the box is never too narrow.
        val widest = min(89.0, Math.abs(centre.lat) + dLat)
        val dLon = dLat / cos(Math.toRadians(widest))
        return BoundingBox(centre.lat - dLat, centre.lat + dLat, centre.lon - dLon, centre.lon + dLon)
    }
}
