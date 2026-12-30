package uk.co.findit.satnav

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import uk.co.findit.satnav.core.Category
import uk.co.findit.satnav.core.Fuel
import uk.co.findit.satnav.core.Listed
import uk.co.findit.satnav.core.Official
import uk.co.findit.satnav.core.Poi
import uk.co.findit.satnav.online.FlowSpeeds
import uk.co.findit.satnav.online.FuelPrices
import uk.co.findit.satnav.online.FuelStation
import uk.co.findit.satnav.online.StationText
import uk.co.findit.satnav.online.KeyName
import uk.co.findit.satnav.online.KeyProvider
import uk.co.findit.satnav.online.LiveTraffic
import uk.co.findit.satnav.online.OnlineError
import uk.co.findit.satnav.online.Secret
import uk.co.findit.satnav.online.SourceStatus
import uk.co.findit.satnav.online.android.Online
import uk.co.findit.satnav.online.of
import uk.co.findit.satnav.online.put

/**
 * Closures, incidents and fuel prices from the internet, when there is a connection. Nothing in the app
 * waits for it, but for measured traffic: a route waits a few seconds for that, when the user has a TomTom key.
 * No request holds a route or anything about the device or its user. Only TomTom is asked about places: squares of the map about 6 km across.
 * Main thread only, except [traffic].
 */
class OnlineModel(
    private val context: Context,
    outer: CoroutineScope, private val data: MapData,
    private val utcNow: () -> Instant, private val settings: () -> Settings, private val onTraffic: () -> Unit,
) {
    /** Nothing that goes wrong with the internet may end the app, and guidance with it. */
    private val scope = outer + CoroutineExceptionHandler { _, e -> Log.w("FindIt", "Online: ${e.javaClass.simpleName}") }

    /** One row in Settings. */
    class Source(
        val id: String, val title: String, val on: Boolean,
        /** What the user has to enter before it works; empty when nothing is needed. */
        val keys: List<Key>, val register: String?, val state: String, val credit: String,
    )

    class Key(val name: KeyName, val title: String, val saved: Boolean)

    /** A price as the Nearest-4 list shows it. */
    class PriceTag(
        val pence: String, val age: String,
        /** The prices haven't been brought up to date for two days. */
        val old: Boolean, val lines: List<String>,
    )

    var sources by mutableStateOf<List<Source>>(emptyList())
        private set
    /** The Fuel Finder station of each place listed now. */
    var stations by mutableStateOf<Map<Long, FuelStation>>(emptyMap())
        private set
    /** Prices for the places listed now. */
    var prices by mutableStateOf<Map<Long, PriceTag>>(emptyMap())
        private set
    /** Goes up with everything new about the roads. */
    var trafficVersion by mutableStateOf(0)
        private set

    @Volatile var online: Online? = null
        private set
    /** What is already on the device; null until it has been read, or when it is all switched off. */
    val traffic: LiveTraffic? get() = online?.traffic?.takeIf { t -> t.feeds.any { it.id !in t.off } }

    /** Measured traffic, when it can be asked for: a key, switched on, and a connection. For the routing thread. */
    fun flow(): FlowSpeeds? = online?.flow?.takeIf { TOMTOM !in settings().trafficOff && it.ready && metered() != null }

    private var trafficJob: Job? = null
    private var fuelJob: Job? = null
    private var lookedAt = 0L
    /** Read by the fuel download between its pages. */
    @Volatile private var inFront = false
    private val connections = context.getSystemService(ConnectivityManager::class.java)

    init {
        scope.launch {
            withContext(Dispatchers.IO) { online = Online(context, data.installer, data.downloads, { data.freeBytes }, DevFeed.feeds(context)) }
            apply()
            onTraffic() // what was saved last time may still hold
        }
    }

    /** After a change of the settings. */
    fun apply() {
        val o = online ?: return
        val off = settings().trafficOff
        if (o.traffic.off != off) {
            o.traffic.off = off
            changed()
        }
        lookedAt = 0
        show()
    }

    private fun changed() {
        trafficVersion++
        onTraffic()
    }

    /** Is the connection paid for by the amount? Null: there is none. */
    fun metered(): Boolean? = connections.getNetworkCapabilities(connections.activeNetwork)?.takeIf { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
        ?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }

    /** Several times a second; asks for what is due. [routed]: a route is being followed, also out of sight. */
    fun tick(elapsed: Long, visible: Boolean, routed: Boolean, fuel: Fuel?) {
        inFront = visible
        if (elapsed - lookedAt < LOOK_MS && lookedAt != 0L || !visible && !routed) return
        lookedAt = elapsed
        val o = online ?: return
        val metered = metered() ?: return
        if (trafficJob?.isActive != true) {
            // Often while it can change the way, seldom when it only colours the map.
            val every = (if (routed) 5L else 15L) * if (metered) 2 else 1
            trafficJob = scope.launch {
                val fresh = withContext(Dispatchers.IO) { o.traffic.refresh(utcNow(), WAIT_MS, Duration.ofMinutes(every)) }
                show()
                if (fresh) changed()
            }
        }
        // Only for someone looking at FindIt, and for a vehicle that burns fuel.
        if (fuelJob?.isActive != true && visible && settings().fuelPrices && fuel != null && fuel != Fuel.ELECTRIC) {
            fuelJob = scope.launch {
                withContext(Dispatchers.IO) { o.fuel.refresh(utcNow(), metered) { inFront } }
                show()
            }
        }
    }

    // ---- fuel prices ----

    /** The prices of these fuel stations. */
    suspend fun tags(pois: List<Poi>, fuel: Fuel): Map<Long, PriceTag> {
        val o = online
        if (o == null || pois.isEmpty() || fuel == Fuel.ELECTRIC || !settings().fuelPrices) return emptyMap()
        return withContext(Dispatchers.Default) {
            val now = utcNow()
            FuelPrices.match(pois, o.fuel.grid()).byPoi.mapNotNull { (id, s) -> tag(s, fuel == Fuel.DIESEL, o.fuel, now)?.let { id to it } }.toMap()
        }
    }

    /** The same for the list on the main screen, where they are kept. */
    suspend fun priced(rows: List<Listed>, fuel: Fuel) {
        val o = online
        val pois = rows.filter { it.kind == Category.FUEL }.map { it.found.poi }
        if (o == null || pois.isEmpty() || fuel == Fuel.ELECTRIC || !settings().fuelPrices) {
            if (prices.isNotEmpty()) prices = emptyMap()
            if (stations.isNotEmpty()) stations = emptyMap()
            return
        }
        val (found, tags) = withContext(Dispatchers.Default) {
            val now = utcNow()
            val byPoi = FuelPrices.match(pois, o.fuel.grid()).byPoi
            byPoi to byPoi.mapNotNull { (id, s) -> tag(s, fuel == Fuel.DIESEL, o.fuel, now)?.let { id to it } }.toMap()
        }
        stations = found
        prices = tags
    }

    /** What Fuel Finder says of each of [pois], by id. Not for the main thread. */
    fun official(pois: List<Poi>): Map<Long, Official> = online?.takeIf { settings().fuelPrices }?.fuel?.official(pois, utcNow()).orEmpty()

    /** Which garage it is, for the details of a fuel station. */
    fun aboutStation(poi: Poi): List<String> = StationText.about(poi, stations[poi.id])

    fun price(poi: Poi): PriceTag? = prices[poi.id]

    private fun tag(s: FuelStation, diesel: Boolean, all: FuelPrices, now: Instant): PriceTag? {
        val p = s.price(diesel) ?: return null
        val grade = if (diesel) "Diesel" else if (s.prices.entries.first { it.value == p }.key == uk.co.findit.satnav.online.Grade.E10) "Petrol (E10)" else "Petrol (E5)"
        val pence = String.format(Locale.UK, "%.1fp", p.pence)
        val age = age(Duration.between(p.updated, now))
        val fetched = all.updated?.let { "Prices last fetched ${clock(it)}" }
        return PriceTag(pence, age, all.old(now), listOfNotNull("$grade: $pence a litre, set $age ago", fetched))
    }

    private fun age(d: Duration): String = when {
        d.toMinutes() < 60 -> "${maxOf(1, d.toMinutes())} min"
        d.toHours() < 48 -> "${d.toHours()} h"
        else -> "${d.toDays()} days"
    }

    // ---- Settings ----

    /** Brings the Settings page up to date. Reading the keys is slow: not on the main thread. */
    fun show() {
        val o = online ?: return
        val s = settings()
        scope.launch {
            sources = withContext(Dispatchers.IO) {
                fun key(name: KeyName, title: String) = Key(name, title, o.keys[name] != null)
                o.traffic.feeds.map { f ->
                    val keys = listOfNotNull(f.key?.let { key(it, "Your key") })
                    Source(f.id, f.title, f.id !in s.trafficOff, keys, HIGHWAYS_REGISTER.takeIf { keys.isNotEmpty() }, words(o.traffic.status(f), keys, o.traffic.onlyPart(f)), f.credit)
                } + listOf(key(KeyName.TOMTOM, "Your key")).let { keys ->
                    val count = "\n${"%,d".format(Locale.UK, o.flow.asked(utcNow()))} of ${"%,d".format(Locale.UK, FlowSpeeds.MOST)} requests used this month on this device"
                    Source(TOMTOM, "Traffic speeds (TomTom)", TOMTOM !in s.trafficOff, keys, FlowSpeeds.REGISTER, words(o.flow.status, keys) + if (keys.all { it.saved }) count else "", FlowSpeeds.CREDIT)
                } + listOf(key(KeyName.FUEL_FINDER_ID, "Your client id"), key(KeyName.FUEL_FINDER_SECRET, "Your client secret")).let { keys ->
                    Source(FUEL, "Fuel prices (Fuel Finder)", s.fuelPrices, keys, FuelPrices.REGISTER, words(o.fuel.status, keys), FuelPrices.CREDIT)
                }
            }
        }
    }

    private fun words(s: SourceStatus, keys: List<Key>, part: Boolean = false): String {
        if (keys.any { !it.saved }) return "Not in use: it needs ${if (keys.size > 1) "a client id and secret" else "a key"} of your own."
        val last = s.lastGood?.let { "Last update: ${clock(it)}" } ?: "Nothing fetched yet"
        return last + (if (part) "\nOnly part of the list" else "") + s.problem?.takeIf { it != OnlineError.Kind.TOO_MANY }?.let { "\nLast try: ${it.words}" }.orEmpty()
    }

    fun clock(t: Instant): String {
        val then = LocalDateTime.ofInstant(t, LONDON)
        val today = LocalDateTime.ofInstant(utcNow(), LONDON).toLocalDate() == then.toLocalDate()
        return then.format(if (today) TIME else DAY_TIME)
    }

    /** [done] gets what went wrong, or null. The text itself is kept nowhere but in the encrypted store. */
    fun saveKey(name: KeyName, text: String, done: (String?) -> Unit) {
        val o = online ?: return done("Not ready yet: try again in a moment.")
        val key = Secret.typed(text) ?: return done("That can't be a key: it should be 8 characters or more, without spaces.")
        change(o, name, key, done)
    }

    fun removeKey(name: KeyName, done: (String?) -> Unit) {
        change(online ?: return, name, null, done)
    }

    /** The keys that may go to the user's other device. For that and nothing else. */
    suspend fun keysToCopy(): Map<KeyProvider, Map<KeyName, Secret>> = withContext(Dispatchers.IO) {
        KeyProvider.entries.filter { it.mayCopy }.mapNotNull { p -> online?.keys?.of(p)?.let { p to it } }.toMap()
    }

    /** Those with a key on this device already, or a part of one. */
    suspend fun keysHere(): Set<KeyProvider> = withContext(Dispatchers.IO) { KeyProvider.entries.filter { p -> p.names.any { online?.keys?.get(it) != null } }.toSet() }

    /** Keys from the user's other device, as if they had been typed here. False: they couldn't be stored. */
    suspend fun takeKeys(p: KeyProvider, keys: Map<KeyName, Secret>): Boolean {
        val o = online ?: return false
        val stored = withContext(Dispatchers.IO) {
            try {
                o.keys.put(p, keys)
                keyChanged(o, p.names.first())
                true
            } catch (e: Exception) {
                Log.w("FindIt", "A key could not be stored: ${e.javaClass.simpleName}")
                false
            }
        }
        lookedAt = 0
        show()
        return stored
    }

    private fun keyChanged(o: Online, name: KeyName) =
        when (name) {
            KeyName.NATIONAL_HIGHWAYS -> o.traffic.feeds.filter { it.key == name }.forEach { o.traffic.newKey(it) }
            KeyName.TOMTOM -> o.flow.newKey()
            else -> o.fuel.newKey()
        }

    private fun change(o: Online, name: KeyName, key: Secret?, done: (String?) -> Unit) {
        scope.launch {
            val wrong = withContext(Dispatchers.IO) {
                try {
                    o.keys[name] = key
                    keyChanged(o, name)
                    null
                } catch (e: Exception) {
                    Log.w("FindIt", "A key could not be stored: ${e.javaClass.simpleName}")
                    "This device could not store the key safely, so it was not kept."
                }
            }
            lookedAt = 0
            show()
            done(wrong)
        }
    }

    /** Asks the source once, now. [done] gets plain words. */
    fun test(id: String, done: (String) -> Unit) {
        val o = online ?: return done("Not ready yet: try again in a moment.")
        scope.launch {
            val wrong = withContext(Dispatchers.IO) {
                if (id == FUEL) o.fuel.test(utcNow()) else if (id == TOMTOM) o.flow.test(utcNow()) else o.traffic.feeds.firstOrNull { it.id == id }?.let { o.traffic.test(it, utcNow()) }
            }
            if (id != FUEL && wrong == null) changed()
            show()
            done(wrong ?: "It works.")
        }
    }

    companion object {
        const val FUEL = "fuel"
        const val TOMTOM = "tomtom"
        const val HIGHWAYS_REGISTER = "https://developer.data.nationalhighways.co.uk"
        private const val LOOK_MS = 15_000L
        /** For the news to be seen in this round; whatever takes longer is found in the next. */
        private const val WAIT_MS = 35_000L
        private val LONDON = ZoneId.of("Europe/London")
        private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)
        private val DAY_TIME = DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.UK)
    }
}
