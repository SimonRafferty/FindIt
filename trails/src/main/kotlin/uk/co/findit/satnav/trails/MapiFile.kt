package uk.co.findit.satnav.trails

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import uk.co.findit.satnav.core.LatLon

/** Unpacks small zip files from other people, in memory only: names in the zip are never used as paths. */
internal object SafeZip {
    /** The entries whose names [wanted] accepts. */
    fun read(bytes: ByteArray, wanted: (String) -> Boolean): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0L
        var count = 0
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (++count > Limits.ZIP_ENTRIES) throw NotALaneFile("This file holds too many parts for FindIt.")
                    // Unwanted entries are read too, and count: skipping one still unpacks it.
                    val keep = !e.isDirectory && wanted(e.name) && e.name !in out
                    val data = take(zip, Limits.UNPACKED_BYTES - total, keep)
                    total += data.second
                    if (keep) out[e.name] = data.first
                }
            }
        } catch (e: ZipException) {
            throw NotALaneFile("This file is damaged. Ask for it to be sent again.")
        } catch (e: java.io.IOException) {
            throw NotALaneFile("This file is cut short. Ask for it to be sent again.")
        } catch (e: IllegalArgumentException) { // names in an unreadable character set
            throw NotALaneFile("This file is damaged. Ask for it to be sent again.")
        }
        return out
    }

    private fun take(from: InputStream, most: Long, keep: Boolean): Pair<ByteArray, Long> {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16_384)
        var n = 0L
        while (true) {
            val got = from.read(buffer)
            if (got < 0) return out.toByteArray() to n
            n += got
            if (n > most) throw NotALaneFile("This file unpacks to far more than a lane file should, so FindIt won't open it.")
            if (keep) out.write(buffer, 0, got)
        }
    }
}

/**
 * MaPi's exchange file (plan 6f): a zip of Java properties files and point lists. Read with some
 * tolerance; written exactly, because MaPi refuses a whole file for one mistake.
 */
object MapiFile {
    const val MIME = "application/vnd.mapi.exchange+zip"
    private const val NO_TIME = Long.MIN_VALUE
    private const val DRAWN_HEADER = "# QuickChart drawn track v1"
    private const val TRACK_HEADER = "# QuickChart imported GPX v1"
    private val ENTRY = Regex("mapi\\.properties|(tracks|markers|tours)/\\d{1,5}\\.properties|tracks/\\d{1,5}\\.qtrk")

    fun read(bytes: ByteArray, nowMillis: Long): FileContents {
        val files = SafeZip.read(bytes) { ENTRY.matches(it) }
        val head = properties(files["mapi.properties"]) ?: throw NotALaneFile(NOT_OURS)
        if (head["format"] != "MaPi exchange") throw NotALaneFile("This isn't a MaPi file.")
        if (head["version"]?.trim() != "1") throw NotALaneFile("This file is from a newer MaPi that FindIt can't read yet.")
        val problems = ArrayList<String>()
        fun numbers(folder: String) = files.keys.filter { it.startsWith("$folder/") && it.endsWith(".properties") }
            .map { it.substringAfter('/').substringBefore('.').toInt() }.distinct().sorted()

        var points = 0
        val trails = LinkedHashMap<Int, MyTrail>()
        for (n in numbers("tracks").take(Limits.TRAILS)) {
            val p = properties(files["tracks/$n.properties"]) ?: continue
            val name = SafeText.name(p["name"], "Trail ${n + 1}")
            val lines = files["tracks/$n.qtrk"]?.let { segments(it) }
            points += lines?.first?.sumOf { it.size } ?: 0
            if (points > Limits.POINTS) throw NotALaneFile("This file has too many points for FindIt (over ${Limits.POINTS}).")
            val good = lines?.first.orEmpty().filter { it.size > 1 }
            if (good.isEmpty()) { problems.add("\"$name\" has no line, so it was left out."); continue }
            if (lines!!.second > 0) problems.add("\"$name\": ${lines.second} damaged points were left out.")
            trails[n] = MyTrail(
                newId(), name, good, if (p["kind"] == "Drawn") TrailOrigin.DRAWN else TrailOrigin.IMPORTED,
                p["created"]?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: nowMillis,
                SafeText.notes(p["notes"]), SafeText.tags(p["tags"].orEmpty().lines()), p["reversed"]?.trim() == "true", SafeText.color(p["color"]), nowMillis,
            )
        }
        val expected = head["tracks"]?.trim()?.toIntOrNull()
        if (expected != null && expected > numbers("tracks").size) problems.add("The file says it holds $expected trails, but only ${numbers("tracks").size} are in it.")

        val markers = numbers("markers").take(Limits.MARKERS).mapNotNull { n ->
            val p = properties(files["markers/$n.properties"])
            val lat = p?.get("lat")?.trim()?.toDoubleOrNull()
            val lon = p?.get("lon")?.trim()?.toDoubleOrNull()
            if (p == null || lat == null || lon == null || !validPosition(lat, lon)) { problems.add("A marker without a position was left out."); return@mapNotNull null }
            Marker(
                newId(), SafeText.name(p["name"], "Marker ${n + 1}"), LatLon(lat, lon), SafeText.notes(p["notes"]), p["created"]?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: nowMillis,
                SafeText.color(p["color"]), (p["size"]?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 24.0).toInt().coerceIn(12, 48), SafeText.tags(p["tags"].orEmpty().lines()),
            )
        }
        val tours = numbers("tours").take(Limits.TOURS).mapNotNull { n ->
            val p = properties(files["tours/$n.properties"]) ?: return@mapNotNull null
            val name = SafeText.name(p["name"], "Tour ${n + 1}", 160)
            val count = (p["count"]?.trim()?.toIntOrNull() ?: 0).coerceIn(0, Limits.TRAILS)
            val lanes = (0 until count).mapNotNull { i ->
                val trail = p["track.$i"]?.trim()?.toIntOrNull()?.let { trails[it] }
                // Tour.reverse is relative to the trail's own direction; MaPi's replaces it.
                trail?.let { TourItem.Lane(TrailRef.Mine(it.id), (p["reverse.$i"]?.trim() == "true") != it.reversed, name = it.name) }
            }
            if (lanes.size < count) problems.add("Tour \"$name\" is missing ${count - lanes.size} of its lanes.")
            if (lanes.isEmpty()) null else Tour(newId(), name, lanes, nowMillis)
        }
        if (trails.isEmpty() && markers.isEmpty()) throw NotALaneFile("There are no lanes in this MaPi file that FindIt can read.")
        return FileContents(trails.values.toList(), markers, tours, problems)
    }

    private fun properties(bytes: ByteArray?): Map<String, String>? = try {
        bytes?.let { b -> Properties().apply { load(ByteArrayInputStream(b)) }.entries.associate { it.key.toString() to it.value.toString() } }
    } catch (e: IllegalArgumentException) { // a broken \u escape
        null
    }

    /** The point list as segments, and how many lines couldn't be read. Reads the reference layout only. */
    internal fun segments(bytes: ByteArray): Pair<List<List<TrailPoint>>, Int> {
        val out = ArrayList<MutableList<TrailPoint>>()
        var segment: String? = null
        var bad = 0
        for (line in String(bytes, Charsets.UTF_8).lineSequence()) {
            if (line.isBlank() || line.startsWith("#")) continue
            val f = line.trim().split(',')
            val lat = f.getOrNull(2)?.toDoubleOrNull()
            val lon = f.getOrNull(3)?.toDoubleOrNull()
            if (f[0].toIntOrNull() == null || lat == null || lon == null || !validPosition(lat, lon)) { bad++; continue }
            if (f[0] != segment) { segment = f[0]; out.add(ArrayList()) }
            fun number(i: Int) = f.getOrNull(i)?.toDoubleOrNull()?.takeIf { it.isFinite() }
            out.last().add(TrailPoint(LatLon(lat, lon), f[1].toLongOrNull()?.takeIf { it >= 0 }, number(4), number(5)?.takeIf { it >= 0 }))
        }
        return out to bad
    }

    /**
     * One file holding all of these. Every lane of a tour must be among [trails]; a tour with a lane
     * that isn't is refused, because MaPi would refuse the whole file.
     */
    fun write(trails: List<MyTrail>, markers: List<Marker> = emptyList(), tours: List<Tour> = emptyList()): ByteArray {
        val number = trails.withIndex().associate { (i, t) -> t.id to i }
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun put(name: String, data: ByteArray) { zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry() }
            put("mapi.properties", store("format" to "MaPi exchange", "version" to 1, "tracks" to trails.size, "markers" to markers.size, "tours" to tours.size))
            trails.forEachIndexed { n, t ->
                val drawn = t.origin == TrailOrigin.DRAWN
                put(
                    "tracks/$n.properties",
                    store(
                        "kind" to if (drawn) "Drawn" else "Track", "created" to maxOf(0, t.createdMillis), "name" to SafeText.name(t.name), "notes" to SafeText.notes(t.notes),
                        "tags" to SafeText.tags(t.tags).joinToString("\n"), "reversed" to t.reversed, "color" to SafeText.color(t.color), "width" to 3, "opacity" to 100,
                    ),
                )
                put("tracks/$n.qtrk", points(if (drawn) DRAWN_HEADER else TRACK_HEADER, t.segments))
            }
            markers.forEachIndexed { n, m ->
                put(
                    "markers/$n.properties",
                    store(
                        "name" to SafeText.name(m.name), "notes" to SafeText.notes(m.notes), "lat" to m.at.lat, "lon" to m.at.lon, "created" to maxOf(0, m.createdMillis),
                        "color" to SafeText.color(m.color), "size" to m.size.coerceIn(12, 48), "tags" to SafeText.tags(m.tags).joinToString("\n"),
                    ),
                )
            }
            tours.forEachIndexed { n, t ->
                val lanes = t.items.filterIsInstance<TourItem.Lane>()
                val fields = arrayListOf<Pair<String, Any>>("name" to SafeText.name(t.name, "Tour", 160), "count" to lanes.size)
                lanes.forEachIndexed { i, lane ->
                    val at = number[lane.ref.id] ?: throw IllegalArgumentException("tour \"${t.name}\" has a lane that isn't in the file")
                    fields.add("track.$i" to at)
                    fields.add("reverse.$i" to (lane.reverse != trails[at].reversed))
                }
                put("tours/$n.properties", store(*fields.toTypedArray()))
            }
        }
        return out.toByteArray()
    }

    internal fun points(header: String, segments: List<List<TrailPoint>>): ByteArray {
        val out = StringBuilder(header).append('\n')
        segments.forEachIndexed { n, s ->
            for (p in s) {
                out.append(n).append(',').append(p.utcMillis ?: NO_TIME).append(',').append(p.at.lat).append(',').append(p.at.lon).append(',')
                    .append(p.elevationM ?: Double.NaN).append(',').append(p.accuracyM ?: Double.NaN).append('\n')
            }
        }
        return out.toString().toByteArray()
    }

    private fun store(vararg fields: Pair<String, Any>): ByteArray {
        val p = Properties()
        for ((k, v) in fields) p.setProperty(k, v.toString())
        return ByteArrayOutputStream().also { p.store(it, null) }.toByteArray()
    }

    /** MaPi's own pattern: MaPi-20261224-092454-697e51.mapi */
    fun fileName(now: LocalDateTime): String =
        "MaPi-" + now.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)) + "-" + newId().take(6) + ".mapi"
}
