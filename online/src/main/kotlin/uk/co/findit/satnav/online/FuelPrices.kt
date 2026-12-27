package uk.co.findit.satnav.online

import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Official
import uk.co.findit.satnav.core.Poi

enum class Grade(val code: String) {
    E10("E10"), E5("E5"), DIESEL("B7_STANDARD"), PREMIUM_DIESEL("B7_PREMIUM"), B10("B10"), HVO("HVO");

    companion object {
        /** The scheme's own pages write it both as B7_STANDARD and B7_Standard. */
        fun of(code: String?): Grade? = entries.firstOrNull { it.code.equals(code, ignoreCase = true) }
    }
}

/** Pence a litre, and when the station last sent it. */
data class Price(val pence: Double, val updated: Instant)

data class FuelStation(
    val id: String, val name: String, val brand: String?, val at: LatLon, val phone: String?, val address: String,
    /** In OpenStreetMap's form, so the app's own reader can use it. Null: not given for every day. */
    val openingHours: String?,
    /** Shut for good, or for three days or more. */
    val closed: Boolean,
    val toilets: Boolean, val lpg: Boolean, val adBluePump: Boolean,
    val prices: Map<Grade, Price> = emptyMap(),
) {
    /** What an ordinary petrol or diesel vehicle pays: E10 (E5 where there is none), or standard diesel. Null: not known. */
    fun price(diesel: Boolean): Price? = if (diesel) prices[Grade.DIESEL] else prices[Grade.E10] ?: prices[Grade.E5]
}

/** Our own places with their station, and the stations we have no place for. */
class FuelMatch(
    val byPoi: Map<Long, FuelStation>,
    /** Places whose own station is shut, while one of another brand is open on or beside the site: which holds isn't known. */
    val unsure: Map<Long, FuelStation>, without: () -> List<FuelStation>) {
    val unmatched: List<FuelStation> by lazy(without)
}

/** All stations by place: sorted once, for many questions. */
class StationGrid(val stations: Collection<FuelStation>) {
    internal val cells = stations.groupBy { Math.floor(it.at.lat / 0.01).toInt() to Math.floor(it.at.lon / 0.01).toInt() }
}

/**
 * Prices and opening times from the official Fuel Finder scheme, with each user's own client id and
 * secret. Written from the published specification (developer.fuel-finder.service.gov.uk);
 * **never tried against the real service**. The whole country is fetched each time: no place is ever sent.
 */
class FuelPrices(
    private val folder: File, private val http: Http, private val keys: KeyVault, private val schedule: Schedule,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    @Volatile private var stations: Map<String, FuelStation> = emptyMap()
    @Volatile private var stationsAt: Instant? = null
    @Volatile private var pricesAt: Instant? = null
    private var allPricesAt: Instant? = null
    private var token: Pair<String, Instant>? = null

    /** The pages of a full list that have arrived, for going on after a break. */
    private class Part(val since: Instant, val got: ArrayList<JSONObject> = ArrayList(), var next: Int = 1)
    private val parts = HashMap<String, Part>()

    init {
        load()
    }

    val hasKey: Boolean get() = keys[KeyName.FUEL_FINDER_ID] != null && keys[KeyName.FUEL_FINDER_SECRET] != null
    val status: SourceStatus get() = schedule.status(PRICES)

    /** When the prices were last brought up to date. */
    val updated: Instant? get() = pricesAt

    /** Show prices in grey: they were fetched over 48 hours ago. A price that hasn't changed for weeks isn't old. */
    fun old(now: Instant): Boolean = pricesAt?.let { it.plus(OLD_PRICES) < now } ?: true

    /** The station's own hours count for a week after they were fetched; then the map's are used again. */
    fun hoursUsable(now: Instant): Boolean = stationsAt?.let { it.plus(OLD_HOURS) >= now } ?: false

    fun all(): Collection<FuelStation> = stations.values

    @Volatile private var sorted: StationGrid? = null
    /** The same, by place. */
    fun grid(): StationGrid = all().let { now -> sorted?.takeIf { it.stations === now } ?: StationGrid(now).also { sorted = it } }

    /** What these places are to know of their stations. A list that is a week old says nothing about what is open. */
    fun official(pois: List<Poi>, now: Instant): Map<Long, Official> {
        val fresh = hoursUsable(now)
        val found = match(pois, grid())
        return found.unsure.mapValues { (_, s) -> Official(s.id, hoursUnknown = fresh) } +
            found.byPoi.mapValues { (_, s) -> Official(s.id, fresh && s.closed, s.openingHours?.takeIf { fresh }) }
    }

    /**
     * Fetches what is due: stations once a day, all prices once a day, changed prices every five minutes (the
     * scheme's rules ask for that of anyone who shows them). On a [metered] connection the two full lists, which are
     * nearly all of the data, only every six days. One request at a time. Takes a minute the first time:
     * call it on a background thread. True: something new came in.
     */
    @Synchronized
    fun refresh(now: Instant, metered: Boolean = false, keepGoing: () -> Boolean = { true }): Boolean {
        if (!hasKey) return false
        val whole = if (metered) SELDOM else DAILY
        var fresh = false
        // On a mobile connection the full lists are begun at most once an hour, however often they break off.
        // One that broke off goes on from its page as soon as the schedule allows: nothing is fetched twice by that.
        fun mayBegin(id: String, path: String) = !metered || partOf(path, now)?.let { it.next > 1 } == true || schedule.status(id).lastTry?.let { it <= now && it.plus(HOUR) > now } != true
        if (schedule.due(STATIONS, whole, now) && mayBegin(STATIONS, ALL_STATIONS_PATH)) fresh = attempt(STATIONS, now) { fetchStations(now, keepGoing) }
        if (stations.isNotEmpty() && schedule.due(PRICES, OFTEN, now)) fresh = attempt(PRICES, now) { fetchPrices(now, whole, mayBegin(ALL_PRICES, ALL_PRICES_PATH), keepGoing) } || fresh
        if (fresh) save()
        return fresh
    }

    private fun attempt(id: String, now: Instant, work: () -> Boolean): Boolean = try {
        work().also { if (it) schedule.good(id, now) }
    } catch (e: OnlineError) {
        schedule.failed(id, e, now)
        false
    } catch (e: RuntimeException) {
        // Whatever the service sends, it must not stop the app.
        schedule.failed(id, OnlineError(OnlineError.Kind.BAD_DATA), now)
        false
    }

    /** The keys were changed: ask again at once, with a new pass. */
    @Synchronized
    fun newKey() {
        token = null
        for (id in listOf(STATIONS, PRICES)) schedule.reset(id)
    }

    /** For the "Test" button: null when a page of stations came back, otherwise what is wrong. */
    @Synchronized
    fun test(now: Instant): String? = try {
        token = null
        if (batch(ALL_STATIONS_PATH, 1, null, now).isEmpty()) throw OnlineError(OnlineError.Kind.BAD_DATA)
        for (id in listOf(STATIONS, PRICES)) schedule.reset(id)
        null
    } catch (e: OnlineError) {
        e.kind.words
    }

    private fun fetchStations(now: Instant, keepGoing: () -> Boolean): Boolean {
        schedule.tried(STATIONS, now)
        val got = LinkedHashMap<String, FuelStation>()
        for (o in whole(ALL_STATIONS_PATH, now, keepGoing) ?: return false) station(o)?.let { got[it.id] = it }
        if (got.isEmpty()) throw OnlineError(OnlineError.Kind.BAD_DATA)
        stations = got.mapValues { (id, s) -> s.copy(prices = stations[id]?.prices.orEmpty()) }
        stationsAt = now
        return true
    }

    private fun fetchPrices(now: Instant, every: Duration, mayBegin: Boolean, keepGoing: () -> Boolean): Boolean {
        val last = pricesAt?.takeIf { it <= now }
        val everything = last == null || mayBegin && allPricesAt?.let { it <= now && it.plus(every) > now } != true
        if (everything && !mayBegin) return false
        if (everything) schedule.tried(ALL_PRICES, now)
        val since = if (everything) null else SINCE.format(last!!.minus(OVERLAP))
        val got = HashMap<String, Map<Grade, Price>>()
        val each = { o: JSONObject -> prices(o, now)?.let { (id, p) -> got[id] = p } ?: Unit }
        if (everything) (whole(ALL_PRICES_PATH, now, keepGoing) ?: return false).forEach(each)
        else if (!pages(ALL_PRICES_PATH, since, now, keepGoing, each = each)) return false
        if (everything && got.isEmpty()) throw OnlineError(OnlineError.Kind.BAD_DATA)
        stations = stations.mapValues { (id, s) ->
            val new = got[id]
            if (everything) s.copy(prices = new.orEmpty()) else if (new != null) s.copy(prices = s.prices + new) else s
        }
        pricesAt = now
        if (everything) allPricesAt = now
        return true
    }

    /** What there is of a full list, while it is recent enough to go on with. */
    private fun partOf(path: String, now: Instant): Part? = parts[path]?.takeIf { it.since <= now && it.since.plus(KEPT) > now }

    /** A full list, going on from the page where the last try broke off. Null: told to stop. */
    private fun whole(path: String, now: Instant, keepGoing: () -> Boolean): List<JSONObject>? {
        val part = partOf(path, now) ?: Part(now).also { parts[path] = it }
        if (!pages(path, null, now, keepGoing, part.next, { part.next = it + 1 }) { part.got.add(it) }) return null
        parts.remove(path)
        return part.got
    }

    /** Page after page until there are no more. False: told to stop. */
    private fun pages(
        path: String, since: String?, now: Instant, keepGoing: () -> Boolean, first: Int = 1, done: (Int) -> Unit = {}, each: (JSONObject) -> Unit,
    ): Boolean {
        for (n in first..MOST_PAGES) {
            if (!keepGoing()) return false
            val page = batch(path, n, since, now)
            if (page.isEmpty()) return true
            page.forEach(each)
            done(n)
            pause(BETWEEN_MS)
        }
        throw OnlineError(OnlineError.Kind.TOO_LARGE)
    }

    private fun batch(path: String, n: Int, since: String?, now: Instant): List<JSONObject> {
        val url = "$BASE/$path?batch-number=$n" + since?.let { "&effective-start-timestamp=" + it.replace(" ", "%20") }.orEmpty()
        fun ask() = Untrusted.jsonList(http.get(Request(url, mapOf("Authorization" to "Bearer ${token(now)}", "Accept" to "application/json"), keyed = true)).text()).objects()
        return try {
            ask()
        } catch (e: OnlineError) {
            when (e.kind) {
                OnlineError.Kind.NOT_FOUND -> emptyList() // past the last page
                OnlineError.Kind.KEY_REFUSED, OnlineError.Kind.FORBIDDEN -> { // the pass has run out: once more with a new one
                    token = null
                    try {
                        ask()
                    } catch (again: OnlineError) {
                        if (again.kind == OnlineError.Kind.NOT_FOUND) emptyList() else throw again
                    }
                }
                else -> throw e
            }
        }
    }

    /** An hour's pass, kept in memory only. */
    private fun token(now: Instant): String {
        token?.let { (t, until) -> if (now < until) return t }
        val id = keys[KeyName.FUEL_FINDER_ID] ?: throw OnlineError(OnlineError.Kind.NO_KEY)
        val secret = keys[KeyName.FUEL_FINDER_SECRET] ?: throw OnlineError(OnlineError.Kind.NO_KEY)
        val body = JSONObject().put("client_id", id.reveal()).put("client_secret", secret.reveal()).toString()
        val answer = Untrusted.jsonObject(http.get(Request("$BASE/oauth/generate_access_token", json = body, maxBytes = 1 shl 16, keyed = true)).text())
        val data = answer.optJSONObject("data") ?: answer
        val t = data.words("access_token")?.takeIf { it.length <= 4096 && it.all { c -> c.code in 0x21..0x7e } } ?: throw OnlineError(OnlineError.Kind.BAD_DATA)
        token = t to now.plusSeconds(maxOf(60L, minOf(data.optLong("expires_in", 3600), 3600) - 300))
        return t
    }

    private fun save() {
        val o = JSONObject().put("version", VERSION).put("stations", JSONArray(stations.values.map { toJson(it) }))
        stationsAt?.let { o.put("stationsAt", it.epochSecond) }
        pricesAt?.let { o.put("pricesAt", it.epochSecond) }
        allPricesAt?.let { o.put("allPricesAt", it.epochSecond) }
        try {
            File(folder, FILE).replaceWith(o.toString())
        } catch (e: IOException) {
            // No room: still in memory.
        }
    }

    private fun load() {
        try {
            val o = JSONObject(File(folder, FILE).readText())
            if (o.optInt("version") != VERSION) return
            val saved = o.getJSONArray("stations").objects().map { fromJson(it) }.associateBy { it.id }
            fun time(key: String) = if (o.has(key)) Instant.ofEpochSecond(o.getLong(key)) else null
            stations = saved
            stationsAt = time("stationsAt")
            pricesAt = time("pricesAt")
            allPricesAt = time("allPricesAt")
        } catch (e: IOException) {
            // Nothing saved yet.
        } catch (e: JSONException) {
            // Damaged: fetched again when due.
        }
    }

    companion object {
        const val CREDIT = "Fuel prices: Fuel Finder, Open Government Licence v3.0"
        /** The scheme's rules want this link wherever its prices are shown. */
        const val REPORT_A_PRICE = "https://www.fuel-finder.service.gov.uk/motorist/price-report"
        const val REGISTER = "https://www.developer.fuel-finder.service.gov.uk/fuel-finder/access-latest-fuelprices"
        private const val BASE = "https://www.fuel-finder.service.gov.uk/api/v1"
        private const val STATIONS = "fuel-stations"
        private const val PRICES = "fuel-prices"
        /** Only for when the full list was last begun. */
        private const val ALL_PRICES = "fuel-prices-all"
        private const val ALL_STATIONS_PATH = "pfs"
        private const val ALL_PRICES_PATH = "pfs/fuel-prices"
        private val HOUR: Duration = Duration.ofHours(1)
        /** The pages of a list are kept this long after the first of them: the prices in it then are at most this much older. */
        private val KEPT: Duration = Duration.ofHours(4)
        private const val FILE = "fuel.json"
        private const val VERSION = 1
        private const val MOST_PAGES = 60
        /** Under the limit of 100 requests a minute. */
        private const val BETWEEN_MS = 700L
        private val DAILY: Duration = Duration.ofHours(24)
        /** Less than [OLD_HOURS], so that the opening times stay usable. */
        private val SELDOM: Duration = Duration.ofDays(6)
        private val OFTEN: Duration = Duration.ofMinutes(5)
        /** Asks again for the last few minutes, in case the clocks differ. */
        private val OVERLAP: Duration = Duration.ofMinutes(30)
        private val OLD_PRICES: Duration = Duration.ofHours(48)
        private val OLD_HOURS: Duration = Duration.ofDays(7)
        private val SINCE = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)
        private val DAYS = listOf("monday" to "Mo", "tuesday" to "Tu", "wednesday" to "We", "thursday" to "Th", "friday" to "Fr", "saturday" to "Sa", "sunday" to "Su")

        private fun id(o: JSONObject) = o.words("node_id")?.takeIf { it.length <= 100 }

        internal fun station(o: JSONObject): FuelStation? {
            val l = o.optJSONObject("location") ?: return null
            val at = place(l.optDouble("latitude"), l.optDouble("longitude")) ?: return null
            val extras = o.optJSONArray("amenities")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
            return FuelStation(
                id(o) ?: return null, Untrusted.words(o.words("trading_name"), 80), Untrusted.words(o.words("brand_name"), 60).ifEmpty { null }, at,
                o.words("public_phone_number")?.filter { it.isDigit() || it == '+' || it == ' ' }?.take(20)?.ifEmpty { null },
                Untrusted.words(listOfNotNull(l.words("address_line_1"), l.words("city"), l.words("postcode")).joinToString(", ")),
                hours(o.optJSONObject("opening_times")), o.optBoolean("temporary_closure") || o.optBoolean("permanent_closure"),
                "customer_toilets" in extras, "lpg_pumps" in extras, "adblue_pumps" in extras,
            )
        }

        /**
         * "Mo 06:00-22:00; Tu 00:00-24:00; ...". Midnight to midnight without the 24-hour mark is how stations leave a
         * day blank, so such a day isn't known, and then nothing is: a guess could hide a station that is open.
         */
        internal fun hours(o: JSONObject?): String? {
            val week = o?.optJSONObject("usual_days") ?: return null
            val days = DAYS.map { (long, short) -> "$short " + (span(week.optJSONObject(long), "open", "close") ?: return null) }
            val holiday = span(o.optJSONObject("bank_holiday"), "open_time", "close_time")?.let { "PH $it" }
            return (days + listOfNotNull(holiday)).joinToString("; ")
        }

        private fun span(o: JSONObject?, open: String, close: String): String? {
            if (o == null) return null
            if (o.optBoolean("is_24_hours")) return "00:00-24:00"
            val clock = Regex("^([01]\\d|2[0-3]):[0-5]\\d")
            val a = clock.find(o.words(open).orEmpty())?.value ?: return null
            val b = clock.find(o.words(close).orEmpty())?.value ?: return null
            return if (a == b) null else "$a-${if (b == "00:00" || b == "23:59") "24:00" else b}"
        }

        internal fun prices(o: JSONObject, now: Instant): Pair<String, Map<Grade, Price>>? {
            val out = HashMap<Grade, Price>()
            for (p in o.many("fuel_prices")) {
                val grade = Grade.of(p.words("fuel_type")) ?: continue
                // Sent as a number or as text. Outside this range it isn't pence a litre.
                val pence = p.words("price")?.toDoubleOrNull()?.takeIf { it in 50.0..500.0 } ?: continue
                val updated = instant(p.words("price_last_updated")) ?: continue
                if (instant(p.words("price_change_effective_timestamp"))?.let { it > now.plusSeconds(600) } == true) continue // not yet charged
                out[grade] = Price(pence, updated)
            }
            return id(o)?.let { it to out }
        }

        /**
         * Which station is which of our places. Within 50 m unless both have a brand and the brands differ; up to 150 m
         * when the brand is the same and there is only one such pair there. One to one, the surest first.
         */
        fun match(pois: List<Poi>, stations: Collection<FuelStation>): FuelMatch = match(pois, StationGrid(stations))

        fun match(pois: List<Poi>, grid: StationGrid): FuelMatch {
            // A garage that has changed hands may be listed twice: the old record, closed, says nothing about the open one beside it.
            class Pair(val poi: Poi, val station: FuelStation, val metres: Double, val same: Boolean)
            val pairs = ArrayList<Pair>()
            val unsure = HashMap<Long, FuelStation>()
            for (p in pois) {
                // A place joined from two points on the map is matched from the nearer one.
                val points = p.alsoAt + p.position
                val y = Math.floor(p.position.lat / 0.01).toInt()
                val x = Math.floor(p.position.lon / 0.01).toInt()
                val around = (-1..1).flatMap { dy -> (-1..1).flatMap { dx -> grid.cells[y + dy to x + dx].orEmpty() } }
                    .map { s -> s to points.minOf { Flat.metres(it, s.at) } }.filter { it.second <= 150 }
                val openHere = around.any { (s, m) -> !s.closed && m <= 50 }
                for ((s, m) in around) {
                    val same = sameBrand(p, s)
                    if (s.closed && openHere) {
                        if (same == true && m <= 50) unsure[p.id] = s
                        continue
                    }
                    if (same == true || same == null && m <= 50) pairs.add(Pair(p, s, m, same == true))
                }
            }
            val far = pairs.filter { it.same }
            val alone = far.filter { a -> far.count { it.poi === a.poi } == 1 && far.count { it.station === a.station } == 1 }.toHashSet()
            val out = HashMap<Long, FuelStation>()
            val used = HashSet<String>()
            for (p in pairs.filter { it.metres <= 50 || it in alone }.sortedWith(compareBy({ !it.same }, { it.metres }))) {
                if (p.poi.id !in out && used.add(p.station.id)) out[p.poi.id] = p.station
            }
            return FuelMatch(out, unsure - out.keys) { grid.stations.filter { it.id !in used && !it.closed } }
        }

        /** Null: one of them doesn't say. */
        private fun sameBrand(p: Poi, s: FuelStation): Boolean? {
            fun plain(t: String?) = t.orEmpty().lowercase().filter { it.isLetterOrDigit() }
            val ours = listOf(p.brand, p.name, p.operator).map { plain(it) }.filter { it.length > 1 }
            val theirs = listOf(s.brand, s.name).map { plain(it) }.filter { it.length > 1 }
            if (ours.any { a -> theirs.any { b -> a in b || b in a } }) return true
            return if (p.brand.isNullOrBlank() || s.brand.isNullOrBlank()) null else false
        }

        private fun toJson(s: FuelStation) = JSONObject().put("id", s.id).put("name", s.name).put("lat", s.at.lat).put("lon", s.at.lon).put("address", s.address)
            .put("closed", s.closed).put("toilets", s.toilets).put("lpg", s.lpg).put("adblue", s.adBluePump)
            .put("prices", JSONObject().apply { for ((g, p) in s.prices) put(g.code, JSONArray(listOf(p.pence, p.updated.epochSecond))) }).apply {
                s.brand?.let { put("brand", it) }
                s.phone?.let { put("phone", it) }
                s.openingHours?.let { put("hours", it) }
            }

        private fun fromJson(o: JSONObject): FuelStation {
            val p = o.getJSONObject("prices")
            return FuelStation(
                o.getString("id"), o.getString("name"), o.words("brand"), LatLon(o.getDouble("lat"), o.getDouble("lon")), o.words("phone"), o.getString("address"),
                o.words("hours"), o.getBoolean("closed"), o.getBoolean("toilets"), o.getBoolean("lpg"), o.getBoolean("adblue"),
                p.keys().asSequence().mapNotNull { k -> Grade.of(k)?.let { it to p.getJSONArray(k).let { a -> Price(a.getDouble(0), Instant.ofEpochSecond(a.getLong(1))) } } }.toMap(),
            )
        }
    }
}
