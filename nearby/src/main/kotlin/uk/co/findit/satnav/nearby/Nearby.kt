package uk.co.findit.satnav.nearby

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/*
 * Sharing. One device offers things, and says so to the whole Wi-Fi. Any number of others look at what is offered
 * and fetch what they want; everything is asked for by the receiver, from a certain byte on. A connection that fails is simply made
 * again, for as long as neither side has stopped it, and nothing has to be sent twice.
 */

/** Something that is sent: a file, or a few bytes from memory. */
class Goods(val bytes: Long, val open: () -> InputStream) {
    companion object {
        fun of(b: ByteArray) = Goods(b.size.toLong()) { b.inputStream() }
    }
}

/** What may be fetched from this device. */
class Offer(
    /** For the other app, one object for each thing with its "id". Whoever is on the Wi-Fi can see it. */
    val items: JSONArray,
    /** Single things, by name. */
    val goods: Map<String, Goods> = emptyMap(),
    /** For some of the map data: its manifest, with checksums, and its files as "part/path". It may take a while. */
    val maps: ((parts: Set<String>, progress: (Long) -> Unit) -> Pair<String, Map<String, Goods>>)? = null,
) {
    val ids: Set<String> = (0 until items.length()).map { items.getJSONObject(it).getString("id") }.toSet()
}

/** How far one of the things is. The receiver works it out, and tells the sender. */
class Step(val id: String, val title: String, val done: Long, val total: Long, val state: State, val text: String = "") {
    enum class State { WAITING, COMING, DONE, FAILED }

    internal fun json(): JSONObject = JSONObject().put("id", id).put("title", title).put("done", done).put("total", total).put("state", state.name).put("text", text)

    internal companion object {
        /** From the other device. */
        fun of(a: JSONArray): List<Step> = (0 until minOf(a.length(), 30)).map { a.getJSONObject(it) }.map { o ->
            Step(o.getString("id").take(40), Finder.tidyName(o.getString("title")), o.getLong("done"), o.getLong("total"), State.entries.firstOrNull { it.name == o.getString("state") } ?: State.WAITING, o.optString("text").take(200))
        }
    }
}

/** It is over: one of the two has stopped it. */
class Stopped(message: String) : IOException(message)

/** One connection, for as long as it holds: reads what comes, and shows that this side is still there. [gone] is called once. */
internal class Wire(private val channel: Channel, private val json: (Wire, JSONObject) -> Unit, private val data: (ByteBuffer) -> Unit, private val gone: (Wire) -> Unit) {
    @Volatile private var closed = false

    fun start() {
        channel.quietFor(QUIET_MS)
        thread(name = "nearby-read", isDaemon = true) {
            try {
                while (true) {
                    val m = channel.receive()
                    m.data?.let(data)
                    m.json?.let { json(this, it) }
                }
            } catch (e: Exception) { // the connection failed, or something odd was in a message
                close()
                gone(this)
            }
        }
        thread(name = "nearby-ping", isDaemon = true) {
            try { while (!closed) { channel.ping(); Thread.sleep(3_000) } } catch (e: IOException) { close() } catch (e: InterruptedException) { }
        }
    }

    fun send(o: JSONObject): Boolean = try { channel.send(o); true } catch (e: IOException) { close(); false }

    /** Throws when the connection fails. */
    fun send(turn: Int, buffer: ByteArray, size: Int) = channel.send(turn, buffer, size)

    /** A last word, and the end. On threads of their own: it may hang, and this can be the screen's. */
    fun closeWith(o: JSONObject) {
        thread(isDaemon = true) { send(o); Thread.sleep(300); close() }
        thread(isDaemon = true) { Thread.sleep(2_000); close() }
    }

    fun close() {
        closed = true
        channel.close()
    }

    private companion object { const val QUIET_MS = 12_000 }
}

/** On the sender: one device that looks at the offer, or fetches from it. It stays the same one when its connection was down. */
class Guest internal constructor(private val nearby: Nearby, internal val peerId: String) {
    @Volatile var name = ""
        private set
    @Volatile var steps: List<Step> = emptyList()
        private set
    /** The connection is down; the other device will call again. */
    @Volatile var lost = false
        private set
    /** How it ended: empty when all went as it should. */
    @Volatile var ended: String? = null
        private set
    /** It is fetching something, or has done. */
    val started: Boolean get() = job != null
    val active: Boolean get() = job != null && ended == null

    private val lock = Object()
    private var wire: Wire? = null
    @Volatile internal var job: String? = null
        private set
    /** As it was when it was chosen from: what the user ticks afterwards is for others. */
    private var taken: Offer? = null
    private var ids: Set<String> = emptySet()
    private var ready: Pair<String, Map<String, Goods>>? = null
    private val preparing = Any()
    private var turn = 0

    internal fun attach(c: Channel, called: String, forJob: String) {
        // FindIt was started afresh there: what it was fetching is over, unless it asks again.
        if (active && forJob != job) end("Broken off")
        val w = Wire(c, ::handle, {}, ::gone)
        val old = synchronized(lock) {
            name = called
            lost = false
            lock.notifyAll()
            wire.also { wire = w }
        }
        old?.close()
        w.start()
        nearby.changed()
    }

    private fun gone(w: Wire) {
        synchronized(lock) {
            if (wire !== w) return
            wire = null
            if (active) lost = true
        }
        if (active) thread(name = "nearby-limit", isDaemon = true) {
            // Bounded, as this keeps the device awake. The receiver goes on trying, and may take it up again even after that.
            val until = System.nanoTime() + LONGEST_NS
            synchronized(lock) { while (wire == null && active && System.nanoTime() < until) lock.wait(10_000) }
            if (synchronized(lock) { wire == null }) end("$name didn't come back")
        } else if (!started) nearby.forget(this)
        nearby.changed()
    }

    internal fun tell(o: JSONObject) { synchronized(lock) { wire }?.send(o) }

    private fun handle(w: Wire, m: JSONObject) {
        when {
            // Stopped here a moment ago: the goodbye that is on its way is the answer to this as well.
            broken && (m.has("prepare") || m.has("want")) -> return
            m.has("take") -> take(w, m)
            m.has("prepare") -> thread(name = "nearby-prepare", isDaemon = true) {
                try { w.send(JSONObject().put("manifest", prepared(w).first)) } catch (e: Exception) { problem(w, e) }
            }
            m.has("want") -> serve(w, m.getJSONArray("want"), m.getInt("turn"), m.optString("sum"))
            m.has("steps") -> if (active) steps = Step.of(m.getJSONArray("steps"))
            m.has("finished") -> { w.send(JSONObject().put("heard", true)); end("") }
            m.has("bye") -> end("Stopped on $name")
        }
        nearby.changed()
    }

    private fun take(w: Wire, m: JSONObject) {
        val which = m.getString("take").take(64)
        val wanted = m.getJSONArray("ids").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
        val yes = synchronized(lock) {
            if (which != job || taken == null || ended != null) {
                val o = nearby.offered
                if (o == null || !o.ids.containsAll(wanted)) return@synchronized false
                job = which
                taken = o
                ids = wanted
                ready = null
                ended = null
                steps = emptyList()
            }
            true
        }
        w.send(if (yes) JSONObject().put("taken", which) else JSONObject().put("no", "not offered"))
    }

    /** The checksums are worked out once, also when they are asked for again meanwhile. */
    private fun prepared(w: Wire): Pair<String, Map<String, Goods>> = synchronized(preparing) {
        ready?.let { return it }
        val o = taken ?: throw IOException("nothing was chosen")
        val job = job
        var said = 0L
        (o.maps ?: throw IOException("there is no map data")).invoke(ids) { n ->
            if (!active || this.job != job) throw IOException("stopped")
            if (System.nanoTime() - said > 1_000_000_000) { said = System.nanoTime(); w.send(JSONObject().put("preparing", n)) }
        }.also { ready = it }
    }

    private val broken: Boolean get() = !ended.isNullOrEmpty()

    private fun problem(w: Wire, e: Exception) { if (!broken) w.send(JSONObject().put("problem", e.message ?: "an error")) }

    /** One after the other without waiting: with a question for each of 1,300 small files most of the time would go in waiting. */
    private fun serve(w: Wire, want: JSONArray, forTurn: Int, sum: String) {
        synchronized(lock) { turn = forTurn }
        val list = (0 until want.length()).map { i -> want.getJSONArray(i).let { it.getString(0) to it.getLong(1) } }
        thread(name = "nearby-send", isDaemon = true) {
            val buffer = ByteArray(Channel.MOST)
            try {
                val maps = if (sum.isEmpty()) null else prepared(w)
                if (maps != null && maps.first.hashCode().toString() != sum) throw IllegalStateException("the map data there has changed")
                val goods = (taken ?: nearby.offered)?.goods.orEmpty() + maps?.second.orEmpty()
                for ((key, from) in list) {
                    // Only what was offered: a name from the other side is never used as a path.
                    val g = goods[key] ?: throw IllegalStateException("$key wasn't offered")
                    var left = g.bytes - from
                    if (from < 0 || left < 0) throw IllegalStateException("not so long")
                    try { g.open() } catch (e: IOException) { throw IllegalStateException("$key has changed") }.use { input ->
                        if (input is FileInputStream) input.channel.position(from) else input.skip(from)
                        while (left > 0) {
                            if (synchronized(lock) { turn != forTurn || wire !== w } || ended != null) return@thread
                            val n = try { input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()) } catch (e: IOException) { -1 }
                            if (n <= 0) throw IllegalStateException("$key has changed")
                            try { w.send(forTurn, buffer, n) } catch (e: IOException) { return@thread w.close() } // the reader notices, and sees to the rest
                            left -= n
                        }
                    }
                }
            } catch (e: Exception) { problem(w, e) }
        }
    }

    private fun end(why: String) {
        synchronized(lock) {
            if (ended != null) return
            ended = why
            lost = false
            taken = null
            ready = null
            lock.notifyAll()
        }
        nearby.changed()
    }

    /** For tests: as if the app had gone. */
    internal fun crash() { synchronized(lock) { wire }?.close() }

    /** By the user here. The other device hears it now, or when it calls again. */
    internal fun stop() {
        job?.takeIf { active }?.let { nearby.stopped.add(it) }
        val w = synchronized(lock) { wire }
        end("Stopped")
        w?.closeWith(JSONObject().put("bye", true))
    }

    private companion object { const val LONGEST_NS = 1_800_000_000_000L }
}

/**
 * Other FindIts on the same Wi-Fi or hotspot. Nothing goes over the internet. Only while something is offered does this device take
 * calls. [id] stays the same from one start of the app to the next, so that both sides find each other again.
 */
class Nearby(
    private val links: () -> List<Link>, private val name: () -> String, val id: String, private val port: Int = PORT,
    /** Something is different. On any thread, and often. */
    internal val changed: () -> Unit,
) : Closeable {
    private val random = SecureRandom()
    @Volatile private var closed = false
    @Volatile internal var offered: Offer? = null
        private set
    private val all = CopyOnWriteArrayList<Guest>()
    /** What the user here has stopped: a receiver that was out of reach then is told when it calls. */
    internal val stopped: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val shaking = AtomicInteger()
    private val server: ServerSocket = try { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) } } catch (e: IOException) { ServerSocket(0) }
    private val finder = Finder(links, id, ::beacon, port, changed)

    val peers: List<Peer> get() = finder.peers
    /** Devices whose FindIt is too old. */
    val outdated: List<String> get() = finder.outdated
    /** Those that fetch something, or have done. */
    val guests: List<Guest> get() = all.filter { it.started }
    val sending: Boolean get() = all.any { it.active }

    /**
     * Another device that offers something, and goes before this one. If both began in the same moment, one of them has to give way,
     * and both must come to the same answer: whoever is in the middle of it stays, then the one with the lower id.
     */
    val rival: Peer? get() = peers.firstOrNull { it.offering && if (it.busy != sending) it.busy else !sending && it.id < id }

    init { thread(name = "nearby-door", isDaemon = true) { door() } }

    private fun beacon() = JSONObject().put("findit", Finder.KIND).put("id", id).put("name", name()).put("port", server.localPort).put("offering", offered != null && !closed).put("busy", sending)
    internal fun hello() = JSONObject().put("id", id).put("name", name())

    /** Offers this from now on, instead of what was offered before. Null: nothing any more; what is being fetched still goes on. */
    fun offer(o: Offer?) {
        val first = (offered == null) != (o == null)
        offered = o
        thread(name = "nearby-tell", isDaemon = true) {
            for (g in all) if (!g.active) g.tell(JSONObject().put("offer", o?.items ?: JSONObject.NULL))
            if (first) finder.shout()
        }
        changed()
    }

    /** Ends whatever is being fetched from here, and the offer. */
    fun stopSending() {
        all.forEach { if (it.active) it.stop() }
        offer(null)
    }

    /** What is over needn't be shown any more. */
    fun tidy() { all.removeAll { it.started && !it.active } }

    internal fun forget(g: Guest) { all.remove(g) }

    private fun door() {
        while (!closed) {
            val s = try { server.accept() } catch (e: IOException) { if (closed) return else { Thread.sleep(200); continue } }
            // Bounded: whoever just calls and says nothing can't use up the device.
            if (shaking.incrementAndGet() > 8) { shaking.decrementAndGet(); s.close(); continue }
            thread(name = "nearby-shake", isDaemon = true) {
                try { welcome(s) } catch (e: Exception) { s.close() } finally { shaking.decrementAndGet() }
            }
        }
    }

    private fun welcome(s: Socket) {
        s.soTimeout = SHAKE_MS
        val c = Channel.open(s, caller = false, random)
        val h = c.receive(Channel.MOST_HELLO).json ?: throw IOException("an unknown message")
        val who = h.getString("id")
        if (who.length !in 8..64) throw IOException("an unknown message")
        val job = h.optString("job")
        val known = all.firstOrNull { it.peerId == who }
        val no = when {
            job.isNotEmpty() && job in stopped -> "stopped"
            offered == null && !(known != null && known.active && known.job == job) -> "not offering"
            known == null && all.count { it.active || !it.started } >= 12 -> "too many"
            else -> null
        }
        if (no != null) { c.send(JSONObject().put("no", no)); return c.close() }
        c.send(hello().put("offer", offered?.items ?: JSONObject.NULL))
        val guest = synchronized(all) { all.firstOrNull { it.peerId == who } ?: Guest(this, who).also(all::add) }
        guest.attach(c, Finder.tidyName(h.optString("name")), job)
    }

    // ---- receiving ----

    /** Looks at what [p] offers, and fetches from it. */
    fun look(p: Peer) = Host(this, p.id, p.name, p.address, p.port)

    /** The same, by an address that was typed in. */
    fun look(address: InetAddress, port: Int = PORT) = Host(this, null, address.hostAddress.orEmpty(), address, port)

    internal fun peer(id: String): Peer? = finder.peer(id)

    internal fun dial(address: InetAddress, port: Int): Channel {
        val link = links().firstOrNull { it.covers(address) }
        val s = Socket()
        try {
            link?.bindTcp?.invoke(s)
            s.connect(InetSocketAddress(address, port), DIAL_MS)
            s.soTimeout = SHAKE_MS
            return Channel.open(s, caller = true, random)
        } catch (e: Exception) {
            s.close()
            throw if (e is IOException) e else IOException(e)
        }
    }

    /** For tests: the end without a goodbye. */
    internal fun crash() {
        closed = true
        server.close()
        all.forEach { it.crash() }
        finder.close()
    }

    override fun close() {
        closed = true
        all.forEach { if (it.active) it.stop() else it.tell(JSONObject().put("offer", JSONObject.NULL)) }
        try { server.close() } catch (e: IOException) { }
        // Others needn't wait until it is forgotten.
        if (offered != null) { offered = null; try { finder.shout() } catch (e: RuntimeException) { } }
        finder.close()
    }

    companion object {
        const val PORT = 47632
        private const val DIAL_MS = 4_000
        private const val SHAKE_MS = 8_000
    }
}
