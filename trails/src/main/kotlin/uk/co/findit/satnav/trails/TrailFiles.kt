package uk.co.findit.satnav.trails

import uk.co.findit.satnav.core.Flat

/** Opens any lane file by what is in it: the name and type that other apps pass on can't be trusted. */
object TrailFiles {
    /** Throws [NotALaneFile] with words for the user when it isn't one, or is damaged beyond use. */
    fun read(bytes: ByteArray, fileName: String?, nowMillis: Long): FileContents = try {
        cutJumps(open(bytes, fileName, nowMillis))
    } catch (e: StackOverflowError) {
        throw NotALaneFile("This file can't be read.")
    } catch (e: OutOfMemoryError) {
        throw NotALaneFile("This file is too big for this device.")
    } catch (e: RuntimeException) {
        throw NotALaneFile("This file can't be read.")
    }

    /** One wild point would make a line right across the world: no lane goes on after a jump like that. */
    private fun cutJumps(c: FileContents): FileContents {
        fun wild(s: List<TrailPoint>) = s.zipWithNext().any { (a, b) -> Flat.metres(a.at, b.at) > MOST_JUMP_M }
        if (c.trails.none { t -> t.segments.any(::wild) }) return c
        val problems = ArrayList(c.problems)
        val trails = c.trails.mapNotNull { t ->
            if (t.segments.none(::wild)) return@mapNotNull t
            val cut = t.segments.flatMap { s ->
                val out = arrayListOf(arrayListOf<TrailPoint>())
                for (p in s) {
                    if (out.last().isNotEmpty() && Flat.metres(out.last().last().at, p.at) > MOST_JUMP_M) out.add(arrayListOf())
                    out.last().add(p)
                }
                out.filter { it.size > 1 }
            }
            problems.add(if (cut.isEmpty()) "\"${t.name}\" has no usable line, so it was left out." else "\"${t.name}\" had points far from the rest. They were left out.")
            if (cut.isEmpty()) null else t.copy(segments = cut, matched = null)
        }
        val left = trails.map { it.id }.toSet()
        val gone = c.trails.map { it.id }.filter { it !in left }.toSet()
        return FileContents(trails, c.markers, c.tours.map { t -> t.copy(items = t.items.filter { it !is TourItem.Lane || it.ref.id !in gone }) }.filter { it.items.isNotEmpty() }, problems)
    }

    private const val MOST_JUMP_M = 50_000.0

    private fun open(bytes: ByteArray, fileName: String?, nowMillis: Long): FileContents {
        if (bytes.size > Limits.FILE_BYTES) throw NotALaneFile(NOT_OURS)
        if (bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() && bytes[2].toInt() == 3 && bytes[3].toInt() == 4) {
            return if (SafeZip.read(bytes) { it == ShareFile.MANIFEST }.isNotEmpty()) ShareFile.read(bytes, nowMillis) else MapiFile.read(bytes, nowMillis)
        }
        // XML in any encoding shows its brackets among the first bytes.
        val start = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1).replace("\u0000", "")
        if ("<gpx" in start.lowercase()) return GpxFile.read(bytes, fileName, nowMillis)
        throw NotALaneFile(NOT_OURS)
    }
}
