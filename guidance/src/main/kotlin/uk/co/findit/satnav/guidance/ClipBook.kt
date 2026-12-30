package uk.co.findit.satnav.guidance

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Sound as numbers from -1 to 1. */
class Sound(val samples: FloatArray, val rate: Int) {
    val seconds: Double get() = samples.size.toDouble() / rate
}

/**
 * The ready-made clips of one voice: "lily.tsv" (key, byte where it begins, number of samples) and "lily.bin". Two forms:
 *
 * 1: IMA ADPCM, a quarter of the size, decoded in a millisecond without asking anything of the device.
 * 2: Opus, a quarter of that again. Each clip is a row of packets, each with its length before it in two
 *    bytes; the list has the bytes of each clip as well, and at its top the samples at 48 kHz that come before the sound.
 */
class ClipBook(private val sound: File, index: File, private val unpacker: Unpacker? = null) {
    /** Opus into sound: [samples] at [rate], without the first [skip] at 48 kHz. Throws an [IOException] when it can't. */
    fun interface Unpacker {
        fun unpack(packets: List<ByteArray>, skip: Int, samples: Int, rate: Int): FloatArray
    }

    private class Place(val from: Long, val samples: Int, val bytes: Int)
    private val opus: Boolean
    private val skip: Int

    private val places = HashMap<String, Place>()
    val rate: Int
    /** What the clips were multiplied by, so that sentences made on the device are just as loud. */
    val gain: Float

    init {
        val lines = index.readLines()
        val head = lines.firstOrNull()?.split('\t').orEmpty()
        opus = head.size == 4 && head[0] == "FindIt clips 2"
        if (!opus && (head.size != 3 || head[0] != "FindIt clips 1")) throw IOException("${index.name} is not a list of clips")
        skip = if (opus) head[3].toInt() else 0
        rate = head[1].toInt()
        gain = head[2].toFloat()
        val length = sound.length()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val parts = line.split('\t')
            val (key, from, samples) = parts
            val place = Place(from.toLong(), samples.toInt(), if (opus) parts[3].toInt() else (samples.toInt() + 1) / 2)
            if (place.samples <= 0 || place.from < 0 || place.bytes <= 0 || place.from + place.bytes > length) throw IOException("${sound.name} is not complete")
            places[key] = place
        }
    }

    val keys: Set<String> get() = places.keys
    operator fun contains(key: String) = key in places
    fun seconds(key: String): Double? = places[key]?.let { it.samples.toDouble() / rate }

    fun read(key: String): FloatArray? {
        val place = places[key] ?: return null
        val bytes = ByteArray(place.bytes)
        RandomAccessFile(sound, "r").use {
            it.seek(place.from)
            it.readFully(bytes)
        }
        if (!opus) return decode(bytes, place.samples)
        return (unpacker ?: throw IOException("no decoder for ${sound.name}")).unpack(packets(bytes), skip, place.samples, rate)
    }

    companion object {
        private val STEPS = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279,
            307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428,
            4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
        )
        private val MOVES = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

        fun packets(bytes: ByteArray): List<ByteArray> = buildList {
            var at = 0
            while (at < bytes.size) {
                val n = if (at + 2 <= bytes.size) (bytes[at].toInt() and 0xff shl 8) or (bytes[at + 1].toInt() and 0xff) else 0
                if (n == 0 || at + 2 + n > bytes.size) throw IOException("a broken clip")
                add(bytes.copyOfRange(at + 2, at + 2 + n))
                at += 2 + n
            }
        }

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
