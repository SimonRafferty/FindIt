package uk.co.findit.satnav.guidance

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Sound as numbers from -1 to 1. */
class Sound(val samples: FloatArray, val rate: Int) {
    val seconds: Double get() = samples.size.toDouble() / rate
}

/**
 * The ready-made clips of one voice: "lily.tsv" (key, byte where it begins, number of samples) and "lily.bin", in IMA
 * ADPCM: a quarter of the size, and decoded in a millisecond without asking anything of the device.
 */
class ClipBook(private val sound: File, index: File) {
    private class Place(val from: Long, val samples: Int)

    private val places = HashMap<String, Place>()
    val rate: Int
    /** What the clips were multiplied by, so that sentences made on the device are just as loud. */
    val gain: Float

    init {
        val lines = index.readLines()
        val head = lines.firstOrNull()?.split('\t').orEmpty()
        if (head.size != 3 || head[0] != "FindIt clips 1") throw IOException("${index.name} is not a list of clips")
        rate = head[1].toInt()
        gain = head[2].toFloat()
        val length = sound.length()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val (key, from, samples) = line.split('\t')
            val place = Place(from.toLong(), samples.toInt())
            if (place.samples <= 0 || place.from < 0 || place.from + (place.samples + 1) / 2 > length) throw IOException("${sound.name} is not complete")
            places[key] = place
        }
    }

    val keys: Set<String> get() = places.keys
    operator fun contains(key: String) = key in places
    fun seconds(key: String): Double? = places[key]?.let { it.samples.toDouble() / rate }

    fun read(key: String): FloatArray? {
        val place = places[key] ?: return null
        val bytes = ByteArray((place.samples + 1) / 2)
        RandomAccessFile(sound, "r").use {
            it.seek(place.from)
            it.readFully(bytes)
        }
        return decode(bytes, place.samples)
    }

    companion object {
        private val STEPS = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279,
            307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428,
            4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
        )
        private val MOVES = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

        /** Four bits a sample, the lower half of each byte first. */
        fun decode(bytes: ByteArray, samples: Int): FloatArray {
            var value = 0
            var step = 0
            return FloatArray(samples) { i ->
                val code = bytes[i / 2].toInt() shr (if (i % 2 == 0) 0 else 4) and 15
                val size = STEPS[step]
                var change = size shr 3
                if (code and 4 != 0) change += size
                if (code and 2 != 0) change += size shr 1
                if (code and 1 != 0) change += size shr 2
                value = (if (code and 8 != 0) value - change else value + change).coerceIn(-32768, 32767)
                step = (step + MOVES[code and 7]).coerceIn(0, STEPS.lastIndex)
                value / 32768f
            }
        }

        /** Pieces one after the other, each with what stands behind it: a pause as in speech. */
        fun join(pieces: List<Pair<FloatArray, Char>>, rate: Int): Sound {
            fun gap(c: Char) = ((when (c) { '.' -> 0.32; ',' -> 0.13; else -> 0.03 }) * rate).toInt()
            val out = FloatArray(pieces.withIndex().sumOf { (i, p) -> p.first.size + if (i < pieces.lastIndex) gap(p.second) else 0 })
            var at = 0
            for ((i, p) in pieces.withIndex()) {
                p.first.copyInto(out, at)
                at += p.first.size + if (i < pieces.lastIndex) gap(p.second) else 0
            }
            return Sound(out, rate)
        }

        /** Without the silence before and after it. */
        fun trimmed(samples: FloatArray, rate: Int): FloatArray {
            val quiet = 0.006f
            val first = samples.indexOfFirst { it > quiet || it < -quiet }
            if (first < 0) return FloatArray(0)
            val last = samples.indexOfLast { it > quiet || it < -quiet }
            return samples.copyOfRange(maxOf(0, first - rate / 50), minOf(samples.size, last + rate / 25))
        }
    }
}
