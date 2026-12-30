package uk.co.findit.satnav

import android.media.MediaCodec
import android.media.MediaFormat
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import uk.co.findit.satnav.guidance.ClipBook

/**
 * Unpacks the clips of the voices with Android's own Opus decoder (every Android has one since 5.0). Opening it takes longer than
 * a clip does, so it stays open between them. From any thread, one clip at a time.
 */
class OpusClips : ClipBook.Unpacker {
    private var codec: MediaCodec? = null
    private var fresh = false

    @Synchronized
    override fun unpack(packets: List<ByteArray>, skip: Int, samples: Int, rate: Int): FloatArray = try {
        decode(packets, skip, samples, rate)
    } catch (e: IllegalStateException) { // also a MediaCodec.CodecException: Android can take a decoder away
        close()
        try {
            decode(packets, skip, samples, rate)
        } catch (e: IllegalStateException) {
            close()
            throw IOException("the clip can't be unpacked", e)
        }
    }

    @Synchronized
    fun close() {
        runCatching { codec?.release() }
        codec = null
    }

    private fun open(): MediaCodec = codec ?: MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).also {
        codec = it
        // It says nothing of a beginning to leave out: devices differ in what they make of that, so it is done here.
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).put("OpusHead".toByteArray()).put(1).put(1).putShort(0).putInt(OPUS_RATE).putShort(0).put(0)
        val none = { ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).apply { flip() } }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, OPUS_RATE, 1)
        format.setByteBuffer("csd-0", head.apply { flip() })
        format.setByteBuffer("csd-1", none())
        format.setByteBuffer("csd-2", none())
        it.configure(format, null, null, 0)
        it.start()
        fresh = true
    }

    private fun decode(packets: List<ByteArray>, skip: Int, samples: Int, rate: Int): FloatArray {
        val c = open()
        // Nothing of the clip before may be left in it.
        if (!fresh) c.flush()
        fresh = false
        val out = FloatArray(samples)
        val info = MediaCodec.BufferInfo()
        var channels = c.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var outRate = c.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var at = 0L // samples that came out
        var next = 0
        val until = System.nanoTime() + LONGEST_NS
        while (true) {
            if (System.nanoTime() > until) throw IllegalStateException("it takes too long")
            if (next <= packets.size) {
                val i = c.dequeueInputBuffer(if (next == packets.size) WAIT_US else 0)
                if (i >= 0) {
                    if (next < packets.size) {
                        c.getInputBuffer(i)!!.apply { clear() }.put(packets[next])
                        c.queueInputBuffer(i, 0, packets[next].size, next * PACKET_US, 0)
                    } else c.queueInputBuffer(i, 0, 0, next * PACKET_US, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    next++
                }
            }
            val o = c.dequeueOutputBuffer(info, WAIT_US)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                channels = c.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                outRate = c.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            }
            if (o < 0) continue
            val sound = c.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
            sound.position(info.offset).limit(info.offset + info.size)
            val pcm = sound.asShortBuffer()
            // The clips were made at half of Opus' own rate, so there is nothing between two samples to lose.
            val from = skip.toLong() * outRate / OPUS_RATE
            val step = (outRate / rate).coerceAtLeast(1)
            for (k in 0 until pcm.remaining() / channels) {
                val n = at + k - from
                if (n >= 0 && n % step == 0L && n / step < samples) out[(n / step).toInt()] = pcm.get(k * channels) / 32768f
            }
            at += pcm.remaining() / channels
            c.releaseOutputBuffer(o, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        if (at == 0L) throw IllegalStateException("nothing came out")
        return out
    }

    private companion object {
        const val OPUS_RATE = 48_000
        const val PACKET_US = 20_000L
        const val WAIT_US = 5_000L
        const val LONGEST_NS = 2_000_000_000L
    }
}
