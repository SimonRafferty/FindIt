package uk.co.findit.satnav.online

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Why something could not be fetched. [words] is plain English for the settings page; it never holds a key or an address. */
class OnlineError(
    val kind: Kind, val retryAfterS: Long? = null, cause: Throwable? = null,
    /** Part of the answer had arrived: trying again costs that much data again. */
    val partly: Boolean = false,
) : IOException(kind.words, cause) {
    enum class Kind(val words: String) {
        NO_CONNECTION("No connection"), NO_KEY("No key entered"), KEY_REFUSED("The key was refused"),
        /** Perhaps the key, perhaps only a full allowance: [Schedule] decides after a few. */
        FORBIDDEN("The service refused the request"),
        TOO_MANY("Asked too often: waiting"), SERVER("The service has a fault"),
        BAD_DATA("The service sent something unreadable"), TOO_LARGE("The service sent too much"),
        NOT_FOUND("Nothing there"), NO_ROOM("Not enough room on this device"),
        NOT_SAVED("This device couldn't save it"),
    }
}

/** A request. [headers] may hold a key, so this class must never be logged; its text shows only the host. */
class Request(
    val url: String, val headers: Map<String, String> = emptyMap(),
    /** Sent as a POST when given. */
    val json: String? = null,
    val maxBytes: Long = 16L shl 20,
    /** It carries the user's own key, so a refusal may be about that. */
    val keyed: Boolean = false,
) {
    override fun toString() = "Request(${runCatching { URL(url).host }.getOrDefault("?")})"
}

class Answer(val body: ByteArray, private val headers: Map<String, String> = emptyMap()) {
    /** Always read as UTF-8, whatever the answer claims. */
    fun text(): String = String(body, Charsets.UTF_8)
    fun header(name: String): String? = headers[name.lowercase()]
}

/** Tests bring their own. */
interface Http {
    /** Throws [OnlineError] for anything but a complete 200 answer. */
    fun get(request: Request): Answer

    /** The same, straight to a file. */
    fun download(request: Request, to: File)
}

/**
 * HTTPS only, with short time-outs, a size limit counted after unpacking, no cookies and no
 * redirects. It sends nothing about the device but the word "FindIt".
 */
class HttpsFetcher(
    /** After this long, an answer that comes in slower than [slowest] bytes a second is given up. */
    private val patienceMs: Long = 30_000, private val slowest: Long = 4_000,
    private val totalMs: Long = 600_000,
) : Http {
    override fun get(request: Request): Answer {
        val out = ByteArrayOutputStream()
        val headers = fetch(request, out)
        return Answer(out.toByteArray(), headers)
    }

    override fun download(request: Request, to: File) {
        FileOutputStream(to).use {
            fetch(request, it)
            it.fd.sync()
        }
    }

    private fun fetch(request: Request, out: OutputStream): Map<String, String> {
        val url = URL(request.url)
        require(url.protocol == "https") { "only https" }
        var arrived = 0L
        val c = url.openConnection() as HttpsURLConnection
        try {
            c.connectTimeout = 5_000
            c.readTimeout = 10_000
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.setRequestProperty("User-Agent", "FindIt")
            c.setRequestProperty("Accept-Encoding", "gzip")
            for ((k, v) in request.headers) c.setRequestProperty(k, v)
            if (request.json != null) {
                val bytes = request.json.toByteArray()
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            val code = c.responseCode
            if (code != 200) {
                val later = c.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(0, 86_400)
                // "Not now, but later" is a full allowance, never a wrong key.
                throw OnlineError(if (code == 403 && later != null) OnlineError.Kind.TOO_MANY else kindOf(code, request.keyed), later)
            }
            val began = System.nanoTime()
            // Counted as it comes over the air, before unpacking.
            val raw = object : java.io.FilterInputStream(c.inputStream) {
                override fun read(): Int = super.read().also { if (it >= 0) arrived++ }
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) arrived += it }
            }
            val input = if (c.contentEncoding.equals("gzip", ignoreCase = true)) GZIPInputStream(raw) else raw
            copy(input, out, request.maxBytes) {
                val ms = (System.nanoTime() - began) / 1_000_000
                if (ms > totalMs || ms > patienceMs && arrived * 1000 / ms < slowest) throw OnlineError(OnlineError.Kind.NO_CONNECTION, partly = true)
            }
            return c.headerFields.entries.filter { it.key != null }.associate { it.key.lowercase() to it.value.first() }
        } catch (e: OnlineError) {
            throw e
        } catch (e: IOException) {
            // The cause is kept out: some of Android's messages repeat the address.
            throw OnlineError(OnlineError.Kind.NO_CONNECTION, partly = arrived > 0)
        } finally {
            c.disconnect()
        }
    }

    /** Without a key, a refusal is a firewall or a busy shared address, and passes. */
    private fun kindOf(code: Int, keyed: Boolean) = when (code) {
        401 -> if (keyed) OnlineError.Kind.KEY_REFUSED else OnlineError.Kind.SERVER
        403 -> if (keyed) OnlineError.Kind.FORBIDDEN else OnlineError.Kind.SERVER
        404, 410 -> OnlineError.Kind.NOT_FOUND
        429 -> OnlineError.Kind.TOO_MANY
        else -> OnlineError.Kind.SERVER
    }
}

/** Copies at most [maxBytes]; more is an error, not a shorter file. */
internal fun copy(input: InputStream, out: OutputStream, maxBytes: Long, keepGoing: () -> Unit = {}) {
    val buffer = ByteArray(1 shl 15)
    var total = 0L
    while (true) {
        keepGoing()
        val n = input.read(buffer)
        if (n < 0) return
        total += n
        if (total > maxBytes) throw OnlineError(OnlineError.Kind.TOO_LARGE)
        out.write(buffer, 0, n)
    }
}

/** Received text as JSON. Deep nesting is refused first: it would overflow the parser's stack and end the app. */
internal object Untrusted {
    private const val DEEPEST = 60

    fun jsonObject(text: String): JSONObject = parse(text) { JSONObject(it) }

    /** A list on its own, or the list under `data`. */
    fun jsonList(text: String): JSONArray = parse(text) { t ->
        if (t.trimStart().startsWith("[")) JSONArray(t) else JSONObject(t).optJSONArray("data") ?: throw JSONException("no list")
    }

    private fun <T> parse(text: String, how: (String) -> T): T {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in text) {
            if (inString) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') inString = false
            } else if (c == '"') {
                inString = true
            } else if (c == '{' || c == '[') {
                if (++depth > DEEPEST) throw OnlineError(OnlineError.Kind.BAD_DATA)
            } else if (c == '}' || c == ']') {
                depth--
            }
        }
        return try {
            how(text)
        } catch (e: JSONException) {
            throw OnlineError(OnlineError.Kind.BAD_DATA)
        }
    }

    /** Plain text only: no mark-up, no control or direction-changing characters, and not too long. */
    fun words(text: String?, most: Int = 160): String {
        val plain = text.orEmpty().replace(Regex("<[^>]{0,200}>"), " ").filter { it != '<' && it != '>' }
            .map { if (Character.getType(it).toByte() in HIDDEN) ' ' else it }.joinToString("")
            .replace(Regex("\\s+"), " ").trim()
        return if (plain.length <= most) plain else plain.take(most - 1).trimEnd() + "…"
    }

    private val HIDDEN = setOf(Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR)
}

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

/** A list of objects, also when a single one is given without a list. */
internal fun JSONObject.many(key: String): List<JSONObject> = optJSONArray(key)?.objects() ?: listOfNotNull(optJSONObject(key))

/** The value as text, or null when it is missing, null or empty. */
internal fun JSONObject.words(key: String): String? = if (isNull(key)) null else opt(key)?.toString()?.trim()?.ifEmpty { null }

/** Written beside the old file and then put in its place in one step. */
internal fun File.replaceWith(text: String) {
    parentFile?.mkdirs()
    val fresh = File("$path.new")
    FileOutputStream(fresh).use {
        it.write(text.toByteArray())
        it.fd.sync()
    }
    Files.move(fresh.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}
