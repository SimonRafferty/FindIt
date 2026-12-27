package uk.co.findit.satnav.core

import java.io.InputStream
import java.time.OffsetDateTime
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

data class TrackPoint(val position: LatLon, val utcMillis: Long?)

/** Just enough GPX to replay a track (developer aid). */
object Gpx {
    fun read(stream: InputStream): List<TrackPoint> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stream)
        val nodes = document.getElementsByTagName("trkpt")
        return (0 until nodes.length).map { index ->
            val point = nodes.item(index) as Element
            val time = point.getElementsByTagName("time").item(0)?.textContent?.trim()
            TrackPoint(
                LatLon(point.getAttribute("lat").toDouble(), point.getAttribute("lon").toDouble()),
                time?.let { OffsetDateTime.parse(it).toInstant().toEpochMilli() },
            )
        }
    }
}
