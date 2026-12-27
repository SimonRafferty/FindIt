package uk.co.findit.satnav.online

import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import org.json.JSONObject
import uk.co.findit.satnav.core.LatLon

/**
 * National Highways, Road and Lane Closures v2.0: England's motorways and main A roads. DATEX II 3.4
 * as JSON. Written from the official specification and its samples
 * (developer.data.nationalhighways.co.uk); **never tried against the real service**, which needs a key.
 */
class NationalHighways : Feed {
    override val id = "national-highways"
    override val title = "National Highways (England)"
    override val credit = "Powered by National Highways’ Transport Data Feeds"
    override val key = KeyName.NATIONAL_HIGHWAYS

    override fun fetch(http: Http, key: Secret?, now: Instant): FeedNews {
        val secret = key ?: throw OnlineError(OnlineError.Kind.NO_KEY)
        val items = LinkedHashMap<String, LiveItem>()
        var asOf = now
        var calls = 0
        // The whole network each time. The times only say which day: for a day ahead, and for sudden
        // closures (which the service asks to be given a start) a day back.
        for ((type, from, to) in listOf(Triple("unplanned", now.minus(DAY), now), Triple("planned", now, now.plus(DAY)))) {
            var url: String? = "$BASE?closureType=$type&startDateTime=${stamp(from)}&endDateTime=${stamp(to)}"
            while (url != null) {
                if (++calls > MOST_CALLS) return FeedNews(items.values.toList(), asOf, complete = false)
                val answer = http.get(
                    Request(url, mapOf("Ocp-Apim-Subscription-Key" to secret.reveal(), "X-Response-MediaType" to "application/json", "X-Data-Format" to "DATEXII", "Accept" to "application/json"), keyed = true),
                )
                val page = parse(answer.text(), type == "planned")
                for (i in page.items) items[i.id] = i
                asOf = minOf(asOf, page.asOf)
                // A link that can't be followed is a fault: it must not pass for the end of the list.
                url = answer.header("x-next")?.let { next(it) ?: throw OnlineError(OnlineError.Kind.BAD_DATA) }
            }
        }
        return FeedNews(items.values.toList(), asOf)
    }

    companion object {
        private const val BASE = "https://api.data.nationalhighways.co.uk/roads/v2.0/closures"
        /** 10 a minute are allowed for each key. */
        private const val MOST_CALLS = 8
        private val DAY: Duration = Duration.ofDays(1)
        private val STAMP = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC)
        private fun stamp(t: Instant) = STAMP.format(t.truncatedTo(ChronoUnit.SECONDS))

        /** The link to the next page, only if it leads to the same service: the key goes with it. */
        internal fun next(link: String): String? = try {
            val u = URI(BASE).resolve(link.trim())
            if (u.scheme == "https" && u.host == URI(BASE).host && u.port == -1 && u.userInfo == null && u.path == URI(BASE).path) u.toString() else null
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: java.net.URISyntaxException) {
            null
        }

        private val SHUT = setOf("roadClosed", "carriagewayClosures", "closedPermanentlyForTheWinter")
        /** Not part of the road that is driven on. */
        private val NOT_ROAD = setOf("cycleTrack", "footpath", "layBy", "emergencyArea")
        private val NOT_LANES = setOf("hardShoulder", "layBy", "cycleLane", "busStop", "centralReservation", "emergencyLane", "setDownArea", "escapeLane", "lh", "rh")
        private val SLIPS = setOf("entrySlipRoad", "exitSlipRoad", "slipRoads", "connectingCarriageway")
        private val COMPASS = mapOf(
            "northBound" to 0, "northEastBound" to 45, "eastBound" to 90, "southEastBound" to 135,
            "southBound" to 180, "southWestBound" to 225, "westBound" to 270, "northWestBound" to 315,
        )

        internal fun parse(text: String, planned: Boolean): FeedNews {
            val payload = Untrusted.jsonObject(text).optJSONObject("D2Payload") ?: throw OnlineError(OnlineError.Kind.BAD_DATA)
            val asOf = instant(payload.words("publicationTime")) ?: throw OnlineError(OnlineError.Kind.BAD_DATA)
            val out = ArrayList<LiveItem>()
            for (s in payload.many("situation")) {
                if ((s.optJSONObject("headerInformation")?.words("informationStatus") ?: "real") != "real") continue // an exercise or a test
                for (r in s.many("situationRecord")) r.optJSONObject("sitRoadOrCarriagewayOrLaneManagement")?.let { out += record(it, planned) }
            }
            return FeedNews(out, asOf)
        }

        /** An "extendedG" value stands for the one given beside it. */
        private fun value(o: JSONObject?): String? = o?.words("value")?.let { if (it == "extendedG") o.words("extendedValueG") else it }

        private fun record(r: JSONObject, planned: Boolean): List<LiveItem> {
            val id = r.words("idG") ?: return emptyList()
            val validity = r.optJSONObject("validity")
            if (validity?.words("validityStatus") == "suspended" || r.words("probabilityOfOccurrence") == "riskOf") return emptyList()
            val times = validity?.optJSONObject("validityTimeSpecification")
            val start = instant(times?.words("overallStartTime"))
            val end = instant(times?.words("overallEndTime"))
            // Finished works stay in the feed for a week: only the times tell. Works without an end can't be told.
            if (planned && (start == null || end == null)) return emptyList()
            val type = value(r.optJSONObject("roadOrCarriagewayOrLaneManagementType"))
            val contraflow = type == "contraflow" || r.optJSONObject("roadOrCarriagewayOrLaneManagementExtensionG")?.optBoolean("hasContraFlow") == true
            val place = r.optJSONObject("locationReference") ?: return emptyList()
            val parts = place.optJSONObject("locLocationGroupByList")?.many("locationContainedInGroup") ?: listOf(place)
            return parts.flatMapIndexed { i, p -> part("$id/$i", p, type, contraflow, start, end, planned) }
        }

        /**
         * One place of a record: the main carriageway, its slip road, or one item for each when it names both.
         * A closed main carriageway must never pass for its slip road: where it isn't plain which is meant, it is the main one.
         */
        private fun part(id: String, p: JSONObject, type: String?, contraflow: Boolean, start: Instant?, end: Instant?, planned: Boolean): List<LiveItem> {
            val linear = p.optJSONObject("locLinearLocation")
            val spot = p.optJSONObject("locPointLocation")
            val more = (linear ?: spot)?.optJSONObject("supplementaryPositionalDescription")
            val carriageways = more?.many("carriageway").orEmpty()
            val driven = carriageways.filter { kind(it) !in NOT_ROAD }
            if (carriageways.isNotEmpty() && driven.isEmpty()) return emptyList()
            val element = p.optJSONObject("locSingleRoadLinearLocation")?.many("linearWithinLinearElement")?.firstOrNull()
                ?: spot?.many("pointAlongLinearElement")?.firstOrNull()
            val code = element?.optJSONObject("linearElement")?.optJSONObject("locLinearElementByCode")
            val road = code?.words("roadName")
            val described = more?.words("locationDescription")
            // What the record itself calls it decides; its description only when it says nothing.
            val (slips, main) = driven.partition { kind(it) in SLIPS }
            val named = driven.any { kind(it) != null }
            val elementType = code?.optJSONObject("linearElementByCodeExtensionG")?.words("linearElementType")
            val isSlip = if (elementType != null) "Slip" in elementType else onlySlip(described.orEmpty())
            val groups = when {
                !named -> listOf(isSlip to driven)
                else -> listOf(false to main, true to slips).filter { it.second.isNotEmpty() }
            }

            val word = element?.words("directionOnLinearSection") ?: element?.words("directionAtPoint")
            val relative = element?.words("directionRelativeOnLinearSection") ?: element?.words("directionRelativeAtPoint")
            val travel = if (word == "bothWays" || word == "allDirections" || relative == "both") Travel.BOTH else {
                Travel(false, COMPASS[word] ?: Travel.bearingIn(described), alongLine = relative == "aligned")
            }
            var line = linear?.optJSONObject("gmlLineString")?.optJSONObject("locGmlLineString")?.let { line(it) }.orEmpty()
            if (relative == "opposite") line = line.reversed()
            val at = spot?.optJSONObject("pointByCoordinates")?.optJSONObject("pointCoordinates")
                ?.let { place(it.optDouble("latitude"), it.optDouble("longitude")) }
            if (line.size < 2 && at == null) return emptyList()
            return groups.mapNotNull { (slip, ways) ->
                val state = state(ways, type, contraflow)
                val closed = state == State.SHUT
                if (state == State.NOTHING) null else LiveItem(
                    "national-highways", if (slip && groups.size > 1) "$id/slip" else id, closed, listOfNotNull(road),
                    if (line.size > 1) listOf(line) else emptyList(), at.takeIf { line.size < 2 },
                    if (relative == "opposite") travel.copy(alongLine = true) else travel, slip, state == State.BADLY_SLOWER,
                    start, end, planned = planned,
                    text = Untrusted.words((described ?: road ?: "Road") + if (closed) ": closed" else ": lane closed"),
                )
            }
        }

        private fun kind(c: JSONObject): String? = value(c.optJSONObject("carriageway"))

        private val SLIP_WORDS = Regex("\\b(slip|link) ?roads?\\b", RegexOption.IGNORE_CASE)
        private val MAIN_WORDS = Regex("\\b(between|carriageway|mainline|main line)\\b", RegexOption.IGNORE_CASE)

        /** "J24 exit slip road", but not "between the J24 exit slip road and the J24 entry slip road": that is the road between them. */
        private fun onlySlip(described: String) = SLIP_WORDS.findAll(described).count() == 1 && !MAIN_WORDS.containsMatchIn(described)

        private enum class State { SHUT, SLOWER, BADLY_SLOWER, NOTHING }

        /**
         * Shut only when no lane is left. The lanes of each place count for more than the kind of the
         * whole record, which may cover other places too. With a contraflow, traffic still gets through.
         */
        private fun state(carriageways: List<JSONObject>, type: String?, contraflow: Boolean): State {
            var shut = 0
            var open = 0
            var restricted = 0
            var usable: Int? = null
            for (c in carriageways) {
                for (l in c.many("lane")) {
                    val use = value(l.optJSONObject("laneUsage"))
                    if (use in NOT_LANES) continue
                    val status = l.optJSONObject("laneExtensionG")?.optJSONObject("impactOnLanes")?.optJSONObject("impactExtensionG")?.words("lanesStatus")
                    if (status == "closed") shut += if (use == "allLanesCompleteCarriageway") 99 else 1
                    else if (status != null) open++
                }
                val impact = c.optJSONObject("carriagewayExtensionG")?.optJSONObject("impactOnCarriageway") ?: continue
                restricted += impact.optInt("numberOfLanesRestricted")
                if (impact.has("numberOfOperationalLanes")) usable = (usable ?: 0) + impact.optInt("numberOfOperationalLanes")
            }
            open = maxOf(open, usable ?: 0)
            shut = maxOf(shut, if (usable != null) restricted else 0)
            val gone = open == 0 && (type in SHUT || shut > 0 && usable == 0 || shut >= 99)
            return when {
                gone && !contraflow -> State.SHUT
                gone || shut > 0 && shut >= open && open > 0 -> State.BADLY_SLOWER
                shut > 0 -> State.SLOWER
                else -> State.NOTHING
            }
        }

        /** "lat lon lat lon ...": the order in all the samples of version 2. */
        private fun line(o: JSONObject): List<LatLon> {
            val step = if (o.optInt("srsDimension", 2) == 3) 3 else 2
            val n = o.words("posList").orEmpty().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toDoubleOrNull() ?: return emptyList() }
            if (n.size % step != 0 || n.size > 40_000) return emptyList()
            return (n.indices step step).map { place(n[it], n[it + 1]) ?: return emptyList() }
        }
    }
}
