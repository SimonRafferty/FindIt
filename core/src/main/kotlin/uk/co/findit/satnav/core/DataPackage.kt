package uk.co.findit.satnav.core

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.DateTimeException
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** The parts of the map data. Each is replaced as a whole, and on its own. */
enum class DataPart(val key: String, val title: String) {
    PLACES("places", "Places"), SEARCH("search", "Search"), CLOSURES("closures", "Closures and orders"),
    ROUTING("routing", "Roads for routing"), MAP("map", "Map"), VOICE("voice", "Voices"),
    TRAILS("trails", "Green lanes"), ZONES("zones", "Clean air zones and tolls"),
}

/**
 * A part's build label: a date, and often a time ("2026-12-24", "2026-12-24 22:46", "20261223T212127Z").
 * Builds of one day are told apart by the time; a label without one is the oldest of its day.
 */
object BuildLabel {
    /** For comparing: labels sort by age. */
    fun key(build: String): String = build.filter { it.isDigit() }.take(14).padEnd(14, '0')

    fun date(build: String): LocalDate? = try {
        LocalDate.parse(key(build).take(8), DateTimeFormatter.BASIC_ISO_DATE)
    } catch (e: DateTimeException) {
        null
    }

    /** "24 December 2026, 22:46" */
    fun words(build: String): String {
        val day = date(build)?.format(DAY) ?: return build
        val time = key(build).substring(8, 12)
        return if (time == "0000") day else "$day, ${time.take(2)}:${time.drop(2)}"
    }

    private val DAY = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK)
}

class PackageFile(val path: String, val bytes: Long, val sha256: String)

class PackagePart(val part: DataPart, val build: String, val files: List<PackageFile>) {
    val bytes: Long get() = files.sumOf { it.bytes }

    /** Changes when any file does: tells whether the part is already installed, or half copied. */
    val fingerprint: String by lazy {
        val all = files.sortedBy { it.path }.joinToString("\n") { "${it.path} ${it.bytes} ${it.sha256}" }
        hex(MessageDigest.getInstance("SHA-256").digest(all.toByteArray())).take(16)
    }
}

/** manifest.json of a data package: the format is described in app/README.md. */
class PackageManifest(val created: String, val parts: List<PackagePart>) {
    /**
     * For a package from someone else: without the parts that say they were made after [latest]. Such a part would
     * never be replaced by a true one again, and would make the app think that it is later than it is.
     */
    fun madeBy(latest: LocalDate) = PackageManifest(created, parts.filter { p -> BuildLabel.date(p.build)?.let { it <= latest } == true })

    companion object {
        const val FILE_NAME = "manifest.json"
        private val SHA = Regex("[0-9a-f]{64}")

        fun parse(json: String): PackageManifest {
            val o = JSONObject(json)
            if (o.getInt("format") != 1) throw IOException("the package is for a newer FindIt")
            val parts = o.getJSONArray("parts").objects().mapNotNull { p ->
                val part = DataPart.entries.firstOrNull { it.key == p.getString("id") } ?: return@mapNotNull null
                val files = p.getJSONArray("files").objects().map { f ->
                    PackageFile(f.getString("path"), f.getLong("bytes"), f.getString("sha256"))
                }
                if (files.isEmpty() || files.any { !safe(it.path) || it.bytes < 0 || !SHA.matches(it.sha256) }) {
                    throw IOException("the package's list of files is damaged")
                }
                PackagePart(part, p.getString("build"), files)
            }
            if (parts.isEmpty() || parts.distinctBy { it.part }.size != parts.size) throw IOException("the package's list of files is damaged")
            return PackageManifest(o.optString("created"), parts)
        }

        /** Relative, with no way out of the folder. */
        internal fun safe(path: String) = path.isNotEmpty() && '\\' !in path && ':' !in path &&
            path.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }
}

/** Where a package is read from. */
interface PackageSource {
    fun open(path: String): InputStream

    /** The same, without its first [from] bytes. */
    fun open(path: String, from: Long): InputStream = open(path).also { input ->
        try { skip(input, from) } catch (e: IOException) { input.close(); throw e }
    }

    /** These will be opened next, in this order, each from that byte on. For a source that is far away. */
    fun expect(files: List<Pair<String, Long>>) = Unit

    /** The file itself when it may be moved instead of copied (it is in the app's own folder). */
    fun movable(path: String): File? = null
}

private fun skip(input: InputStream, bytes: Long) {
    var left = bytes
    val buffer = ByteArray(1 shl 16)
    while (left > 0) {
        val jumped = input.skip(left)
        val n = if (jumped > 0) jumped else input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()).toLong()
        if (n <= 0) return
        left -= n
    }
}

/** A file isn't what the list says it should be. */
class DamagedFile(message: String) : IOException(message)

/** What is installed: folder and build of each part. */
class InstalledPart(val folder: File, val build: String, val fingerprint: String)

/**
 * Keeps the map data under [root]: `parts/<part>-<fingerprint>/` folders, and `installed.json`,
 * which says which of them are in use. A part is copied into `staging/`, checked, renamed into
 * `parts/`, and only then named in installed.json, itself replaced by a rename. So whatever goes
 * wrong, and whenever, installed.json names complete, checked data: the old or the new.
 */
class DataInstaller(private val root: File, stagingName: String = "staging") {
    private val pointer = File(root, "installed.json")
    private val partsDir = File(root, "parts")
    private val staging = File(root, stagingName)

    fun installed(): Map<DataPart, InstalledPart> = try {
        val o = if (pointer.exists()) JSONObject(pointer.readText()) else JSONObject()
        DataPart.entries.filter { o.has(it.key) }.associateWith { p ->
            val e = o.getJSONObject(p.key)
            InstalledPart(File(partsDir, e.getString("folder")), e.getString("build"), e.getString("fingerprint"))
        }.filterValues { it.folder.isDirectory }
    } catch (e: org.json.JSONException) {
        emptyMap()
    }

    /** Parts of [manifest] that differ from what is installed and aren't older than it. */
    fun wanted(manifest: PackageManifest): List<PackagePart> {
        val have = installed()
        return manifest.parts.filter { p ->
            val old = have[p.part]
            old == null || old.fingerprint != p.fingerprint && BuildLabel.key(p.build) >= BuildLabel.key(old.build)
        }.sortedBy { it.part }
    }

    /** Parts of [manifest] that were made before the installed ones: never installed. */
    fun older(manifest: PackageManifest): List<PackagePart> {
        val have = installed()
        return manifest.parts.filter { p -> have[p.part]?.let { BuildLabel.key(p.build) < BuildLabel.key(it.build) && it.fingerprint != p.fingerprint } == true }
    }

    /**
     * Free space needed before starting: one part at a time, and each old part goes once its
     * replacement is in use, so far less than a second full set. Nothing for files that are moved.
     */
    fun spaceNeeded(manifest: PackageManifest, moving: Boolean): Long {
        if (moving) return SPARE
        val have = installed()
        var change = 0L
        var peak = 0L
        for (p in wanted(manifest)) {
            val already = sizeOf(stagingOf(p))
            peak = maxOf(peak, change + p.bytes - already)
            change += p.bytes - already - (have[p.part]?.let { sizeOf(it.folder) } ?: 0)
        }
        return if (peak == 0L) 0 else peak + SPARE
    }

    /** True if an import was interrupted and can carry on. */
    fun unfinished(): Boolean = staging.listFiles()?.isNotEmpty() == true

    fun discardUnfinished() {
        staging.deleteRecursively()
    }

    /**
     * Installs [part]. [validate] is given the finished folder and throws if it can't be used.
     * [progress] gets the bytes dealt with so far. Throws, with the old part still in use, if
     * anything fails; copied files are kept so that trying again carries on from there.
     */
    fun install(
        part: PackagePart, source: PackageSource, keepGoing: () -> Unit, progress: (Long) -> Unit, validate: (File) -> Unit,
    ) {
        fetch(part, source, keepGoing, progress)
        put(part, keepGoing, validate)
    }

    /** The first half of [install]: brings the files here and checks each. Nothing changes for whoever uses the old ones. */
    fun fetch(part: PackagePart, source: PackageSource, keepGoing: () -> Unit, progress: (Long) -> Unit) {
        val folder = stagingOf(part)
        folder.mkdirs()
        val finished = File(folder, FINISHED)
        val done = if (finished.exists()) finished.readLines().toHashSet() else HashSet()
        var total = 0L
        source.expect(part.files.filter { it.path !in done || File(folder, it.path).length() != it.bytes }.map { it.path to usable(halfOf(File(folder, it.path)), it.bytes) })
        FileOutputStream(finished, true).use { log ->
            for (f in part.files) {
                keepGoing()
                val target = File(folder, f.path)
                if (f.path !in done || target.length() != f.bytes) {
                    target.parentFile!!.mkdirs()
                    val before = total
                    bring(f, source, target, keepGoing) { progress(before + it) }
                    // Only listed once it is safely written and its checksum agrees.
                    log.write((f.path + "\n").toByteArray())
                    log.fd.sync()
                }
                total += f.bytes
                progress(total)
            }
        }
    }

    /** Every file of it is here, and has been checked. */
    fun fetched(part: PackagePart): Boolean {
        val folder = stagingOf(part)
        val done = File(folder, FINISHED).takeIf { it.isFile }?.readLines()?.toHashSet() ?: return false
        return part.files.all { it.path in done && File(folder, it.path).length() == it.bytes }
    }

    /** Deletes what has been fetched of any other part. */
    fun keepOnly(parts: List<PackagePart>) {
        val names = parts.map { stagingOf(it).name }.toSet()
        staging.listFiles()?.filter { it.name !in names }?.forEach { it.deleteRecursively() }
    }

    /** The files that [fetch] has brought, in order. */
    fun fetchedFiles(part: PackagePart): List<File> = part.files.map { File(stagingOf(part), it.path) }

    /** What [unpack] has made of them; null: not yet. */
    fun unpacked(part: PackagePart): File? = File(stagingOf(part), UNPACKED).takeIf { it.isDirectory }

    /** Unpacks what has been fetched, all of it or nothing. The packed files go afterwards. */
    fun unpack(part: PackagePart, work: (File) -> Unit) {
        val fresh = File(stagingOf(part), "$UNPACKED.new")
        fresh.deleteRecursively()
        fresh.mkdirs()
        work(fresh)
        if (!moved(fresh, File(stagingOf(part), UNPACKED))) throw IOException("can't unpack ${part.part.title}")
        fetchedFiles(part).forEach { it.delete() }
    }

    /** How much of it takes up room here already. */
    fun sizeFetched(part: PackagePart): Long = sizeOf(stagingOf(part))

    /** The second half of [install]: puts fetched files in use. */
    private fun put(part: PackagePart, keepGoing: () -> Unit, validate: (File) -> Unit) = put(listOf(part to stagingOf(part)), keepGoing) { _, folder -> validate(folder) }

    /**
     * Puts parts in use together, and has the app open them: [reopened] is asked for each, after [switched]. If it says no or fails
     * in any way, all the old ones are in use again, and are opened again.
     */
    fun replace(
        parts: List<Pair<PackagePart, File>>, keepGoing: () -> Unit, validate: (PackagePart, File) -> Unit, switched: () -> Unit, reopened: (DataPart) -> Boolean,
    ) {
        val ids = parts.map { it.first.part }
        val old = installed().let { now -> ids.associateWith { now[it] } }
        fun opens(part: DataPart) = try {
            reopened(part)
        } catch (e: Throwable) { // whatever it is, the old data worked
            false
        }
        put(parts, keepGoing, validate)
        switched()
        val failed = ids.filterNot(::opens)
        if (failed.isNotEmpty()) {
            putBack(old)
            switched()
            ids.forEach(::opens)
            throw IOException("can't be opened: ${failed.joinToString { it.title }}")
        }
        removeOld()
    }

    /** Puts several parts in use in one move: all, or none if one of them fails [validate] or anything else goes wrong. */
    fun put(parts: List<Pair<PackagePart, File>>, keepGoing: () -> Unit, validate: (PackagePart, File) -> Unit) {
        for ((part, folder) in parts) {
            keepGoing()
            try {
                validate(part, folder)
            } catch (e: Exception) {
                folder.deleteRecursively()
                throw IOException("${part.part.title}: ${e.message}", e)
            }
        }
        partsDir.mkdirs()
        point(parts.associate { (part, folder) ->
            val final = File(partsDir, "${part.part.key}-${part.fingerprint}")
            final.deleteRecursively() // left over from an earlier try: it isn't in use, or it wouldn't be wanted
            File(folder, FINISHED).delete()
            if (!moved(folder, final)) throw IOException("can't put ${part.part.title} in place")
            part.part to InstalledPart(final, part.build, part.fingerprint)
        })
        parts.forEach { (_, folder) -> if (folder.name == UNPACKED) folder.parentFile?.deleteRecursively() }
    }

    /** Copies or moves one file, checking it on the way. */
    private fun bring(f: PackageFile, source: PackageSource, target: File, keepGoing: () -> Unit, progress: (Long) -> Unit) {
        val own = source.movable(f.path)
        if (own != null) {
            if (own.length() == f.bytes) {
                FileInputStream(own).use { check(f, it, null, 0, MessageDigest.getInstance("SHA-256"), keepGoing, progress) }
                if (moved(own, target)) return
            }
        }
        // A half-copied file carries on from where it stopped: what is there is read back first,
        // so the checksum covers what is really on the disk.
        val half = halfOf(target)
        val keep = usable(half, f.bytes)
        val sum = MessageDigest.getInstance("SHA-256")
        var have = 0L
        if (keep > 0) {
            if (keep < half.length()) RandomAccessFile(half, "rw").use { it.setLength(keep) }
            FileInputStream(half).use { have = feed(it, sum, null, keepGoing) {} }
        } else {
            half.delete()
        }
        try {
            source.open(f.path, have).use { input ->
                FileOutputStream(half, true).use { output ->
                    check(f, input, output, have, sum, keepGoing, progress)
                    output.fd.sync()
                }
            }
        } catch (e: DamagedFile) {
            half.delete()
            throw e
        }
        // The checksum is of what was read, not of what is on the disk: something else may have written there as well.
        if (half.length() != f.bytes) {
            half.delete()
            throw DamagedFile("${f.path} was not written properly: try again")
        }
        if (!moved(half, target)) throw IOException("can't write ${f.path}")
    }

    private fun halfOf(target: File) = File(target.path + ".half")

    /**
     * So much of a half-copied file is safe to go on from. It is written to the storage for good every [BLOCK]; what came after
     * that may be garbage if the device lost its power, as head units do when the ignition is turned off.
     */
    private fun usable(half: File, whole: Long): Long {
        val n = half.length()
        return if (n > whole) 0 else maxOf(0, n - 2 * BLOCK)
    }

    /** A rename: all at once, or not at all. It never turns into a copy. */
    private fun moved(from: File, to: File): Boolean = try {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        true
    } catch (e: IOException) {
        false
    }

        private fun check(
        f: PackageFile, input: InputStream, output: FileOutputStream?, have: Long, sum: MessageDigest,
        keepGoing: () -> Unit, progress: (Long) -> Unit,
    ) {
        val read = have + feed(input, sum, output, keepGoing) { progress(have + it) }
        if (read < f.bytes) throw IOException("${f.path} is cut short: copy the package again")
        if (read > f.bytes || hex(sum.digest()) != f.sha256) throw DamagedFile("${f.path} is damaged: copy the package again")
    }

    private fun feed(input: InputStream, sum: MessageDigest, output: FileOutputStream?, keepGoing: () -> Unit, progress: (Long) -> Unit): Long {
        val buffer = ByteArray(1 shl 18)
        var total = 0L
        var safe = 0L
        while (true) {
            keepGoing()
            val n = input.read(buffer)
            if (n < 0) return total
            output?.write(buffer, 0, n)
            sum.update(buffer, 0, n)
            total += n
            if (output != null && total - safe >= BLOCK) {
                output.fd.sync()
                safe = total
            }
            progress(total)
        }
    }

    /**
     * Takes a part out of use before its replacement has come, for want of room: the only case in which there is none for a while.
     * Its files go once [letGo] has made the app close them.
     */
    fun release(part: DataPart, letGo: () -> Unit) {
        val old = installed()[part] ?: return
        point(mapOf(part to null))
        letGo()
        old.folder.deleteRecursively()
    }

    fun sizeInstalled(part: DataPart): Long = installed()[part]?.let { sizeOf(it.folder) } ?: 0

    /** Deletes whatever has been fetched of these, in whichever version. */
    fun discard(parts: Set<DataPart>) {
        staging.listFiles()?.filter { f -> parts.any { f.name.startsWith("${it.key}-") } }?.forEach { it.deleteRecursively() }
    }

    /** New files can't be opened after all: what was there before is in use again (null: nothing was). Before [removeOld]. */
    fun putBack(old: Map<DataPart, InstalledPart?>) = point(old)

    private fun point(changes: Map<DataPart, InstalledPart?>) {
        val o = JSONObject()
        for ((p, v) in installed() + changes) if (v != null) o.put(p.key, JSONObject().put("folder", v.folder.name).put("build", v.build).put("fingerprint", v.fingerprint))
        val fresh = File(root, "installed.json.new")
        FileOutputStream(fresh).use {
            it.write(o.toString(1).toByteArray())
            it.fd.sync()
        }
        if (!moved(fresh, pointer)) throw IOException("can't switch to the new data")
    }

    /** Deletes parts no longer in use. Call it once nothing has the old files open. */
    fun removeOld() {
        val used = installed().values.map { it.folder.name }.toSet()
        if (pointer.exists() && used.isEmpty()) return // unreadable list: touch nothing
        partsDir.listFiles()?.filter { it.name !in used }?.forEach { it.deleteRecursively() }
    }

    private fun stagingOf(p: PackagePart) = File(staging, "${p.part.key}-${p.fingerprint}")

    private fun sizeOf(f: File): Long = f.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    private companion object {
        const val FINISHED = "finished.txt"
        const val UNPACKED = "unpacked"
        const val SPARE = 50L shl 20
        const val BLOCK = 4L shl 20
    }
}

internal fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
