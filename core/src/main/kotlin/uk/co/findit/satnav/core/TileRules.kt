package uk.co.findit.satnav.core

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.BitSet

/** A height, width, length or weight limit written in the map tiles for one direction of one piece of road. */
class TileLimit(val dimension: Dimension, val value: Double, val cars: Boolean, val trucks: Boolean, val exceptAccess: Boolean)

/**
 * What the engine's tiles say about a piece of road: size limits, and "access only".
 *
 * The planner has to know this for the roads next to each stop, because the engine lifts such rules
 * there without a word. The Android library leaves out the engine's own call for it ("locate"), so
 * they are read from the tile files. The layout is that of the engine version in [VERSION];
 * any other is refused, and then no route is shown.
 *
 * [open] gives a tile file, unpacked, by level and number, or null if there is no such tile.
 */
class TileRules(private val open: (level: Int, tile: Int) -> InputStream?) {
    private class Tile(val accessOnly: BitSet, val accessOnlyTrucks: BitSet, val limits: Map<Int, List<TileLimit>>)

    private val tiles = HashMap<Int, Tile>()

    fun limits(edge: Long): List<TileLimit> = tile(edge).limits[index(edge)].orEmpty()

    fun accessOnly(edge: Long, truck: Boolean): Boolean {
        val t = tile(edge)
        return t.accessOnly[index(edge)] || truck && t.accessOnlyTrucks[index(edge)]
    }

    /** An edge's number holds level (3 bits), tile (22 bits) and its place in the tile (21 bits). */
    private fun index(edge: Long) = (edge shr 25 and 0x1fffff).toInt()

    private fun tile(edge: Long): Tile = tiles.getOrPut((edge and 0x1ffffff).toInt()) {
        val level = (edge and 7).toInt()
        val number = (edge shr 3 and 0x3fffff).toInt()
        try {
            (open(level, number) ?: throw IOException("tile $level/$number is missing")).use { read(it) }
        } catch (e: IOException) {
            throw RoutingRefused(DAMAGED)
        }
    }

    private fun read(stream: InputStream): Tile {
        val input = DataInputStream(stream.buffered(1 shl 16))
        val header = Header.read(input)
        val edges = header.edges
        skip(input, header.beforeEdges)

        val accessOnly = BitSet(edges)
        val accessOnlyTrucks = BitSet(edges)
        val record = ByteArray(EDGE)
        for (i in 0 until edges) {
            input.readFully(record)
            if (record[15].toInt() and 0x40 != 0) accessOnly.set(i) // bit 62 of the second word
            if (record[31].toInt() and 0x10 != 0) accessOnlyTrucks.set(i) // bit 60 of the fourth
        }
        skip(input, edges * (header.edgeBytes - EDGE))

        val found = HashMap<Int, MutableList<TileLimit>>()
        var last = 0
        for (i in 0 until header.limits) {
            input.readFully(record, 0, 16)
            val what = word(record, 0)
            val edge = (what and 0x3fffff).toInt()
            // They are in order: anything else means the layout isn't what it should be.
            if (edge < last || edge >= edges) throw IOException("limits out of order")
            last = edge
            found.getOrPut(edge) { ArrayList(2) }.add(limit(record) ?: continue)
        }
        return Tile(accessOnly, accessOnlyTrucks, found)
    }

    /** Where things are in a tile. */
    internal class Header(
        /** Bytes between this and the edges. */
        val beforeEdges: Long,
        val edges: Int, val edgeBytes: Long, val limits: Int,
        /** Where the roads' names and shapes begin, from the start of the tile. */
        val roads: Long,
    ) {
        companion object {
            fun read(input: DataInputStream): Header {
                val header = ByteArray(HEADER).also { input.readFully(it) }
                val version = String(header, 16, 16, Charsets.ISO_8859_1).trimEnd('\u0000')
                if (version != VERSION) throw IOException("tiles made by engine $version")
                val nodes = word(header, 40) and 0x1fffff
                val transitions = word(header, 48) and 0x3fffff
                val extended = word(header, 0) < 0 // the top bit
                return Header(
                    nodes * NODE + transitions * 8, (word(header, 40) shr 21 and 0x1fffff).toInt(), if (extended) EDGE + 8L else EDGE.toLong(),
                    (word(header, 72) and 0xffffff).toInt(), word(header, 104) and 0xffffffffL,
                )
            }
        }
    }

    companion object {
        /** One record of the tile's limits. Null: about something else, such as hazardous loads, axle weights and times of day. */
        internal fun limit(record: ByteArray): TileLimit? {
            val what = word(record, 0)
            val dimension = when ((what shr 22 and 0x3f).toInt()) {
                1 -> Dimension.HEIGHT
                2 -> Dimension.WIDTH
                3 -> Dimension.LENGTH
                4 -> Dimension.WEIGHT
                else -> return null
            }
            return TileLimit(dimension, word(record, 8) / 100.0, what shr 28 and 1 == 1L, what shr 31 and 1 == 1L, what shr 40 and 1 == 1L)
        }

        /** Eight bytes, lowest first. */
        internal fun word(bytes: ByteArray, at: Int): Long {
            var v = 0L
            for (k in 7 downTo 0) v = v shl 8 or (bytes[at + k].toLong() and 0xff)
            return v
        }

        internal fun skip(input: DataInputStream, bytes: Long) {
            var left = bytes
            while (left > 0) {
                val n = input.skip(left)
                if (n <= 0) {
                    if (input.read() < 0) throw EOFException()
                    left--
                } else {
                    left -= n
                }
            }
        }

        const val VERSION = "3.9.3"
        const val DAMAGED = "Map data damaged: download it again. No route can be planned"
        internal const val HEADER = 272
        private const val NODE = 32L
        internal const val EDGE = 48

        /** "2/000/812/881.gph.gz": where a tile lies in the tiles folder. */
        fun path(level: Int, tile: Int): String {
            val digits = tile.toString().padStart(if (level == 2) 9 else 6, '0')
            return "$level/${digits.chunked(3).joinToString("/")}.gph.gz"
        }
    }
}
