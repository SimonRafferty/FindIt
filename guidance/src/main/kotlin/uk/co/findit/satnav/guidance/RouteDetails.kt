package uk.co.findit.satnav.guidance

import org.json.JSONArray
import org.json.JSONObject
import uk.co.findit.satnav.core.Edge

/** One lane before a junction. [ways] are the arrows painted on it; [use] is true when it serves the route. */
data class Lane(val ways: Set<LaneArrow>, val use: Boolean, /** The arrow to follow, when [use]. */ val follow: LaneArrow?)

/** In the order of the engine's bits, from 2 up. */
enum class LaneArrow(internal val bit: Int) {
    AHEAD(2), SHARP_LEFT(4), LEFT(8), SLIGHT_LEFT(16), SLIGHT_RIGHT(32), RIGHT(64), SHARP_RIGHT(128), U_TURN(256),
    MERGE_LEFT(512), MERGE_RIGHT(1024),
}

/** What the engine says about a manoeuvre that core's Manoeuvre doesn't keep. */
data class ManoeuvreDetail(
    /** Names at the start of the new road, where they differ from those further on. */
    val beginNames: List<String> = emptyList(),
    /** Motorway junction number, "25". */
    val exitNumber: String? = null,
    /** Road numbers on the sign. */
    val branches: List<String> = emptyList(),
    /** Places on the sign. */
    val towards: List<String> = emptyList(),
    /** Left to right; empty when not known, or when none is marked as the one to use. */
    val lanes: List<Lane> = emptyList(),
) {
    companion object {
        val NONE = ManoeuvreDetail()

        /**
         * The details in one raw answer of the engine: for each leg, one for each manoeuvre, in order.
         * Lanes are only there when the request had `"turn_lanes": true`.
         */
        fun parse(answer: String): List<List<ManoeuvreDetail>> =
            JSONObject(answer).getJSONObject("trip").getJSONArray("legs").objects().map { leg ->
                leg.getJSONArray("maneuvers").objects().map { of(it) }
            }

        private fun of(m: JSONObject): ManoeuvreDetail {
            val sign = m.optJSONObject("sign")
            fun texts(key: String) = sign?.optJSONArray(key)?.objects().orEmpty().map { it.optString("text") }.filter { it.isNotEmpty() }
            val names = m.optJSONArray("begin_street_names")
            return ManoeuvreDetail(
                names?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
                texts("exit_number_elements").firstOrNull(), texts("exit_branch_elements"), texts("exit_toward_elements"),
                lanes(m.optJSONArray("lanes")?.objects().orEmpty()),
            )
        }

        private fun lanes(raw: List<JSONObject>): List<Lane> {
            // "active" also suits the junction after this one; "valid" only this one. No marks at all: no guessing.
            val key = listOf("active", "valid").firstOrNull { k -> raw.any { it.optInt(k) > 1 } } ?: return emptyList()
            return raw.map { o ->
                val follow = LaneArrow.entries.firstOrNull { o.optInt(key) and it.bit != 0 }
                Lane(LaneArrow.entries.filterTo(LinkedHashSet()) { o.optInt("directions") and it.bit != 0 }, follow != null, follow)
            }
        }

        private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
    }
}

/** A piece of the road driven, by metres from the start of the route. Same words for class, use and surface as the engine. */
data class RoadPiece(
    val fromM: Double, val toM: Double, val names: List<String>, val roadClass: String, val use: String = "road",
    /** Null: not known. */
    val surface: String? = null,
    val kmh: Double = 0.0,
    /** How built-up it is, 0 to 15. */
    val density: Int = 0,
) {
    /** Certainly a surfaced public road. Anything unclear counts as part of a green lane. */
    val properRoad: Boolean
        get() = roadClass in PUBLIC && surface in PAVED && use !in NOT_ROADS

    companion object {
        private val PUBLIC = setOf("motorway", "trunk", "primary", "secondary", "tertiary", "unclassified", "residential")
        private val PAVED = setOf("paved_smooth", "paved", "paved_rough")
        private val NOT_ROADS = setOf("track", "driveway", "alley", "parking_aisle", "service_road", "footway", "path", "bridleway", "cycleway")

        /** From core's check of a leg. [legStartM]: metres from the start of the route to that leg. */
        fun of(edges: List<Edge>, legStartM: Double): List<RoadPiece> {
            var reached = 0.0
            return edges.mapNotNull { e ->
                val from = maxOf(e.fromM, reached) // overlapping pieces of the check give the same road twice
                if (e.toM <= from) return@mapNotNull null
                reached = e.toM
                RoadPiece(legStartM + from, legStartM + e.toM, e.names, e.roadClass, e.use, e.surface, e.kmh, e.density)
            }
        }
    }
}

/** The green lane that is leg [leg] of the route. Its line is only roughly right: the off-road guide of the trails module leads along it. */
data class LaneStretch(val fromM: Double, val toM: Double, val leg: Int)
