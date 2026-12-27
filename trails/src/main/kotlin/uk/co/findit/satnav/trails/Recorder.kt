package uk.co.findit.satnav.trails

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.Fix
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon

/**
 * Decides which positions are worth keeping: about every 25 m on a straight, every 5 m on bends,
 * nothing while standing still, and no bad fixes. Never joins across a gap.
 */
internal class Thinner {
    private var kept: Fix? = null
    private var direction: Double? = null
    /** A fix that jumped too far to believe on its own. */
    private var jumped: Fix? = null
    private var latest: Fix? = null

    /** Null: leave it out. True: keep it, starting a new segment. */
    fun take(f: Fix): Boolean? {
        if ((f.accuracyM ?: 0.0) > MOST_ERROR_M || !validPosition(f.position.lat, f.position.lon)) return null
        val last = kept ?: return keep(f, true)
        val seconds = (f.elapsedMillis - last.elapsedMillis) / 1000.0
        val metres = Flat.metres(last.position, f.position)
        // The clock restarts with the device.
        if (seconds < 0) return keep(f, true)
        if (metres / maxOf(1.0, seconds) > MOST_MPS) {
            val before = jumped
            jumped = f
            // One wild fix is a glitch. Two that agree mean the earlier place was the wrong one.
            return if (before != null && Flat.metres(before.position, f.position) < 100) keep(f, true) else null
        }
        jumped = null
        // Positions stopped coming for a while and it has moved on: leave a gap, not a straight line.
        val silent = latest?.let { f.elapsedMillis - it.elapsedMillis > SILENT_MS } == true
        latest = f
        if (silent && metres > GAP_M) return keep(f, true)
        val slow = (f.speedMps ?: 9.0) < 0.7
        // While parked the position wanders by about its accuracy.
        if (metres < (if (slow) maxOf(12.0, f.accuracyM ?: 0.0) else maxOf(5.0, (f.accuracyM ?: 0.0) / 3))) return null
        val heading = Flat.heading(last.position, f.position).toDouble()
        val turn = direction?.let { Flat.angle(heading, it) } ?: 180.0
        return if (metres >= 25 || turn >= 10) { direction = heading; keep(f, false) } else null
    }

    private fun keep(f: Fix, fresh: Boolean): Boolean { if (fresh) direction = null; kept = f; latest = f; jumped = null; return fresh }

    /** The newest good fix that wasn't kept: the true end when recording stops. */
    fun tail(): Fix? = latest?.takeIf { l -> kept != null && l !== kept && Flat.metres(l.position, kept!!.position) >= 3 }

    private companion object {
        const val MOST_ERROR_M = 35.0
        const val MOST_MPS = 45.0
        const val SILENT_MS = 15_000L
        const val GAP_M = 100.0
    }
}

/**
 * Records one trail at a time into a file that only ever grows. Every point reaches the system as it
 * is taken, so nothing is lost when the app is killed, and the disk every ten seconds, for when the
 * power goes. A recording found unfinished at the start is carried on with, after a gap.
 *
 * When there is no room to write, it goes on in memory and tries again now and then: see [noRoom].
 */
class TrailRecorder(dir: File, private val store: TrailStore) {
    enum class State { OFF, RECORDING, PAUSED }

    private val file = File(dir, "recording.log")
    /** The one just stopped, for "Keep recording". */
    private val stopped = File(dir, "recording-stopped.log")
    private var out: FileOutputStream? = null
    /** Lines not yet in the file. */
    private val waiting = ArrayDeque<String>()
    private var retryIn = 0
    private var id = ""
    private var startedMillis = 0L
    private var segment = -1
    private var thinner = Thinner()
    private var lastSync = 0L
    private val lines = ArrayList<ArrayList<TrailPoint>>()

    var state = State.OFF
        private set
    var distanceM = 0.0
        private set
    /** The last points are only in memory, because they can't be written. */
    val noRoom: Boolean get() = state != State.OFF && waiting.isNotEmpty()

    init {
        dir.mkdirs()
        if (file.exists()) {
            recover()
            // Killed in the moment between saving the trail and putting the recording away: it was stopped.
            if (state != State.OFF && store.trail(id) != null) {
                out?.close()
                out = null
                state = State.OFF
                stopped.delete()
                file.renameTo(stopped)
            }
        }
    }

    /** The line so far, for the map. */
    val line: List<List<LatLon>> get() = lines.map { s -> s.map { it.at } }
    val start: LatLon? get() = lines.firstOrNull()?.firstOrNull()?.at

    fun start(utcMillis: Long) {
        if (state != State.OFF) return
        stopped.delete()
        id = newId()
        startedMillis = utcMillis
        reset()
        file.delete()
        write("H" + JSONObject().put("id", id).put("started", utcMillis), true)
        state = State.RECORDING
    }

    private fun reset() { waiting.clear(); retryIn = 0; lines.clear(); segment = -1; distanceM = 0.0; thinner = Thinner() }

    fun pause() { if (state == State.RECORDING) { addTail(); write("P", true); state = State.PAUSED } }

    fun resume() { if (state == State.PAUSED) { write("R", true); thinner = Thinner(); state = State.RECORDING } }

    /** Every fix, about once a second. True when the line has grown. */
    fun add(f: Fix, elevationM: Double? = null): Boolean {
        if (state != State.RECORDING) return false
        val fresh = thinner.take(f) ?: return false
        put(f, elevationM, fresh || segment < 0)
        return true
    }

    private fun put(f: Fix, elevationM: Double?, fresh: Boolean) {
        if (fresh) segment++
        val p = TrailPoint(f.position, f.utcMillis, elevationM, f.accuracyM)
        keep(segment, p)
        write(String.format(Locale.ROOT, "%d,%d,%.7f,%.7f,%s,%s", segment, f.utcMillis, p.at.lat, p.at.lon, elevationM ?: Double.NaN, f.accuracyM ?: Double.NaN), false)
        if (Math.abs(f.elapsedMillis - lastSync) > 10_000) { flush(true); lastSync = f.elapsedMillis }
    }

    private fun keep(n: Int, p: TrailPoint) {
        while (lines.size <= n) lines.add(ArrayList())
        lines[n].lastOrNull()?.let { distanceM += Flat.metres(it.at, p.at) }
        lines[n].add(p)
    }

    private fun addTail() { thinner.tail()?.let { put(it, null, false) } }

    /** Each line ends in ";" so that one cut short by a power failure can be told from a whole one. */
    private fun write(text: String, sync: Boolean) {
        waiting.add("$text;\n")
        flush(sync)
    }

    /** Never throws: a full disk may cost the file, but not the recording. */
    private fun flush(sync: Boolean) {
        if (retryIn > 0 && --retryIn > 0) return
        try {
            val o = out ?: FileOutputStream(file, true).also { out = it }
            while (waiting.isNotEmpty()) {
                o.write(waiting.first().toByteArray())
                waiting.removeFirst()
            }
            if (sync) o.fd.sync()
        } catch (e: IOException) {
            runCatching { out?.close() }
            out = null
            retryIn = RETRY
            // What was cut short has no ";", and stays ignored once it is on a line of its own.
            waiting.firstOrNull()?.let { if (!it.startsWith("\n")) waiting[0] = "\n$it" }
        }
    }

    /**
     * Stops, and saves it among My trails under [name]. Null when there was nothing worth keeping.
     * The trail is safely stored before the recording is put away. Throws, and goes on recording, when
     * it can't be stored.
     */
    @Throws(IOException::class)
    fun stop(name: String): MyTrail? {
        if (state == State.OFF) return null
        if (state == State.RECORDING) addTail()
        retryIn = 0
        flush(true)
        val segments = lines.filter { it.size > 1 }.map { it.toList() }
        val trail = if (distanceM < 20) null else MyTrail(
            id, store.trail(id)?.name ?: store.freeName(SafeText.name(name)), segments, TrailOrigin.RECORDED, startedMillis, addedMillis = maxOf(startedMillis, segments.last().last().utcMillis ?: 0),
        )
        if (trail != null) store.save(trail)
        runCatching { out?.close() }
        out = null
        state = State.OFF
        stopped.delete()
        file.renameTo(stopped)
        return trail
    }

    /** "Keep recording", offered for 10 s after Stop: goes on as if it hadn't been pressed. */
    fun keepRecording(): Boolean {
        if (state != State.OFF || !stopped.exists() || !stopped.renameTo(file)) return false
        recover()
        if (state != State.OFF) store.deleteTrail(id)
        return state != State.OFF
    }

    /** Lets go of the file without stopping, as being killed does. For tests: Windows won't rename an open file. */
    internal fun abandon() { out?.close(); out = null }

    private companion object {
        /** Points to wait before trying a full disk again. */
        const val RETRY = 10
    }

    /** Reads an unfinished recording back and goes on with it. Damage costs the damaged lines, no more. */
    private fun recover() {
        reset()
        var paused = false
        var head = false
        val text = file.readText()
        for (raw in text.split('\n')) {
            if (!raw.endsWith(";")) continue
            val s = raw.dropLast(1)
            when {
                s.startsWith("H") -> try {
                    JSONObject(s.drop(1)).let { id = TrailJson.id(it.getString("id")); startedMillis = it.getLong("started") }
                    head = true
                } catch (e: JSONException) { continue }
                s == "P" -> paused = true
                s == "R" -> paused = false
                else -> {
                    val f = s.split(',')
                    val n = f[0].toIntOrNull()
                    val lat = f.getOrNull(2)?.toDoubleOrNull()
                    val lon = f.getOrNull(3)?.toDoubleOrNull()
                    if (f.size != 6 || n == null || n < 0 || n > lines.size + 1000 || lat == null || lon == null || !validPosition(lat, lon)) continue
                    keep(n, TrailPoint(LatLon(lat, lon), f[1].toLongOrNull(), f[4].toDoubleOrNull()?.takeIf { it.isFinite() }, f[5].toDoubleOrNull()?.takeIf { it.isFinite() }))
                }
            }
        }
        if (!head) {
            if (lines.isEmpty()) { file.delete(); return }
            id = newId()
            startedMillis = lines.firstOrNull { it.isNotEmpty() }?.first()?.utcMillis ?: 0
        }
        segment = lines.size - 1
        // Ends a line that was cut short; it has no ";", so it stays ignored.
        if (text.isNotEmpty() && !text.endsWith("\n")) waiting.add("\n")
        if (!head) waiting.add("H" + JSONObject().put("id", id).put("started", startedMillis) + ";\n")
        flush(true)
        state = if (paused) State.PAUSED else State.RECORDING
    }
}
