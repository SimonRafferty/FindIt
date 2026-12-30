package uk.co.findit.satnav.nearby

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * A network that this device is on. [gateway]: the device whose hotspot it is, if it isn't this one's own. [bind] ties a socket to it:
 * on a Wi-Fi without internet Android would send everything by mobile data otherwise.
 */
class Link(val address: Inet4Address, val prefix: Int, val gateway: Inet4Address?, val bindUdp: (DatagramSocket) -> Unit = {}, val bindTcp: (Socket) -> Unit = {}) {
    private val mask = if (prefix <= 0) 0 else -1 shl (32 - prefix)
    fun covers(a: InetAddress) = a is Inet4Address && number(a) and mask == number(address) and mask
    val broadcast: InetAddress get() = address(number(address) or mask.inv())
    /** The addresses around this one: all of a hotspot's, and 254 at the most. */
    fun around(): List<InetAddress> {
        val base = number(address) and (if (prefix < 24) -256 else mask)
        val last = if (prefix < 24) 255 else mask.inv()
        return (1 until last).map { base + it }.filter { it != number(address) }.map(::address)
    }

    companion object {
        private fun number(a: Inet4Address) = java.nio.ByteBuffer.wrap(a.address).int
        private fun address(n: Int): InetAddress = InetAddress.getByAddress(java.nio.ByteBuffer.allocate(4).putInt(n).array())

        /** Those the system lists itself, without the mobile network and VPNs. Of these the gateway isn't known. */
        fun ofThisDevice(): List<Link> = try {
            NetworkInterface.getNetworkInterfaces().toList().filter { i -> i.isUp && !i.isLoopback && !i.isPointToPoint && OTHERS.none { i.name.startsWith(it) } }
                .flatMap { it.interfaceAddresses }.mapNotNull { a -> (a.address as? Inet4Address)?.takeIf { it.isSiteLocalAddress }?.let { Link(it, a.networkPrefixLength.toInt(), null) } }
        } catch (e: IOException) { emptyList() } catch (e: NullPointerException) { emptyList() }

        private val OTHERS = listOf("rmnet", "ccmni", "pdp", "tun", "ppp", "clat", "v4-", "dummy")
    }
}

/** Another FindIt within reach. [offering]: it has something to send. [busy]: somebody is receiving it just now. */
class Peer(val id: String, val name: String, val address: InetAddress, val port: Int, val offering: Boolean, val busy: Boolean, internal val seen: Long = System.nanoTime())

/**
 * Finds other FindIts without any help from Android or Google: small packets to everybody on the network, to the hotspot's own device,
 * and now and then to each address around, as some hotspots don't pass on the first kind. Whoever hears one answers.
 */
internal class Finder(private val links: () -> List<Link>, private val me: String, private val beacon: () -> JSONObject, private val port: Int, private val changed: () -> Unit) : Closeable {
    private val found = ConcurrentHashMap<String, Peer>()
    @Volatile private var closed = false
    private val ear: DatagramSocket? = try {
        DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(this@Finder.port)) }
    } catch (e: IOException) { null }

    /** Names of devices whose FindIt is too old for this one, and when they were last heard. */
    private val old = ConcurrentHashMap<String, Long>()

    val peers: List<Peer> get() = found.values.filter { System.nanoTime() - it.seen < LASTS_NS }.sortedBy { it.id }
    val outdated: List<String> get() = old.filterValues { System.nanoTime() - it < LASTS_NS }.keys.sorted()
    fun peer(id: String): Peer? = found[id]

    init {
        if (ear != null) thread(name = "nearby-ear", isDaemon = true) { listen(ear) }
        thread(name = "nearby-call", isDaemon = true) { call() }
    }

    /** Also used for one whose address was typed in. */
    fun add(said: JSONObject, from: InetAddress) {
        val id = said.optString("id")
        val port = said.optInt("port")
        if (id.length !in 8..64 || port !in 1..65535 || id == me) return
        if (said.optString("findit") != KIND) {
            if (said.has("findit") && old.size < 20) { old[tidyName(said.optString("name"))] = System.nanoTime(); changed() }
            return
        }
        // Bounded: anybody on the network can make some up.
        if (found.size >= 50 && !found.containsKey(id)) return
        found[id] = Peer(id, tidyName(said.optString("name")), from, port, said.optBoolean("offering"), said.optBoolean("busy"))
        changed()
    }

    private fun listen(ear: DatagramSocket) {
        val packet = DatagramPacket(ByteArray(1024), 1024)
        while (!closed) try {
            packet.length = 1024
            ear.receive(packet)
            val said = Channel.json(String(packet.data, 0, packet.length))
            val from = packet.address
            add(said, from)
            if (said.optBoolean("ask") && said.optString("id") != me) links().firstOrNull { it.covers(from) }?.let { say(it, listOf(from), ask = false) }
        } catch (e: IOException) {
            if (!closed) pause(200)
        } catch (e: RuntimeException) { }
    }

    private fun call() {
        var round = 0
        while (!closed) {
            for (l in links()) say(l, listOfNotNull(l.broadcast, l.gateway) + if (round % 5 == 1) l.around() else emptyList(), ask = true)
            if (found.values.any { System.nanoTime() - it.seen > LASTS_NS }) changed()
            round++
            pause(2_000)
        }
    }

    /** Something is different here: all are told at once, twice in case one is lost. Takes a moment; also works just before [close]. */
    fun shout() {
        repeat(2) { for (l in links()) say(l, listOfNotNull(l.broadcast, l.gateway) + peers.map { it.address }.filter(l::covers), ask = false) }
    }

    private fun say(l: Link, to: List<InetAddress>, ask: Boolean) {
        try {
            DatagramSocket(null).use { s ->
                s.broadcast = true
                l.bindUdp(s)
                val b = beacon().put("ask", ask).toString().toByteArray()
                for (a in to) try { s.send(DatagramPacket(b, b.size, a, port)) } catch (e: IOException) { }
            }
        } catch (e: IOException) { } catch (e: RuntimeException) { }
    }

    private fun pause(ms: Long) = try { Thread.sleep(ms) } catch (e: InterruptedException) { }

    override fun close() {
        closed = true
        ear?.close()
    }

    companion object {
        private const val LASTS_NS = 12_000_000_000L
        /** What fits together. FindIt up to 0.24 said "1". */
        const val KIND = "2"
        /** It comes from a stranger and is shown on the screen. */
        fun tidyName(s: String) = s.filter { !it.isISOControl() && it.category !in setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR) }.trim().take(30).ifEmpty { "FindIt" }
    }
}
