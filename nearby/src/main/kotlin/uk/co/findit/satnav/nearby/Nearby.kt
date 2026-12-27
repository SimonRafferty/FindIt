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
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.PackageManifest
import uk.co.findit.satnav.core.PackageSource

/** Something that is sent: a file, or a few bytes from memory. */
class Goods(val bytes: Long, val open: () -> InputStream) {
    companion object {
        fun of(f: File) = Goods(f.length()) { FileInputStream(f) }
        fun of(b: ByteArray) = Goods(b.size.toLong()) { b.inputStream() }
    }
}

/** What is offered to the other device. Nothing of it goes before the other user has said yes. */
class Offer(
    /** For the other user, and for the other app: what kinds there are. */
    val about: JSONObject,
    /** Single things, by name. */
    val goods: Map<String, Goods> = emptyMap(),
    /** The manifest of the map data, with checksums, and its files as "part/path". It may take a while. */
    val maps: ((progress: (Long) -> Unit) -> Pair<String, Map<String, Goods>>)? = null,
)

/**
 * The connection to one other device, for as long as either of the two wants it. If the Wi-Fi fails while something is being sent
 * it stays, and goes on with a new [Channel] once the other device is back: [Nearby] calls again. Everything is asked for by the
 * receiver, from a certain byte on, so that nothing has to be sent twice.
 */
class Session internal constructor(private val nearby: Nearby, first: Channel, val called: Boolean, hello: JSONObject, internal val address: InetAddress, internal val port: Int) {
    enum class State {
        /** Connected; nothing going on. */
        OPEN,
        /** This side has offered something and waits for the other's yes. */
        ASKING,
        /** The other side has offered something: see [offered]. */
        ASKED, SENDING, RECEIVING,
        /** It is over, for the reason in [ended]. */
        ENDED
    }

    val peerId: String = hello.getString("id")
    val name: String = Finder.tidyName(hello.optString("name"))
    /** What the other device has, as it told. */
    val theirs: JSONObject = hello.optJSONObject("has") ?: JSONObject()
    /** To be compared on the two screens. */
    val number: String = first.number
    internal val secret = first.secret()
    /** How often the other device didn't know this connection any more. */
    @Volatile internal var refused = 0

    @Volatile var state = State.OPEN
        private set
    /** The connection is down, and is being looked for. */
    @Volatile var lost = false
        private set
    @Volatile var offered: JSONObject? = null
        private set
    @Volatile var ended: String? = null
        private set
    /** Of what is being sent, as far as the receiver has dealt with it. */
    @Volatile var done = 0L
        private set
    @Volatile var total = 0L
        private set
    /** "Getting ready", or the part that is being installed over there. */
    @Volatile var doing = ""
        private set
    /** What the last transfer came to, as the receiver put it. */
    @Volatile var result: Pair<Boolean, String>? = null
        private set

    private val lock = Object()
    private var channel: Channel? = first
    private var queue = ArrayBlockingQueue<java.nio.ByteBuffer>(QUEUE)
    private var turn = 0
    private var offer: Offer? = null
    private var ready: Pair<String, Map<String, Goods>>? = null
    private var preparing = false
    private var manifest: String? = null
    private var problem: String? = null
    /** The yes has gone out: before that the sender wouldn't know what to do with a request. */
    private var answered = false
    /** The receiver's last word on a transfer, until the sender is known to have it. */
    private var verdict: JSONObject? = null

    val over: Boolean get() = state == State.ENDED
    /** Somebody waits for something: the device mustn't doze. */
    val awake: Boolean get() = !over && state != State.OPEN
    /** Has to go on even if the page is closed. */
    val busy: Boolean get() = state == State.SENDING || state == State.RECEIVING

    init { begin(first) }

    // ---- the connection ----

    private fun begin(c: Channel) {
        c.quietFor(QUIET_MS)
        thread(name = "nearby-read", isDaemon = true) {
            try {
                while (true) {
                    val m = c.receive()
                    m.data?.let(::arrived)
                    m.json?.let { handle(c, it) }
                }
            } catch (e: Exception) { // the connection failed, or something odd was in a message
                gone(c)
            }
        }
        thread(name = "nearby-ping", isDaemon = true) {
            try { while (synchronized(lock) { channel === c }) { c.ping(); Thread.sleep(3_000) } } catch (e: IOException) { c.close() } catch (e: InterruptedException) { }
        }
    }

    private fun gone(c: Channel) {
        c.close()
        val stay = synchronized(lock) {
            if (channel !== c) return
            channel = null
            lock.notifyAll()
            busy
        }
        if (stay) {
            lost = true
            nearby.changed()
            thread(name = "nearby-limit", isDaemon = true) {
                val until = System.nanoTime() + LONGEST_NS
                synchronized(lock) { while (channel == null && !over && System.nanoTime() < until) lock.wait(5_000) }
                if (synchronized(lock) { channel == null }) end("$name couldn't be found again. Send it once more: it carries on where it stopped.")
            }
            if (called) nearby.callAgain(this)
        } else end("The connection has ended")
    }

    /** The same two devices again, over [c]. */
    internal fun resume(c: Channel) {
        val old = synchronized(lock) {
            if (over) return c.close()
            val old = channel
            channel = c
            lost = false
            lock.notifyAll()
            old
        }
        old?.close()
        begin(c)
        nearby.changed()
    }

    private fun send(o: JSONObject): Boolean {
        val c = synchronized(lock) { channel } ?: return false
        return try { c.send(o); true } catch (e: IOException) { c.close(); false }
    }

    /** Ends it for both. */
    fun close(why: String = "The connection has ended") {
        val c = synchronized(lock) { channel }
        // On a thread of its own: it may hang, and this can be the screen's.
        if (c != null) {
            thread(isDaemon = true) { try { c.send(JSONObject().put("bye", true)) } catch (e: IOException) { }; c.close() }
            thread(isDaemon = true) { Thread.sleep(1_500); c.close() }
        }
        end(why)
    }

    private fun end(why: String) {
        synchronized(lock) {
            if (over) return
            state = State.ENDED
            ended = why
            lost = false
            offer = null
            lock.notifyAll()
        }
        nearby.over(this)
        nearby.changed()
    }

    private fun handle(c: Channel, m: JSONObject) {
        when {
            m.has("bye") -> end("$name has ended the connection")
            // Both at once: the one that was called gives way.
            m.has("offer") -> synchronized(lock) {
                if (state == State.OPEN || state == State.ASKING && !called) {
                    offered = m.getJSONObject("offer")
                    offer = null
                    result = null
                    state = State.ASKED
                }
            }
            m.has("answer") -> synchronized(lock) { if (state == State.ASKING) {
                if (m.getBoolean("answer")) {
                    doing = ""
                    done = 0
                    total = 0
                    state = State.SENDING
                } else {
                    offer = null
                    result = false to "$name said no"
                    state = State.OPEN
                }
            } }
            m.has("want") -> if (state == State.SENDING) offer?.let { serve(c, it, m.getJSONArray("want"), m.getInt("turn")) }
            m.has("prepare") -> if (state == State.SENDING) offer?.let { prepare(it) }
            m.has("manifest") -> synchronized(lock) { manifest = m.getString("manifest"); lock.notifyAll() }
            m.has("problem") -> synchronized(lock) { problem = Finder.tidyName(m.getString("problem")).let { "$name can't send it: $it" }; lock.notifyAll() }
            m.has("at") -> {
                done = m.getLong("at")
                total = m.getLong("of")
                doing = m.optString("doing").take(60)
            }
            m.has("verdict") -> {
                synchronized(lock) { turn++ } // whatever is still being sent for it stops
                send(JSONObject().put("heard", true))
                if (state == State.SENDING) {
                    offer = null
                    ready = null
                    result = m.getBoolean("verdict") to m.optString("text").take(400)
                    state = State.OPEN
                }
            }
            m.has("heard") -> synchronized(lock) { verdict = null; lock.notifyAll() }
        }
        nearby.changed()
    }

    // ---- sending ----

    fun offer(o: Offer) {
        synchronized(lock) {
            if (state != State.OPEN) return
            offer = o
            ready = null
            result = null
            state = State.ASKING
        }
        thread(isDaemon = true) { send(JSONObject().put("offer", o.about)) }
        nearby.changed()
    }

    private fun prepare(o: Offer) {
        synchronized(lock) {
            if (preparing) return
            preparing = true
        }
        thread(name = "nearby-prepare", isDaemon = true) {
            try {
                doing = "Getting ready"
                val r = ready ?: o.maps!!.invoke { n ->
                    if (offer !== o) throw IOException("stopped")
                    done = n
                    nearby.changed()
                    send(JSONObject().put("at", n).put("of", 0).put("doing", "Getting ready"))
                }
                ready = r
                send(JSONObject().put("manifest", r.first))
            } catch (e: Exception) {
                send(JSONObject().put("problem", e.message ?: "an error"))
            } finally {
                synchronized(lock) { preparing = false }
            }
        }
    }

    /** One after the other without waiting: with a question for each of 1,300 small files most of the time would go in waiting. */
    private fun serve(c: Channel, o: Offer, want: JSONArray, forTurn: Int) {
        synchronized(lock) { turn = forTurn }
        val goods = o.goods + ready?.second.orEmpty()
        val list = (0 until want.length()).map { i -> want.getJSONArray(i).let { it.getString(0) to it.getLong(1) } }
        thread(name = "nearby-send", isDaemon = true) {
            val buffer = ByteArray(Channel.MOST)
            try {
                for ((key, from) in list) {
                    // Only what was offered: a name from the other side is never used as a path.
                    val g = goods[key] ?: throw IllegalStateException("$key wasn't offered")
                    var left = g.bytes - from
                    if (from < 0 || left < 0) throw IllegalStateException("not so long")
                    try {
                        g.open()
                    } catch (e: IOException) { throw IllegalStateException("$key has changed") }.use { input ->
                        if (input is FileInputStream) input.channel.position(from) else input.skip(from)
                        while (left > 0) {
                            if (synchronized(lock) { turn != forTurn || channel !== c }) return@thread
                            val n = try { input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()) } catch (e: IOException) { -1 }
                            if (n <= 0) throw IllegalStateException("$key has changed")
                            c.send(forTurn, buffer, n)
                            left -= n
                        }
                    }
                }
            } catch (e: IllegalStateException) {
                send(JSONObject().put("problem", e.message))
            } catch (e: IOException) {
                c.close() // the reader notices, and sees to the rest
            }
        }
    }

    // ---- receiving ----

    fun answer(yes: Boolean) {
        synchronized(lock) {
            if (state != State.ASKED) return
            state = if (yes) State.RECEIVING else State.OPEN
            answered = false
            manifest = null
            problem = null
            verdict = null
        }
        done = 0
        total = 0
        doing = ""
        thread(isDaemon = true) {
            send(JSONObject().put("answer", yes))
            synchronized(lock) { answered = true; lock.notifyAll() }
        }
        nearby.changed()
    }

    private fun arrived(b: java.nio.ByteBuffer) {
        val forTurn = b.getInt()
        val q = synchronized(lock) { queue.takeIf { turn == forTurn } } ?: return
        // While the storage is slower than the Wi-Fi this waits, and so in the end does the sender.
        while (!q.offer(b, 500, TimeUnit.MILLISECONDS)) if (synchronized(lock) { queue !== q || over }) return
    }

    /** Tells the sender how far it is. */
    fun report(at: Long, of: Long, what: String) {
        done = at
        total = of
        doing = what
        send(JSONObject().put("at", at).put("of", of).put("doing", what))
    }

    /** All is done, or it went wrong. The sender hears it even if the connection is just down. */
    fun finish(ok: Boolean, text: String) {
        if (state != State.RECEIVING) return
        val v = JSONObject().put("verdict", ok).put("text", text)
        synchronized(lock) {
            verdict = v
            // If it was given up part-way, the rest is still coming: it must not be waited for, or the reader hangs.
            turn++
            queue = ArrayBlockingQueue(QUEUE)
        }
        thread(isDaemon = true) {
            val until = System.nanoTime() + 60_000_000_000L
            while (!over && synchronized(lock) { verdict === v } && System.nanoTime() < until) {
                send(v)
                synchronized(lock) { if (verdict === v) lock.wait(3_000) }
            }
            synchronized(lock) { if (verdict === v) verdict = null }
            if (state == State.RECEIVING) {
                offered = null
                state = State.OPEN
                if (synchronized(lock) { channel == null }) end("The connection has ended")
            }
            nearby.changed()
        }
        result = ok to text
        nearby.changed()
    }

    /** One of the single things, whole. */
    fun fetch(name: String, bytes: Long, most: Int): ByteArray {
        if (bytes !in 0..most) throw IOException("it is too big")
        return Source(emptyMap(), "").use { s ->
            s.sizes = mapOf(name to bytes)
            s.expect(listOf(name to 0L))
            s.open(name, 0).use { it.readNBytesCompat(bytes.toInt()) }
        }
    }

    /** The map data, to be installed like any other package. Waits until the sender has it ready. */
    fun maps(): Source {
        while (true) {
            val c = connected()
            send(JSONObject().put("prepare", true))
            synchronized(lock) {
                // Asked again now and then: the answer may have been lost with the last connection.
                val until = System.nanoTime() + 5_000_000_000L
                while (channel === c && manifest == null && problem == null && !over && System.nanoTime() < until) lock.wait(1_000)
                problem?.let { throw IOException(it) }
                val text = manifest ?: return@synchronized
                val sizes = try { PackageManifest.parse(text).parts.flatMap { p -> p.files.map { "${p.part.key}/${it.path}" to it.bytes } }.toMap() } catch (e: JSONException) { throw IOException("the list of files is damaged") }
                return Source(sizes, text)
            }
        }
    }

    /** Waits for the connection, for as long as it takes. */
    private fun connected(stop: () -> Boolean = { false }): Channel = synchronized(lock) {
        while (true) {
            if (over) throw IOException(ended ?: "the connection has ended")
            if (stop()) throw IOException("stopped")
            if (answered) channel?.let { return it }
            lock.wait(500)
        }
        @Suppress("UNREACHABLE_CODE") throw IllegalStateException()
    }

    /** Reads what the other device sends as if it were a folder here. When the connection fails, reading waits and then goes on at the same byte. */
    inner class Source internal constructor(internal var sizes: Map<String, Long>, private val text: String) : PackageSource, Closeable {
        /** What was asked for and hasn't all come yet; the first from [at] on. */
        private val coming = ArrayDeque<Pair<String, Long>>()
        private var on: Channel? = null
        private var mine = -1
        private var piece: java.nio.ByteBuffer? = null
        @Volatile private var closed = false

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
            val c = connected { closed }
            synchronized(lock) {
                mine = ++turn
                queue = ArrayBlockingQueue(QUEUE)
                problem = null
            }
            piece = null
            on = c
            send(JSONObject().put("turn", mine).put("want", JSONArray(coming.map { JSONArray().put(it.first).put(it.second) })))
        }

        /** The next bytes of the first of [coming]. */
        private fun next(): java.nio.ByteBuffer {
            while (true) {
                if (closed) throw IOException("stopped")
                val q = synchronized(lock) {
                    if (over) throw IOException(ended ?: "the connection has ended")
                    if (on == null || channel !== on) null else queue
                }
                if (q == null) { ask(); continue }
                piece?.takeIf { it.hasRemaining() }?.let { return it }
                piece = q.poll(300, TimeUnit.MILLISECONDS)
                if (piece == null) synchronized(lock) { problem }?.let { throw IOException(it) }
            }
        }

        private inner class Incoming(private val path: String, private val size: Long) : InputStream() {
            private var at = coming.first().second
            private var shut = false
            init { if (at >= size) finished() }

            private fun finished() {
                if (coming.firstOrNull()?.first == path) coming.removeFirst()
            }

            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (shut) throw IOException("closed")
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
                if (!shut && at < size) on = null
                shut = true
            }
        }

        override fun close() {
            closed = true
            synchronized(lock) { lock.notifyAll() }
        }
    }

    private companion object {
        /** 4 MB. */
        const val QUEUE = 64
        const val QUIET_MS = 12_000
        /** Long enough to turn a hotspot off and on again, or to drive round the corner. */
        const val LONGEST_NS = 600_000_000_000L
    }
}

private fun InputStream.readNBytesCompat(n: Int): ByteArray {
    val b = ByteArray(n)
    var at = 0
    while (at < n) { val got = read(b, at, n - at); if (got < 0) throw IOException("cut short"); at += got }
    return b
}

/**
 * Other FindIts on the same Wi-Fi or hotspot, and the connections to them. Nothing goes over the internet. Seen by others, and
 * open to new connections, only while [visible].
 */
class Nearby(
    private val links: () -> List<Link>, private val name: () -> String, private val version: String,
    /** What this device has, for the other to see what is new. Only told over an encrypted connection. */
    private val has: () -> JSONObject, private val port: Int = PORT,
    /** Something is different. On any thread, and often. */
    internal val changed: () -> Unit,
) : Closeable {
    private val random = SecureRandom()
    private val id = ByteArray(12).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
    @Volatile var visible = true
    @Volatile private var closed = false
    private val sessions = CopyOnWriteArrayList<Session>()
    private val shaking = AtomicInteger()
    private val server: ServerSocket = try { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) } } catch (e: IOException) { ServerSocket(0) }
    private val finder = Finder(links, id, ::beacon, port, changed)

    /** Those that can be sent to now. */
    val peers: List<Peer> get() = finder.peers.filter { it.open }
    val all: List<Session> get() = sessions
    val busy: Boolean get() = sessions.any { it.busy }
    val awake: Boolean get() = sessions.any { it.awake }

    init { thread(name = "nearby-door", isDaemon = true) { door() } }

    private fun beacon() = JSONObject().put("findit", "1").put("id", id).put("name", name()).put("port", server.localPort).put("open", visible)
    private fun hello() = JSONObject().put("id", id).put("name", name()).put("version", version)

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
        if (h.has("again")) {
            val old = sessions.firstOrNull { !it.over && it.peerId == h.optString("id") && MessageDigest.isEqual(c.proof(it.secret, true), unhex(h.getString("again"))) }
            if (old == null) { c.send(JSONObject().put("no", "not known")); return c.close() }
            c.send(hello().put("again", hex(c.proof(old.secret, false))))
            return old.resume(c)
        }
        if (!visible || sessions.count { !it.over } >= 8) { c.send(JSONObject().put("no", "Nearby devices isn't open there")); return c.close() }
        c.send(hello().put("has", has()))
        add(Session(this, c, called = false, h, s.inetAddress, 0))
    }

    /** The two devices are connected once. If both have called at the same time, both keep the call of the one with the lower id. */
    @Synchronized
    private fun add(s: Session) {
        val old = sessions.firstOrNull { !it.over && it.peerId == s.peerId }
        sessions.add(s)
        if (old != null) {
            // The same way round, or in the middle of something: the other side has begun afresh.
            val keepNew = old.called == s.called || old.busy || s.called == (id < s.peerId)
            (if (keepNew) old else s).close()
        }
        changed()
    }

    internal fun over(s: Session) = thread(isDaemon = true) { Thread.sleep(60_000); sessions.remove(s); changed() }.let { }

    /** Forgets one that is over. */
    fun forget(s: Session) { sessions.remove(s); changed() }

    private fun dial(address: InetAddress, port: Int): Socket {
        val link = links().firstOrNull { it.covers(address) }
        val s = Socket()
        try {
            link?.bindTcp?.invoke(s)
            s.connect(InetSocketAddress(address, port), DIAL_MS)
            s.soTimeout = SHAKE_MS
            return s
        } catch (e: Exception) {
            s.close()
            throw if (e is IOException) e else IOException(e)
        }
    }

    /** Takes a second or so. */
    fun connect(p: Peer): Session = connect(p.address, p.port)

    fun connect(address: InetAddress, port: Int = PORT): Session {
        val s = dial(address, port)
        try {
            val c = Channel.open(s, caller = true, random)
            c.send(hello().put("has", has()))
            val h = c.receive(Channel.MOST_HELLO).json ?: throw IOException("an unknown message")
            if (h.has("no")) throw IOException(Finder.tidyName(h.getString("no")))
            return Session(this, c, called = true, h, address, port).also(::add)
        } catch (e: IOException) {
            s.close()
            throw e
        } catch (e: JSONException) {
            s.close()
            throw IOException("an unknown message")
        }
    }

    /** Until it is back or no longer wanted. */
    internal fun callAgain(old: Session) = thread(name = "nearby-again", isDaemon = true) {
        while (!old.over && old.lost && !closed) {
            val now = finder.peer(old.peerId)
            for ((address, port) in listOfNotNull(now?.let { it.address to it.port }, old.address to old.port).distinct()) {
                var s: Socket? = null
                try {
                    s = dial(address, port)
                    val c = Channel.open(s, caller = true, random)
                    c.send(hello().put("again", hex(c.proof(old.secret, true))))
                    val h = c.receive(Channel.MOST_HELLO).json ?: throw IOException()
                    if (h.has("no")) {
                        // FindIt was started afresh over there: it knows nothing of this any more.
                        c.close()
                        if (MISSES_BEFORE_END <= ++old.refused) old.close("${old.name} has lost its place. Send it again: it carries on where it stopped.")
                        continue
                    }
                    if (!MessageDigest.isEqual(c.proof(old.secret, false), unhex(h.getString("again")))) throw IOException()
                    old.refused = 0
                    old.resume(c)
                    return@thread
                } catch (e: IOException) { s?.close() } catch (e: JSONException) { s?.close() }
            }
            Thread.sleep(1_500)
        }
    }.let { }

    override fun close() {
        closed = true
        sessions.forEach { it.close() }
        finder.close()
        try { server.close() } catch (e: IOException) { }
    }

    companion object {
        const val PORT = 47632
        private const val DIAL_MS = 4_000
        private const val SHAKE_MS = 8_000
        private const val MISSES_BEFORE_END = 3
        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        private fun unhex(s: String): ByteArray = if (s.length != 64) throw IOException("an unknown message") else try { ByteArray(32) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() } } catch (e: NumberFormatException) { throw IOException("an unknown message") }
    }
}
