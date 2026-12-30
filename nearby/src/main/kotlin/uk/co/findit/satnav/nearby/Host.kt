package uk.co.findit.satnav.nearby

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.PackageManifest
import uk.co.findit.satnav.core.PackageSource

/**
 * On a receiver: the device that offers something. The connection is made, and made again whenever it is down, until [close]. While
 * something is being fetched, reading simply waits meanwhile and then goes on at the same byte; also when FindIt was started afresh there
 * and offers the same again.
 */
class Host internal constructor(private val nearby: Nearby, private val peerId: String?, called: String, private val address: InetAddress, private val port: Int) : Closeable {
    @Volatile var name = called
        private set
    /** Known once it has answered. */
    @Volatile var id: String? = peerId
        private set
    /** What it offers; null: not known yet, or nothing any more. */
    @Volatile var offer: JSONArray? = null
        private set
    @Volatile var connected = false
        private set
    /** The other user has stopped it. */
    @Volatile var ended: String? = null
        private set
    /** It has another version of FindIt. */
    @Volatile var misfit = false
        private set
    /** Bytes of map data the sender has gone through to get it ready; 0: it isn't doing that. */
    @Volatile var preparing = 0L
        private set

    private val lock = Object()
    @Volatile private var closed = false
    private var wire: Wire? = null
    private var job: String? = null
    private var ids: Set<String> = emptySet()
    /** The sender knows of [job]: before that it wouldn't know what to do with a request. */
    private var taken = false
    private var steps: List<Step> = emptyList()
    private var finished = false
    private var heard = false
    private var queue = ArrayBlockingQueue<ByteBuffer>(QUEUE)
    private var turn = 0
    private var manifest: String? = null
    private var problem: String? = null

    init { thread(name = "nearby-keep", isDaemon = true) { keep() } }

    // ---- the connection ----

    private fun keep() {
        var first = true
        while (!closed && ended == null) {
            val there = peerId?.let { nearby.peer(it) }
            val call = synchronized(lock) {
                if (wire != null) { lock.wait(1_000); false }
                // Only looking: no use in calling a device that says it offers nothing.
                else if (job == null && !first && there != null && !there.offering) { lock.wait(500); false }
                else true
            }
            if (!call) continue
            first = false
            try { connect(there?.address ?: address, there?.port ?: port) } catch (e: OtherVersion) { misfit = true; nearby.changed() } catch (e: IOException) { } catch (e: JSONException) { }
            synchronized(lock) { if (wire == null && !closed) lock.wait(1_500) }
        }
    }

    private fun connect(address: InetAddress, port: Int) {
        val c = nearby.dial(address, port)
        try {
            c.send(nearby.hello().apply { synchronized(lock) { job }?.let { put("job", it) } })
            val h = c.receive(Channel.MOST).json ?: throw IOException("an unknown message")
            if (h.has("no")) {
                if (h.getString("no") == "stopped" && synchronized(lock) { job } != null) end("$name has stopped it")
                offer = null
                nearby.changed()
                return c.close()
            }
            if (peerId != null && h.getString("id") != peerId) throw IOException("another device")
            id = h.getString("id")
            name = Finder.tidyName(h.optString("name"))
            offer = h.optJSONArray("offer")
            misfit = false
        } catch (e: Exception) { c.close(); throw e }
        val w = Wire(c, ::handle, ::arrived, ::gone)
        val again = synchronized(lock) {
            if (closed) return c.close()
            wire = w
            taken = false
            connected = true
            lock.notifyAll()
            job
        }
        w.start()
        if (again != null) take(w)
        nearby.changed()
    }

    private fun take(w: Wire) {
        val m = synchronized(lock) { JSONObject().put("take", job).put("ids", JSONArray(ids.toList())) }
        w.send(m)
    }

    private fun gone(w: Wire) {
        synchronized(lock) {
            if (wire !== w) return
            wire = null
            taken = false
            connected = false
            lock.notifyAll()
        }
        nearby.changed()
    }

    private fun handle(w: Wire, m: JSONObject) {
        when {
            m.has("offer") -> offer = m.optJSONArray("offer")
            m.has("taken") -> {
                val (say, end) = synchronized(lock) { taken = m.getString("taken") == job; lock.notifyAll(); steps to finished }
                if (say.isNotEmpty()) w.send(message(say))
                if (end) w.send(JSONObject().put("finished", true))
            }
            // It doesn't offer that at the moment: asked again a little later, as its user may not have ticked it yet.
            m.has("no") -> { offer = null; thread(isDaemon = true) { Thread.sleep(2_000); w.close() } }
            m.has("preparing") -> preparing = m.getLong("preparing")
            m.has("manifest") -> synchronized(lock) { manifest = m.getString("manifest"); preparing = 0; lock.notifyAll() }
            m.has("problem") -> synchronized(lock) { problem = "$name can't send it: ${m.getString("problem").take(120)}"; lock.notifyAll() }
            m.has("heard") -> synchronized(lock) { heard = true; lock.notifyAll() }
            m.has("bye") -> if (synchronized(lock) { job } != null) end("$name has stopped it") else { offer = null; w.close() }
        }
        nearby.changed()
    }

    private fun end(why: String) {
        synchronized(lock) {
            if (ended == null) ended = why
            lock.notifyAll()
        }
        nearby.changed()
    }

    // ---- what is chosen ----

    /** These are to be fetched. [job] names it, also in another start of the app. */
    fun take(job: String, ids: Set<String>) {
        val w = synchronized(lock) {
            this.job = job
            this.ids = ids
            taken = false
            finished = false
            heard = false
            steps = emptyList()
            manifest = null
            problem = null
            wire
        }
        if (w != null) thread(isDaemon = true) { take(w) }
    }

    private fun message(s: List<Step>) = JSONObject().put("steps", JSONArray(s.map { it.json() }))

    /** Tells the sender how far it is. Whatever is said while the connection is down is said when it is back. */
    fun report(s: List<Step>) {
        val w = synchronized(lock) { steps = s; wire.takeIf { taken } } ?: return
        w.send(message(s))
    }

    /** All has been dealt with. Waits a while for the sender to hear it. */
    fun finish(s: List<Step>) {
        report(s)
        val w = synchronized(lock) { finished = true; wire.takeIf { taken } }
        w?.send(JSONObject().put("finished", true))
        val until = System.nanoTime() + 30_000_000_000L
        synchronized(lock) {
            while (!heard && !closed && ended == null && System.nanoTime() < until) lock.wait(500)
            job = null
        }
    }

    /** Also stops what is being fetched, on both sides. */
    override fun close() {
        val (w, stop) = synchronized(lock) {
            if (closed) return
            closed = true
            lock.notifyAll()
            wire to (job != null)
        }
        if (w != null) if (stop) w.closeWith(JSONObject().put("bye", true)) else w.close()
    }

    // ---- fetching ----

    private fun arrived(b: ByteBuffer) {
        val forTurn = b.getInt()
        val q = synchronized(lock) { queue.takeIf { turn == forTurn } } ?: return
        // While the storage is slower than the Wi-Fi this waits, and so in the end does the sender.
        while (!q.offer(b, 500, TimeUnit.MILLISECONDS)) if (synchronized(lock) { queue !== q } || closed) return
    }

    /** One of the single things, whole. */
    fun fetch(name: String, bytes: Long, most: Int): ByteArray {
        if (bytes !in 0..most) throw IOException("it is too big")
        return Source(mapOf(name to bytes), "").use { s ->
            s.expect(listOf(name to 0L))
            s.open(name, 0).use { input ->
                val b = ByteArray(bytes.toInt())
                var at = 0
                while (at < b.size) { val n = input.read(b, at, b.size - at); if (n < 0) throw IOException("cut short"); at += n }
                b
            }
        }
    }

    /** The map data among what was taken, to be installed like any other package. Waits until the sender has it ready. */
    fun maps(): Source {
        synchronized(lock) { problem = null }
        while (true) {
            val w = connection()
            w.send(JSONObject().put("prepare", true))
            val text = synchronized(lock) {
                while (wire === w && manifest == null && problem == null && !closed && ended == null) lock.wait(1_000)
                problem?.let { throw IOException(it) }
                manifest
            } ?: continue
            val sizes = try { PackageManifest.parse(text).parts.flatMap { p -> p.files.map { "${p.part.key}/${it.path}" to it.bytes } }.toMap() } catch (e: JSONException) { throw IOException("the list of files is damaged") }
            return Source(sizes, text)
        }
    }

    /** Until the sender is there and knows what was taken: [offer] is right then. */
    fun await() { connection() }

    /** Waits for the connection, for as long as it takes. */
    private fun connection(stop: () -> Boolean = { false }): Wire = synchronized(lock) {
        while (true) {
            ended?.let { throw Stopped(it) }
            if (closed || stop()) throw Stopped("stopped")
            wire?.takeIf { job == null || taken }?.let { return it }
            lock.wait(500)
        }
        @Suppress("UNREACHABLE_CODE") throw IllegalStateException()
    }

    /** Reads what the other device sends as if it were a folder here. */
    inner class Source internal constructor(private val sizes: Map<String, Long>, private val text: String) : PackageSource, Closeable {
        /** What was asked for and hasn't all come yet; the first from [at] on. */
        private val coming = ArrayDeque<Pair<String, Long>>()
        private var on: Wire? = null
        private var piece: ByteBuffer? = null
        @Volatile private var shut = false

        override fun expect(files: List<Pair<String, Long>>) {
            coming.clear()
            coming.addAll(files)
            on = null
        }

        override fun open(path: String): InputStream = if (path == PackageManifest.FILE_NAME) text.byteInputStream() else open(path, 0)

        override fun open(path: String, from: Long): InputStream {
            val size = sizes[path] ?: throw IOException("$path isn't in the list")
            // Not as announced: ask afresh, for this and what comes after it.
            if (coming.firstOrNull() != path to from) {
                while (coming.isNotEmpty() && coming.first().first != path) coming.removeFirst()
                if (coming.isNotEmpty()) coming.removeFirst()
                coming.addFirst(path to from)
                on = null
            }
            return Incoming(path, size)
        }

        private fun ask() {
            val w = connection { shut }
            val mine = synchronized(lock) {
                queue = ArrayBlockingQueue(QUEUE)
                problem = null
                ++turn
            }
            piece = null
            on = w
            w.send(JSONObject().put("turn", mine).put("sum", if (text.isEmpty()) "" else text.hashCode().toString()).put("want", JSONArray(coming.map { JSONArray().put(it.first).put(it.second) })))
        }

        /** The next bytes of the first of [coming]. */
        private fun next(): ByteBuffer {
            while (true) {
                ended?.let { throw Stopped(it) }
                if (shut || closed) throw Stopped("stopped")
                val q = synchronized(lock) { if (on == null || wire !== on) null else queue }
                if (q == null) { ask(); continue }
                piece?.takeIf { it.hasRemaining() }?.let { return it }
                piece = q.poll(300, TimeUnit.MILLISECONDS)
                if (piece == null) synchronized(lock) { problem }?.let { throw IOException(it) }
            }
        }

        private inner class Incoming(private val path: String, private val size: Long) : InputStream() {
            private var at = coming.first().second
            private var over = false
            init { if (at >= size) finished() }

            private fun finished() {
                if (coming.firstOrNull()?.first == path) coming.removeFirst()
            }

            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (over) throw IOException("closed")
                if (len == 0) return 0
                if (at >= size) return -1
                val p = next()
                val n = minOf(len.toLong(), p.remaining().toLong(), size - at).toInt()
                p.get(b, off, n)
                at += n
                coming[0] = path to at
                if (at == size) finished()
                return n
            }

            /** Given up part-way: what is still on its way is of no use. */
            override fun close() {
                if (!over && at < size) on = null
                over = true
            }
        }

        override fun close() {
            shut = true
            synchronized(lock) {
                // What is still on its way mustn't hold up the reader.
                turn++
                queue = ArrayBlockingQueue(QUEUE)
                lock.notifyAll()
            }
        }
    }

    private companion object {
        /** 4 MB. */
        const val QUEUE = 64
    }
}
