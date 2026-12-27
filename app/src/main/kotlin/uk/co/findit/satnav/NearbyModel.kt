package uk.co.findit.satnav

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings.Global
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.nearby.Goods
import uk.co.findit.satnav.nearby.Link
import uk.co.findit.satnav.nearby.MapsForSending
import uk.co.findit.satnav.nearby.Nearby
import uk.co.findit.satnav.nearby.Offer
import uk.co.findit.satnav.nearby.OtherVersion
import uk.co.findit.satnav.nearby.Peer
import uk.co.findit.satnav.nearby.Session
import uk.co.findit.satnav.online.DeviceCopy
import uk.co.findit.satnav.trails.Limits
import uk.co.findit.satnav.trails.Parcel

/**
 * The page Nearby devices: maps, lanes, keys and favourites straight from one FindIt to another, by Wi-Fi or a hotspot, with no
 * internet and no files.
 */
class NearbyModel(
    private val context: Context, private val scope: CoroutineScope, private val data: MapData, private val online: OnlineModel, private val planning: PlanningModel,
    private val nowMs: () -> Long, private val receiver: Receiver,
) {
    /** Does something with what has come. Called on the main thread. */
    interface Receiver {
        /** Null, or why map data can't be taken in now. */
        fun mapsBlocked(): String?
        fun maps(from: Session)
        fun lanes(name: String, bytes: ByteArray)
        fun copy(file: ByteArray, code: String)
    }

    /** One connection, as the page shows it. */
    class Shown(
        val session: Session, val name: String, val number: String, val state: Session.State, val lost: Boolean, val offered: List<String>, val offersKeys: Boolean,
        val done: Long, val total: Long, val doing: String, val result: Pair<Boolean, String>?, val ended: String?,
    )

    var open by mutableStateOf(false)
        private set
    var peers by mutableStateOf(emptyList<Peer>())
        private set
    var shown by mutableStateOf<Shown?>(null)
        private set
    /** Calling the device of this name. */
    var calling by mutableStateOf<String?>(null)
        private set
    var note by mutableStateOf<String?>(null)
        private set
    /** This device's own addresses, to be typed in on the other if the two don't find each other. */
    var addresses by mutableStateOf(emptyList<String>())
        private set

    // What to send.
    var parts by mutableStateOf(emptySet<DataPart>())
        private set
    var withKeys by mutableStateOf(false)
        private set
    var withFavourites by mutableStateOf(false)
        private set
    /** Lanes or a tour, picked in My trails. */
    var parcels by mutableStateOf(emptyList<Parcel>())
        private set
    var hasKeys by mutableStateOf(false)
        private set
    val hasFavourites: Boolean get() = planning.favourites.any { it.place != null }
    var sizes by mutableStateOf(emptyMap<DataPart, Long>())
        private set

    private val prefs = context.getSharedPreferences("nearby", Context.MODE_PRIVATE)
    /** How others see this device. */
    var name by mutableStateOf(prefs.getString("name", null) ?: usualName())
        private set
    private val sending = MapsForSending(File(context.filesDir, "map-sums.json"))
    private var nearby: Nearby? = null
    private var chosen: Session? = null
    private val stale = AtomicBoolean()
    private val wifi = Wifi(context)

    private fun usualName() = Global.getString(context.contentResolver, Global.DEVICE_NAME)?.ifBlank { null } ?: "${Build.MANUFACTURER} ${Build.MODEL}"

    fun rename(new: String) {
        name = new.trim().take(30).ifEmpty { usualName() }
        prefs.edit().putString("name", name).apply()
    }

    fun begin(lanes: List<Parcel> = emptyList()) {
        open = true
        note = null
        parcels = lanes
        withKeys = false
        withFavourites = false
        parts = emptySet()
        scope.launch {
            hasKeys = online.keysToCopy().isNotEmpty()
            sizes = withContext(Dispatchers.IO) { data.installed.mapValues { (_, i) -> i.folder.walk().filter { it.isFile }.sumOf { it.length() } } }
        }
        val n = nearby
        if (n != null) {
            n.visible = true
            preset()
            return refresh()
        }
        wifi.start()
        nearby = Nearby(wifi::links, { name }, BuildConfig.VERSION_NAME, { MapsForSending.has(builds()) }) { if (!stale.getAndSet(true)) scope.launch { refresh() } }
        // Devices go out of reach and the Wi-Fi changes without a word.
        val mine = nearby
        scope.launch { while (nearby === mine) { refresh(); delay(2_000) } }
    }

    /** The page is closed. What has been agreed to goes on. */
    fun end() {
        open = false
        parcels = emptyList()
        withKeys = false
        val n = nearby ?: return
        n.visible = false
        if (!n.busy) shut()
    }

    private fun shut() {
        val n = nearby ?: return
        nearby = null
        chosen = null
        shown = null
        peers = emptyList()
        scope.launch(Dispatchers.IO) { n.close() }
        wifi.stop()
        NearbyService.stop(context)
        serving = false
    }

    private fun builds() = data.installed.entries.associate { (part, i) -> part.key to i.build }
    private var serving = false

    private fun refresh() {
        stale.set(false)
        val n = nearby ?: return
        peers = n.peers
        addresses = wifi.links().map { it.address.hostAddress.orEmpty() }.distinct()
        // Somebody has called, and nothing else is going on.
        val c = chosen
        val live = n.all.filter { !it.over && !it.lost && it !== c }
        if (c == null) live.firstOrNull()?.let(::choose)
        // The same device has connected again: both had called, or FindIt was started afresh there.
        else if (c.over) live.firstOrNull { it.peerId == c.peerId || it.name == c.name }?.let(::choose)
        else if (c.lost) live.firstOrNull { it.name == c.name }?.let { new -> c.close(); choose(new) }
        shown = chosen?.let { s ->
            val offered = s.offered
            Shown(s, s.name, s.number, s.state, s.lost, offered?.let(::words).orEmpty(), offered?.has("copy") == true, s.done, s.total, s.doing, s.result, s.ended)
        }
        if (n.awake != serving) serving = if (n.awake) NearbyService.start(context) else { NearbyService.stop(context); false }
        if (!open && !n.busy) shut()
    }

    private fun choose(s: Session) {
        chosen = s
        preset()
    }

    /** To begin with what the other one lacks is ticked, unless lanes were picked. */
    private fun preset() {
        val s = chosen ?: return
        val new = MapsForSending.newFor(s.theirs, builds())
        parts = if (parcels.isNotEmpty() || !TrailsModel.SHARE_APP) emptySet() else DataPart.entries.filter { it.key in new }.toSet()
    }

    /** Has the other device the same of this, or newer? */
    fun upToDate(part: DataPart): Boolean = chosen?.let { s -> data.installed[part]?.let { part.key !in MapsForSending.newFor(s.theirs, mapOf(part.key to it.build)) } } ?: true

    fun call(p: Peer) = call(p.name) { it.connect(p) }

    fun call(typed: String) {
        val numbers = typed.trim().split('.').map { it.toIntOrNull() }
        if (numbers.size != 4 || numbers.any { it == null || it !in 0..255 }) { note = "That isn't an address. It looks like 192.168.43.1"; return }
        val address = InetAddress.getByAddress(ByteArray(4) { numbers[it]!!.toByte() })
        if (!address.isSiteLocalAddress) { note = "That address isn't on a Wi-Fi or hotspot"; return }
        call(typed.trim()) { it.connect(address) }
    }

    private fun call(who: String, how: (Nearby) -> Session) {
        val n = nearby ?: return
        if (calling != null) return
        calling = who
        note = null
        scope.launch {
            try {
                val s = withContext(Dispatchers.IO) { how(n) }
                if (nearby === n && !s.over) choose(s)
            } catch (e: OtherVersion) {
                note = "The two devices have versions of FindIt that don't fit together. Bring both up to date."
            } catch (e: Exception) {
                Log.w("FindIt", "Nearby: no connection", e)
                note = "Couldn't connect to $who. Is Nearby devices open there, and are both on the same Wi-Fi or hotspot?"
            }
            calling = null
            refresh()
        }
    }

    fun toggle(p: DataPart) { parts = if (p in parts) parts - p else parts + p }
    fun toggleKeys() { withKeys = !withKeys }
    fun toggleFavourites() { withFavourites = !withFavourites }
    fun dropLanes() { parcels = emptyList() }
    val installed: Set<DataPart> get() = data.installed.keys
    val nothing: Boolean get() = parts.isEmpty() && !withKeys && !withFavourites && parcels.isEmpty()

    /** Pressed after the numbers were compared: from here on what goes, goes to that device only. */
    fun send() {
        val s = chosen ?: return
        if (nothing || s.state != Session.State.OPEN) return
        val maps = parts.sorted().mapNotNull { p -> data.installed[p]?.let { MapsForSending.Part(p.key, it.build, it.folder) } }
        val lanes = parcels
        val keys = withKeys
        val favourites = withFavourites
        val bytes = sizes
        scope.launch {
            try {
                val goods = HashMap<String, Goods>()
                val about = JSONObject()
                if (maps.isNotEmpty()) about.put("maps", JSONArray(maps.map { m -> JSONObject().put("id", m.id).put("build", m.build).put("bytes", bytes[DataPart.entries.first { it.key == m.id }] ?: 0) }))
                if (lanes.isNotEmpty()) about.put("lanes", JSONArray(lanes.mapIndexed { i, p ->
                    val b = withContext(Dispatchers.IO) { java.io.ByteArrayOutputStream().also(p.write).toByteArray() }
                    goods["lanes$i"] = Goods.of(b)
                    JSONObject().put("title", p.title).put("name", p.fileName).put("bytes", b.size)
                }))
                if (keys || favourites) {
                    val inside = DeviceCopy.Contents(if (keys) online.keysToCopy() else emptyMap(), if (favourites) planning.favourites else null)
                    val code = DeviceCopy.newCode()
                    // Its code goes with it: this connection is what keeps others out.
                    val b = code.toByteArray() + withContext(Dispatchers.Default) { DeviceCopy.write(inside, code, nowMs()) }
                    goods["copy"] = Goods.of(b)
                    about.put("copy", JSONObject().put("bytes", b.size).put("keys", keys).put("favourites", favourites))
                }
                s.offer(Offer(about, goods, if (maps.isEmpty()) null else { p -> sending.make(maps, p) }))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w("FindIt", "Nearby: ${e.javaClass.simpleName}")
                note = "This couldn't be sent"
            }
            refresh()
        }
    }

    fun mapsBlocked() = receiver.mapsBlocked()

    /** What is offered, in words. It comes from the other device. */
    private fun words(o: JSONObject): List<String> {
        val out = ArrayList<String>()
        try {
            o.optJSONArray("maps")?.let { a ->
                for (i in 0 until minOf(a.length(), 20)) {
                    val m = a.getJSONObject(i)
                    val part = DataPart.entries.firstOrNull { it.key == m.getString("id") } ?: continue
                    out.add("${part.title}, ${uk.co.findit.satnav.core.BuildLabel.words(m.getString("build").take(30))}, ${uk.co.findit.satnav.ui.size(m.getLong("bytes"))}")
                }
            }
            o.optJSONArray("lanes")?.let { a -> for (i in 0 until minOf(a.length(), 20)) out.add("Lanes: " + uk.co.findit.satnav.trails.SafeText.fileName(a.getJSONObject(i).getString("title")).take(60)) }
            o.optJSONObject("copy")?.let { c -> out.add(listOfNotNull("API keys".takeIf { c.optBoolean("keys") }, "favourites".takeIf { c.optBoolean("favourites") }).joinToString(" and ").replaceFirstChar { it.uppercase() }) }
        } catch (e: org.json.JSONException) { }
        return out
    }

    fun answer(yes: Boolean) {
        val s = chosen ?: return
        val o = s.offered ?: return
        if (s.state != Session.State.ASKED) return
        if (!yes) { s.answer(false); return refresh() }
        val maps = o.has("maps")
        if (maps) receiver.mapsBlocked()?.let { note = it; return }
        note = null
        s.answer(true)
        refresh()
        scope.launch {
            try {
                o.optJSONArray("lanes")?.let { a ->
                    for (i in 0 until minOf(a.length(), 20)) {
                        val l = a.getJSONObject(i)
                        val b = withContext(Dispatchers.IO) { s.fetch("lanes$i", l.getLong("bytes"), Limits.FILE_BYTES.toInt()) }
                        receiver.lanes(l.optString("name").take(120), b)
                    }
                }
                o.optJSONObject("copy")?.let { c ->
                    val b = withContext(Dispatchers.IO) { s.fetch("copy", c.getLong("bytes"), DeviceCopy.MOST_BYTES + DeviceCopy.CODE_LENGTH) }
                    if (b.size <= DeviceCopy.CODE_LENGTH) throw IOException("it is damaged")
                    receiver.copy(b.copyOfRange(DeviceCopy.CODE_LENGTH, b.size), String(b, 0, DeviceCopy.CODE_LENGTH, Charsets.US_ASCII))
                }
                // Last: it takes longest, and reports for itself.
                if (maps) receiver.maps(s) else s.finish(true, "Received on $name")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w("FindIt", "Nearby: ${e.javaClass.simpleName}")
                note = "It didn't arrive: ${e.message}"
                s.finish(false, "It didn't arrive")
            }
            refresh()
        }
    }

    /** Ends the connection, and with it whatever is under way. What has arrived of map data is kept. */
    fun hangUp() {
        val s = chosen ?: return
        s.close()
        nearby?.forget(s)
        chosen = null
        note = null
        refresh()
    }
}

/** The networks that another device could be on: a Wi-Fi this device has joined, and its own hotspot. */
private class Wifi(private val context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val joined = ConcurrentHashMap<Network, Link>()
    private var asked = false
    private var heard: WifiManager.MulticastLock? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, p: android.net.LinkProperties) {
            val own = p.linkAddresses.firstOrNull { it.address is Inet4Address }
            if (own == null) { joined.remove(network); return }
            val gateway = p.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address && !it.gateway!!.isAnyLocalAddress }?.gateway as? Inet4Address
            joined[network] = Link(own.address as Inet4Address, own.prefixLength, gateway, { network.bindSocket(it) }, { network.bindSocket(it) })
        }

        override fun onLost(network: Network) { joined.remove(network) }
    }

    fun start() {
        // Without asking for internet: a hotspot on a trail has none, and Android would use mobile data instead of it.
        val wanted = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        asked = try {
            manager.requestNetwork(wanted, callback)
            true
        } catch (e: RuntimeException) {
            Log.w("FindIt", "Nearby: Wi-Fi can't be asked for", e)
            runCatching { manager.registerNetworkCallback(wanted, callback) }.isSuccess
        }
        // Otherwise many devices drop what is meant for everybody. Finding works without it, only slower.
        heard = runCatching { context.applicationContext.getSystemService(WifiManager::class.java).createMulticastLock("FindIt:nearby").apply { setReferenceCounted(false); acquire() } }.getOrNull()
    }

    fun stop() {
        if (asked) runCatching { manager.unregisterNetworkCallback(callback) }
        asked = false
        joined.clear()
        runCatching { heard?.release() }
        heard = null
    }

    fun links(): List<Link> {
        val wifi = joined.values.toList()
        return wifi + Link.ofThisDevice().filter { l -> wifi.none { it.address == l.address } }
    }
}
