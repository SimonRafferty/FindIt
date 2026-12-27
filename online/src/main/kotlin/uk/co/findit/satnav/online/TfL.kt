package uk.co.findit.satnav.online

import java.time.Instant
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.LatLon

/** Transport for London's road disruptions, no key (api.tfl.gov.uk, Unified API). Only streets given with their own lines are used. */
class TfL : Feed {
    override val id = "tfl"
    override val title = "Transport for London"
    override val credit = "Powered by TfL Open Data"
    override val key: KeyName? = null

    override fun fetch(http: Http, key: Secret?, now: Instant) =
        FeedNews(parse(http.get(Request("https://api.tfl.gov.uk/Road/all/Disruption?stripContent=false")).text()), now)

    companion object {
        private val PLANNED = setOf("works", "planned events")

        internal fun parse(text: String): List<LiveItem> {
            if (!text.trimStart().startsWith("[")) throw OnlineError(OnlineError.Kind.BAD_DATA)
            return Untrusted.jsonList(text).objects().flatMap { disruption(it) }
        }

        private fun disruption(o: JSONObject): List<LiveItem> {
            val id = o.words("id") ?: return emptyList()
            val status = o.words("status").orEmpty()
            if (status.contains("clear", ignoreCase = true) || o.optBoolean("isProvisional")) return emptyList()
            val planned = o.words("category").orEmpty().lowercase() in PLANNED
            val spells = o.many("recurringSchedules").mapNotNull { s ->
                (instant(s.words("startTime")) ?: return@mapNotNull null) to (instant(s.words("endTime")) ?: return@mapNotNull null)
            }
            return o.many("streets").mapIndexedNotNull { i, s ->
                val kind = s.words("closure").orEmpty().lowercase()
                val closed = kind == "closed" || kind == "full closure"
                // "Partial closure" and the like; "Open" says that nothing is shut.
                if (!closed && ("partial" !in kind && "restrict" !in kind && "lane" !in kind)) return@mapIndexedNotNull null
                val name = Untrusted.words(s.words("name"), 120)
                val roads = roads(name)
                val lines = s.many("segments").mapNotNull { line(it.words("lineString")) }
                val way = s.words("directions").orEmpty()
                val travel = when {
                    Regex("\\b(both|all)\\b", RegexOption.IGNORE_CASE).containsMatchIn(way) -> Travel.BOTH
                    else -> Travel(false, Travel.bearingIn(way) ?: return@mapIndexedNotNull null)
                }
                if (roads.isEmpty() || lines.isEmpty()) return@mapIndexedNotNull null
                LiveItem(
                    "tfl", "$id/$i", closed, roads, Lines.joined(lines), null, travel,
                    start = instant(o.words("startDateTime")), end = instant(o.words("endDateTime")), spells = spells, planned = planned,
                    text = Untrusted.words("${title(roads)}: ${if (closed) "closed" else "partly closed"}${if (travel.both) "" else " " + way.lowercase()}"),
                )
            }
        }

        /** "[A315] STAINES ROAD (TW4 )" is the A315 and Staines Road. */
        internal fun roads(name: String): List<String> {
            val number = Regex("\\[([ABM]\\d{1,4}(?:\\(M\\))?)]").findAll(name).map { it.groupValues[1] }.toList()
            val street = name.replace(Regex("\\[[^]]*]"), " ").replace(Regex("\\([^)]*\\)?"), " ").replace(Regex("\\s+"), " ").trim()
            return number + listOf(street).filter { it.isNotEmpty() }
        }

        private fun title(roads: List<String>) = roads.joinToString(" ") { r ->
            if (r.any { it.isDigit() }) r else r.lowercase().split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
        }

        private fun line(text: String?): List<LatLon>? = try {
            val a = JSONArray(text ?: return null)
            List(a.length()) { i -> a.getJSONArray(i).let { place(it.getDouble(1), it.getDouble(0)) } ?: return null }.takeIf { it.size in 2..2000 }
        } catch (e: JSONException) {
            null
        }
    }
}
