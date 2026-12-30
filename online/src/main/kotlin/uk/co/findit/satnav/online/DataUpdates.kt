package uk.co.findit.satnav.online

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import javax.net.ssl.HttpsURLConnection
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.BuildLabel
import uk.co.findit.satnav.core.DamagedFile
import uk.co.findit.satnav.core.DataInstaller
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.core.PackageFile
import uk.co.findit.satnav.core.PackageManifest
import uk.co.findit.satnav.core.PackagePart
import uk.co.findit.satnav.core.PackageSource
import uk.co.findit.satnav.core.Unpack

/** Reads a file on the internet from any place in it. Tests bring their own. */
fun interface Ranges {
    /** Throws [OnlineError]. Reading may break off at any moment with an [IOException]. */
    fun from(url: String, start: Long): InputStream
}

/**
 * New data from the owner's repository. `manifest.json` there is made by pipeline/rebuild (its README, "Files for SNData").
 * A part comes in pieces, in the background, over as many connections as it takes; each is checked against its size and
 * SHA-256, and the whole is unpacked in a folder of its own. Nothing changes for the app until it puts that in use itself.
 *
 * The parts of [SET] are drawn on the same roads: they are only taken together, and only if all come from the same map.
 *
 * [installer] must keep its unfinished files in a folder of its own, apart from an import by hand.
 */
class DataUpdates(
    private val installer: DataInstaller, private val work: File, private val http: Http, private val ranges: Ranges,
    private val schedule: Schedule, private val freeBytes: () -> Long, private val base: String = BASE, private val assets: String = ASSETS,
) {
    private val listed = File(work, "manifest.json")
    private val state = File(work, "state.json")

    /** When the list of parts was last read, and what went wrong since. */
    val status: SourceStatus get() = schedule.status(LIST)
    val download: SourceStatus get() = schedule.status(PARTS)

    /** Reads the list, at most once a day unless [atOnce]. True if it was read. */
    @Synchronized
    fun look(now: Instant, atOnce: Boolean = false): Boolean {
        if (atOnce) {
            schedule.reset(LIST)
            schedule.reset(PARTS)
        }
        if (!schedule.due(LIST, DAILY, now)) return false
        return try {
            val text = http.get(Request("$base/${PackageManifest.FILE_NAME}", maxBytes = 4L shl 20)).text()
            Untrusted.jsonObject(text)
            if (parse(text).isEmpty()) throw OnlineError(OnlineError.Kind.BAD_DATA)
            listed.replaceWith(text)
            schedule.good(LIST, now)
            true
        } catch (e: OnlineError) {
            // Nothing has been published yet.
            if (e.kind == OnlineError.Kind.NOT_FOUND) schedule.good(LIST, now) else schedule.failed(LIST, e, now)
            false
        } catch (e: IOException) {
            schedule.failed(LIST, OnlineError(OnlineError.Kind.BAD_DATA), now)
            false
        }
    }

    /** A part of the list. [part] has the pieces that are fetched for its files; [whole] what they unpack to, the same as on a USB stick. */
    class Remote internal constructor(val part: PackagePart, val whole: PackagePart, val osmBuild: String, internal val form: String, internal val unpacked: Long, internal val urls: Map<String, String>) {
        /** Room that unpacking takes beside the pieces: one that is used as it is takes none. */
        internal val extra: Long get() = if (form == "files" || form == "file" && part.files.size == 1) 0 else unpacked
    }

    /** What exactly went wrong with the last download, for the log. */
    @Volatile var trouble: String? = null
        private set

    /** Has a list of parts ever been read? */
    val known: Boolean get() = listed.isFile

    /** Something the user can choose: a single part, or the set as one. [parts]: those of it that are new here. */
    class Choice(val all: List<Remote>, val parts: List<Remote>, val state: State) {
        enum class State { NEW, SAME, OLDER }
        val ids: Set<DataPart> get() = all.map { it.part.part }.toSet()
        /** To be downloaded. */
        val bytes: Long get() = parts.sumOf { it.part.bytes }
        /** To be found on this device while it comes: the pieces, and what they unpack to. */
        val room: Long get() = parts.sumOf { it.part.bytes + it.extra }
        val build: String get() = all.maxOf { it.part.build }
    }

    /**
     * What there is, compared with what is installed. [today]: nothing may be from after it. [byHand]: the user asked for it.
     * Then lanes that don't say which map they are from will do, as they do in an import from USB; by itself FindIt never takes them.
     */
    @Synchronized
    fun choices(today: LocalDate, byHand: Boolean = false): List<Choice> {
        val all = try {
            parse(listed.readText())
        } catch (e: IOException) {
            return emptyList() // none yet
        }
        val bad = remembered()
        val have = installer.installed()
        // A day for clocks that differ. Labels of the future would keep out every later update.
        val fits = all.filter { r -> BuildLabel.date(r.part.build)?.let { it <= today.plusDays(1) } == true && bad.optInt(r.part.fingerprint) < MOST_TIMES }
        // The same data may have come on a USB stick: its files say so. Of other data the date decides. The orders of the lanes are
        // added to when they are installed, so for those it is always the date.
        fun same(r: Remote) = have[r.part.part]?.let { it.fingerprint == r.whole.fingerprint || r.part.part == DataPart.TRAILS && BuildLabel.key(it.build) == BuildLabel.key(r.part.build) } ?: false
        fun older(r: Remote) = !same(r) && have[r.part.part]?.build?.let { BuildLabel.key(it) > BuildLabel.key(r.part.build) } ?: false
        fun choice(of: List<Remote>): Choice {
            val new = of.filter { !same(it) && !older(it) }
            return Choice(of, new, if (of.any(::older)) Choice.State.OLDER else if (new.isEmpty()) Choice.State.SAME else Choice.State.NEW)
        }
        val set = fits.filter { it.part.part in SET }
        val build = set.firstOrNull { it.part.part == DataPart.ROUTING }?.osmBuild.orEmpty()
        val good = set.size == SET.size && build.isNotEmpty() && set.all { sameMap(it.part.part, it.osmBuild, build, byHand) }
        return (fits - set.toSet()).map { choice(listOf(it)) } + listOfNotNull(set.takeIf { good }?.let(::choice))
    }

    /** What to take: single parts, and the set as one. [only]: what the user has chosen; null: everything. See [choices]. */
    fun wanted(today: LocalDate, byHand: Boolean = false, only: Set<DataPart>? = null): List<List<Remote>> =
        choices(today, byHand).filter { c -> c.state == Choice.State.NEW && (only == null || c.ids.any { it in only }) }.map { it.parts }

    /** Those of [wanted] that are here, whole, checked and unpacked: each part with its folder. */
    @Synchronized
    fun ready(today: LocalDate, byHand: Boolean = false, only: Set<DataPart>? = null): List<Map<Remote, File>> =
        wanted(today, byHand, only).mapNotNull { set -> set.associateWith { installer.unpacked(it.part) ?: return@mapNotNull null } }

    /** [fetch] is to stop for now. */
    class Paused : IOException()

    /**
     * Downloads what is wanted, from where it broke off last time. Returns when all is here, or it broke off again
     * ([download] says why). [keepGoing] stops it by throwing; what has arrived is kept. [room] is asked to make some for these
     * parts, until the function it is given says 0 or less; false: it can't. It isn't asked while there is anything that can be put in use, as that makes room too.
     */
    @Synchronized
    fun fetch(
        now: Instant, today: LocalDate, keepGoing: () -> Unit, byHand: Boolean = false, only: Set<DataPart>? = null,
        room: (List<DataPart>, () -> Long) -> Boolean = { _, _ -> false }, progress: (PackagePart, Long) -> Unit,
    ) {
        val sets = wanted(today, byHand, only)
        installer.keepOnly(sets.flatten().map { it.part })
        // It goes on from where it broke off, so trying again soon costs nothing.
        if (byHand && download.problem == OnlineError.Kind.NO_CONNECTION) schedule.reset(PARTS)
        for (set in sets) {
            if (!schedule.due(PARTS, Duration.ZERO, now)) return
            // The old data goes only after all of the set is in use.
            val left = set.filter { installer.unpacked(it.part) == null }
            fun lack() = left.sumOf { it.part.bytes + it.extra - installer.sizeFetched(it.part) } + SPARE - freeBytes()
            val other = sets.any { s -> s !== set && s.all { installer.unpacked(it.part) != null } }
            val fits = try { left.isEmpty() || lack() <= 0 || !other && room(left.map { it.part.part }, ::lack) } catch (e: Paused) { return }
            if (!fits) {
                schedule.failed(PARTS, OnlineError(OnlineError.Kind.NO_ROOM), now)
                return
            }
            for (r in left) {
                try {
                    if (!installer.fetched(r.part)) installer.fetch(r.part, Pieces(r), keepGoing) { progress(r.part, it) }
                } catch (e: Paused) {
                    return
                } catch (e: DamagedFile) {
                    // Just after new data has been put there the list and the files can differ for a while. Not for ever, though.
                    remember(remembered().let { it.put(r.part.fingerprint, it.optInt(r.part.fingerprint) + 1) })
                    schedule.reset(LIST)
                    schedule.failed(PARTS, OnlineError(OnlineError.Kind.BAD_DATA, partly = true), now)
                    return
                } catch (e: IOException) {
                    // Whatever the internet does wrong comes as an OnlineError: see Pieces. The rest is this device's own storage.
                    trouble = "${r.part.part.key} at ${installer.sizeFetched(r.part) shr 20} MB, ${freeBytes() shr 20} MB free: ${e.cause ?: e}"
                    schedule.failed(PARTS, e as? OnlineError ?: OnlineError(OnlineError.Kind.NOT_SAVED), now)
                    return
                }
                try {
                    installer.unpack(r.part) { unpack(r, it, keepGoing) }
                } catch (e: Paused) {
                    return
                } catch (e: DamagedFile) {
                    refuse(r.part)
                    schedule.failed(PARTS, OnlineError(OnlineError.Kind.BAD_DATA, partly = true), now)
                    return
                } catch (e: IOException) {
                    schedule.failed(PARTS, OnlineError(OnlineError.Kind.NO_ROOM), now)
                    return
                }
            }
            if (left.isNotEmpty()) schedule.good(PARTS, now)
        }
    }

    private fun unpack(r: Remote, into: File, keepGoing: () -> Unit) {
        val pieces = installer.fetchedFiles(r.part)
        val name = SINGLE[r.part.part]
        when {
            r.form == "files" -> pieces.forEach { if (!it.renameTo(File(into, it.name))) throw IOException("can't move ${it.name}") }
            r.form == "tar" -> Unpack(into, r.unpacked, keepGoing).tar(pieces)
            name == null -> throw DamagedFile("a single file is not enough")
            r.extra == 0L -> if (!pieces[0].renameTo(File(into, name))) throw IOException("can't move $name")
            else -> Unpack(into, r.unpacked, keepGoing).file(pieces, name, gzip = r.form == "gzip")
        }
        // The pieces were right; is it also what the list says is in them? It is known by that from now on.
        val found = into.walk().filter { it.isFile }.associate { it.relativeTo(into).invariantSeparatorsPath to it.length() }
        if (found != r.whole.files.associate { it.path to it.bytes }) throw DamagedFile("other files than the list says")
    }

    /** It arrived whole, but can't be used: never again. */
    @Synchronized
    fun refuse(part: PackagePart) = remember(remembered().put(part.fingerprint, MOST_TIMES))

    /** Something has been put in use, so there may be room now. */
    fun again() = schedule.reset(PARTS)

    /** The user asks again: what was refused gets another chance, perhaps with a newer FindIt. What has arrived is still there. */
    @Synchronized
    fun forgive() {
        state.delete()
    }

    /** Parts and forms this app doesn't know are left out; anything else that is odd makes the whole list useless. */
    private fun parse(text: String): List<Remote> = try {
        val o = JSONObject(text)
        if (o.getInt("format") != 1) throw OnlineError(OnlineError.Kind.BAD_DATA)
        // The files of each part, in the form of a package's own list, checked like that.
        val whole = PackageManifest.parse(text).parts.associateBy { it.part }
        val all = o.getJSONArray("parts").objects().mapNotNull { p ->
            val part = DataPart.entries.firstOrNull { it.key == p.getString("id") } ?: return@mapNotNull null
            val form = p.getString("form").takeIf { it in FORMS } ?: return@mapNotNull null
            val urls = LinkedHashMap<String, String>()
            val pieces = p.getJSONArray("pieces").objects().mapIndexed { i, x ->
                val url = x.getString("url")
                val name = if (form == "files") url.substringAfterLast('/') else "piece-%03d".format(i + 1)
                urls[name] = url
                PackageFile(name, x.getLong("bytes"), x.getString("sha256"))
            }
            val unpacked = p.getLong("unpacked_bytes")
            val files = whole.getValue(part)
            val odd = pieces.isEmpty() || pieces.size > MOST_PIECES || urls.size != pieces.size || unpacked !in 1..MOST_UNPACKED || files.bytes != unpacked ||
                pieces.any { it.bytes !in 1..MOST_PIECE || !SHA.matches(it.sha256) || !NAME.matches(it.path) } ||
                urls.values.any { u -> addresses.none { u.startsWith(it) && PATH.matches(u.substring(it.length)) && ".." !in u } } ||
                (form == "file" || form == "files") && pieces.sumOf { it.bytes } != unpacked
            if (odd) throw OnlineError(OnlineError.Kind.BAD_DATA)
            // '2026-12-23T21:21:27Z' and '20261223T212127Z' are the same moment.
            Remote(PackagePart(part, p.getString("build"), pieces), files, sameMoment(p.optString("osm_build")), form, unpacked, urls)
        }
        if (all.distinctBy { it.part.part }.size != all.size) throw OnlineError(OnlineError.Kind.BAD_DATA)
        all
    } catch (e: OnlineError) {
        throw e
    } catch (e: JSONException) {
        throw OnlineError(OnlineError.Kind.BAD_DATA)
    } catch (e: IOException) {
        throw OnlineError(OnlineError.Kind.BAD_DATA)
    }

    /** Each piece is asked for from the place where the last try broke off. */
    private inner class Pieces(private val r: Remote) : PackageSource {
        override fun open(path: String): InputStream = object : InputStream() {
            private var from = 0L
            private var got = 0L
            private var stream: InputStream? = null
            override fun skip(n: Long): Long = if (stream == null) n.also { from += it } else stream!!.skip(n).also { got += it }
            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                // All of it had arrived already, but it hadn't been checked yet.
                val whole = r.part.files.first { it.path == path }.bytes
                if (stream == null && from == whole) return -1
                try {
                    val n = (stream ?: ranges.from(r.urls.getValue(path), from).also { stream = it }).read(b, off, len)
                    if (n > 0) got += n
                    // A connection can also break off without a word.
                    if (n < 0 && from + got < whole) throw OnlineError(OnlineError.Kind.NO_CONNECTION, partly = true)
                    return n
                } catch (e: OnlineError) {
                    throw e
                } catch (e: IOException) {
                    throw OnlineError(OnlineError.Kind.NO_CONNECTION, cause = e, partly = true)
                }
            }
            override fun close() = stream?.close() ?: Unit
        }
    }

    /** How often each part that arrived was no good. */
    private fun remembered(): JSONObject = try {
        JSONObject(state.readText())
    } catch (e: IOException) {
        JSONObject()
    } catch (e: JSONException) {
        JSONObject()
    }

    private fun remember(o: JSONObject) = state.replaceWith(o.toString())

    private val addresses = listOf("$base/", "$assets/")

    companion object {
        const val BASE = "https://raw.githubusercontent.com/SimonRafferty/SNData/main"
        const val ASSETS = "https://github.com/SimonRafferty/SNData/releases/download"
        const val LIST = "data-list"
        const val PARTS = "data-parts"
        /** Drawn on the same roads: with roads of another day a gate can stand open. */
        val SET = setOf(DataPart.ROUTING, DataPart.CLOSURES, DataPart.ZONES, DataPart.TRAILS, DataPart.SEARCH)
        /** What the only file of a part is called in the app. */
        private val SINGLE = mapOf(DataPart.MAP to "map.pmtiles", DataPart.SEARCH to "search.sqlite", DataPart.PLACES to "pois.sqlite", DataPart.ZONES to "zones.json")
        private val FORMS = setOf("file", "gzip", "tar", "files")
        private val DAILY: Duration = Duration.ofHours(24)
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")
        private val PATH = Regex("[A-Za-z0-9._/-]{1,200}")
        private val SHA = Regex("[0-9a-f]{64}")
        private const val MOST_TIMES = 2
        private const val MOST_PIECES = 20
        private const val MOST_PIECE = 1_900_000_000L
        private const val MOST_UNPACKED = 8_000_000_000L
        private const val SPARE = 100L shl 20

        /** Does a part of [SET] made from the map [own] go with roads from the map [roads]? "" is not known. */
        fun sameMap(part: DataPart, own: String, roads: String, byHand: Boolean) = own == roads || byHand && part == DataPart.TRAILS && own.isEmpty()

        fun sameMoment(text: String) = text.replace("-", "").replace(":", "")
    }
}

/** From GitHub, which sends every download on to a server of its own; to no other. Sends nothing but the word "FindIt". */
class GithubRanges : Ranges {
    override fun from(url: String, start: Long): InputStream {
        var next = url
        try {
            for (hop in 0..3) {
                val u = URL(next)
                if (u.protocol != "https" || u.host != "github.com" && !u.host.endsWith(".githubusercontent.com")) throw OnlineError(OnlineError.Kind.BAD_DATA)
                val c = u.openConnection() as HttpsURLConnection
                c.connectTimeout = 10_000
                c.readTimeout = 20_000
                c.instanceFollowRedirects = false
                c.useCaches = false
                c.setRequestProperty("User-Agent", "FindIt")
                c.setRequestProperty("Accept-Encoding", "identity")
                if (start > 0) c.setRequestProperty("Range", "bytes=$start-")
                val code = c.responseCode
                if (code == (if (start > 0) 206 else 200)) return c.inputStream
                if (code == 200) { // it doesn't do parts of a file: read over what is here already
                    val all = c.inputStream
                    val buffer = ByteArray(1 shl 16)
                    var left = start
                    while (left > 0) {
                        val n = all.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                        if (n < 0) throw OnlineError(OnlineError.Kind.BAD_DATA)
                        left -= n
                    }
                    return all
                }
                val to = c.getHeaderField("Location")
                c.disconnect()
                if (code !in 301..308 || to == null) throw OnlineError(if (code == 404) OnlineError.Kind.NOT_FOUND else if (code == 429) OnlineError.Kind.TOO_MANY else OnlineError.Kind.SERVER)
                next = URL(u, to).toString()
            }
        } catch (e: OnlineError) {
            throw e
        } catch (e: IOException) {
            throw OnlineError(OnlineError.Kind.NO_CONNECTION, cause = e)
        }
        throw OnlineError(OnlineError.Kind.SERVER)
    }
}
