package uk.co.findit.satnav.online

import java.io.StringReader
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/**
 * Traffic Wales: motorways and trunk roads, as RSS, no key (traffic.wales/developers). Each item is one
 * line of text and one point, so a closure shuts the road at that point only, not up to where it ends.
 */
class TrafficWales : Feed {
    override val id = "traffic-wales"
    override val title = "Traffic Wales"
    override val credit = "Traffic Wales © Crown copyright"
    override val key: KeyName? = null

    override fun fetch(http: Http, key: Secret?, now: Instant): FeedNews {
        val most = 2L shl 20
        val sudden = parse(http.get(Request("$BASE/incidents-events/rss.xml", maxBytes = most)).text(), planned = false)
        val works = parse(http.get(Request("$BASE/roadworks/rss.xml", maxBytes = most)).text(), planned = true)
        return FeedNews(sudden + works, now)
    }

    companion object {
        private const val BASE = "https://traffic.wales/feeds"
        private val STAMP = DateTimeFormatter.ofPattern("d/M/uuuu H:mm")
        private val ROAD = Regex("^[AM]\\d{1,4}(\\(M\\))?$")
        private val SHUT = Regex("\\b(road|carriageway|carriageways|bridge|tunnel|all lanes)( is| are)? (fully )?closed\\b|\\b(road|carriageway|full) closure\\b|^closed\\b", RegexOption.IGNORE_CASE)
        /** Closed only for some, or not the road itself. */
        private val NOT_ALL = Regex("\\bclosed (to|for)\\b|\\bslip\\b|\\blay-?by|\\bfoot(way|path)|\\bcycle|\\bhard shoulder|\\bservices\\b", RegexOption.IGNORE_CASE)
        private val LANE = Regex("\\blanes?( \\w+)? (is |are )?closed\\b|\\blane closures?\\b", RegexOption.IGNORE_CASE)
        private val DAILY = Regex("\\b([01]\\d|2[0-3])([0-5]\\d) ?- ?([01]\\d|2[0-4])([0-5]\\d)\\b")

        internal fun parse(xml: String, planned: Boolean): List<LiveItem> = items(xml).mapNotNull { item(it, planned) }

        private fun item(o: Map<String, String>, planned: Boolean): LiveItem? {
            val title = Untrusted.words(o["title"], 400)
            val parts = title.split(" :").map { it.trim(' ', ':') }.filter { it.isNotEmpty() }
            val road = parts.firstOrNull()?.takeIf { ROAD.matches(it) } ?: return null
            val spot = o["georss:point"].orEmpty().trim().split(Regex("[\\s,]+")).mapNotNull { it.toDoubleOrNull() }
            val at = if (spot.size == 2) place(spot[0], spot[1]) else null
            if (NOT_ALL.containsMatchIn(title)) return null
            val lane = LANE.containsMatchIn(title)
            val closed = !lane && parts.drop(1).any { SHUT.containsMatchIn(it) }
            if (at == null || !closed && !lane) return null
            val travel = if (Regex("\\b(both|all) directions\\b", RegexOption.IGNORE_CASE).containsMatchIn(title)) Travel.BOTH else {
                Travel(false, Travel.bearingIn(title) ?: return null) // no direction given: it can't be placed
            }
            val about = o["description"].orEmpty()
            val end = time(about, "(?:Expected end time|End Date)")
            val start = time(about, "Start time")
            if (planned && end == null) return null
            return LiveItem(
                "traffic-wales", o["guid"] ?: title, closed, listOf(road), emptyList(), at, travel, start = start, end = end,
                daily = DAILY.find(title)?.destructured?.let { (h, m, h2, m2) -> h.toInt() * 60 + m.toInt() to minOf(1440, h2.toInt() * 60 + m2.toInt()) }?.takeIf { it.first != it.second },
                planned = planned, text = Untrusted.words("$road: ${parts.drop(1).joinToString(", ")}"),
            )
        }

        private fun time(text: String, label: String): Instant? = Regex("$label:\\s*(\\d{1,2}/\\d{1,2}/\\d{4} \\d{1,2}:\\d{2})").find(text)?.let {
            try {
                LocalDateTime.parse(it.groupValues[1], STAMP).atZone(LONDON).toInstant()
            } catch (e: DateTimeException) {
                null
            }
        }

        /** The items' plain fields. Document types are refused: they can pull in other files, or blow up in memory. */
        private fun items(xml: String): List<Map<String, String>> {
            if (Regex("<!(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(xml)) throw OnlineError(OnlineError.Kind.BAD_DATA)
            val out = ArrayList<Map<String, String>>()
            var channel = false
            val handler = object : DefaultHandler() {
                var item: HashMap<String, String>? = null
                val text = StringBuilder()
                override fun startElement(uri: String?, local: String?, name: String, a: Attributes?) {
                    if (name == "channel") channel = true
                    if (name == "item") item = HashMap()
                    text.setLength(0)
                }
                override fun characters(c: CharArray, from: Int, length: Int) {
                    if (text.length < 20_000) text.append(c, from, length)
                }
                override fun endElement(uri: String?, local: String?, name: String) {
                    if (name == "item") item?.let { out.add(it) }.also { item = null } else item?.put(name, text.toString().trim())
                }
            }
            try {
                SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(xml.trim())), handler)
            } catch (e: SAXException) {
                throw OnlineError(OnlineError.Kind.BAD_DATA)
            }
            if (!channel) throw OnlineError(OnlineError.Kind.BAD_DATA)
            return out
        }
    }
}
