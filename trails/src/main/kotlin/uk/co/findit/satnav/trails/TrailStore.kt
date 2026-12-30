package uk.co.findit.satnav.trails

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Polyline

/** Writes a file so that a cut in power leaves the old one or the new one, never half of one. */
internal fun writeSafely(file: File, text: String) {
    file.parentFile?.mkdirs()
    val fresh = File(file.path + ".new")
    FileOutputStream(fresh).use { it.write(text.toByteArray()); it.fd.sync() }
    Files.move(fresh.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

/** Trails, markers and tours as JSON: in the store and in shared files. */
internal object TrailJson {
    fun trail(t: MyTrail): JSONObject = JSONObject().put("id", t.id).put("name", t.name).put("origin", t.origin.name).put("created", t.createdMillis)
        .put("notes", t.notes).put("tags", JSONArray(t.tags)).put("reversed", t.reversed).put("color", t.color).put("added", t.addedMillis).put("hidden", t.hidden)
        .put("points", String(MapiFile.points("#", t.segments))).put("useMatched", t.useMatched).put("extra", JSONObject(t.extra as Map<*, *>))
        .apply {
            t.matched?.let { m -> put("matched", JSONArray(m.map { JSONObject().put("line", Polyline.encode(it.points, 1e6)).put("approximate", it.approximate) })) }
            t.exportedMillis?.let { put("exported", it) }
        }

    /** Throws when it can't be read. Texts are cleaned again: shared files come through here too. */
    fun trail(o: JSONObject): MyTrail {
        val (segments, bad) = MapiFile.segments(o.getString("points").toByteArray())
        if (bad > 0 || segments.none { it.size > 1 }) throw JSONException("damaged points")
        return MyTrail(
            id(o.getString("id")), SafeText.name(o.getString("name")), segments, TrailOrigin.valueOf(o.getString("origin")), o.getLong("created"),
            SafeText.notes(o.optString("notes")), SafeText.tags(strings(o.optJSONArray("tags"))), o.optBoolean("reversed"), SafeText.color(o.optString("color")),
            o.optLong("added", o.getLong("created")), o.optBoolean("hidden"),
            o.optJSONArray("matched")?.let { m -> (0 until m.length()).map { i -> m.getJSONObject(i).let { LinePart(line(it.getString("line")), it.optBoolean("approximate", true)) } } },
            o.optBoolean("useMatched", true),
            o.optJSONObject("extra")?.let { e -> e.keys().asSequence().take(60).associate { SafeText.name(it, "field", 60) to SafeText.notes(e.optString(it), 2_000) } }.orEmpty(),
            if (o.has("exported")) o.getLong("exported") else null,
        )
    }

    /** An encoded line, checked first: a damaged one would run off the end. */
    fun line(s: String): List<LatLon> {
        if (Polyline.count(s) !in 2..Limits.POINTS) throw JSONException("damaged line")
        return Polyline.decode(s, 1e6).also { l -> if (l.any { !validPosition(it.lat, it.lon) }) throw JSONException("damaged line") }
    }

    /** Ids are used in file names. */
    fun id(s: String): String = if (Regex("[0-9a-fA-F-]{36}").matches(s)) s else throw JSONException("bad id")

    private fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).map { a.optString(it) }

    fun marker(m: Marker): JSONObject = JSONObject().put("id", m.id).put("name", m.name).put("lat", m.at.lat).put("lon", m.at.lon).put("notes", m.notes)
        .put("created", m.createdMillis).put("color", m.color).put("size", m.size).put("tags", JSONArray(m.tags))

    fun marker(o: JSONObject): Marker = Marker(
        id(o.getString("id")), SafeText.name(o.getString("name")), position(o), SafeText.notes(o.optString("notes")), o.optLong("created"),
        SafeText.color(o.optString("color")), o.optInt("size", 24).coerceIn(12, 48), SafeText.tags(strings(o.optJSONArray("tags"))),
    )

    private fun position(o: JSONObject) = LatLon(o.getDouble("lat"), o.getDouble("lon")).also { if (!validPosition(it.lat, it.lon)) throw JSONException("bad position") }

    fun tour(t: Tour): JSONObject = JSONObject().put("id", t.id).put("name", t.name).put("created", t.createdMillis).put(
        "items",
        JSONArray(t.items.map { item ->
            when (item) {
                is TourItem.Stop -> JSONObject().put("stop", item.name).put("lat", item.at.lat).put("lon", item.at.lon).putOpt("detail", item.detail)
                is TourItem.Lane -> JSONObject().put(if (item.ref is TrailRef.Mine) "mine" else "found", item.ref.id).put("reverse", item.reverse).put("name", item.name)
                    .putOpt("snapshot", item.snapshot?.let { s ->
                        JSONObject().put("name", s.name).put("line", Polyline.encode(s.line, 1e6)).put("grade", s.grade).put("reason", s.gradeReason)
                            .put("warnings", JSONArray(s.warnings)).put("checked", s.checked)
                    })
            }
        }),
    )

    fun tour(o: JSONObject): Tour {
        val items = o.getJSONArray("items")
        if (items.length() > Limits.TRAILS) throw JSONException("too many lanes")
        return Tour(
            id(o.getString("id")), SafeText.name(o.getString("name"), "Tour", 160),
            (0 until items.length()).map { i ->
                val e = items.getJSONObject(i)
                if (e.has("stop")) TourItem.Stop(SafeText.name(e.getString("stop")), position(e), e.optString("detail").takeIf { it.isNotEmpty() }?.let { SafeText.name(it) })
                else TourItem.Lane(
                    if (e.has("mine")) TrailRef.Mine(id(e.getString("mine"))) else TrailRef.Found(SafeText.name(e.getString("found"), most = 100)),
                    e.optBoolean("reverse"), SafeText.name(e.optString("name"), "Lane"),
                    e.optJSONObject("snapshot")?.let { s ->
                        LaneSnapshot(SafeText.name(s.getString("name")), line(s.getString("line")), s.optInt("grade", 3).coerceIn(1, 3), SafeText.notes(s.optString("reason"), 1_000),
                            strings(s.optJSONArray("warnings")).take(20).map { SafeText.notes(it, 1_000) }, SafeText.name(s.optString("checked"), "never", 40))
                    },
                )
            },
            o.optLong("created"),
        )
    }

    fun progress(p: TourProgress): JSONObject = JSONObject().put("tour", p.tourId).put("states", JSONArray(p.states.map { it.name })).put("onLane", p.onLane)
        .putOpt("current", p.current).putOpt("ask", p.ask)

    fun progress(o: JSONObject): TourProgress = TourProgress(
        o.getString("tour"), strings(o.getJSONArray("states")).map { ItemState.valueOf(it) }, if (o.has("current")) o.getInt("current") else null, o.optBoolean("onLane"),
        if (o.has("ask")) o.getInt("ask") else null,
    )
}

/** What an import did. [undo] takes exactly this back. */
class ImportResult(val trails: List<MyTrail>, val markers: List<Marker>, val tours: List<Tour>, val alreadyHere: Int, val problems: List<String>) {
    /** "11 lanes added", for the map screen. */
    val summary: String get() {
        fun n(count: Int, one: String) = if (count == 0) null else "$count $one${if (count == 1) "" else "s"}"
        val added = listOfNotNull(n(trails.size, "lane"), n(markers.size, "marker"), n(tours.size, "tour")).joinToString(", ")
        val had = if (alreadyHere == 0) "" else "$alreadyHere already here"
        return listOf(if (added.isEmpty()) "" else "$added added", had).filter { it.isNotEmpty() }.joinToString(". ").ifEmpty { "Nothing new" }
    }
}

/**
 * The user's trails, markers and tours, one file each, so that damage to one can't lose the others.
 * An unreadable file is left where it is and reported in [unreadable]. Use from one thread at a time.
 */
class TrailStore(root: File) {
    private inner class Folder<T : Any>(private val dir: File, private val idOf: (T) -> String, private val write: (T) -> JSONObject, read: (JSONObject) -> T) {
        val items = LinkedHashMap<String, T>()

        init {
            dir.mkdirs()
            for (f in dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }) {
                try {
                    read(JSONObject(f.readText())).let { items[idOf(it)] = it }
                } catch (e: JSONException) { unreadable.add(f.name) } catch (e: IOException) { unreadable.add(f.name) } catch (e: IllegalArgumentException) { unreadable.add(f.name) }
            }
        }

        fun put(t: T) { writeSafely(File(dir, idOf(t) + ".json"), write(t).toString()); items[idOf(t)] = t }
        fun remove(id: String) { if (items.remove(id) != null) File(dir, "$id.json").delete() }
    }

    /** Files that couldn't be read. Never deleted by the app. */
    val unreadable = ArrayList<String>()
    private val trailFolder = Folder(File(root, "trails"), MyTrail::id, { TrailJson.trail(it) }, { TrailJson.trail(it) })
    private val markerFolder = Folder(File(root, "markers"), Marker::id, { TrailJson.marker(it) }, { TrailJson.marker(it) })
    private val tourFolder = Folder(File(root, "tours"), Tour::id, { TrailJson.tour(it) }, { TrailJson.tour(it) })
    private val progressFile = File(root, "tour-progress.json")
    private val blockedFile = File(root, "blocked.json")

    /** Newest first. */
    val trails: List<MyTrail> get() = trailFolder.items.values.sortedByDescending { it.addedMillis }
    val markers: List<Marker> get() = markerFolder.items.values.toList()
    val tours: List<Tour> get() = tourFolder.items.values.sortedByDescending { it.createdMillis }

    fun trail(id: String): MyTrail? = trailFolder.items[id]
    fun tour(id: String): Tour? = tourFolder.items[id]
    fun save(t: MyTrail) = trailFolder.put(t)
    fun save(t: Tour) = tourFolder.put(t)
    fun save(m: Marker) = markerFolder.put(m)

    fun rename(id: String, name: String) { trail(id)?.let { save(it.copy(name = SafeText.name(name, it.name))) } }
    fun deleteTrail(id: String) = trailFolder.remove(id)
    fun deleteTour(id: String) { tourFolder.remove(id); if (progress()?.tourId == id) progressFile.delete() }
    fun deleteMarker(id: String) = markerFolder.remove(id)

    /** Tours that use a trail, to say so before it is deleted. */
    fun toursWith(trailId: String): List<Tour> = tours.filter { t -> t.items.any { it is TourItem.Lane && it.ref == TrailRef.Mine(trailId) } }

    /** Adds " 2", " 3", ... when the name is taken. */
    fun freeName(name: String): String {
        val taken = trailFolder.items.values.map { it.name.lowercase() }.toSet()
        return if (name.lowercase() !in taken) name else generateSequence(2) { it + 1 }.map { "$name $it" }.first { it.lowercase() !in taken }
    }

    /** Adds what is new. Trails of the same shape as one already here are skipped, and tours use that one instead. */
    fun add(from: FileContents): ImportResult {
        val same = HashMap<String, MyTrail>()
        val added = ArrayList<MyTrail>()
        for (t in from.trails) {
            val line = t.segments.map { s -> s.map { it.at } }
            val have = trailFolder.items.values.firstOrNull { h -> Shapes.same(h.segments.map { s -> s.map { it.at } }, line) }
            if (have != null) { same[t.id] = have; continue }
            val fresh = if (trail(t.id) != null) t.copy(id = newId()) else t
            same[t.id] = fresh
            save(fresh)
            added.add(fresh)
        }
        val markers = from.markers.filter { m -> markerFolder.items.values.none { it.name == m.name && Flat.metres(it.at, m.at) < 25 } }
            .map { if (it.id in markerFolder.items) it.copy(id = newId()) else it }.onEach { save(it) }
        val given = from.trails.associateBy { it.id }
        val tours = from.tours.map { t ->
            t.copy(id = if (tour(t.id) != null) newId() else t.id, items = t.items.map { item ->
                val now = (item as? TourItem.Lane)?.let { same[it.ref.id] } ?: return@map item
                // The one already here may run the other way: keep the direction the tour means.
                val was = given.getValue(item.ref.id)
                item.copy(ref = TrailRef.Mine(now.id), reverse = item.reverse != (now !== was && now.id != was.id && opposite(was, now)))
            })
        }.filter { t -> this.tours.none { it.name == t.name && it.items == t.items } }.onEach { save(it) }
        return ImportResult(added, markers, tours, from.trails.size - added.size, from.problems)
    }

    /** How many trails and tours [add] would add. */
    fun news(from: FileContents): Pair<Int, Int> {
        val here = trails.map { h -> h to h.segments.map { s -> s.map { it.at } } }
        val same = from.trails.associate { t -> t.id to t.segments.map { s -> s.map { it.at } }.let { line -> here.firstOrNull { Shapes.same(it.second, line) }?.first } }
        val had = tours.map { t -> t.name to t.items.map { (it as? TourItem.Lane)?.ref?.id ?: it } }.toSet()
        val fresh = from.tours.count { t -> (t.name to t.items.map { i -> (i as? TourItem.Lane)?.ref?.let { r -> same[r.id]?.id ?: r.id } ?: i }) !in had }
        return same.values.count { it == null } to fresh
    }

    /** Do they run in opposite directions, as each is to be driven? */
    private fun opposite(a: MyTrail, b: MyTrail): Boolean {
        val p = a.lines().flatten()
        val q = b.lines().flatten()
        return Flat.metres(p.first(), q.first()) + Flat.metres(p.last(), q.last()) > Flat.metres(p.first(), q.last()) + Flat.metres(p.last(), q.first())
    }

    fun undo(done: ImportResult) {
        done.tours.forEach { deleteTour(it.id) }
        done.markers.forEach { deleteMarker(it.id) }
        done.trails.forEach { deleteTrail(it.id) }
    }

    fun progress(): TourProgress? = try {
        if (progressFile.exists()) TrailJson.progress(JSONObject(progressFile.readText())) else null
    } catch (e: JSONException) { null } catch (e: IllegalArgumentException) { null }

    fun saveProgress(p: TourProgress) = writeSafely(progressFile, TrailJson.progress(p).toString())

    /** Lanes the user found blocked, with the day (yyyy-mm-dd): mentioned when they go into another tour. */
    fun blocked(): Map<String, String> = try {
        if (!blockedFile.exists()) emptyMap() else JSONObject(blockedFile.readText()).let { o -> o.keys().asSequence().associateWith { o.getString(it) } }
    } catch (e: JSONException) { emptyMap() }

    fun setBlocked(ref: TrailRef, day: String?) {
        val now = blocked().toMutableMap()
        if (day == null) now.remove(ref.id) else now[ref.id] = day
        writeSafely(blockedFile, JSONObject(now as Map<*, *>).toString())
    }

    /** Exporting marks them, for "Only new since last export". */
    fun markExported(ids: Collection<String>, nowMillis: Long) = ids.forEach { id -> trail(id)?.let { save(it.copy(exportedMillis = nowMillis)) } }
}

/** Files handed over while driving wait here, as they arrived, and are read once the vehicle has stopped. */
class Inbox(private val dir: File) {
    class Waiting(val file: File, val name: String)

    /** Keeps a copy at once: the other app may take its own away. The name is only kept as text. */
    fun keep(bytes: ByteArray, name: String?) {
        val id = "${System.currentTimeMillis()}-${newId()}"
        writeSafely(File(dir, "$id.name"), SafeText.name(name, "Lanes"))
        val data = File(dir, "$id.data.new")
        FileOutputStream(data).use { it.write(bytes); it.fd.sync() }
        if (!data.renameTo(File(dir, "$id.data"))) throw IOException("can't save the file")
    }

    fun waiting(): List<Waiting> = dir.listFiles { f -> f.name.endsWith(".data") }.orEmpty().sortedBy { it.name }.map { f ->
        Waiting(f, File(f.path.removeSuffix(".data") + ".name").let { if (it.exists()) it.readText() else "Lanes" })
    }

    fun done(w: Waiting) { w.file.delete(); File(w.file.path.removeSuffix(".data") + ".name").delete() }
}
