package uk.co.findit.satnav

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import android.util.Log
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.time.LocalDate
import java.util.zip.GZIPInputStream
import org.json.JSONObject
import uk.co.findit.satnav.core.BuildLabel
import uk.co.findit.satnav.core.DamagedFile
import uk.co.findit.satnav.core.DataInstaller
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.online.DataUpdates
import uk.co.findit.satnav.core.OrderFile
import uk.co.findit.satnav.core.PackageManifest
import uk.co.findit.satnav.core.PackagePart
import uk.co.findit.satnav.core.PackageSource
import uk.co.findit.satnav.core.PoiDatabase
import uk.co.findit.satnav.core.SearchDatabase
import uk.co.findit.satnav.zones.ZoneBook
import uk.co.findit.satnav.trails.FileFinder
import uk.co.findit.satnav.trails.FoundTrails
import uk.co.findit.satnav.trails.OrderBook
import uk.co.findit.satnav.trails.ReceivedFile

/**
 * The installed map data, and the import of new data packages (see app/README.md). Everything here
 * blocks except [folder] and [installed].
 */
class MapData(private val context: Context) {
    private val base = context.getExternalFilesDir(null) ?: context.filesDir
    val installer = DataInstaller(File(base, "mapdata"))
    /** The same data, but with what comes over the internet kept apart from an import that isn't finished. */
    val downloads = DataInstaller(File(base, "mapdata"), "downloads")
    val freeBytes: Long get() = StatFs(base.apply { mkdirs() }.path).availableBytes

    /** A package copied here (by adb or a file manager) is moved into place, so it never needs double the space. */
    val dropFolder = File(base, "import")

    @Volatile var installed = installer.installed()
        private set

    /** The folder of an installed part, or null. */
    fun folder(part: DataPart): File? = installed[part]?.folder

    /** A package waiting in [dropFolder], whichever way it was copied there. */
    fun dropped(): File? = listOf(File(dropFolder, PACKAGE_NAME), dropFolder)
        .firstOrNull { File(it, PackageManifest.FILE_NAME).isFile }

    /** Which parts of a received file are new here, in words; empty: none. Nothing older than what is installed counts. */
    fun news(f: ReceivedFile): List<String> = f.parts.mapNotNull { p ->
        val part = DataPart.entries.firstOrNull { it.key == p.id } ?: return@mapNotNull null
        val old = installed[part]
        val age = old?.let { BuildLabel.key(p.build).compareTo(BuildLabel.key(it.build)) } ?: 1
        // With the same label it is the same if its files are; the orders of the lanes are added to when they are installed.
        val new = age > 0 || age == 0 && p.files.any { (path, bytes) -> path != TRAIL_ORDERS && File(old!!.folder, path).length() != bytes }
        if (new) "${part.title}: ${BuildLabel.words(p.build)}" else null
    }

    /** The package in [dropFolder], as one of the received files. */
    fun droppedFile(finder: FileFinder): ReceivedFile? = dropped()?.let { finder.folder(it) }

    /** Clears [dropFolder] if exactly what is in it is in use already. */
    fun tidyDropped() {
        val folder = dropped() ?: return
        val parts = try { PackageManifest.parse(File(folder, PackageManifest.FILE_NAME).readText()).parts } catch (e: Exception) { return }
        if (parts.all { installed[it.part]?.fingerprint == it.fingerprint }) clearDropFolder()
    }

    fun unfinished(): Boolean = installer.unfinished()

    fun discardUnfinished() = installer.discardUnfinished()

    /** What an import would do. */
    class Plan(
        val manifest: PackageManifest, val source: PackageSource, val parts: List<String>,
        /** Each part with its date and the date of what it replaces. */
        val lines: List<String>,
        /** Parts left alone because what is installed is newer. */
        val older: List<String>,
        val bytes: Long, val needed: Long, val free: Long, val moving: Boolean,
        /** Only for a file from another person's device: the last day anything in it can be from. */
        val latest: LocalDate? = null,
    )

    /** [today]: set for a file that comes from another person's device, whose dates can't be trusted either. */
    fun examine(source: PackageSource, moving: Boolean, today: LocalDate? = null): Plan {
        val text = try {
            source.open(PackageManifest.FILE_NAME).use { it.readBytes().decodeToString() }
        } catch (e: IOException) {
            throw IOException("there is no FindIt data package in that folder (no ${PackageManifest.FILE_NAME})")
        }
        val all = try {
            PackageManifest.parse(text)
        } catch (e: org.json.JSONException) {
            throw IOException("the package's ${PackageManifest.FILE_NAME} is damaged")
        }
        // A day or so for clocks that differ.
        val latest = today?.plusDays(2)
        val manifest = if (latest == null) all else all.madeBy(latest)
        if (manifest.parts.isEmpty()) throw IOException("it says it was made in the future. If it wasn't, this device's date is wrong")
        val wanted = installer.wanted(manifest)
        base.mkdirs()
        return Plan(
            manifest, source, wanted.map { it.part.title }, wanted.map { compared(it) }, installer.older(manifest).map { it.part.title }, wanted.sumOf { it.bytes },
            installer.spaceNeeded(manifest, moving), freeBytes, moving, latest,
        )
    }

    private fun compared(p: PackagePart): String {
        val old = installed[p.part]?.build ?: return "${p.part.title}: ${BuildLabel.words(p.build)}"
        val same = BuildLabel.key(old) == BuildLabel.key(p.build)
        return "${p.part.title}: ${BuildLabel.words(p.build)}, " + if (same) "the same date as installed, but not the same data" else "replaces ${BuildLabel.words(old)}"
    }

    /**
     * Installs everything in [plan] that is new, one part at a time. [switched] is called after
     * each part has been switched over: it must reopen whatever was using the old one.
     */
    fun install(plan: Plan, keepGoing: () -> Unit, progress: (String, Long) -> Unit, switched: (DataPart) -> Unit) {
        var before = 0L
        for (part in installer.wanted(plan.manifest)) {
            install(part, plan.source, plan.latest, keepGoing, { what, done -> progress(what, before + done) }, switched)
            before += part.bytes
        }
    }

    private fun install(part: PackagePart, source: PackageSource, latest: LocalDate?, keepGoing: () -> Unit, progress: (String, Long) -> Unit, switched: (DataPart) -> Unit) {
        // Paths in the manifest are inside the part's own folder.
        val inPart = object : PackageSource {
            override fun open(path: String) = source.open("${part.part.key}/$path")
            override fun open(path: String, from: Long) = source.open("${part.part.key}/$path", from)
            override fun expect(files: List<Pair<String, Long>>) = source.expect(files.map { "${part.part.key}/${it.first}" to it.second })
            override fun movable(path: String) = source.movable("${part.part.key}/$path")
        }
        installer.install(part, inPart, keepGoing, { progress(part.part.title, it) }) { folder ->
            progress("${part.part.title}: checking", part.bytes)
            check(part.part, folder, latest)
        }
        installed = installer.installed()
        switched(part.part)
        installer.removeOld()
    }

    /**
     * One part straight from another device, which the user has agreed to. [mayRelease]: the old one may go first if there isn't
     * room for both. [switched] also when that has happened. What has come stays here if it is broken off; see [discard].
     */
    fun receive(part: PackagePart, source: PackageSource, latest: LocalDate, keepGoing: () -> Unit, mayRelease: () -> Boolean, progress: (String, Long) -> Unit, switched: (DataPart) -> Unit) {
        if (installed[part.part]?.fingerprint == part.fingerprint) return // before FindIt was started again
        makeRoom(listOf(part.part), { part.bytes - installer.sizeFetched(part) + SPARE - freeBytes }, mayRelease, switched) {
            installer.keepOnly(listOf(part))
            downloads.discardUnfinished()
        }
        for (again in 2 downTo 0) try {
            return install(part, source, latest, keepGoing, progress, switched)
        } catch (e: DamagedFile) {
            if (again == 0) throw e
            Log.w("FindIt", "Once more: ${e.message}")
        }
    }

    /** [message] is for the user. */
    class NoRoom(message: String) : IOException(message)

    /**
     * Until [lack] is nothing: first what is of no use any more goes, with [tidy]; then the installed [parts], as new ones are on their
     * way. Throws [NoRoom], with nothing in use deleted, if not even that would do.
     */
    fun makeRoom(parts: List<DataPart>, lack: () -> Long, mayRelease: () -> Boolean, switched: (DataPart) -> Unit, tidy: () -> Unit) {
        if (lack() <= 0) return
        tidy()
        installer.removeOld()
        if (lack() <= 0) return
        val old = parts.filter { it in installed && it !in KEPT }.associateWith { installer.sizeInstalled(it) }
        val short = lack() - old.values.sum()
        if (short > 0) throw NoRoom("not enough room: free ${uk.co.findit.satnav.ui.size(short)} more on this device")
        if (!mayRelease()) throw NoRoom("not enough room for the old and the new at once: end the route, then try again")
        for ((part, _) in old.entries.sortedByDescending { it.value }) {
            Log.i("FindIt", "The old ${part.key} goes first, for want of room")
            installer.release(part) {
                installed = installer.installed()
                switched(part)
            }
            // Room can take a moment to be given back.
            for (i in 0 until 20) if (lack() > 0) Thread.sleep(100) else return
        }
    }

    /** Is there too little room for a new one of [bytes] beside the old? */
    fun tight(part: DataPart, bytes: Long): Boolean = part in installed && part !in KEPT && bytes + SPARE > freeBytes

    /** What has come of these and isn't in use. */
    fun discard(parts: Set<DataPart>) = installer.discard(parts)

    /**
     * Downloaded parts are put in use together: all or none. [reopened] makes the app open the new files of a part; if one
     * can't be opened, all the old ones come back. [latest]: nothing in them may be from after it. [byHand]: see [DataUpdates.wanted].
     */
    fun update(parts: Map<DataUpdates.Remote, File>, latest: LocalDate, byHand: Boolean, keepGoing: () -> Unit, reopened: (DataPart) -> Boolean) {
        val ids = parts.keys.map { it.part.part }
        // Not only what the list says: what is written in the files themselves, also in those that stay.
        if (ids.any { it in DataUpdates.SET }) {
            val folders = DataUpdates.SET.associateWith { id -> parts.entries.firstOrNull { it.key.part.part == id }?.value ?: installed[id]?.folder }
            val roads = folders[DataPart.ROUTING]?.let { osmBuild(DataPart.ROUTING, it) }.orEmpty()
            val other = folders.filter { (id, folder) -> folder == null || roads.isEmpty() || !DataUpdates.sameMap(id, osmBuild(id, folder), roads, byHand) }.keys
            if (other.isNotEmpty()) throw IOException("not from the same map: ${other.joinToString { it.title }}")
        }
        // In use it is known by its own files, like the same data from a USB stick.
        downloads.replace(parts.map { it.key.whole to it.value }, keepGoing, { part, folder -> check(part.part, folder, latest) }, { installed = installer.installed() }, reopened)
    }

    /** How much of a download is here. */
    fun arrived(part: PackagePart): Long = minOf(downloads.sizeFetched(part), part.bytes)

    /** Which map the roads in it come from; empty: it doesn't say. */
    private fun osmBuild(part: DataPart, folder: File): String = DataUpdates.sameMoment(
        try {
            when (part) {
                DataPart.ROUTING -> JSONObject(File(folder, "tiles.json").readText()).getString("osm_build")
                DataPart.ZONES -> ZoneBook.load(File(folder, ZONES)).osmBuild
                DataPart.CLOSURES -> checkOrders(CLOSURES) { gunzip(File(folder, CLOSURES)) }.osmBuild
                DataPart.TRAILS -> meta(File(folder, TRAILS), "osm_build")
                DataPart.SEARCH -> meta(File(folder, SEARCH), "osm_timestamp")
                else -> null
            }.orEmpty()
        } catch (e: Exception) {
            Log.w("FindIt", "${part.key} doesn't say which map it is from", e)
            ""
        },
    )

    private fun meta(file: File, key: String): String? = openDatabase(file).use { db ->
        db.prepare("SELECT value FROM meta WHERE key = ?").use {
            it.bindText(1, key)
            if (it.step()) it.getText(0) else null
        }
    }

    /** Opens the data for real. Checksums only prove that it is what was sent. */
    private fun check(part: DataPart, folder: File, latest: LocalDate?) {
        try {
            when (part) {
                DataPart.PLACES -> openDatabase(File(folder, POIS)).let { db -> PoiDatabase(db).use { it.validate() } }
                DataPart.SEARCH -> openDatabase(File(folder, SEARCH)).use {
                    check(SearchDatabase(it).postcodes("EX1", uk.co.findit.satnav.core.LatLon(50.7, -3.5)).isNotEmpty()) { "no postcodes in it" }
                }
                DataPart.MAP -> FileInputStream(File(folder, MAP)).use { input ->
                    val head = ByteArray(8)
                    check(input.read(head) == 8 && String(head, 0, 7) == "PMTiles" && head[7].toInt() == 3) { "not a map file" }
                }
                DataPart.ROUTING -> {
                    JSONObject(File(folder, "tiles.json").readText()).getString("osm_build")
                    JSONObject(File(folder, "way-splits.json").readText())
                    JSONObject(File(folder, "valhalla.android.json").readText()).getJSONObject("mjolnir")
                    checkOrders("warnings.json") { File(folder, "warnings.json").bufferedReader() }
                    check(File(folder, "tiles").isDirectory) { "no tiles in it" }
                    // Unpacked tiles beside the packed ones would be used instead of them.
                    check(File(folder, "tiles").walk().none { it.name.endsWith(".gph") }) { "unexpected tiles in it" }
                }
                DataPart.TRAILS -> {
                    FoundTrails(openDatabase(File(folder, TRAILS)), null).use { check(it.attributions().isNotEmpty()) { "no sources in it" } }
                    // An order that has vanished never reopens a lane by itself: never a plain copy.
                    val orders = File(folder, TRAIL_ORDERS)
                    val book = OrderBook.combine(orders, installed[DataPart.TRAILS]?.folder?.let { File(it, TRAIL_ORDERS) }, orders)
                    check(book.orders.isNotEmpty()) { "no orders in it" }
                    check(latest == null || book.checked?.let { it <= latest } == true) { "its orders are dated in the future" }
                }
                DataPart.ZONES -> {
                    val new = ZoneBook.load(File(folder, ZONES))
                    check(new.fault.isEmpty() && new.schemes.isNotEmpty()) { new.fault.ifEmpty { "no zones in it" } }
                    if (latest != null) {
                        val read = new.schemes.values.mapNotNull { it.read }
                        check(read.isNotEmpty() && read.all { it <= latest }) { "its rules are dated in the future" }
                        val old = installed[DataPart.ZONES]?.folder?.let { ZoneBook.load(File(it, ZONES)) }?.takeIf { it.fault.isEmpty() }
                        check(old == null || read.max() >= old.schemes.values.mapNotNull { it.read }.max()) { "its rules are older than those installed" }
                    }
                }
                DataPart.VOICE -> check(Speaker.complete(folder)) { "a voice is not complete" }
                DataPart.CLOSURES -> for (name in listOf(CLOSURES, ORDERS, UNPLACED, UNPLACED_ORDERS)) {
                    val new = checkOrders(name) { gunzip(File(folder, name)) }
                    // The label of a package is only what it says of itself: closures never lapse because of it.
                    val old = installed[DataPart.CLOSURES]?.folder?.let { File(it, name) }?.takeIf { it.isFile }
                        ?.let { OrderFile.read(name.removeSuffix(".gz"), LocalDate.now(), dated = false) { gunzip(it) } }
                    new.notInPlaceOf(old, latest)?.let { throw IOException("$name: $it") }
                }
            }
        } catch (e: Exception) {
            Log.w("FindIt", "New ${part.key} data failed its check", e)
            throw IOException("the data can't be read (${e.message})")
        }
    }

    /** Only its age is no reason to refuse a file: that is said with every route instead. */
    private fun checkOrders(name: String, open: () -> BufferedReader): OrderFile {
        // Its header has the name without ".gz".
        val file = OrderFile.read(name.removeSuffix(".gz"), LocalDate.now(), dated = false, open = open)
        check(file.whole && (file.records.isNotEmpty() || "unmatched" in name)) { "$name: ${file.why}" }
        return file
    }

    /** What was last opened from another app. Closing it ends a read that hangs. */
    @Volatile var reading: java.io.Closeable? = null

    fun openDocument(uri: Uri): InputStream = (context.contentResolver.openInputStream(uri) ?: throw IOException("the file can't be read")).also { reading = it }

    /** A folder picked with Android's own chooser: on a USB stick, a card or the device itself. */
    fun treeSource(tree: Uri): PackageSource {
        val top = DocumentsContract.getTreeDocumentId(tree)
        val listed = HashMap<String, Map<String, String>>()
        fun children(id: String): Map<String, String> = listed.getOrPut(id) {
            val out = HashMap<String, String>()
            val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            context.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), columns, null, null, null)?.use {
                while (it.moveToNext()) out[it.getString(1)] = it.getString(0)
            }
            out
        }
        fun find(from: String, path: String): String? = path.split('/').fold(from as String?) { id, name -> id?.let { children(it)[name] } }
        // The package's own folder was picked, or the one it lies in.
        val root = if (find(top, PackageManifest.FILE_NAME) == null) find(top, PACKAGE_NAME) ?: top else top
        return object : PackageSource {
            override fun open(path: String): InputStream {
                val id = find(root, path) ?: throw IOException("$path is missing from the package")
                return openDocument(DocumentsContract.buildDocumentUriUsingTree(tree, id))
            }
        }
    }

    /** [movable]: its files may be moved into place, as it is FindIt's own; otherwise they are only read. */
    fun folderSource(folder: File, movable: Boolean): PackageSource = object : PackageSource {
        override fun open(path: String): InputStream = FileInputStream(File(folder, path)).also { reading = it }
        override fun movable(path: String) = if (movable) File(folder, path) else null
    }

    /** What is left of a package that was moved into place. */
    fun clearDropFolder() {
        dropFolder.deleteRecursively()
    }

    companion object {
        const val PACKAGE_NAME = "FindIt-data"
        private const val SPARE = 50L shl 20
        /** New ones are checked against the old, which so can't go first. They are small. */
        private val KEPT = setOf(DataPart.TRAILS, DataPart.ZONES, DataPart.CLOSURES)
        const val POIS = "pois.sqlite"
        const val SEARCH = "search.sqlite"
        const val TRAILS = "trails.sqlite"
        const val ZONES = "zones.json"
        const val TRAIL_ORDERS = "trail-orders.json"
        const val MAP = "map.pmtiles"
        const val CLOSURES = "closures.json.gz"
        const val ORDERS = "orders.json.gz"
        const val UNPLACED = "closures-unmatched.json.gz"
        const val UNPLACED_ORDERS = "orders-unmatched.json.gz"

        fun openDatabase(file: File): SQLiteConnection {
            if (!file.isFile) throw IOException("${file.name} is missing")
            return BundledSQLiteDriver().open(file.absolutePath, SQLITE_OPEN_READONLY)
        }

        fun gunzip(file: File): BufferedReader = GZIPInputStream(FileInputStream(file), 1 shl 16).bufferedReader()
    }
}
