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
import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.BuildLabel
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.core.Favourite
import uk.co.findit.satnav.core.PackageManifest
import uk.co.findit.satnav.nearby.Goods
import uk.co.findit.satnav.nearby.Host
import uk.co.findit.satnav.nearby.Link
import uk.co.findit.satnav.nearby.MapsForSending
import uk.co.findit.satnav.nearby.Nearby
import uk.co.findit.satnav.nearby.Offer
import uk.co.findit.satnav.nearby.Step
import uk.co.findit.satnav.nearby.Stopped
import uk.co.findit.satnav.online.DeviceCopy
import uk.co.findit.satnav.online.KeyName
import uk.co.findit.satnav.online.KeyProvider
import uk.co.findit.satnav.online.Secret
import uk.co.findit.satnav.trails.Limits
import uk.co.findit.satnav.trails.Parcel
import uk.co.findit.satnav.ui.size

/**
 * The page Nearby devices: map data, lanes, keys and favourites straight from one FindIt to others, by Wi-Fi or a hotspot, with no
 * internet and no files. One device sends: it offers what is ticked there to the whole Wi-Fi. The others tick
 * what they want of it and import that in one go. Main thread only, except where it says so.
 */
class NearbyModel(
    private val context: Context, private val scope: CoroutineScope, private val data: MapData, private val online: OnlineModel, private val planning: PlanningModel,
    private val nowMs: () -> Long, private val receiver: Receiver,
) {
    /** The rest of the app. */
    interface Receiver {
        /** Null, or why map data can't be taken in now. */
        fun mapsBlocked(): String?
        /** Runs it as the one import that there may be at a time. */
        fun run(work: suspend CoroutineScope.() -> Unit): Job
        /** Map data may only be missing for a while when nothing needs it. From any thread. */
        fun mayRelease(): Boolean
        /** A part has changed, or gone. Blocks; not on the main thread. */
        fun switched(part: DataPart)
        /** How much of it is new here, in words; null: nothing. */
        suspend fun newLanes(name: String, bytes: ByteArray): String?
        /** Takes them in. What came of it, in words; throws if nothing did. */
        suspend fun lanes(name: String, bytes: ByteArray): String
        fun today(): LocalDate
    }

    enum class Mode { SEND, RECEIVE }

    /** Something to be ticked. [ticked] null: there is no box, as there is nothing to be had. */
    class Row(val id: String, val title: String, val note: String, val ticked: Boolean?)

    /** A device that receives from this one. */
    class Taker(val name: String, val steps: List<Step>, val lost: Boolean, val ended: String?)

    var open by mutableStateOf(false)
        private set
    var mode by mutableStateOf<Mode?>(null)
        private set
    /** Another device that offers something: this one can't send then. */
    var sender by mutableStateOf<String?>(null)
        private set
    /** Devices whose FindIt is too old for this. */
    var outdated by mutableStateOf(emptyList<String>())
        private set
    /** What has just happened, or why something can't. */
    var note by mutableStateOf<String?>(null)
        private set
    /** This device's own addresses, to be typed in on the other if the two don't find each other. */
    var addresses by mutableStateOf(emptyList<String>())
        private set

    private val prefs = context.getSharedPreferences("nearby", Context.MODE_PRIVATE)
    /** How others see this device. */
    var name by mutableStateOf(prefs.getString("name", null) ?: usualName())
        private set
    private val id = prefs.getString("id", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("id", it).apply() }
    private var nearby: Nearby? = null
    private val stale = AtomicBoolean()
    private val wifi = Wifi(context)
    private var serving = false

    private fun usualName() = Global.getString(context.contentResolver, Global.DEVICE_NAME)?.ifBlank { null } ?: "${Build.MANUFACTURER} ${Build.MODEL}"

    fun rename(new: String) {
        name = new.trim().take(30).ifEmpty { usualName() }
        prefs.edit().putString("name", name).apply()
    }

    /** With [lanes], which were picked in My trails, it sends at once. */
    fun begin(lanes: List<Parcel> = emptyList()) {
        open = true
        note = null
        start()
        if (lanes.isNotEmpty()) {
            parcel = lanes.first()
            val before = mode == Mode.SEND
            send()
            if (mode == Mode.SEND) {
                if (!before) ticks = emptySet()
                ticks = ticks + LANES
                offer()
            }
        }
    }

    /** After a start of FindIt: an import that was broken off goes on when its sender is there. */
    fun resume() {
        if (unfinished != null) start()
    }

    private fun start() {
        if (unfinished != null) mode = Mode.RECEIVE
        if (nearby != null) return refresh()
        wifi.start()
        val n = Nearby(wifi::links, { name }, id) { if (!stale.getAndSet(true)) scope.launch { refresh() } }
        nearby = n
        // Devices go out of reach and the Wi-Fi changes without a word.
        scope.launch { while (nearby === n) { refresh(); delay(2_000) } }
    }

    /** The page is closed. What is under way goes on. */
    fun end() {
        open = false
        if (nearby != null && !busy) shut()
    }

    private val busy: Boolean get() = nearby?.sending == true || receiving || unfinished != null

    private fun shut() {
        val n = nearby ?: return
        nearby = null
        leave()
        mode = null
        takers = emptyList()
        parcel = null
        sender = null
        scope.launch(Dispatchers.IO) { n.close() }
        wifi.stop()
        NearbyService.stop(context)
        serving = false
    }

    private fun refresh() {
        stale.set(false)
        val n = nearby ?: return
        addresses = wifi.links().map { it.address.hostAddress.orEmpty() }.distinct()
        outdated = n.outdated
        sender = n.peers.firstOrNull { it.offering }?.name
        if (mode == Mode.SEND) {
            n.rival?.let { r ->
                stopOffering()
                note = "${r.name} is sending already. Only one device can send at a time."
            }
        }
        takers = n.guests.map { Taker(it.name, it.steps, it.lost, it.ended) }
        if (mode == Mode.RECEIVE) seek(n)
        val going = n.sending || receiving
        if (going != serving) serving = if (going) NearbyService.start(context) else { NearbyService.stop(context); false }
        if (!open && !busy) shut()
    }

    // ---- sending ----

    /** What there is to send. */
    var rows by mutableStateOf(emptyList<Row>())
        private set
    var takers by mutableStateOf(emptyList<Taker>())
        private set
    /** Lanes or a tour, picked in My trails. */
    private var parcel: Parcel? = null
    private var ticks = emptySet<String>()
    private var keys: Map<KeyProvider, Map<KeyName, Secret>> = emptyMap()
    private var sizes = emptyMap<DataPart, Long>()
    private var offering: Job? = null
    private val sums = MapsForSending(File(context.filesDir, "map-sums.json"))

    fun send() {
        if (receiving || unfinished != null || mode == Mode.SEND) return
        note = null
        sender?.let { note = "$it is sending already. Only one device can send at a time."; return }
        leave()
        nearby?.tidy()
        mode = Mode.SEND
        ticks = data.installed.keys.map { it.key }.toSet()
        offer()
    }

    fun tick(id: String) {
        if (mode == Mode.SEND) {
            ticks = if (id in ticks) ticks - id else ticks + id
            offer()
        } else if (!receiving) {
            chosen = if (id in chosen) chosen - id else chosen + id
            show()
        }
    }

    /** Whoever is receiving something gets what was chosen there; from now on others see this. */
    private fun offer() {
        showRows()
        offering?.cancel()
        offering = scope.launch {
            try {
                keys = online.keysToCopy()
                sizes = withContext(Dispatchers.IO) { data.installed.keys.associateWith { data.installer.sizeInstalled(it) } }
                showRows()
                val o = withContext(Dispatchers.Default) { made(ticks) }
                if (mode == Mode.SEND) nearby?.offer(o)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w("FindIt", "Nearby: ${e.javaClass.simpleName}")
                note = "This can't be sent"
            }
        }
    }

    private fun showRows() {
        val maps = DataPart.entries.mapNotNull { p -> data.installed[p]?.let { i -> Row(p.key, p.title, listOfNotNull(BuildLabel.words(i.build), sizes[p]?.let(::size)).joinToString(", "), p.key in ticks) } }
        val lanes = Row(LANES, "Lanes and tours", parcel?.title ?: "Touch to choose them in My trails", parcel != null && LANES in ticks)
        val own = listOfNotNull(
            Row(KEYS, "API keys", keys.keys.joinToString { it.title }.ifEmpty { "None on this device" }, (KEYS in ticks).takeIf { keys.isNotEmpty() }),
            Row(FAVOURITES, "Favourites", planning.favourites.filter { it.place != null }.joinToString { it.name }.ifEmpty { "None on this device" }, (FAVOURITES in ticks).takeIf { planning.favourites.any { it.place != null } }),
        )
        rows = maps + lanes + own
    }

    /** True: lanes have to be picked first. */
    fun needsLanes(id: String) = id == LANES && parcel == null

    private fun made(ticks: Set<String>): Offer {
        val items = JSONArray()
        val goods = HashMap<String, Goods>()
        val maps = DataPart.entries.filter { it.key in ticks }.mapNotNull { p -> data.installed[p]?.let { p to it } }
        for ((p, i) in maps) items.put(JSONObject().put("id", p.key).put("build", i.build).put("bytes", data.installer.sizeInstalled(p)).put("sum", i.fingerprint))
        parcel?.takeIf { LANES in ticks }?.let { p ->
            val b = java.io.ByteArrayOutputStream().also(p.write).toByteArray()
            goods[LANES] = Goods.of(b)
            items.put(JSONObject().put("id", LANES).put("title", p.title).put("name", p.fileName).put("bytes", b.size))
        }
        // Its code goes with it: the connection is what keeps others out.
        fun copy(id: String, inside: DeviceCopy.Contents, about: JSONObject) {
            val code = DeviceCopy.newCode()
            val b = code.toByteArray() + DeviceCopy.write(inside, code, nowMs())
            goods[id] = Goods.of(b)
            items.put(about.put("id", id).put("bytes", b.size))
        }
        val k = keys
        if (KEYS in ticks && k.isNotEmpty()) copy(KEYS, DeviceCopy.Contents(k, null), JSONObject().put("sums", JSONObject(k.entries.associate { (p, v) -> p.name to sum(p, v) } as Map<*, *>)))
        val f = planning.favourites
        if (FAVOURITES in ticks && f.any { it.place != null }) copy(FAVOURITES, DeviceCopy.Contents(emptyMap(), f), JSONObject().put("sums", JSONArray(f.map(::sum))))
        return Offer(items, goods) { ids, progress ->
            // One after the other: what the first has worked out the next needn't.
            synchronized(sums) { sums.make(maps.filter { it.first.key in ids }.map { (p, i) -> MapsForSending.Part(p.key, i.build, i.folder) }, progress) }
        }
    }

    // Only to tell whether the other device has the same.
    private fun sum(p: KeyProvider, k: Map<KeyName, Secret>) = digest(p.names.joinToString("\n") { "${it.id}=${k[it]?.reveal()}" })
    private fun sum(f: Favourite) = f.place?.let { digest("${f.name}|${it.name}|%.5f|%.5f".format(java.util.Locale.ROOT, it.at.lat, it.at.lon)) }.orEmpty()
    private fun digest(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    private fun stopOffering() {
        offering?.cancel()
        nearby?.stopSending()
        mode = null
    }

    // ---- receiving ----

    /** What the other device offers; null: not known yet. */
    var offered by mutableStateOf<List<Row>?>(null)
        private set
    /** The device it comes from; null: there is none. */
    var from by mutableStateOf<String?>(null)
        private set
    /** What is being imported, or was last. */
    var steps by mutableStateOf(emptyList<Step>())
        private set
    var receiving by mutableStateOf(false)
        private set
    var stopping by mutableStateOf(false)
        private set
    /** The connection is down, and is being made again. */
    var lost by mutableStateOf(false)
        private set
    /** Bytes that the sender has gone through to get its map data ready. */
    var preparing by mutableStateOf(0L)
        private set
    /** Favourites were taken in, and what was here before can come back. */
    var tookFavourites by mutableStateOf(false)
        private set
    /** An import that isn't finished, also from before a restart. */
    var unfinished by mutableStateOf(read())
        private set

    /** [ids]: what is still to come. */
    class Unfinished(val job: String, val peer: String, val name: String, val ids: List<String>)

    private class Offered(val id: String, val title: String, val note: String, val new: Boolean, val bytes: Long, val name: String, val asked: Boolean)

    private var host: Host? = null
    /** By its address: it isn't among those that were found. */
    private var typed = false
    private var chosen = emptySet<String>()
    private var list: List<Offered>? = null
    private var readFor: Any? = null
    private var reader: Job? = null
    private var importing: Job? = null

    fun receive() {
        if (mode == Mode.RECEIVE || nearby?.sending == true) return
        note = null
        if (mode == Mode.SEND) stopOffering()
        steps = emptyList()
        tookFavourites = false
        mode = Mode.RECEIVE
        refresh()
    }

    private fun leave() {
        host?.close()
        host = null
        typed = false
        reader?.cancel()
        readFor = null
        list = null
        offered = null
        from = null
        lost = false
    }

    /** Finds the device that offers something, and keeps what is shown of it up to date. */
    private fun seek(n: Nearby) {
        val waiting = unfinished
        val there = n.peers.filter { it.offering }
        if (!receiving) {
            val h = host
            if (h != null && (h.ended != null || !typed && there.none { it.id == h.id })) leave()
            if (host == null) {
                val p = if (waiting != null) there.firstOrNull { it.id == waiting.peer } else there.firstOrNull()
                if (p != null) {
                    host = n.look(p)
                    if (waiting != null) return import(waiting)
                }
            }
        }
        val h = host ?: return
        from = h.name
        lost = !h.connected
        preparing = h.preparing
        if (h.misfit) note = OTHER_VERSION
        if (receiving) return
        val offer = h.offer
        if (offer == null) {
            readFor = null
            list = null
            offered = null
            return
        }
        val key = listOf(offer.toString(), data.installed.values.map { it.fingerprint }, planning.favourites, steps.size)
        if (key == readFor || reader?.isActive == true) return
        readFor = key
        reader = scope.launch {
            val all = (0 until minOf(offer.length(), 20)).mapNotNull { i ->
                try {
                    compared(h, offer.getJSONObject(i))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Stopped) {
                    return@launch
                } catch (e: Exception) { // it comes from another device
                    Log.w("FindIt", "Nearby: an odd offer: ${e.javaClass.simpleName}")
                    null
                }
            }
            if (host !== h) return@launch
            val before = list?.map { it.id }?.toSet().orEmpty()
            list = all
            // Once: afterwards the ticks are the user's.
            chosen = chosen.filter { it in before }.toSet() + all.filter { it.new && it.asked && it.id !in before }.map { it.id }
            show()
        }
    }

    private fun show() {
        offered = list?.map { Row(it.id, it.title, it.note, (it.id in chosen).takeIf { _ -> it.new }) }
    }

    val nothingChosen: Boolean get() = list?.none { it.new && it.id in chosen } != false

    /** One of the things on offer, against what is here. */
    private suspend fun compared(h: Host, o: JSONObject): Offered? {
        val id = o.getString("id")
        val bytes = o.getLong("bytes")
        fun it(title: String, note: String, new: Boolean, asked: Boolean = new) = Offered(id, title, note, new, bytes, o.optString("name").take(120), asked)
        DataPart.entries.firstOrNull { it.key == id }?.let { p ->
            val build = o.getString("build").take(30)
            val old = data.installed[p]
            val about = "${BuildLabel.words(build)}, ${size(bytes)}"
            if (old == null) return it(p.title, about, true)
            val age = BuildLabel.key(build).compareTo(BuildLabel.key(old.build))
            val same = old.fingerprint == o.optString("sum") || age == 0 && (p == DataPart.TRAILS || withContext(Dispatchers.IO) { data.installer.sizeInstalled(p) } == bytes)
            if (same) return it(p.title, "Already on this device", false)
            if (age < 0) return it(p.title, "Yours is newer: ${BuildLabel.words(old.build)}", false)
            return it(p.title, "$about. Replaces ${BuildLabel.words(old.build)}." + if (data.tight(p, bytes)) " Not enough room for both: yours is deleted first." else "", true)
        }
        return when (id) {
            LANES -> {
                val title = "Lanes: " + uk.co.findit.satnav.trails.SafeText.fileName(o.getString("title")).take(60)
                val b = withContext(Dispatchers.IO) { h.fetch(LANES, bytes, Limits.FILE_BYTES.toInt()) }
                val new = receiver.newLanes(o.optString("name").take(120), b)
                it(title, new ?: "Already on this device", new != null)
            }
            KEYS -> {
                val theirs = o.getJSONObject("sums")
                val mine = online.keysToCopy()
                val here = online.keysHere()
                val providers = KeyProvider.entries.filter { theirs.has(it.name) }
                val other = providers.filter { p -> mine[p]?.let { sum(p, it) } != theirs.getString(p.name) }
                val replaced = other.filter { it in here }
                it("API keys", if (other.isEmpty()) "Already on this device" else other.joinToString { it.title } + if (replaced.isEmpty()) "" else ". Replaces your own: ${replaced.joinToString { it.title }}.", other.isNotEmpty(), replaced.isEmpty() && other.isNotEmpty())
            }
            FAVOURITES -> {
                val theirs = o.getJSONArray("sums").let { a -> (0 until a.length()).map { a.getString(it) } }
                val other = planning.favourites.filterIndexed { i, f -> theirs.getOrNull(i).orEmpty().let { it.isNotEmpty() && it != sum(f) } }
                val replaced = other.filter { it.place != null }
                it("Favourites", if (other.isEmpty()) "Already on this device" else "${other.size} new or different" + if (replaced.isEmpty()) "" else ". Replaces your own: ${replaced.joinToString { it.name }}.", other.isNotEmpty(), replaced.isEmpty() && other.isNotEmpty())
            }
            else -> null // of a newer FindIt
        }
    }

    /** Everything that is ticked, in one go. */
    fun import() {
        val h = host ?: return
        val what = list?.filter { it.new && it.id in chosen }.orEmpty()
        val peer = h.id ?: return
        if (what.isEmpty() || receiving) return
        steps = what.map { Step(it.id, it.title, 0, it.bytes, Step.State.WAITING) }
        import(Unfinished(UUID.randomUUID().toString(), peer, h.name, what.map { it.id }))
    }

    private fun import(u: Unfinished) {
        val h = host ?: return
        if (receiving) return
        val parts = u.ids.mapNotNull { id -> DataPart.entries.firstOrNull { it.key == id } }.sorted()
        if (parts.isNotEmpty()) receiver.mapsBlocked()?.let {
            note = it
            if (unfinished != null) leave() // tried again a little later
            return
        }
        note = null
        keep(u)
        if (steps.none { it.id in u.ids }) steps = u.ids.map { id -> Step(id, title(id), 0, 0, Step.State.WAITING) }
        val order = u.ids.filter { id -> parts.none { it.key == id } } + parts.map { it.key }
        steps = steps.sortedBy { order.indexOf(it.id) }
        receiving = true
        lost = false
        h.take(u.job, u.ids.toSet())
        importing = receiver.run {
            reader?.join()
            val work = Work(h, u, steps, coroutineContext[Job]!!)
            try {
                withContext(Dispatchers.IO) { work.all(order, parts) }
                note = if (work.steps.all { it.state == Step.State.DONE }) "All imported" else "Not everything could be imported"
            } catch (e: Stopped) {
                note = h.ended ?: "Stopped"
            } catch (e: CancellationException) {
                note = "Stopped"
            } finally {
                // All of it, also when this has been cancelled: otherwise it would end on coming back from the storage.
                withContext(NonCancellable) {
                    // Whatever is only half here is of no use now.
                    withContext(Dispatchers.IO) { data.discard(parts.toSet()) }
                    keep(null)
                    steps = work.steps.map { s ->
                        val broken = s.state == Step.State.WAITING || s.state == Step.State.COMING
                        if (broken) Step(s.id, s.title, s.done, s.total, Step.State.FAILED, "Stopped." + work.missing(s.id)) else s
                    }
                    receiving = false
                    stopping = false
                    leave()
                    refresh()
                }
            }
        }
        refresh()
    }

    /** The import itself, away from the main thread. */
    private inner class Work(private val h: Host, private var left: Unfinished, @Volatile var steps: List<Step>, private val job: Job) {
        private val gone = HashSet<String>()
        private var shownAt = 0L
        private var toldAt = 0L

        fun missing(id: String) = when {
            DataPart.entries.none { it.key == id } || data.installed.keys.any { it.key == id } -> ""
            id in gone -> " The old one was deleted to make room, so there is none on this device now: import it again."
            else -> " There is none on this device now."
        }

        suspend fun all(order: List<String>, parts: List<DataPart>) {
            for (id in order) if (parts.none { it.key == id }) one(id) { small(id) }
            if (parts.isNotEmpty()) maps(parts)
            show(true)
            h.finish(steps)
        }

        private suspend fun one(id: String, work: suspend () -> String) {
            set(id, Step.State.COMING)
            try {
                val text = work()
                set(id, Step.State.DONE, text)
            } catch (e: Stopped) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                job.ensureActive()
                Log.w("FindIt", "Nearby: $id: ${e.javaClass.simpleName}")
                data.discard(DataPart.entries.filter { it.key == id }.toSet())
                set(id, Step.State.FAILED, (e.message ?: "It couldn't be taken in").replaceFirstChar { it.uppercase() } + "." + missing(id))
            }
            left = Unfinished(left.job, left.peer, left.name, left.ids - id)
            val now = left
            withContext(Dispatchers.Main) { keep(now) }
        }

        private suspend fun small(id: String): String {
            h.await()
            val o = h.offer?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.optString("id") == id } }
                ?: throw IOException("${h.name} doesn't offer it any more")
            val bytes = o.getLong("bytes")
            if (id == LANES) return receiver.lanes(o.optString("name").take(120), h.fetch(LANES, bytes, Limits.FILE_BYTES.toInt()))
            val b = h.fetch(id, bytes, DeviceCopy.MOST_BYTES + DeviceCopy.CODE_LENGTH)
            if (b.size <= DeviceCopy.CODE_LENGTH) throw IOException("it is damaged")
            val file = b.copyOfRange(DeviceCopy.CODE_LENGTH, b.size)
            // How the clock of the other device is set doesn't matter here.
            val inside = DeviceCopy.read(file, String(b, 0, DeviceCopy.CODE_LENGTH, Charsets.US_ASCII), DeviceCopy.madeMs(file) ?: nowMs())
            return withContext(Dispatchers.Main) {
                if (id == KEYS) {
                    val failed = inside.keys.filter { (p, k) -> !online.takeKeys(p, k) }.keys
                    if (failed.isNotEmpty()) throw IOException("these couldn't be stored: ${failed.joinToString { it.title }}. What was here before is still in use")
                } else {
                    if (!planning.takeFavourites(inside.favourites ?: throw IOException("it is damaged"))) throw IOException("the favourites couldn't be saved. Yours are as they were")
                    tookFavourites = planning.canUndoTake
                }
                ""
            }
        }

        private suspend fun maps(parts: List<DataPart>) {
            // A day or so for clocks that differ.
            val latest = receiver.today().plusDays(2)
            try {
                h.maps().use { source ->
                    val manifest = PackageManifest.parse(source.open(PackageManifest.FILE_NAME).use { it.readBytes().decodeToString() })
                    for (p in manifest.parts) resize(p.part.key, p.bytes)
                    for (part in parts) one(part.key) {
                        val p = manifest.parts.firstOrNull { it.part == part } ?: throw IOException("${h.name} doesn't have it any more")
                        if (BuildLabel.date(p.build)?.let { it <= latest } != true) throw IOException("it says it was made in the future. If it wasn't, this device's date is wrong")
                        data.receive(p, source, latest, { job.ensureActive() }, receiver::mayRelease, { what, done -> set(part.key, Step.State.COMING, if (what == part.title) "" else "Checking", done) }) { which ->
                            if (data.installed[which] == null) gone.add(which.key)
                            receiver.switched(which)
                        }
                        ""
                    }
                }
            } catch (e: Stopped) {
                throw e
            } catch (e: IOException) { // none of them could be begun
                for (part in parts) if (steps.first { it.id == part.key }.state == Step.State.WAITING) one(part.key) { throw e }
            }
        }

        private fun resize(id: String, total: Long) { steps = steps.map { if (it.id == id) Step(id, it.title, it.done, total, it.state, it.text) else it } }

        private fun set(id: String, state: Step.State, text: String = "", done: Long? = null) {
            val before = steps.first { it.id == id }
            steps = steps.map { if (it.id != id) it else Step(id, it.title, if (state == Step.State.DONE) it.total else done ?: it.done, it.total, state, text) }
            show(state != before.state || text != before.text)
        }

        /** Not for every block. */
        private fun show(atOnce: Boolean) {
            val t = System.nanoTime() / 1_000_000
            if (atOnce || t - shownAt > 300) {
                shownAt = t
                val now = steps
                scope.launch { if (receiving) this@NearbyModel.steps = now }
            }
            if (atOnce || t - toldAt > 1000) {
                toldAt = t
                h.report(steps)
            }
        }
    }

    private fun title(id: String) = DataPart.entries.firstOrNull { it.key == id }?.title ?: when (id) { LANES -> "Lanes and tours"; KEYS -> "API keys"; else -> "Favourites" }

    fun undoFavourites() {
        scope.launch {
            note = if (planning.undoTake()) "The favourites are as they were before" else "That couldn't be saved. Is the storage of this device full?"
            tookFavourites = false
        }
    }

    private fun keep(u: Unfinished?) {
        unfinished = u
        prefs.edit().putString("unfinished", u?.let { JSONObject().put("job", it.job).put("peer", it.peer).put("name", it.name).put("ids", JSONArray(it.ids)).toString() }).apply()
    }

    private fun read(): Unfinished? = try {
        prefs.getString("unfinished", null)?.let(::JSONObject)?.let { o -> Unfinished(o.getString("job"), o.getString("peer"), o.getString("name"), o.getJSONArray("ids").let { a -> (0 until a.length()).map { a.getString(it) } }) }
    } catch (e: JSONException) { null }

    // ---- both ----

    /** Ends everything that is under way, on both sides. The other device is told; what is only half there is deleted. */
    fun stopAll() {
        if (mode == Mode.SEND) {
            stopOffering()
            note = "Stopped"
        } else if (receiving) {
            stopping = true
            val h = host
            importing?.cancel()
            h?.close()
        } else unfinished?.let { u ->
            // It was only waiting for its sender.
            keep(null)
            steps = emptyList()
            note = "Stopped"
            leave()
            scope.launch(Dispatchers.IO) { data.discard(DataPart.entries.filter { it.key in u.ids }.toSet()) }
        }
        refresh()
    }

    /** By an address, where a Wi-Fi doesn't let devices find each other. */
    fun call(typedIn: String) {
        val n = nearby ?: return
        if (receiving) return
        val numbers = typedIn.trim().split('.').map { it.toIntOrNull() }
        if (numbers.size != 4 || numbers.any { it == null || it !in 0..255 }) { note = "That isn't an address. It looks like 192.168.43.1"; return }
        val address = InetAddress.getByAddress(ByteArray(4) { numbers[it]!!.toByte() })
        if (!address.isSiteLocalAddress) { note = "That address isn't on a Wi-Fi or hotspot"; return }
        note = null
        leave()
        typed = true
        host = n.look(address)
        refresh()
        unfinished?.let(::import)
    }

    companion object {
        const val LANES = "lanes"
        const val KEYS = "keys"
        const val FAVOURITES = "favourites"

        /** Without making one. */
        fun isUnfinished(context: Context) = context.getSharedPreferences("nearby", Context.MODE_PRIVATE).contains("unfinished")
        const val OTHER_VERSION = "The other device has a version of FindIt that doesn't fit this one. Bring both up to date."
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
