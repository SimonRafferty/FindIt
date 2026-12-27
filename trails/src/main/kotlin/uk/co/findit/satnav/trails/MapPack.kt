package uk.co.findit.satnav.trails

import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.LocalDateTime
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.PackageManifest
import uk.co.findit.satnav.core.PackageSource

/**
 * All the map data as one file (`.finditmaps`), for a phone that has none. It is
 * written straight from the installed files, so the sender needs no spare space, and its exact size is
 * known beforehand.
 *
 * Layout: "FINDITMAPS1\n"; the length of the list (8 bytes, big end first); the list, as the
 * manifest.json of app/README.md without the checksums; then each file's bytes, followed by its
 * SHA-256 (32 bytes), in the order of the list.
 */
object MapPack {
    const val MIME = "application/vnd.findit.maps"
    private val MAGIC = "FINDITMAPS1\n".toByteArray()
    private const val SUM = 32
    private const val MOST_LIST = 32 shl 20

    /** One installed part: its id and build as in the manifest, and its folder. */
    class Part(val id: String, val build: String, val folder: File)

    private class Entry(val file: File, val path: String, val bytes: Long)

    /** Lists the files now; [Parcel.write] then streams them. */
    fun of(parts: List<Part>, created: LocalDateTime): Parcel {
        val lists = parts.map { p ->
            p to p.folder.walkTopDown().filter { it.isFile }.map { Entry(it, it.relativeTo(p.folder).invariantSeparatorsPath, it.length()) }.sortedBy { it.path }.toList()
        }.filter { it.second.isNotEmpty() }
        val list = JSONObject().put("format", 1).put("created", created.withNano(0).toString()).put(
            "parts",
            JSONArray(lists.map { (p, files) ->
                JSONObject().put("id", p.id).put("build", p.build).put("files", JSONArray(files.map { JSONObject().put("path", it.path).put("bytes", it.bytes) }))
            }),
        ).toString().toByteArray()
        val all = lists.flatMap { it.second }
        return Parcel(FileFinder.name("FindIt maps", created, "finditmaps"), MIME, MAGIC.size + 8L + list.size + all.sumOf { it.bytes + SUM }, "FindIt maps and places", { Reader(MAGIC + ByteBuffer.allocate(8).putLong(list.size.toLong()).array() + list, all) }) { raw ->
            val out = DataOutputStream(BufferedOutputStream(raw, 1 shl 16))
            out.write(MAGIC)
            out.writeLong(list.size.toLong())
            out.write(list)
            for (e in all) {
                val sum = MessageDigest.getInstance("SHA-256")
                val sent = e.file.inputStream().use { it.copyTo(DigestOutputStream(out, sum), 1 shl 17) }
                if (sent != e.bytes) throw IOException("${e.path} changed while it was being sent")
                out.write(sum.digest())
            }
            out.flush()
        }
    }

    /** The same bytes as [Parcel.write] gives, from anywhere. Read from front to back, no file is read twice. */
    private class Reader(private val head: ByteArray, private val all: List<Entry>) : RandomBytes {
        /** Where each file begins; its checksum follows it. */
        private val starts = LongArray(all.size).also { s -> var at = head.size.toLong(); all.forEachIndexed { i, e -> s[i] = at; at += e.bytes + SUM } }
        private var open = -1
        private var file: RandomAccessFile? = null
        private var sum = MessageDigest.getInstance("SHA-256")
        /** So much of the open file is in [sum]. */
        private var summed = 0L
        private val sums = HashMap<Int, ByteArray>()

        override fun read(at: Long, into: ByteArray, size: Int): Int {
            var done = 0
            while (done < size) {
                val n = some(at + done, into, done, size - done)
                if (n <= 0) break
                done += n
            }
            return done
        }

        /** As far as one piece goes. */
        private fun some(at: Long, into: ByteArray, to: Int, most: Int): Int {
            if (at < head.size) return minOf(most, head.size - at.toInt()).also { head.copyInto(into, to, at.toInt(), at.toInt() + it) }
            var i = starts.binarySearch(at)
            if (i < 0) i = -i - 2
            // Empty files have only a checksum, so no two begin at the same place.
            if (i !in all.indices) return 0
            val inFile = at - starts[i]
            if (inFile >= all[i].bytes) {
                val from = (inFile - all[i].bytes).toInt()
                if (from >= SUM) return 0
                return minOf(most, SUM - from).also { sumOf(i).copyInto(into, to, from, from + it) }
            }
            open(i)
            file!!.seek(inFile)
            val n = file!!.read(into, to, minOf(most.toLong(), all[i].bytes - inFile).toInt())
            if (n <= 0) throw IOException("${all[i].path} changed while it was being sent")
            if (inFile <= summed && inFile + n > summed) {
                sum.update(into, to + (summed - inFile).toInt(), (inFile + n - summed).toInt())
                summed = inFile + n
            }
            return n
        }

        private fun open(i: Int) {
            if (open == i) return
            close()
            file = RandomAccessFile(all[i].file, "r")
            open = i
            sum = MessageDigest.getInstance("SHA-256")
            summed = 0
        }

        private fun sumOf(i: Int): ByteArray = sums.getOrPut(i) {
            open(i)
            val buffer = ByteArray(1 shl 17)
            file!!.seek(summed)
            while (summed < all[i].bytes) {
                val n = file!!.read(buffer, 0, minOf(buffer.size.toLong(), all[i].bytes - summed).toInt())
                if (n <= 0) throw IOException("${all[i].path} changed while it was being sent")
                sum.update(buffer, 0, n)
                summed += n
            }
            // Finished: from here on the file would have to be summed afresh, but the result is kept.
            sum.digest()
        }

        override fun close() {
            file?.close()
            file = null
            open = -1
        }
    }

    /** True for a file that starts like one of these. */
    fun looksLikeOne(start: ByteArray) = start.size >= MAGIC.size && MAGIC.indices.all { start[it] == MAGIC[it] }

    /** What the list says of the file. [bytes]: how long it is when all of it is there. */
    class Head(val created: String, val bytes: Long, val parts: List<HeadPart>)

    /** One part of the map data in it: its files, with their sizes. */
    class HeadPart(val id: String, val build: String, val files: Map<String, Long>)

    /** Only looks at the beginning. Null: cut short in its list already, or damaged. */
    fun head(from: InputStream): Head? = try {
        val input = DataInputStream(from.buffered(1 shl 16))
        val magic = ByteArray(MAGIC.size).also { input.readFully(it) }
        val length = input.readLong()
        if (!looksLikeOne(magic) || length !in 2..MOST_LIST) null
        else {
            val list = strangeJson(String(ByteArray(length.toInt()).also { input.readFully(it) }))
            val parts = list.getJSONArray("parts")
            var bytes = MAGIC.size + 8 + length
            val all = (0 until parts.length()).map { p ->
                val part = parts.getJSONObject(p)
                val files = part.getJSONArray("files")
                HeadPart(part.getString("id"), part.getString("build"), (0 until files.length()).associate { i ->
                    val f = files.getJSONObject(i)
                    bytes += f.getLong("bytes") + SUM
                    f.getString("path") to f.getLong("bytes")
                })
            }
            Head(list.optString("created"), bytes, all)
        }
    } catch (e: EOFException) { null } catch (e: JSONException) { null }

    /**
     * Reads the whole file once to check it, and returns it as a package folder, which the app
     * examines and installs like any other. [open] gives the file from its beginning each time.
     */
    fun read(open: () -> InputStream, keepGoing: () -> Unit = {}, progress: (Long) -> Unit = {}): PackageSource {
        val where = HashMap<String, Pair<Long, Long>>()
        val manifest: JSONObject
        try {
            DataInputStream(open().buffered(1 shl 17)).use { input ->
                val magic = ByteArray(MAGIC.size)
                input.readFully(magic)
                if (!looksLikeOne(magic)) throw IOException("this isn't a FindIt maps file")
                val length = input.readLong()
                if (length !in 2..MOST_LIST) throw IOException("the file's list is damaged")
                val list = ByteArray(length.toInt())
                input.readFully(list)
                manifest = strangeJson(String(list))
                var at = MAGIC.size + 8 + length
                val buffer = ByteArray(1 shl 17)
                val parts = manifest.getJSONArray("parts")
                for (p in 0 until parts.length()) {
                    val part = parts.getJSONObject(p)
                    val files = part.getJSONArray("files")
                    for (i in 0 until files.length()) {
                        val f = files.getJSONObject(i)
                        val bytes = f.getLong("bytes")
                        if (bytes < 0) throw IOException("the file's list is damaged")
                        val sum = MessageDigest.getInstance("SHA-256")
                        var left = bytes
                        while (left > 0) {
                            keepGoing()
                            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            if (n < 0) throw EOFException()
                            sum.update(buffer, 0, n)
                            left -= n
                            progress(at + bytes - left)
                        }
                        val said = ByteArray(SUM)
                        input.readFully(said)
                        val found = sum.digest()
                        if (!found.contentEquals(said)) throw IOException("the maps were damaged on the way: send them again")
                        f.put("sha256", found.joinToString("") { "%02x".format(it) })
                        // DataInstaller asks by the path inside the part's folder of the package.
                        if (where.put("${part.getString("id")}/${f.getString("path")}", at to bytes) != null) throw IOException("the file's list is damaged")
                        at += bytes + SUM
                    }
                }
            }
        } catch (e: EOFException) {
            throw IOException("the maps file is cut short: send it again")
        } catch (e: JSONException) {
            throw IOException("the maps file is damaged: send it again")
        }
        // Checks every path too: nothing may lead out of the part's folder.
        val text = manifest.toString()
        try { PackageManifest.parse(text) } catch (e: JSONException) { throw IOException("the maps file is damaged: send it again") }
        return PackSource(open, text.toByteArray(), where)
    }

    /** Paths as in a package folder: "manifest.json", or "part/path". */
    private class PackSource(private val from: () -> InputStream, private val manifest: ByteArray, private val where: Map<String, Pair<Long, Long>>) : PackageSource {
        override fun open(path: String): InputStream {
            if (path == PackageManifest.FILE_NAME) return ByteArrayInputStream(manifest)
            val (at, bytes) = where[path] ?: throw IOException("$path isn't in the file")
            val input = from()
            try {
                var left = at
                while (left > 0) {
                    val n = input.skip(left)
                    if (n > 0) left -= n else if (input.read() >= 0) left-- else throw EOFException("$path is cut short")
                }
            } catch (e: IOException) {
                input.close()
                throw e
            }
            return Piece(input, bytes)
        }
    }

    /** Ends where one file of the pack ends. */
    private class Piece(private val input: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int = if (left <= 0) -1 else input.read().also { if (it >= 0) left-- }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (left <= 0) return -1
            return input.read(b, off, minOf(len.toLong(), left).toInt()).also { if (it > 0) left -= it }
        }
        override fun skip(n: Long): Long = input.skip(minOf(n, left)).also { left -= it }
        override fun close() = input.close()
    }
}
