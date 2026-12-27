package uk.co.findit.satnav.core

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.Collections
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/** Unpacks downloaded data. What comes out must have exactly the size that was announced: never a byte more is written. */
class Unpack(private val into: File, private val announced: Long, private val keepGoing: () -> Unit) {
    private var written = 0L
    private val buffer = ByteArray(1 shl 18)

    /** [pieces] end to end are one file, called [name] here. */
    fun file(pieces: List<File>, name: String, gzip: Boolean) = checked {
        joined(pieces).use { input -> save(if (gzip) GZIPInputStream(input, 1 shl 16) else input, File(into, name), Long.MAX_VALUE) }
    }

    /** [pieces] end to end are a plain tar of files only. Links, devices and names that lead out of the folder are refused. */
    fun tar(pieces: List<File>) = checked {
        joined(pieces).use { input ->
            val head = ByteArray(BLOCK)
            var longName: String? = null
            var files = 0
            while (true) {
                keepGoing()
                fill(input, head)
                if (head.all { it.toInt() == 0 }) break
                // The sum of the header itself, with eight spaces in place of the sum.
                if (head.indices.sumOf { if (it in 148..155) 32 else head[it].toInt() and 0xff } != octal(head, 148, 8).toInt()) throw DamagedFile("a damaged entry")
                val size = octal(head, 124, 12)
                when (val type = head[156].toInt().toChar()) {
                    'x' -> longName = longName(input, size)
                    '5' -> {} // folders are made as files need them
                    '0', '\u0000' -> {
                        val name = longName ?: listOf(text(head, 345, 155), text(head, 0, 100)).filter { it.isNotEmpty() }.joinToString("/")
                        longName = null
                        if (!PackageManifest.safe(name)) throw DamagedFile("a file with an unsafe name")
                        if (++files > MOST_FILES) throw DamagedFile("too many files")
                        val target = File(into, name)
                        if (target.exists()) throw DamagedFile("$name is there twice")
                        target.parentFile!!.mkdirs()
                        save(input, target, size)
                        skipRest(input, size)
                    }
                    else -> throw DamagedFile("an entry of type '$type'")
                }
            }
        }
    }

    private fun checked(work: () -> Unit) {
        try {
            work()
        } catch (e: EOFException) {
            throw DamagedFile("it ends too soon")
        } catch (e: ZipException) {
            throw DamagedFile("it can't be unpacked")
        }
        if (written != announced) throw DamagedFile("$written bytes instead of $announced")
    }

    private fun joined(pieces: List<File>): InputStream =
        BufferedInputStream(SequenceInputStream(Collections.enumeration(pieces.map { FileInputStream(it) })), 1 shl 16)

    /** Exactly [size] bytes, or all there are for the largest number. */
    private fun save(input: InputStream, target: File, size: Long) {
        FileOutputStream(target).use { out ->
            var left = size
            while (left > 0) {
                keepGoing()
                val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (n < 0) if (size == Long.MAX_VALUE) break else throw EOFException()
                written += n
                if (written > announced) throw DamagedFile("more than $announced bytes")
                out.write(buffer, 0, n)
                left -= n
            }
            out.fd.sync()
        }
    }

    /** Of an extended header only the name counts: "27 path=some/long/name\n". */
    private fun longName(input: InputStream, size: Long): String? {
        if (size > MOST_HEADER) throw DamagedFile("a damaged entry")
        val bytes = ByteArray(size.toInt())
        fill(input, bytes)
        skipRest(input, size)
        var at = 0
        var name: String? = null
        while (at < bytes.size) {
            val space = (at until bytes.size).firstOrNull { bytes[it].toInt() == ' '.code } ?: throw DamagedFile("a damaged entry")
            val length = String(bytes, at, space - at).toIntOrNull()?.takeIf { it > space - at && at + it <= bytes.size } ?: throw DamagedFile("a damaged entry")
            val (key, value) = String(bytes, space + 1, at + length - space - 2).split('=', limit = 2).takeIf { it.size == 2 } ?: throw DamagedFile("a damaged entry")
            if (key == "path") name = value
            if (key == "size") throw DamagedFile("a file that is too large")
            at += length
        }
        return name
    }

    private fun skipRest(input: InputStream, size: Long) {
        val rest = ((BLOCK - size % BLOCK) % BLOCK).toInt()
        if (rest > 0) fill(input, ByteArray(rest))
    }

    private fun fill(input: InputStream, bytes: ByteArray) {
        var at = 0
        while (at < bytes.size) {
            val n = input.read(bytes, at, bytes.size - at)
            if (n < 0) throw EOFException()
            at += n
        }
    }

    private fun text(b: ByteArray, from: Int, most: Int): String = String(b, from, (0 until most).firstOrNull { b[from + it].toInt() == 0 } ?: most)

    private fun octal(b: ByteArray, from: Int, length: Int): Long =
        text(b, from, length).trim().let { if (it.isEmpty()) 0 else it.toLongOrNull(8)?.takeIf { n -> n >= 0 } ?: throw DamagedFile("a damaged entry") }

    private companion object {
        const val BLOCK = 512
        const val MOST_FILES = 50_000
        const val MOST_HEADER = 1L shl 16
    }
}
