package uk.co.findit.satnav.nearby

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.BuildLabel

/** Installed map data as a package for another device: the manifest needs a checksum of each file, and those are kept in [cache]. */
class MapsForSending(private val cache: File) {
    class Part(val id: String, val build: String, val folder: File)

    /** [progress] gets the bytes read so far; what it throws ends the work. One at a time. */
    @Synchronized
    fun make(parts: List<Part>, progress: (Long) -> Unit = {}): Pair<String, Map<String, Goods>> {
        val known = try { JSONObject(cache.readText()) } catch (e: IOException) { JSONObject() } catch (e: JSONException) { JSONObject() }
        val now = JSONObject()
        val goods = LinkedHashMap<String, Goods>()
        var read = 0L
        var said = 0L
        val list = JSONArray()
        try {
            for (p in parts) {
                val files = JSONArray()
                for (f in p.folder.walkTopDown().filter { it.isFile }.sortedBy { it.path }) {
                    val path = f.relativeTo(p.folder).invariantSeparatorsPath
                    val bytes = f.length()
                    // A file that has been changed since has another size or date.
                    val key = "${p.folder.name}/$path $bytes ${f.lastModified()}"
                    val sum = known.optString(key).ifEmpty {
                        sum(f) { n ->
                            read += n
                            if (read - said > 10_000_000) { said = read; progress(read) }
                        }
                    }
                    now.put(key, sum)
                    files.put(JSONObject().put("path", path).put("bytes", bytes).put("sha256", sum))
                    goods["${p.id}/$path"] = Goods(bytes) { java.io.FileInputStream(f) }
                }
                if (files.length() > 0) list.put(JSONObject().put("id", p.id).put("build", p.build).put("files", files))
            }
        } finally {
            // Also when it was stopped: the next time is quicker then.
            for (k in known.keys()) if (!now.has(k)) now.put(k, known.getString(k))
            if (read > 0) try { cache.writeText(now.toString()) } catch (e: IOException) { }
        }
        return JSONObject().put("format", 1).put("created", "").put("parts", list).toString() to goods
    }

    private fun sum(f: File, progress: (Int) -> Unit): String {
        val d = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 18)
        f.inputStream().use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                d.update(buffer, 0, n)
                progress(n)
            }
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Which of [mine] (part to build) the other device lacks, or has older. [theirs]: what it told of itself. */
        fun newFor(theirs: JSONObject, mine: Map<String, String>): Set<String> = mine.filter { (id, build) ->
            val other = theirs.optJSONObject("parts")?.optString(id).orEmpty()
            other.isEmpty() || BuildLabel.key(build) > BuildLabel.key(other)
        }.keys

        fun has(mine: Map<String, String>): JSONObject = JSONObject().put("parts", JSONObject(mine))
    }
}
