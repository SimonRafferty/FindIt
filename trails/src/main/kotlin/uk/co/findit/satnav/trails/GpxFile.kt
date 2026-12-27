package uk.co.findit.satnav.trails

import java.io.StringReader
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import uk.co.findit.satnav.core.LatLon

/** GPX 1.0 and 1.1 in, 1.1 out. One track or route is one trail; waypoints become markers. */
object GpxFile {
    private const val MOST_DEPTH = 40
    private const val MOST_TEXT = 100_000

    fun read(bytes: ByteArray, fileName: String?, nowMillis: Long): FileContents {
        val text = decode(bytes)
        // No lane file has a document type. Refusing it rules out entity tricks on every XML parser,
        // which matters because Android's ignores the usual switches. The parser gets this same text,
        // so a file can't hide one behind another encoding.
        if (text.contains("<!DOCTYPE", ignoreCase = true) || text.contains("<!ENTITY", ignoreCase = true)) {
            throw NotALaneFile("This file has parts a lane file never needs, so FindIt won't open it.")
        }
        val handler = Handler(fileName?.substringBeforeLast('.') ?: "Trail", nowMillis)
        try {
            val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = false; isValidating = false }
            factory.newSAXParser().parse(InputSource(StringReader(text)), handler)
        } catch (e: TooMuch) {
            throw NotALaneFile(e.message!!)
        } catch (e: SAXException) {
            // A file cut short still has good trails before the damage.
            if (!handler.isGpx || handler.trails.isEmpty() && handler.markers.isEmpty()) throw NotALaneFile("This GPX file is damaged.")
            handler.problems.add("The file is damaged: some of it may be missing.")
        }
        if (!handler.isGpx) throw NotALaneFile("This isn't a GPX file.")
        if (handler.badPoints > 0) handler.problems.add("${handler.badPoints} points without a usable position were left out.")
        return FileContents(handler.trails, handler.markers, problems = handler.problems)
    }

    private fun decode(b: ByteArray): String {
        fun starts(vararg x: Int) = b.size >= x.size && x.indices.all { b[it] == x[it].toByte() }
        val charset = when {
            starts(0xFE, 0xFF) || starts(0, '<'.code) -> Charsets.UTF_16BE
            starts(0xFF, 0xFE) || starts('<'.code, 0) -> Charsets.UTF_16LE
            else -> when (Regex("encoding\\s*=\\s*[\"']([A-Za-z0-9_-]+)").find(String(b, 0, minOf(b.size, 200), Charsets.ISO_8859_1))?.groupValues?.get(1)?.lowercase()) {
                "iso-8859-1", "latin1", "windows-1252", "us-ascii" -> Charsets.ISO_8859_1
                else -> Charsets.UTF_8
            }
        }
        return String(b, charset).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
    }

    private class TooMuch(message: String) : SAXException(message)

    private class Handler(private val fallbackName: String, private val now: Long) : DefaultHandler() {
        val trails = ArrayList<MyTrail>()
        val markers = ArrayList<Marker>()
        val problems = ArrayList<String>()
        var badPoints = 0
        var isGpx = false
        private val path = ArrayList<String>()
        private val text = StringBuilder()
        private var points = 0
        private var fields = LinkedHashMap<String, String>()
        private var segments = ArrayList<List<TrailPoint>>()
        private var segment = ArrayList<TrailPoint>()

        // The point being read.
        private var at: LatLon? = null
        private var time: Long? = null
        private var height: Double? = null

        override fun resolveEntity(publicId: String?, systemId: String?) = InputSource(StringReader(""))

        override fun startElement(uri: String?, localName: String?, qName: String, a: Attributes) {
            val tag = qName.substringAfter(':').lowercase()
            if (path.isEmpty()) {
                if (tag != "gpx") throw SAXException("not GPX")
                isGpx = true
            }
            if (path.size >= MOST_DEPTH) throw TooMuch("This file isn't laid out like a lane file.")
            path.add(tag)
            text.setLength(0)
            when {
                (tag == "trk" || tag == "rte") && path.size == 2 -> begin()
                tag == "wpt" && path.size == 2 -> { begin(); point(a) }
                tag == "trkseg" -> segment = ArrayList()
                tag == "trkpt" || tag == "rtept" -> point(a)
                tag == "link" -> a.getValue("href")?.let { keep("link", it) }
            }
        }

        private fun begin() { fields = LinkedHashMap(); segments = ArrayList(); segment = ArrayList() }

        private fun point(a: Attributes) {
            if (++points > Limits.POINTS) throw TooMuch("This file has too many points for FindIt (over ${Limits.POINTS}).")
            val lat = a.getValue("lat")?.trim()?.toDoubleOrNull()
            val lon = a.getValue("lon")?.trim()?.toDoubleOrNull()
            at = if (lat != null && lon != null && validPosition(lat, lon)) LatLon(lat, lon) else null
            if (at == null) badPoints++
            time = null
            height = null
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (text.length < MOST_TEXT) text.append(ch, start, minOf(length, MOST_TEXT - text.length))
        }

        private fun keep(key: String, value: String) {
            val clean = SafeText.notes(value, 2_000)
            if (clean.isEmpty() || fields.size >= 60) return
            if (key !in fields) fields[key] = clean else if (key == "link" && clean !in fields.getValue(key)) fields[key] = fields[key] + "\n" + clean
        }

        override fun endElement(uri: String?, localName: String?, qName: String) {
            val tag = path.removeAt(path.lastIndex)
            val parent = path.lastOrNull()
            val inPoint = path.any { it == "trkpt" || it == "rtept" }
            val said = text.toString().trim()
            text.setLength(0)
            when {
                tag == "trkpt" || tag == "rtept" -> at?.let { segment.add(TrailPoint(it, time, height)) }
                tag == "trkseg" -> { if (segment.isNotEmpty()) segments.add(segment); segment = ArrayList() }
                (tag == "trk" || tag == "rte") && path.size == 1 -> {
                    if (segment.isNotEmpty()) segments.add(segment)
                    trail()
                    segment = ArrayList()
                }
                tag == "wpt" && path.size == 1 -> marker()
                tag == "time" && parent in POINT -> time = millis(said)
                tag == "ele" && parent in POINT -> height = said.toDoubleOrNull()?.takeIf { it.isFinite() && it in -500.0..9000.0 }
                inPoint || path.size < 2 || said.isEmpty() || path[1] == "metadata" -> Unit
                else -> keep(if (tag == "text" && parent == "link") "link text" else tag, said)
            }
        }

        /** The file's own description and comment, without saying the same thing twice. */
        private fun notes() = SafeText.notes(listOfNotNull(fields.remove("desc"), fields.remove("cmt")).distinct().joinToString("\n"))

        private fun trail() {
            val good = segments.filter { it.size > 1 }
            if (good.isEmpty()) { problems.add("\"${SafeText.name(fields["name"])}\" has no line, so it was left out."); return }
            if (trails.size >= Limits.TRAILS) throw TooMuch("This file has too many trails for FindIt.")
            val name = SafeText.name(fields.remove("name"), if (trails.isEmpty()) SafeText.name(fallbackName, "Trail") else "Trail ${trails.size + 1}")
            val created = good.first().first().utcMillis ?: now
            val notes = notes()
            trails.add(MyTrail(newId(), name, good, TrailOrigin.IMPORTED, created, notes, addedMillis = now, extra = fields))
        }

        private fun marker() {
            val p = at ?: return
            if (markers.size >= Limits.MARKERS) throw TooMuch("This file has too many markers for FindIt.")
            val name = SafeText.name(fields.remove("name"), "Marker ${markers.size + 1}")
            markers.add(Marker(newId(), name, p, notes(), time ?: now))
        }

        private companion object { val POINT = setOf("trkpt", "rtept", "wpt") }
    }

    private fun millis(s: String): Long? = runCatching { OffsetDateTime.parse(s).toInstant().toEpochMilli() }
        .recoverCatching { LocalDateTime.parse(s).toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull()?.takeIf { it >= 0 }

    /** One trail as GPX 1.1, drawn in its direction of travel. */
    fun write(trail: MyTrail): ByteArray {
        val out = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        out.append("<gpx version=\"1.1\" creator=\"FindIt\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        out.append(" <trk>\n  <name>").append(escape(trail.name)).append("</name>\n")
        if (trail.notes.isNotEmpty()) out.append("  <desc>").append(escape(trail.notes)).append("</desc>\n")
        val segments = if (trail.reversed) trail.segments.asReversed().map { it.asReversed() } else trail.segments
        for (s in segments) {
            out.append("  <trkseg>\n")
            for (p in s) {
                out.append(String.format(Locale.ROOT, "   <trkpt lat=\"%.7f\" lon=\"%.7f\">", p.at.lat, p.at.lon))
                p.elevationM?.let { out.append(String.format(Locale.ROOT, "<ele>%.1f</ele>", it)) }
                // Times running backwards would confuse other apps, so a reversed trail has none.
                if (!trail.reversed) p.utcMillis?.let { out.append("<time>").append(Instant.ofEpochMilli(it)).append("</time>") }
                out.append("</trkpt>\n")
            }
            out.append("  </trkseg>\n")
        }
        return out.append(" </trk>\n</gpx>\n").toString().toByteArray()
    }

    private fun escape(s: String) = s.filter { it == '\n' || it == '\t' || it >= ' ' && it != '\uFFFE' && it != '\uFFFF' }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
