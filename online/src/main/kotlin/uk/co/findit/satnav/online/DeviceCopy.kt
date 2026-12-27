package uk.co.findit.satnav.online

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.Favourite
import uk.co.findit.satnav.core.Favourites
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Place

/**
 * API keys and favourites in one small encrypted file (`.finditcopy`), for the user's own other device.
 *
 * Layout: "FINDITCOPY", the format's version (1 byte), when it was made (8 bytes, ms UTC), the salt (16), the nonce (12); then
 * JSON, encrypted with AES-256-GCM. Everything before the JSON is authenticated with it. The key comes from the one-time code
 * by PBKDF2-HMAC-SHA256. The code is never in the file.
 *
 * The code has 4 characters: some 280,000 possibilities. That keeps out the curious, not somebody determined
 * who has the file: they can try them all on a computer of their own, where neither the slow key nor the hour stops them.
 */
object DeviceCopy {
    const val MIME = "application/vnd.findit.copy"
    /** The ending of its name. */
    const val ENDING = "finditcopy"
    /** Far more than three keys and five places need. */
    const val MOST_BYTES = 64 shl 10

    /** Everything is optional; [favourites] are the five slots, in order. The text form shows nothing of it. */
    class Contents(val keys: Map<KeyProvider, Map<KeyName, Secret>>, val favourites: List<Favourite>?)

    /** [message] is for the user. */
    class Refused(message: String) : IOException(message)

    private val MAGIC = "FINDITCOPY".toByteArray(Charsets.US_ASCII)
    private const val VERSION: Byte = 2
    private const val SALT = 16
    private const val NONCE = 12
    private const val TAG = 16
    private val HEAD = MAGIC.size + 1 + 8 + SALT + NONCE
    private const val ROUNDS = 600_000

    /** Without 0 O, 1 I L, 2 Z, 5 S, 8 B, U V. */
    private const val LETTERS = "34679ACDEFGHJKMNPQRTWXY"
    const val CODE_LENGTH = 4

    private const val GOOD_FOR_MS = 60 * 60_000L
    /** Two devices' clocks rarely agree, and one may not have been set by GPS yet. */
    private const val CLOCKS_MS = 10 * 60_000L

    private const val NAME = 60
    private const val PLACE = 200
    private const val DETAIL = 300

    const val NOT_OPENED = "This can't be opened. Either the code is wrong, or the file was damaged on the way."

    fun newCode(random: SecureRandom = SecureRandom()): String = String(CharArray(CODE_LENGTH) { LETTERS[random.nextInt(LETTERS.length)] })

    /** What was typed, without spaces and dashes, in capitals. */
    fun tidy(typed: String): String = typed.filter { !it.isWhitespace() && it != '-' }.uppercase(Locale.ROOT)

    /** Does a file that starts like this claim to be one? */
    fun looksLikeOne(start: ByteArray) = start.size >= MAGIC.size && MAGIC.indices.all { start[it] == MAGIC[it] }

    /** When it was made, by the other device's clock; null: not such a file. */
    fun madeMs(start: ByteArray): Long? = if (looksLikeOne(start) && start.size >= MAGIC.size + 9) ByteBuffer.wrap(start, MAGIC.size + 1, 8).long else null

    /** Made too long ago to be opened. */
    fun tooOld(madeMs: Long, nowMs: Long) = nowMs - madeMs > GOOD_FOR_MS + CLOCKS_MS

    /** Why a file can't be opened by this version, whatever its code; null: it can. */
    fun wrongVersion(file: ByteArray): String? = when {
        !looksLikeOne(file) || file.size <= MAGIC.size || file[MAGIC.size] == VERSION -> null
        file[MAGIC.size] > VERSION -> "This file was made by a newer FindIt. Bring FindIt up to date on this device first."
        else -> "This file was made by an older FindIt. Bring FindIt up to date on the other device, then make a new one."
    }

    fun write(what: Contents, code: String, nowMs: Long, random: SecureRandom = SecureRandom()): ByteArray {
        val keys = JSONArray()
        for ((p, all) in what.keys) if (p.mayCopy) for (n in p.names) keys.put(JSONObject().put("id", n.id).put("value", all.getValue(n).reveal()))
        val inside = JSONObject().put("keys", keys)
        what.favourites?.let { list -> inside.put("favourites", JSONArray(list.map { json(it) })) }
        val salt = ByteArray(SALT).also { random.nextBytes(it) }
        val nonce = ByteArray(NONCE).also { random.nextBytes(it) }
        val head = ByteArrayOutputStream()
        DataOutputStream(head).run {
            write(MAGIC)
            writeByte(VERSION.toInt())
            writeLong(nowMs)
            write(salt)
            write(nonce)
        }
        return head.toByteArray() + cipher(Cipher.ENCRYPT_MODE, code, salt, nonce, head.toByteArray()).doFinal(inside.toString().toByteArray())
    }

    /** Slow on purpose: about a second. Everything in it has been checked when it comes back; otherwise [Refused]. */
    fun read(file: ByteArray, typed: String, nowMs: Long): Contents {
        if (file.size !in HEAD + TAG..MOST_BYTES || !looksLikeOne(file)) throw Refused(NOT_OPENED)
        wrongVersion(file)?.let { throw Refused(it) }
        val code = tidy(typed)
        val head = file.copyOf(HEAD)
        val salt = head.copyOfRange(MAGIC.size + 9, MAGIC.size + 9 + SALT)
        val nonce = head.copyOfRange(HEAD - NONCE, HEAD)
        val text = try {
            if (code.length != CODE_LENGTH || code.any { it !in LETTERS }) throw Refused(NOT_OPENED)
            String(cipher(Cipher.DECRYPT_MODE, code, salt, nonce, head).doFinal(file, HEAD, file.size - HEAD), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            throw Refused(NOT_OPENED)
        }
        // Only so that a forgotten file isn't used by mistake: whoever has file and code can set their clock back.
        val age = nowMs - ByteBuffer.wrap(head, MAGIC.size + 1, 8).long
        if (age > GOOD_FOR_MS + CLOCKS_MS) throw Refused("This file is more than an hour old, by this device's clock. Make a new one. If the clock is wrong, set it right first.")
        if (age < -CLOCKS_MS) throw Refused("By this device's clock, this file was made in the future. Set the clocks of both devices right, then make a new one.")
        // It came with the right code, but that doesn't make it well formed.
        return try {
            contents(Untrusted.jsonObject(text))
        } catch (e: OnlineError) {
            throw Refused(ODD)
        } catch (e: JSONException) {
            throw Refused(ODD)
        }
    }

    /** The slots whose place would be lost: another one is in the file. */
    fun overwritten(here: List<Favourite>, file: List<Favourite>): List<Int> = here.indices.filter { i -> here[i].place != null && file[i].place != null && here[i] != file[i] }

    /** A slot that is empty in the file leaves what is here. */
    fun merged(here: List<Favourite>, file: List<Favourite>): List<Favourite> = here.indices.map { i -> if (file[i].place != null) file[i] else here[i] }

    private const val ODD = "There is something in this file that FindIt doesn't expect, so nothing is taken from it."

    private fun cipher(mode: Int, code: String, salt: ByteArray, nonce: ByteArray, head: ByteArray): Cipher {
        val spec = PBEKeySpec(code.toCharArray(), salt, ROUNDS, 256)
        val key = try {
            SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG * 8, nonce))
            updateAAD(head)
        }
    }

    private fun json(f: Favourite) = JSONObject().put("name", f.name.take(NAME)).put(
        "place",
        f.place?.let { p ->
            JSONObject().put("name", p.name.take(PLACE)).put("lat", p.at.lat).put("lon", p.at.lon).put("detail", p.detail?.take(DETAIL)).put("area", p.area)
        },
    )

    private fun contents(o: JSONObject): Contents {
        val list = o.getJSONArray("keys")
        if (list.length() > KeyName.entries.size) throw JSONException("too many keys")
        val keys = HashMap<KeyName, Secret>()
        for (i in 0 until list.length()) {
            val k = list.getJSONObject(i)
            val name = KeyName.entries.firstOrNull { it.id == k.get("id") } ?: throw JSONException("unknown key")
            val value = k.get("value") as? String ?: throw JSONException("not a key")
            val secret = Secret.typed(value)?.takeIf { it.reveal() == value } ?: throw JSONException("not a key")
            if (keys.put(name, secret) != null) throw JSONException("twice the same key")
        }
        val whole = KeyProvider.entries.filter { p -> p.names.any { it in keys } }.associateWith { p ->
            p.names.associateWith { keys[it] ?: throw JSONException("half a key") }
        }
        val favourites = if (o.isNull("favourites")) null else o.getJSONArray("favourites").let { a ->
            if (a.length() != Favourites.empty.size) throw JSONException("not five favourites")
            (0 until a.length()).map { favourite(a.getJSONObject(it)) }
        }
        return Contents(whole.filterKeys { it.mayCopy }, favourites)
    }

    private fun favourite(o: JSONObject): Favourite {
        val place = if (o.isNull("place")) null else o.getJSONObject("place").let { p ->
            val at = LatLon(p.getDouble("lat"), p.getDouble("lon"))
            // Not "outside": that would let "not a number" through.
            if (!(at.lat in -90.0..90.0 && at.lon in -180.0..180.0)) throw JSONException("not a place")
            Place(words(p, "name", PLACE), at, if (p.isNull("detail")) null else words(p, "detail", DETAIL).ifEmpty { null }, p.getBoolean("area"))
        }
        return Favourite(words(o, "name", NAME), place)
    }

    private fun words(o: JSONObject, key: String, most: Int): String {
        val text = o.get(key) as? String ?: throw JSONException("not a text")
        if (text.length > most) throw JSONException("too long")
        return Untrusted.words(text, most)
    }
}
