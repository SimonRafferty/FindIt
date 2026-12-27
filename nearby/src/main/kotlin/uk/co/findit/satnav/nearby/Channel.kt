package uk.co.findit.satnav.nearby

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock
import org.json.JSONObject

/** The other device speaks another version of this. */
class OtherVersion(val theirs: Int) : IOException("the other device has another version of FindIt")

/** One message: [json], or a piece of a file. */
internal class Message(val json: JSONObject?, val data: ByteBuffer?)

/**
 * An encrypted connection to another FindIt. Both sides make a fresh ECDH key (P-256) for each connection. The side that called is
 * bound to its key, by a hash, before it sees the other's; only then does it show it. So somebody in between can't pick keys
 * until the numbers agree: they have one try in 10,000. Everything after that is AES-256-GCM, with a key and a counter for each direction.
 *
 * A record: its length (4 bytes), then the encrypted bytes with their tag. Inside: the kind (1 byte), then the message.
 */
internal class Channel private constructor(
    private val socket: Socket, private val input: DataInputStream, private val output: DataOutputStream,
    private val seal: Keys, private val unseal: Keys, val number: String, private val resumeSecret: ByteArray, private val transcript: ByteArray, val caller: Boolean,
) : Closeable {
    private class Keys(key: ByteArray, private val iv: ByteArray) {
        private val key = SecretKeySpec(key, "AES")
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var count = 0L

        /** Each nonce is used once: the counter is 64 bits and there is a new key for each connection. */
        fun next(mode: Int): Cipher {
            val nonce = iv.copyOf()
            val n = ByteBuffer.allocate(8).putLong(count++).array()
            for (i in n.indices) nonce[4 + i] = (nonce[4 + i].toInt() xor n[i].toInt()).toByte()
            return cipher.apply { init(mode, key, GCMParameterSpec(TAG * 8, nonce)) }
        }
    }

    private val writing = ReentrantLock()

    fun send(json: JSONObject) {
        val all = json.toString().toByteArray()
        writing.withLock {
            var at = 0
            while (all.size - at > MOST) {
                record(PART, all, at, MOST)
                at += MOST
            }
            record(JSON, all, at, all.size - at)
        }
    }

    /** A piece of a file, for the request numbered [turn]. */
    fun send(turn: Int, data: ByteArray, size: Int) = writing.withLock { record(DATA, data, 0, size, turn) }

    /** Shows that this side is still there. Not needed while something else is being sent. */
    fun ping() {
        if (writing.tryLock()) try { record(PING, ByteArray(0), 0, 0) } finally { writing.unlock() }
    }

    private fun record(kind: Int, bytes: ByteArray, from: Int, size: Int, turn: Int? = null) {
        val head = if (turn == null) byteArrayOf(kind.toByte()) else ByteBuffer.allocate(5).put(kind.toByte()).putInt(turn).array()
        try {
            val c = seal.next(Cipher.ENCRYPT_MODE)
            // In one array: some of Android's older ciphers give nothing back before the end.
            val plain = ByteArray(head.size + size)
            head.copyInto(plain)
            bytes.copyInto(plain, head.size, from, from + size)
            val sealed = c.doFinal(plain)
            output.writeInt(sealed.size)
            output.write(sealed)
            output.flush()
        } catch (e: GeneralSecurityException) {
            throw IOException("encryption failed", e)
        }
    }

    /** The next one. Only one thread may read. [most]: how long it may be. */
    fun receive(most: Int = MOST_JSON): Message {
        var parts: ByteArrayOutputStream? = null
        while (true) {
            val size = input.readInt()
            if (size !in TAG + 1..MOST + 5 + TAG) throw IOException("damaged on the way")
            val sealed = ByteArray(size)
            input.readFully(sealed)
            val plain = try { unseal.next(Cipher.DECRYPT_MODE).doFinal(sealed) } catch (e: GeneralSecurityException) { throw IOException("damaged on the way", e) }
            if (plain.isEmpty()) throw IOException("damaged on the way")
            when (plain[0].toInt()) {
                PING -> Unit
                DATA -> return Message(null, if (plain.size < 5) throw IOException("damaged on the way") else ByteBuffer.wrap(plain, 1, plain.size - 1))
                PART, JSON -> {
                    val all = parts ?: ByteArrayOutputStream().also { parts = it }
                    if (all.size() + plain.size > most) throw IOException("too long a message")
                    all.write(plain, 1, plain.size - 1)
                    if (plain[0].toInt() == JSON) return Message(json(String(all.toByteArray())), null)
                }
                else -> throw IOException("an unknown message")
            }
        }
    }

    /** What shows that this is the same device as in the connection [secret] comes from. Different for each connection and side. */
    fun proof(secret: ByteArray, byCaller: Boolean): ByteArray = hmac(secret, transcript + (if (byCaller) 1 else 2).toByte())

    /** Known to these two devices only. */
    fun secret(): ByteArray = resumeSecret.copyOf()

    fun quietFor(ms: Int) { socket.soTimeout = ms }

    override fun close() = try { socket.close() } catch (e: IOException) { }

    companion object {
        /** Goes up when two versions couldn't understand each other. */
        const val VERSION = 1
        internal val MAGIC = "FINDITNEAR".toByteArray(Charsets.US_ASCII)
        const val MOST = 64 shl 10
        /** For the first message, which can come from anybody. */
        const val MOST_HELLO = 16 shl 10
        private const val MOST_JSON = 8 shl 20
        private const val TAG = 16
        private const val POINT = 64
        private const val PING = 0
        private const val JSON = 1
        private const val PART = 2
        private const val DATA = 3

        /** Shakes hands. [socket] has a time limit for reading set. */
        fun open(socket: Socket, caller: Boolean, random: SecureRandom = SecureRandom()): Channel {
            socket.tcpNoDelay = true
            val input = DataInputStream(socket.getInputStream().buffered(1 shl 17))
            val output = DataOutputStream(socket.getOutputStream().buffered(1 shl 17))
            try {
                val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), random) }.generateKeyPair()
                val mine = bytes(pair.public as ECPublicKey) + ByteArray(32).also { random.nextBytes(it) }
                val hello = MAGIC + VERSION.toByte()
                fun theirHello() {
                    val h = ByteArray(hello.size).also { input.readFully(it) }
                    if (!h.copyOf(MAGIC.size).contentEquals(MAGIC)) throw IOException("that isn't FindIt")
                    if (h.last() != VERSION.toByte()) throw OtherVersion(h.last().toInt())
                }
                val theirs = ByteArray(POINT + 32)
                val bound = ByteArray(32)
                output.write(hello)
                if (caller) {
                    output.write(sha(mine))
                    output.flush()
                    theirHello()
                    input.readFully(theirs)
                    output.write(mine)
                    output.flush()
                } else {
                    output.flush() // first, so that a device with another version learns it
                    theirHello()
                    input.readFully(bound)
                    output.write(mine)
                    output.flush()
                    input.readFully(theirs)
                    if (!MessageDigest.isEqual(sha(theirs), bound)) throw IOException("the handshake was tampered with")
                }
                val shared = KeyAgreement.getInstance("ECDH").run {
                    init(pair.private)
                    doPhase(key(theirs.copyOf(POINT), (pair.public as ECPublicKey)), true)
                    generateSecret()
                }
                val transcript = sha(hello + if (caller) mine + theirs else theirs + mine)
                val root = hmac(transcript, shared) // HKDF, RFC 5869
                fun derive(what: String, size: Int) = hmac(root, "FindIt $what".toByteArray() + 1.toByte()).copyOf(size)
                val toServer = Keys(derive("key caller", 32), derive("iv caller", 12))
                val toCaller = Keys(derive("key called", 32), derive("iv called", 12))
                val number = "%04d".format(java.util.Locale.ROOT, ByteBuffer.wrap(derive("number", 8)).long.ushr(1) % 10_000)
                return Channel(socket, input, output, if (caller) toServer else toCaller, if (caller) toCaller else toServer, number, derive("again", 32), transcript, caller)
            } catch (e: GeneralSecurityException) {
                throw IOException("the handshake failed", e)
            }
        }

        private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
        private fun hmac(key: ByteArray, what: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(what) }

        private fun bytes(k: ECPublicKey) = fixed(k.w.affineX) + fixed(k.w.affineY)
        private fun fixed(n: BigInteger): ByteArray = n.toByteArray().let { b -> if (b.size > 32) b.copyOfRange(b.size - 32, b.size) else ByteArray(32 - b.size) + b }

        /** Only a point that is on the curve. */
        private fun key(b: ByteArray, like: ECPublicKey): ECPublicKey {
            val x = BigInteger(1, b.copyOf(32))
            val y = BigInteger(1, b.copyOfRange(32, POINT))
            val curve = like.params.curve
            val p = (curve.field as ECFieldFp).p
            if (x >= p || y >= p || (y * y - (x * x * x + curve.a * x + curve.b)).mod(p).signum() != 0) throw IOException("the handshake was tampered with")
            return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), like.params)) as ECPublicKey
        }

        /** The reader calls itself for every bracket inside a bracket: one that is nothing but brackets would end the app. */
        internal fun json(text: String): JSONObject {
            var depth = 0
            var quoted = false
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (quoted) { if (c == '\\') i++ else if (c == '"') quoted = false }
                else if (c == '"') quoted = true
                else if (c == '{' || c == '[') { if (++depth > 12) throw IOException("an unknown message") }
                else if (c == '}' || c == ']') depth--
                i++
            }
            return try { JSONObject(text) } catch (e: org.json.JSONException) { throw IOException("an unknown message", e) }
            // Android's reader takes other quotes too, so the count above can be led astray.
            catch (e: StackOverflowError) { throw IOException("an unknown message") }
        }
    }
}
