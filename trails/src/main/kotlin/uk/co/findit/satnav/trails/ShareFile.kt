package uk.co.findit.satnav.trails

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/**
 * JSON from other people. The reader calls itself for every bracket inside a bracket, so a file that is
 * nothing but brackets would end the app: refused before it is read.
 */
internal fun strangeJson(text: String): JSONObject {
    var depth = 0
    var quoted = false
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (quoted) { if (c == '\\') i++ else if (c == '"') quoted = false }
        else if (c == '"') quoted = true
        else if (c == '{' || c == '[') { if (++depth > 20) throw JSONException("too deep") }
        else if (c == '}' || c == ']') depth--
        i++
    }
    return JSONObject(text)
}

/**
 * FindIt's own file for one tour or a set of trails (`.findit`, described in README.md): everything
 * FindIt knows about them, with a version and a checksum. It never holds vehicles, places, or trails
 * that weren't chosen.
 */
object ShareFile {
    const val MIME = "application/vnd.findit.lanes+zip"
    const val VERSION = 1
    internal const val MANIFEST = "findit.json"
    private const val CONTENT = "lanes.json"

    fun write(trails: List<MyTrail>, markers: List<Marker> = emptyList(), tours: List<Tour> = emptyList(), nowMillis: Long): ByteArray {
        val have = trails.map { it.id }.toSet()
        for (t in tours) for (i in t.items) require(i !is TourItem.Lane || if (i.ref is TrailRef.Mine) i.ref.id in have else i.snapshot != null) { "tour \"${t.name}\" has a lane that isn't in the file" }
        val content = JSONObject()
            // When it was exported or hidden is this device's own business.
            .put("trails", JSONArray(trails.map { TrailJson.trail(it.copy(exportedMillis = null, hidden = false)) }))
            .put("markers", JSONArray(markers.map { TrailJson.marker(it) })).put("tours", JSONArray(tours.map { TrailJson.tour(it) })).toString().toByteArray()
        val manifest = JSONObject().put("format", "FindIt lanes").put("version", VERSION).put("created", nowMillis).put("bytes", content.size).put("sha256", sha256(content))
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in listOf(MANIFEST to manifest.toString().toByteArray(), CONTENT to content)) { zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry() }
        }
        return out.toByteArray()
    }

    fun read(bytes: ByteArray, nowMillis: Long): FileContents {
        val files = SafeZip.read(bytes) { it == MANIFEST || it == CONTENT }
        try {
            val head = strangeJson(String(files[MANIFEST] ?: throw NotALaneFile("This isn't a FindIt file.")))
            if (head.getString("format") != "FindIt lanes") throw NotALaneFile("This isn't a FindIt lanes file.")
            if (head.getInt("version") > VERSION) throw NotALaneFile("This file is from a newer FindIt. Update FindIt to open it.")
            val content = files[CONTENT]
            if (content == null || content.size != head.getInt("bytes") || sha256(content) != head.getString("sha256")) throw NotALaneFile("This file was damaged on the way. Ask for it to be sent again.")
            val o = strangeJson(String(content))
            fun <T> list(key: String, most: Int, read: (JSONObject) -> T): List<T> {
                val a = o.optJSONArray(key) ?: return emptyList()
                if (a.length() > most) throw NotALaneFile("This file holds too much for FindIt.")
                return (0 until a.length()).map { read(a.getJSONObject(it)) }
            }
            // The sender's own dates and marks aren't ours.
            val trails = list("trails", Limits.TRAILS) { TrailJson.trail(it).copy(addedMillis = nowMillis, exportedMillis = null, hidden = false) }
            if (trails.sumOf { t -> t.segments.sumOf { it.size } } > Limits.POINTS) throw NotALaneFile("This file has too many points for FindIt.")
            return FileContents(trails, list("markers", Limits.MARKERS) { TrailJson.marker(it) }, list("tours", Limits.TOURS) { TrailJson.tour(it) })
        } catch (e: JSONException) {
            throw NotALaneFile("This file can't be read. Ask for it to be sent again.")
        } catch (e: IllegalArgumentException) {
            throw NotALaneFile("This file can't be read. Ask for it to be sent again.")
        }
    }

    fun fileName(what: String, now: java.time.LocalDateTime) = FileFinder.name(what, now, "findit")
}

/** Something that can be read from anywhere in it. One thread at a time. */
interface RandomBytes : java.io.Closeable {
    /** Fills [into] up to [size] and gives how many there were: fewer only at the end. */
    fun read(at: Long, into: ByteArray, size: Int): Int
}

private class InMemory(private val data: ByteArray) : RandomBytes {
    override fun read(at: Long, into: ByteArray, size: Int): Int {
        val n = minOf(size.toLong(), data.size - at).coerceAtLeast(0).toInt()
        if (n > 0) data.copyInto(into, 0, at.toInt(), at.toInt() + n)
        return n
    }

    override fun close() = Unit
}

/** What can be handed to another device. [write] and [random] may be called more than once; both give the same bytes. */
class Parcel(val fileName: String, val mime: String, val bytes: Long, val title: String, val random: (() -> RandomBytes)? = null, val write: (java.io.OutputStream) -> Unit) {
    companion object {
        fun of(fileName: String, mime: String, title: String, data: ByteArray) = Parcel(fileName, mime, data.size.toLong(), title, { InMemory(data) }) { it.write(data) }
    }
}
