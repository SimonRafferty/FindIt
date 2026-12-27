package uk.co.findit.satnav

import android.util.Log
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/**
 * A recording of drives for fault finding, off unless the user switches it on in Settings: positions,
 * routes and what guidance did, one JSON object a line, in the app's private storage, where no other app
 * can read them. They leave it only by [copyOut]. The oldest go when there are too many.
 */
class DriveLog(
    private val folder: File,
    /** Where a cable can reach ([copyOut]), and where 0.6 kept its recordings. */
    private val outside: File,
) {
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "drive-log") }
    // Only on that thread.
    private var writer: FileWriter? = null
    private var file: File? = null

    init {
        thread.execute { bringIn() }
    }

    /** Recordings of version 0.6 lay where other apps can read them on older Android. */
    private fun bringIn() {
        val old = File(outside, "drives")
        try {
            for (f in old.listFiles().orEmpty()) {
                f.copyTo(File(folder, f.name), overwrite = true)
                f.delete()
            }
            old.delete()
        } catch (e: IOException) {
            Log.w("FindIt", "Can't move the old recordings", e) // tried again at the next start
        }
    }

    /** Puts all recordings into one file that a cable can reach, in place of the last such file. */
    fun copyOut(done: (String?) -> Unit) = thread.execute {
        val out = File(outside, COPY)
        val name = try {
            ZipOutputStream(out.outputStream().buffered()).use { zip ->
                for (f in files().sortedBy { it.name }) {
                    zip.putNextEntry(ZipEntry(f.name))
                    f.inputStream().use { it.copyTo(zip) }
                }
            }
            COPY
        } catch (e: IOException) {
            Log.w("FindIt", "Can't copy the recordings", e)
            out.delete()
            null
        }
        done(name)
    }

    @Volatile var on = false
        set(value) {
            if (field && !value) thread.execute { close() }
            field = value
        }

    /** [what] happened; [more] is its details by name. */
    fun add(what: String, elapsedMs: Long, vararg more: Pair<String, Any?>) {
        if (!on) return
        thread.execute {
            try {
                val line = JSONObject().put("t", elapsedMs).put("what", what)
                for ((name, value) in more) line.put(name, value)
                (writer ?: open()).append(line.toString()).append('\n').flush()
                if ((file?.length() ?: 0) > FILE_BYTES) close()
            } catch (e: IOException) {
                Log.w("FindIt", "Can't record the drive", e)
                close()
            }
        }
    }

    /** The drive is over: the next one gets a file of its own. */
    fun end() = thread.execute { close() }

    private fun open(): FileWriter {
        folder.mkdirs()
        var kept = 0L
        for (old in files().sortedByDescending { it.name }) {
            kept += old.length()
            if (kept > ALL_BYTES - FILE_BYTES) old.delete()
        }
        val new = File(folder, "drive-${LocalDateTime.now().format(NAME)}.jsonl")
        file = new
        return FileWriter(new, true).also { writer = it }
    }

    private fun close() {
        try {
            writer?.close()
        } catch (e: IOException) {
            // Nothing more can be done for it.
        }
        writer = null
        file = null
    }

    private fun files(): List<File> = folder.listFiles { f -> f.name.startsWith("drive-") }?.toList().orEmpty()

    /** How many recordings there are, and their bytes. */
    fun size(): Pair<Int, Long> = files().let { all -> all.size to all.sumOf { it.length() } }

    fun deleteAll(done: () -> Unit) = thread.execute {
        close()
        files().forEach { it.delete() }
        File(outside, COPY).delete()
        done()
    }

    companion object {
        private const val FILE_BYTES = 10L shl 20
        /** All recordings together. */
        const val ALL_BYTES = 50L shl 20
        const val COPY = "findit-drives.zip"
        private val NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss")
    }
}
