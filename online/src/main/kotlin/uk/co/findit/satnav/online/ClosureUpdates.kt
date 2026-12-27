package uk.co.findit.satnav.online

import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.zip.GZIPInputStream
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.DataInstaller
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.core.OrderFile
import uk.co.findit.satnav.core.PackageManifest
import uk.co.findit.satnav.core.PackagePart
import uk.co.findit.satnav.core.PackageSource

/** Closures and orders that are downloaded and checked, waiting to be put in use. */
class ReadyUpdate internal constructor(internal val part: PackagePart, internal val folder: File, internal val created: Instant)

/**
 * New closures and orders from the owner's repository. It is a small
 * data package holding only the `closures` part, so the app's own installer puts it in place in one step.
 * Until that step, and if anything at all goes wrong, the files in use stay.
 */
class ClosureUpdates(
    private val installer: DataInstaller, private val work: File, private val http: Http, private val schedule: Schedule,
    private val base: String = BASE,
) {
    private val state = File(work, "state.json")

    val status: SourceStatus get() = schedule.status(ID)

    /** Looks for an update, at most once a day, and downloads it. Null: nothing new, or it didn't work ([status] says which). */
    @Synchronized
    fun fetch(now: Instant): ReadyUpdate? {
        if (!schedule.due(ID, DAILY, now)) return null
        return try {
            download(now).also { schedule.good(ID, now) }
        } catch (e: OnlineError) {
            schedule.failed(ID, e, now)
            null
        } catch (e: IOException) {
            schedule.failed(ID, OnlineError(OnlineError.Kind.BAD_DATA), now)
            null
        }
    }

    private fun download(now: Instant): ReadyUpdate? {
        val text = try {
            http.get(Request("$base/${PackageManifest.FILE_NAME}", maxBytes = 1 shl 16)).text()
        } catch (e: OnlineError) {
            if (e.kind == OnlineError.Kind.NOT_FOUND) return null else throw e // nothing published yet
        }
        Untrusted.jsonObject(text) // refuses what could upset the parser
        val manifest = try {
            PackageManifest.parse(text)
        } catch (e: JSONException) {
            throw OnlineError(OnlineError.Kind.BAD_DATA)
        }
        val created = instant(manifest.created) ?: throw OnlineError(OnlineError.Kind.BAD_DATA)
        val part = manifest.parts.singleOrNull()?.takeIf { it.part == DataPart.CLOSURES } ?: throw OnlineError(OnlineError.Kind.BAD_DATA)
        if (part.files.map { it.path }.toSet() != FILES || part.files.size != FILES.size) throw OnlineError(OnlineError.Kind.BAD_DATA)
        if (part.files.any { it.bytes > MOST_BYTES }) throw OnlineError(OnlineError.Kind.TOO_LARGE)
        if (created > now.plus(Duration.ofDays(1))) throw OnlineError(OnlineError.Kind.BAD_DATA)

        val known = remembered()
        if (part.fingerprint == known.optString("refused") || part.fingerprint == installer.installed()[DataPart.CLOSURES]?.fingerprint) return null
        if (created.epochSecond <= known.optLong("created", Long.MIN_VALUE)) return null

        val folder = File(work, "update-${part.fingerprint}")
        work.listFiles()?.filter { it.isDirectory && it != folder }?.forEach { it.deleteRecursively() }
        folder.mkdirs()
        for (f in part.files) {
            val target = File(folder, f.path)
            if (target.length() == f.bytes && sum(target) == f.sha256) continue // from an earlier try
            http.download(Request("$base/${DataPart.CLOSURES.key}/${f.path}", maxBytes = f.bytes), target)
            // Just after a push the list and the files can differ for some minutes: later it will be right.
            if (target.length() != f.bytes || sum(target) != f.sha256) {
                target.delete()
                throw OnlineError(OnlineError.Kind.BAD_DATA)
            }
        }
        return try {
            check(folder, now)
            ReadyUpdate(part, folder, created)
        } catch (e: Refused) {
            // It would be refused every day: don't fetch it again.
            remember(known.put("refused", part.fingerprint))
            folder.deleteRecursively()
            if (e.broken) throw OnlineError(OnlineError.Kind.BAD_DATA) else null
        }
    }

    /**
     * Puts it in use, when no route is being planned or driven. Throws, with the old files still in
     * use, if it can't. Afterwards the app must open its closure files again, and then call
     * `DataInstaller.removeOld()`; until then the old ones stay on the disk.
     */
    @Synchronized
    fun install(ready: ReadyUpdate, now: Instant) {
        val source = object : PackageSource {
            override fun open(path: String): InputStream = FileInputStream(File(ready.folder, path))
        }
        installer.install(ready.part, source, {}, {}) { folder ->
            // Again: a newer package may have been put in by hand since the download.
            try {
                check(folder, now)
            } catch (e: Refused) {
                throw IOException("it is damaged, or older than what is in use")
            }
        }
        remember(JSONObject().put("created", ready.created.epochSecond))
        ready.folder.deleteRecursively()
    }

    private class Refused(val broken: Boolean) : Exception()

    /** Every file must be whole, and none may be older than the one in use. */
    private fun check(folder: File, now: Instant) {
        val today = now.atZone(LONDON).toLocalDate()
        val inUse = installer.installed()[DataPart.CLOSURES]?.folder
        for (name in FILES) {
            val plain = name.removeSuffix(".gz")
            val read = OrderFile.read(plain, today, dated = false) { unpacked(File(folder, name)).bufferedReader() }
            if (!read.whole || read.records.isEmpty() && "unmatched" !in name) throw Refused(true)
            val new = age(File(folder, name)) ?: throw Refused(true)
            // A date in the future would keep out every later update.
            if (new.first.toLocalDate() > today.plusDays(1) || new.second > today.plusDays(1)) throw Refused(true)
            val old = inUse?.let { age(File(it, name)) } ?: continue
            if (new.first < old.first || new.first == old.first && new.second < old.second) throw Refused(false)
        }
    }

    /** The newest order in a file, and the day it was built; null when it doesn't say. */
    private fun age(file: File): Pair<LocalDateTime, LocalDate>? = try {
        val head = unpacked(file).bufferedReader().use { JSONObject((it.readLine() ?: return null) + "]}") }
        LocalDateTime.parse(head.getString("dtro_newest").take(19)) to LocalDate.parse(head.getString("build_date"))
    } catch (e: IOException) {
        null
    } catch (e: JSONException) {
        null
    } catch (e: java.time.DateTimeException) {
        null
    }

    /** Stops a small file from unpacking into an endless one. */
    private fun unpacked(file: File): InputStream = object : FilterInputStream(GZIPInputStream(FileInputStream(file), 1 shl 16)) {
        var left = MOST_UNPACKED
        override fun read(): Int = super.read().also { if (it >= 0) count(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count(it) }
        fun count(n: Int) {
            left -= n
            if (left < 0) throw IOException("too large")
        }
    }

    private fun sum(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) digest.update(buffer, 0, input.read(buffer).also { if (it < 0) return digest.digest().joinToString("") { b -> "%02x".format(b) } })
        }
    }

    private fun remembered(): JSONObject = try {
        JSONObject(state.readText())
    } catch (e: IOException) {
        JSONObject()
    } catch (e: JSONException) {
        JSONObject()
    }

    private fun remember(o: JSONObject) = state.replaceWith(o.toString())

    companion object {
        const val BASE = "https://raw.githubusercontent.com/SimonRafferty/SNData/main/live"
        const val ID = "closure-updates"
        private val DAILY: Duration = Duration.ofHours(24)
        private val FILES = setOf("closures.json.gz", "orders.json.gz", "closures-unmatched.json.gz", "orders-unmatched.json.gz")
        /** Now about 1 and 3 MB. */
        private const val MOST_BYTES = 20L shl 20
        private const val MOST_UNPACKED = 100L shl 20
    }
}
