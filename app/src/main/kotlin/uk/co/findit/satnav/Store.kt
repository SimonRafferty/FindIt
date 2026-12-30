package uk.co.findit.satnav

import android.content.Context
import uk.co.findit.satnav.trails.TourItem
import uk.co.findit.satnav.trails.TrailRef
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import uk.co.findit.satnav.core.BaseType
import uk.co.findit.satnav.core.Connector
import uk.co.findit.satnav.core.DistanceUnit
import uk.co.findit.satnav.core.Favourite
import uk.co.findit.satnav.core.Favourites
import uk.co.findit.satnav.core.Fuel
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.LengthUnit
import uk.co.findit.satnav.core.Place
import uk.co.findit.satnav.core.PlanDraft
import uk.co.findit.satnav.core.RouteOptions
import uk.co.findit.satnav.core.Trailer
import uk.co.findit.satnav.core.Vehicle
import uk.co.findit.satnav.core.ZoneDetails
import uk.co.findit.satnav.core.WeightUnit
import uk.co.findit.satnav.guidance.RoadKind
import uk.co.findit.satnav.guidance.SoundMode
import uk.co.findit.satnav.guidance.StreetToStop
import uk.co.findit.satnav.guidance.UsualTimes

enum class ThemeChoice { AUTO, DAY, NIGHT }

data class Settings(
    val distanceUnit: DistanceUnit = DistanceUnit.MILES,
    val lengthUnit: LengthUnit = LengthUnit.FEET_INCHES,
    val weightUnit: WeightUnit = WeightUnit.KILOGRAMS,
    val theme: ThemeChoice = ThemeChoice.AUTO,
    val displayScale: Float = 1f,
    val aheadAngle: Int = 60,
    val muted: Boolean = false,
    val route: RouteOptions = RouteOptions(),
    /** The map is shown tilted ("3D"). */
    val tilted: Boolean = false,
    val soundMode: SoundMode = SoundMode.CHIMES_AND_VOICE,
    val voice: VoiceChoice = VoiceChoice.LILY,
    /** A short vibration or blip at every press. */
    val feedback: Boolean = true,
    /** Drives are recorded for fault finding: see [DriveLog]. */
    val recordDrives: Boolean = false,
    /** Listens for "Hey Findit" while the app is on the screen. */
    val handsFree: Boolean = false,
    /** Sources of live closures that are switched off, by id. */
    val trafficOff: Set<String> = emptySet(),
    val fuelPrices: Boolean = true,
    /** Green lanes at all: on the map, their button and the one that records. Off for most people. */
    val greenLanes: Boolean = false,
    /** What the Trails panel lists. */
    val ownTrails: Boolean = true,
    val foundTrails: Boolean = true,
    /** Off unless the user asks for them: nothing says they are more than somebody's track. */
    val showUnverified: Boolean = false,
)

/** Saved vehicles and settings, in app storage (kept apart from the data packages). */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("findit", Context.MODE_PRIVATE)
    private val hasTrails by lazy { listOf("trails", "tours").any { File(context.filesDir, "trails/$it").list().orEmpty().any { f -> f.endsWith(".json") } } }

    /** Never empty: without any of the user's own there is the ordinary car, which isn't stored. */
    fun loadVehicles(): List<Vehicle> {
        val array = JSONArray(prefs.getString("vehicles", "[]"))
        return (0 until array.length()).map { vehicleFrom(array.getJSONObject(it)) }.ifEmpty { listOf(Vehicle.ORDINARY) }
    }

    fun saveVehicles(vehicles: List<Vehicle>) {
        val array = JSONArray()
        vehicles.filter { it != Vehicle.ORDINARY }.forEach { array.put(it.toJson()) }
        prefs.edit().putString("vehicles", array.toString()).apply()
    }

    var currentVehicleId: String?
        get() = prefs.getString("currentVehicle", null)
        set(value) = prefs.edit().putString("currentVehicle", value).apply()

    /** Last known position, so day/night is right before the first fix. */
    var lastPosition: LatLon?
        get() = prefs.getString("lastPosition", null)?.split(',')?.let { LatLon(it[0].toDouble(), it[1].toDouble()) }
        set(value) = prefs.edit().putString("lastPosition", value?.let { "${it.lat},${it.lon}" }).apply()

    fun loadSettings(): Settings {
        val d = Settings()
        return Settings(
            distanceUnit = enumValueOf(prefs.getString("distanceUnit", d.distanceUnit.name)!!),
            lengthUnit = enumValueOf(prefs.getString("lengthUnit", d.lengthUnit.name)!!),
            weightUnit = enumValueOf(prefs.getString("weightUnit", d.weightUnit.name)!!),
            theme = enumValueOf(prefs.getString("theme", d.theme.name)!!),
            displayScale = prefs.getFloat("displayScale", d.displayScale),
            aheadAngle = prefs.getInt("aheadAngle", d.aheadAngle),
            muted = prefs.getBoolean("muted", d.muted),
            route = RouteOptions(
                prefs.getBoolean("shortest", false), prefs.getBoolean("avoidTolls", false),
                prefs.getBoolean("avoidMotorways", false), prefs.getBoolean("avoidFerries", false),
                prefs.getBoolean("allowCharges", false),
            ),
            tilted = prefs.getBoolean("tilted", false),
            soundMode = enumValueOf(prefs.getString("soundMode", d.soundMode.name)!!),
            // Before 0.11 there were a woman's and a man's voice.
            voice = VoiceChoice.entries.firstOrNull { it.name == prefs.getString("voice", null) } ?: if (prefs.getBoolean("maleVoice", false)) VoiceChoice.DANIEL else VoiceChoice.LILY,
            feedback = prefs.getBoolean("feedback", true),
            recordDrives = prefs.getBoolean("recordDrives", false),
            handsFree = prefs.getBoolean("handsFree", false),
            trafficOff = prefs.getStringSet("trafficOff", null).orEmpty().toSet(),
            fuelPrices = prefs.getBoolean("fuelPrices", true),
            // Before 0.23.4 there was no such switch: whoever has trails or tours of their own keeps seeing them.
            greenLanes = prefs.getBoolean("greenLanes", hasTrails),
            ownTrails = prefs.getBoolean("ownTrails", true),
            foundTrails = prefs.getBoolean("foundTrails", true),
            showUnverified = prefs.getBoolean("showUnverified", false),
        )
    }

    fun saveSettings(s: Settings) {
        prefs.edit()
            .putString("distanceUnit", s.distanceUnit.name)
            .putString("lengthUnit", s.lengthUnit.name)
            .putString("weightUnit", s.weightUnit.name)
            .putString("theme", s.theme.name)
            .putFloat("displayScale", s.displayScale)
            .putInt("aheadAngle", s.aheadAngle)
            .putBoolean("muted", s.muted)
            .putBoolean("shortest", s.route.shortest)
            .putBoolean("avoidTolls", s.route.avoidTolls)
            .putBoolean("avoidMotorways", s.route.avoidMotorways)
            .putBoolean("avoidFerries", s.route.avoidFerries)
            .putBoolean("allowCharges", s.route.allowCharges)
            .putBoolean("tilted", s.tilted)
            .putString("soundMode", s.soundMode.name)
            .putString("voice", s.voice.name)
            .putBoolean("feedback", s.feedback)
            .putBoolean("recordDrives", s.recordDrives)
            .putBoolean("handsFree", s.handsFree)
            .putStringSet("trafficOff", s.trafficOff)
            .putBoolean("fuelPrices", s.fuelPrices)
            .putBoolean("greenLanes", s.greenLanes)
            .putBoolean("ownTrails", s.ownTrails)
            .putBoolean("foundTrails", s.foundTrails)
            .putBoolean("showUnverified", s.showUnverified)
            .apply()
    }

    /** The vehicle whose trailer was left behind by "Continue, no trailer", until it is chosen or edited again. */
    var unhitched: String?
        get() = prefs.getString("unhitched", null)
        set(value) = prefs.edit().putString("unhitched", value).apply()

    // How long a vehicle takes against the prediction, by kind of road: figures only, no places.
    private fun timesKey(vehicleId: String) = "times-$vehicleId"

    fun usualTimes(vehicleId: String?): UsualTimes = try {
        val o = JSONObject(vehicleId?.let { prefs.getString(timesKey(it), null) } ?: "{}")
        fun map(name: String) = o.optJSONObject(name)?.let { m -> RoadKind.entries.filter { m.has(it.name) }.associateWith { m.getDouble(it.name) } }.orEmpty()
        UsualTimes(map("actual"), map("predicted"))
    } catch (e: org.json.JSONException) {
        UsualTimes()
    }

    fun saveUsualTimes(vehicleId: String, t: UsualTimes) {
        fun json(m: Map<RoadKind, Double>) = JSONObject().apply { for ((k, v) in m) put(k.name, v) }
        prefs.edit().putString(timesKey(vehicleId), JSONObject().put("actual", json(t.actualS)).put("predicted", json(t.predictedS)).toString()).apply()
    }

    fun forgetUsualTimes() {
        prefs.edit().apply { for (key in prefs.all.keys) if (key.startsWith("times-")) remove(key) }.apply()
    }

    /** That it is set for an ordinary car is said once, after the app has been installed. */
    var toldOrdinary: Boolean
        get() = prefs.getBoolean("toldOrdinary", false)
        set(value) = prefs.edit().putBoolean("toldOrdinary", value).apply()

    /** The user asked for the maps by internet, and they aren't all here yet. */
    var downloadingMaps: Boolean
        get() = prefs.getBoolean("downloadingMaps", false)
        set(value) = prefs.edit().putBoolean("downloadingMaps", value).apply()

    /** What of them was chosen; null: everything that is new. */
    var downloadParts: Set<String>?
        get() = prefs.getStringSet("downloadParts", null)?.toSet()
        set(value) = prefs.edit().putStringSet("downloadParts", value).apply()

    /** The folder an unfinished import was reading. */
    var importFrom: String?
        get() = prefs.getString("importFrom", null)
        set(value) = prefs.edit().putString("importFrom", value).apply()

    var recents: List<Place>
        get() = read("recents") { a -> a.map { place(it) } } ?: emptyList()
        set(value) = write("recents", JSONArray(value.map { json(it) }))

    val favourites: List<Favourite>
        get() = read("favourites") { a -> a.map { Favourite(it.getString("name"), it.optJSONObject("place")?.let { p -> place(p) }) } }
            ?.takeIf { it.size == Favourites.empty.size } ?: Favourites.empty

    /** Those from before a copy from another device took their place: for "Undo", also after a restart, until a favourite is next changed. */
    val favouritesBefore: List<Favourite>?
        get() = read("favouritesBefore") { a -> a.map { Favourite(it.getString("name"), it.optJSONObject("place")?.let { p -> place(p) }) } }?.takeIf { it.size == Favourites.empty.size }

    /** True once they have really been written; otherwise they are as they were. Slow. [before]: what "Undo" would bring back from now on. */
    fun saveFavourites(new: List<Favourite>, before: List<Favourite>?): Boolean {
        val old = favourites
        val oldBefore = favouritesBefore
        fun put(now: List<Favourite>, undo: List<Favourite>?) =
            prefs.edit().putString("favourites", json(now).toString()).apply { if (undo == null) remove("favouritesBefore") else putString("favouritesBefore", json(undo).toString()) }
        if (put(new, before).commit()) return true
        put(old, oldBefore).apply()
        return false
    }

    private fun json(list: List<Favourite>) = JSONArray(list.map { f -> JSONObject().put("name", f.name).put("place", f.place?.let { json(it) }) })

    /** The stops still ahead of a route, active or cancelled. */
    var trip: SavedTrip?
        get() = read("trip") { a ->
            SavedTrip(
                a.drop(1).map { o ->
                    Stop(place(o), o.optJSONObject("instead")?.let { place(it) }, o.optJSONObject("lane")?.let { lane(it) }, if (o.has("item")) o.getInt("item") else null, o.optJSONObject("street")?.let { street(it) })
                },
                a.first().getJSONArray("allowed").let { k -> (0 until k.length()).map { k.getString(it) }.toSet() },
                a.first().getString("figures"),
            ).takeIf { it.stops.isNotEmpty() }
        }
        set(value) = write(
            "trip",
            value?.let { t ->
                JSONArray(listOf(JSONObject().put("allowed", JSONArray(t.allowed.toList())).put("figures", t.figures)) + t.stops.map { s -> json(s.place).put("instead", s.instead?.let { json(it) }).put("lane", s.lane?.let { json(it) }).put("item", s.item).put("street", s.street?.let { json(it) }) })
            },
        )

    var tripActive: Boolean
        get() = prefs.getBoolean("tripActive", false)
        set(value) = prefs.edit().putBoolean("tripActive", value).apply()

    /** Route planning that was interrupted. */
    var plan: PlanDraft?
        get() = read("plan") { a ->
            val o = a.first()
            PlanDraft(
                a.drop(1).map { place(it) }, o.optJSONObject("destination")?.let { place(it) },
                o.getBoolean("searching"), o.getString("typed"), o.getInt("firstRow"), o.getInt("fromRoute"),
            )
        }
        set(value) = write(
            "plan",
            value?.let { d ->
                val o = JSONObject().put("destination", d.destination?.let { json(it) }).put("searching", d.searching)
                    .put("typed", d.typed).put("firstRow", d.firstRow).put("fromRoute", d.fromRoute)
                JSONArray(listOf(o) + d.waypoints.map { json(it) })
            },
        )

    private fun json(p: Place) = JSONObject().put("name", p.name).put("lat", p.at.lat).put("lon", p.at.lon).put("detail", p.detail).put("area", p.area)
    private fun place(o: JSONObject) =
        Place(
            o.getString("name"), LatLon(o.getDouble("lat"), o.getDouble("lon")), o.optString("detail").takeIf { it.isNotEmpty() },
            o.optBoolean("area"),
        )

    private fun json(s: StreetToStop) = JSONObject().put("key", s.key).put("road", s.road).put("line", JSONArray(s.line.flatMap { listOf(it.lat, it.lon) }))
    private fun street(o: JSONObject): StreetToStop {
        val line = o.getJSONArray("line")
        return StreetToStop((0 until line.length() / 2).map { LatLon(line.getDouble(2 * it), line.getDouble(2 * it + 1)) }, o.getString("key"), if (o.isNull("road")) null else o.getString("road"))
    }

    /** Which lane it is, and no more: its line and whether it may be driven are looked up again. */
    private fun json(l: LaneStop) = JSONObject().put("id", l.lane.ref.id).put("own", l.lane.ref is TrailRef.Mine).put("reverse", l.lane.reverse).put("name", l.lane.name).put("end", l.isEnd).apply {
        if (l.piece !== LaneStop.WHOLE) put("fromM", l.piece.fromM).put("toM", l.piece.toM)
    }
    private fun lane(o: JSONObject): LaneStop {
        val id = o.getString("id")
        return LaneStop(TourItem.Lane(if (o.getBoolean("own")) TrailRef.Mine(id) else TrailRef.Found(id), o.getBoolean("reverse"), o.getString("name")), o.getBoolean("end"), piece = if (o.has("fromM")) uk.co.findit.satnav.trails.LanePiece(o.getDouble("fromM"), o.getDouble("toM")) else LaneStop.WHOLE)
    }

    private fun <T> read(key: String, how: (List<JSONObject>) -> T): T? = try {
        prefs.getString(key, null)?.let { text -> JSONArray(text).let { a -> how((0 until a.length()).map { a.getJSONObject(it) }) } }
    } catch (e: org.json.JSONException) {
        null // from another version: start afresh
    } catch (e: NoSuchElementException) {
        null
    }

    private fun write(key: String, value: JSONArray?) = prefs.edit().putString(key, value?.toString()).apply()

    private fun Vehicle.toJson() = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("baseType", baseType.name)
        put("heightM", heightM)
        put("widthM", widthM)
        put("lengthM", lengthM)
        put("grossWeightKg", grossWeightKg)
        trailer?.let {
            put(
                "trailer",
                JSONObject().put("heightM", it.heightM).put("widthM", it.widthM)
                    .put("lengthM", it.lengthM).put("trainWeightKg", it.trainWeightKg),
            )
        }
        euroStandard?.let { put("euroStandard", it) }
        put("fuel", fuel.name)
        put("connectors", JSONArray(connectors.map { it.name }))
        put("minChargerKw", minChargerKw)
        put("showTrails", showTrails)
        put("cruiseMph", cruiseMph)
        put("quiet", quiet)
        // Only what has been filled in: anything else is not known.
        zone.motorhome?.let { put("motorhome", it) }
        zone.vanBody?.let { put("vanBody", it) }
        zone.firstRegistered?.let { put("firstRegistered", it.toString()) }
        zone.historicTax?.let { put("historicTax", it) }
        zone.original?.let { put("original", it) }
    }

    private fun vehicleFrom(o: JSONObject): Vehicle {
        val connectors = o.getJSONArray("connectors")
        fun known(key: String): Boolean? = if (o.has(key)) o.getBoolean(key) else null
        return Vehicle(
            id = o.getString("id"),
            name = o.getString("name"),
            baseType = BaseType.valueOf(o.getString("baseType")),
            heightM = o.getDouble("heightM"),
            widthM = o.getDouble("widthM"),
            lengthM = o.getDouble("lengthM"),
            grossWeightKg = o.getDouble("grossWeightKg"),
            trailer = o.optJSONObject("trailer")?.let {
                Trailer(it.getDouble("heightM"), it.getDouble("widthM"), it.getDouble("lengthM"), it.getDouble("trainWeightKg"))
            },
            euroStandard = if (o.has("euroStandard")) o.getInt("euroStandard") else null,
            fuel = Fuel.valueOf(o.getString("fuel")),
            connectors = (0 until connectors.length()).map { Connector.valueOf(connectors.getString(it)) }.toSet(),
            minChargerKw = o.getInt("minChargerKw"),
            showTrails = o.getBoolean("showTrails"),
            cruiseMph = o.optDouble("cruiseMph", Vehicle.DEFAULT_CRUISE_MPH), // saved before 0.4: none
            zone = ZoneDetails(
                known("motorhome"), known("vanBody"),
                if (o.has("firstRegistered")) LocalDate.parse(o.getString("firstRegistered")) else null, known("historicTax"), known("original"),
            ),
            quiet = known("quiet") ?: true,
        )
    }
}
