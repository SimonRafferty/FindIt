package uk.co.findit.satnav.trails.android

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import uk.co.findit.satnav.trails.Limits
import uk.co.findit.satnav.trails.MapPack
import uk.co.findit.satnav.trails.NOT_OURS
import uk.co.findit.satnav.trails.NotALaneFile
import uk.co.findit.satnav.trails.Parcel
import uk.co.findit.satnav.trails.RandomBytes

/** Files that other apps hand to FindIt, by opening or sharing them. */
object IncomingFiles {
    /** The files in an intent that opened the app; empty when it brought none. */
    @Suppress("DEPRECATION") // the newer calls need Android 13
    fun from(context: Context, intent: Intent?): List<Uri> {
        val all = when (intent?.action) {
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty().filterNotNull()
            else -> emptyList()
        }
        return all.filter { it.scheme == "content" || it.scheme == "file" && isOutside(context, it) }.take(32)
    }

    /** Old file managers give the place of a file instead of offering it. That must not lead into FindIt's own folders. */
    private fun isOutside(context: Context, uri: Uri): Boolean = try {
        val path = File(uri.path.orEmpty()).canonicalPath
        !path.startsWith("/data/") && !path.startsWith("/proc/") && context.packageName !in path
    } catch (e: IOException) { false }

    fun name(context: Context, uri: Uri): String? = if (uri.scheme == "file") uri.lastPathSegment else try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null }
    } catch (e: RuntimeException) { null }

    /** Is it a maps file? Those are read in place by [MapPack.read], never into memory. */
    fun isMaps(context: Context, uri: Uri): Boolean = MapPack.looksLikeOne(start(context, uri))

    /** Its first few bytes: they tell what it is. Empty when it can't be read. */
    fun start(context: Context, uri: Uri): ByteArray = try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val start = ByteArray(16)
            var n = 0
            while (n < start.size) { val got = input.read(start, n, start.size - n); if (got < 0) break; n += got }
            start.copyOf(n)
        } ?: ByteArray(0)
    } catch (e: IOException) { ByteArray(0) } catch (e: SecurityException) { ByteArray(0) }

    /** The whole of a lane file. Read it at once: the right to it can end with the other app. */
    fun read(context: Context, uri: Uri): ByteArray {
        try {
            val out = ByteArrayOutputStream()
            (context.contentResolver.openInputStream(uri) ?: throw IOException("no data")).use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) return out.toByteArray()
                    out.write(buffer, 0, n)
                    if (out.size() > Limits.FILE_BYTES) throw NotALaneFile(NOT_OURS)
                }
            }
        } catch (e: IOException) {
            throw NotALaneFile("FindIt couldn't read this file.")
        } catch (e: SecurityException) {
            throw NotALaneFile("The other app didn't let FindIt read this file.")
        }
    }
}

/**
 * Gives other apps the things the user has just chosen to share, and nothing else: each has an address
 * nobody can guess, and only the app it was sent to may read it. A map pack is written as it is read.
 */
class ShareProvider : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri): String? = offered[uri.lastPathSegment]?.mime

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? {
        val p = offered[uri.lastPathSegment] ?: return null
        val columns = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE } ?: listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns.toTypedArray(), 1).apply { addRow(columns.map { if (it == OpenableColumns.SIZE) p.bytes else p.fileName }) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val key = uri.lastPathSegment
        val p = offered[key]
        if (mode != "r" || p == null) throw FileNotFoundException("not shared any more")
        files[key]?.let { return ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
        // A size to go by, and skipping about in it: some apps refuse, or cut short, what they are only given as a stream.
        p.random?.let { random -> seekable(p, random)?.let { return it } }
        return openPipeHelper(uri, p.mime, null, p) { output, _, _, _, what ->
            // The other app may stop reading at any time: that ends the sending, no more.
            try { FileOutputStream(output.fileDescriptor).use { what!!.write(it) } } catch (e: IOException) { }
        }
    }

    /** Reads come one after the other, on a thread of its own. Null where Android can't do it. */
    private fun seekable(p: Parcel, random: () -> RandomBytes): ParcelFileDescriptor? {
        val thread = HandlerThread("share").apply { start() }
        return try {
            val from = random()
            context!!.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY,
                object : ProxyFileDescriptorCallback() {
                    override fun onGetSize() = p.bytes
                    override fun onRead(offset: Long, size: Int, data: ByteArray): Int = try {
                        from.read(offset, data, size)
                    } catch (e: IOException) {
                        throw ErrnoException("read", OsConstants.EIO)
                    }
                    override fun onRelease() {
                        from.close()
                        thread.quitSafely()
                    }
                },
                Handler(thread.looper),
            )
        } catch (e: IOException) {
            thread.quitSafely()
            null
        } catch (e: RuntimeException) {
            thread.quitSafely()
            null
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = null

    companion object {
        private val offered = ConcurrentHashMap<String, Parcel>()
        /** Those that are plain files already: other apps can then skip about in them. */
        private val files = ConcurrentHashMap<String, File>()

        /** Nobody can read it any more. Whoever has begun to may finish. */
        fun withdraw(uri: Uri) {
            offered.remove(uri.lastPathSegment)
            files.remove(uri.lastPathSegment)
        }

        internal fun offer(context: Context, what: Parcel, file: File? = null): Uri {
            val key = UUID.randomUUID().toString()
            offered[key] = what
            if (file != null) files[key] = file
            return Uri.Builder().scheme("content").authority("${context.packageName}.trails.share").appendPath(key).build()
        }
    }
}

/** Android's own share screen: Quick Share, Bluetooth, WhatsApp, or saving to a USB stick. */
object ShareSheet {
    /** Gives the addresses they are offered at, for [ShareProvider.withdraw]. */
    fun send(context: Context, what: List<Parcel>): List<Uri> = what.map { ShareProvider.offer(context, it) }.also { show(context, what, it) }

    /** FindIt itself: the app as installed here, with the same signature. */
    fun sendApp(context: Context) {
        val apk = File(context.applicationInfo.sourceDir)
        val app = Parcel("FindIt.apk", "application/vnd.android.package-archive", apk.length(), "FindIt") { out -> apk.inputStream().use { it.copyTo(out) } }
        show(context, listOf(app), listOf(ShareProvider.offer(context, app, apk)))
    }

    /** Gives [apk] to Android's own installer. False: there is none. */
    fun install(context: Context, apk: File): Boolean {
        val mime = "application/vnd.android.package-archive"
        val link = ShareProvider.offer(context, Parcel(apk.name, mime, apk.length(), "FindIt") { out -> apk.inputStream().use { it.copyTo(out) } }, apk)
        return try {
            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(link, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: android.content.ActivityNotFoundException) {
            ShareProvider.withdraw(link)
            false
        }
    }

    private fun show(context: Context, what: List<Parcel>, links: List<Uri>) {
        if (links.isEmpty()) return
        val send = Intent(if (links.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = what.map { it.mime }.distinct().singleOrNull() ?: "application/octet-stream"
            if (links.size == 1) putExtra(Intent.EXTRA_STREAM, links[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(links))
            putExtra(Intent.EXTRA_SUBJECT, what.first().title)
            clipData = android.content.ClipData.newRawUri(what.first().title, links[0]).apply { links.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "Send ${what.first().title}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // FindIt opens such files too, but sending them to itself is no use.
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.component?.let { chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(it)) }
        context.startActivity(chooser)
    }
}
