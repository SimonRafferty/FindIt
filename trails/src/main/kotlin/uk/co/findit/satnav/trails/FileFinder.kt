package uk.co.findit.satnav.trails

import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.ZipFile
import org.json.JSONException
import uk.co.findit.satnav.core.PackageManifest

/** What another device or person can send to FindIt. */
enum class ReceivedKind(val title: String) {
    MAPS("Maps and voices"), PACKAGE("Map data folder"), COPY("Keys and favourites"), LANES("Lanes and tours")
}

/** A file, or for [ReceivedKind.PACKAGE] a folder, that FindIt can open. */
class ReceivedFile(
    val kind: ReceivedKind, val file: File,
    /** Null for a folder. */
    val bytes: Long?,
    /** When it was saved on this device, by the clock of then; null: that clock wasn't set. */
    val savedMs: Long?,
    /** When it was made on the other device, where the file says so. */
    val made: LocalDateTime?,
    /** False: still on its way, or cut short. */
    val whole: Boolean,
    /** The map data in it. */
    val parts: List<MapPack.HeadPart> = emptyList(),
)

/**
 * Looks through the storage of the device for files that FindIt can open, so that nobody has to hunt for them, and no
 * file picker of Android's is needed: some head units have none. What a file is shows in its content; receivers change names.
 */
class FileFinder(
    /** For a file that starts like a copy of keys and favourites: when it was made. Null: it isn't one. */
    private val copyMade: (ByteArray) -> LocalDateTime?,
    /** Folders that are none of our business, such as FindIt's own. */
    private val skip: Set<File> = emptySet(),
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    /**
     * Calls [found] for each, as it comes. [first] are the places where received files usually are; then everything under [roots] is
     * looked through, nearest the top first, for [mostMs] at the most. False if that wasn't enough for all of it.
     */
    fun look(first: List<File>, roots: List<File>, mostMs: Long = 30_000, keepGoing: () -> Unit = {}, found: (ReceivedFile) -> Unit): Boolean {
        val end = clockMs() + mostMs
        val seen = HashSet<File>()
        val waiting = ArrayDeque<Pair<File, Int>>()
        (first + roots).forEach { waiting.add(it to 0) }
        while (waiting.isNotEmpty()) {
            val (folder, depth) = waiting.removeFirst()
            // The same storage often has several names.
            val real = try { folder.canonicalFile } catch (e: IOException) { continue }
            if (real in skip || !seen.add(real)) continue
            val inside = real.listFiles() ?: continue
            if (inside.any { it.name == PackageManifest.FILE_NAME }) {
                val p = folder(real)
                if (p != null) {
                    found(p)
                    continue
                }
            }
            for (f in inside.sortedByDescending { it.lastModified() }) {
                keepGoing()
                if (clockMs() > end) return false
                when {
                    f.name.startsWith(".") -> Unit
                    f.isDirectory -> if (depth < DEPTH) waiting.add(f to depth + 1)
                    else -> try { recognise(f)?.let(found) } catch (e: IOException) { } catch (e: SecurityException) { }
                }
            }
        }
        return true
    }

    /** Null: nothing for FindIt. */
    fun recognise(f: File): ReceivedFile? {
        val ending = f.extension.lowercase(Locale.ROOT)
        val bytes = f.length()
        if (ending in OTHERS || bytes < 16) return null
        val start = f.inputStream().use { input ->
            val b = ByteArray(1024)
            var n = 0
            while (n < b.size) { val got = input.read(b, n, b.size - n); if (got < 0) break; n += got }
            b.copyOf(n)
        }
        if (MapPack.looksLikeOne(start)) {
            val head = f.inputStream().use { MapPack.head(it) }
            val made = head?.let { try { LocalDateTime.parse(it.created) } catch (e: java.time.format.DateTimeParseException) { null } }
            return ReceivedFile(ReceivedKind.MAPS, f, bytes, saved(f), made, head?.bytes == bytes, head?.parts.orEmpty())
        }
        copyMade(start)?.let { return ReceivedFile(ReceivedKind.COPY, f, bytes, saved(f), it, true) }
        if (bytes > Limits.FILE_BYTES) return null
        val lanes = when {
            start[0] == 'P'.code.toByte() && start[1] == 'K'.code.toByte() -> if (ending == "findit" || ending == "mapi") true else holdsLanes(f)
            // XML in any encoding shows its brackets among the first bytes.
            else -> ending == "gpx" || "<gpx" in String(start, Charsets.ISO_8859_1).replace("\u0000", "").lowercase(Locale.ROOT)
        }
        return if (lanes) ReceivedFile(ReceivedKind.LANES, f, bytes, saved(f), null, true) else null
    }

    private fun holdsLanes(f: File) = try {
        ZipFile(f).use { it.getEntry(ShareFile.MANIFEST) != null || it.getEntry("mapi.properties") != null }
    } catch (e: IOException) { false } catch (e: IllegalArgumentException) { false }

    /** A map data folder; null: it isn't one. */
    fun folder(folder: File): ReceivedFile? {
        val parts = manifest(folder)?.parts?.takeIf { all -> all.any { File(folder, it.part.key).isDirectory } } ?: return null
        val whole = parts.all { p -> p.files.all { File(folder, "${p.part.key}/${it.path}").length() == it.bytes } }
        return ReceivedFile(
            ReceivedKind.PACKAGE, folder, parts.sumOf { it.bytes }, saved(File(folder, PackageManifest.FILE_NAME)), null, whole,
            parts.map { p -> MapPack.HeadPart(p.part.key, p.build, p.files.associate { it.path to it.bytes }) },
        )
    }

    /** Head units without a clock of their own begin in 1970 or in the year they were made. */
    private fun saved(f: File): Long? = f.lastModified().takeIf { it > 1_700_000_000_000 }

    companion object {
        private fun manifest(folder: File): PackageManifest? = try {
            File(folder, PackageManifest.FILE_NAME).takeIf { it.length() < 32 shl 20 }?.let { PackageManifest.parse(it.readText()) }
        } catch (e: IOException) { null } catch (e: JSONException) { null } catch (e: RuntimeException) { null }

        /**
         * True if it is gone. Of a map data folder only what its own list names goes, and folders that are empty then: it
         * may be the top of somebody's USB stick, with other things in it.
         */
        fun delete(f: ReceivedFile): Boolean {
            if (f.kind != ReceivedKind.PACKAGE) return f.file.delete() || !f.file.exists()
            val parts = manifest(f.file)?.parts ?: return false
            for (p in parts) {
                val top = File(f.file, p.part.key)
                val inside = top.canonicalFile
                for (x in p.files) File(top, x.path).let { if (it.canonicalFile.startsWith(inside)) it.delete() }
                top.walkBottomUp().filter { it.isDirectory }.forEach { it.delete() } // only the empty ones can go
            }
            if (parts.any { p -> p.files.any { File(f.file, "${p.part.key}/${it.path}").exists() } }) return false
            // The list last: until then it can be tried again.
            return File(f.file, PackageManifest.FILE_NAME).delete().also { f.file.delete() }
        }

        private const val DEPTH = 8

        /** Never ours, whatever is in them: not opened at all. */
        private val OTHERS = ("jpg jpeg png gif webp heic dng bmp svg mp4 mkv avi mov 3gp ts mp3 m4a aac ogg opus wav flac amr mid pdf doc docx xls xlsx ppt pptx " +
            "apk apks xapk obb so dex jar db sqlite pmtiles gz tar rar 7z iso html htm css js csv log").split(' ').toSet()

        private val AT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm", Locale.ROOT)

        /** Date and time come first: many file pickers show only the beginning, and by name the newest is the last. */
        fun name(what: String, made: LocalDateTime, ending: String) = "${AT.format(made)} ${SafeText.fileName(what)}.$ending"
    }
}
