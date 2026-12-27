package uk.co.findit.satnav

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.co.findit.satnav.online.DeviceCopy
import uk.co.findit.satnav.trails.FileFinder
import uk.co.findit.satnav.trails.ReceivedFile
import uk.co.findit.satnav.trails.ReceivedKind

/** The page of received files: FindIt finds them itself, so it doesn't depend on a file picker. */
class ReceivedModel(private val context: Context, private val scope: CoroutineScope, private val data: MapData, private val nowMs: () -> Long) {
    /** Only these are shown. */
    var kinds by mutableStateOf(emptySet<ReceivedKind>())
        private set
    /** May FindIt look? */
    var allowed by mutableStateOf(mayRead())
        private set
    /** [news]: the map data in it that isn't here yet. [no]: why it can't be opened; null: it can. */
    class Found(val f: ReceivedFile, val news: List<String>, val no: String?)

    /** Those that can be opened come first, then the newest. */
    var files by mutableStateOf(emptyList<Found>())
        private set
    var looking by mutableStateOf(false)
        private set
    /** Some of the storage wasn't reached in the time there was. */
    var incomplete by mutableStateOf(false)
        private set
    var freeBytes by mutableStateOf(0L)
        private set
    /** Why the last one couldn't be deleted. */
    var note by mutableStateOf<String?>(null)
        private set
    /** The file that was opened last, if FindIt can delete it: offered once what was in it is in. */
    var taken by mutableStateOf<ReceivedFile?>(null)
    private var open = false
    private var job: Job? = null

    fun begin(kinds: Set<ReceivedKind>) {
        this.kinds = kinds
        open = true
        allowed = mayRead()
        look()
    }

    fun end() {
        open = false
        job?.cancel()
        looking = false
        files = emptyList()
    }

    /** Back from Android's page or question about it. */
    fun recheck() {
        val before = allowed
        allowed = mayRead()
        if (open && allowed && !before) look()
    }

    fun look() {
        job?.cancel()
        files = emptyList()
        incomplete = false
        note = null
        looking = true
        job = scope.launch {
            val wanted = kinds
            val all = withContext(Dispatchers.IO) {
                val here = coroutineContext
                freeBytes = data.freeBytes
                val finder = { skip: Set<File> -> FileFinder({ start -> DeviceCopy.madeMs(start)?.let { local(it) } }, skip) }
                fun show(f: ReceivedFile) {
                    if (f.kind !in wanted) return
                    val found = judged(f)
                    // Shown as they come: a big card can take a while.
                    scope.launch { if (here[Job]?.isActive == true && files.none { it.f.same(f) }) files = sorted(files + found) }
                }
                // Put in FindIt's own folder from a computer: no permission is needed for that.
                data.droppedFile(finder(emptySet()))?.let(::show)
                if (!allowed) return@withContext true
                val roots = roots()
                val first = roots.flatMap { r -> USUAL.map { File(r, it) } }.filter { it.isDirectory }
                // Other apps' private folders can't hold what was sent to the user, and FindIt's own hold its data.
                val skip = roots.flatMap { r -> listOf("Android/data", "Android/obb").map { File(r, it).canonicalFile } }.toSet()
                finder(skip).look(first, roots, keepGoing = { here.ensureActive() }, found = ::show)
            }
            incomplete = !all
            looking = false
        }
    }

    /** The same stick can be there twice, in two places. */
    private fun ReceivedFile.same(o: ReceivedFile) = kind == o.kind && file.name == o.file.name && bytes == o.bytes && savedMs != null && savedMs == o.savedMs

    private fun sorted(all: List<Found>) = all.sortedWith(compareBy<Found> { it.no != null }.thenByDescending { x -> x.f.made?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli() ?: x.f.savedMs ?: 0 })

    private fun judged(f: ReceivedFile): Found {
        val maps = f.kind == ReceivedKind.MAPS || f.kind == ReceivedKind.PACKAGE
        val news = if (maps) data.news(f) else emptyList()
        val no = when {
            !f.whole -> "Not all here: still arriving, or cut short"
            maps && news.isEmpty() -> "Already installed, or older than what is"
            f.kind == ReceivedKind.COPY && f.made != null && DeviceCopy.tooOld(f.made!!.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), nowMs()) ->
                "Over an hour old, so it can't be opened any more"
            else -> null
        }
        return Found(f, news, no)
    }

    /** Is it the one that a computer put in FindIt's own folder? */
    fun isDropped(f: ReceivedFile) = f.file.startsWith(data.dropFolder)

    /** For good: Android has no bin for these. */
    fun delete(f: ReceivedFile) {
        note = null
        scope.launch {
            val gone = withContext(Dispatchers.IO) {
                try {
                    if (isDropped(f)) data.clearDropFolder().let { !f.file.exists() } else FileFinder.delete(f)
                } catch (e: Exception) { false }.also { freeBytes = data.freeBytes }
            }
            if (gone) {
                files = files.filter { it.f.file != f.file }
                if (taken?.file == f.file) taken = null
            } else note = "Android didn't let FindIt delete ${f.file.name}."
        }
    }

    private fun mayRead(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else RIGHTS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** The device's own storage, cards and USB sticks. Head units put the last in all sorts of places. */
    private fun roots(): List<File> {
        val out = ArrayList<File>()
        out.add(Environment.getExternalStorageDirectory())
        context.getExternalFilesDirs(null).filterNotNull().mapTo(out) { File(it.path.substringBefore("/Android/data/")) }
        if (Build.VERSION.SDK_INT >= 30) context.getSystemService(StorageManager::class.java).storageVolumes.mapNotNullTo(out) { it.directory }
        for (top in listOf("/storage", "/mnt", "/mnt/media_rw", "/mnt/usb_storage")) {
            File(top).listFiles { f -> f.isDirectory && f.canRead() && (top != "/mnt" || "usb" in f.name.lowercase() || "sd" in f.name.lowercase()) }?.filter { it.name != "self" && it.name != "emulated" }?.let(out::addAll)
        }
        return out.mapNotNull { runCatching { it.canonicalFile }.getOrNull() }.distinct()
    }

    companion object {
        /** Up to Android 10: to find files, and to delete them. Android asks for both in one question. */
        val RIGHTS = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)

        /** Quick Share and browsers; Bluetooth; WhatsApp now and before Android 11. */
        private val USUAL = listOf(
            "Download/Quick Share", "Download/Nearby Share", "Download", "Download/Bluetooth", "Bluetooth", "bluetooth", "Documents",
            "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents", "WhatsApp/Media/WhatsApp Documents",
        )

        fun local(ms: Long): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault())
    }
}
