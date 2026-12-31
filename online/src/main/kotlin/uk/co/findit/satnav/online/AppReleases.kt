package uk.co.findit.satnav.online

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/** A version of FindIt itself, as published. */
class AppRelease(val version: String, val url: String, val bytes: Long, val sha256: String) {
    fun newerThan(installed: String): Boolean {
        val a = parts(version)
        val b = parts(installed)
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    private fun parts(v: String) = v.split('.').map { it.toIntOrNull() ?: 0 }
}

/** The newest FindIt on its own GitHub page. Asks only when told to, and sends nothing about the device or its version. */
class AppReleases(private val http: Http, private val ranges: Ranges) {

    /** Null: the newest release has no app that can be used. Throws [OnlineError]. */
    fun latest(): AppRelease? {
        val o = Untrusted.jsonObject(http.get(Request("https://api.github.com/repos/$REPO/releases/latest", mapOf("Accept" to "application/vnd.github+json"), maxBytes = 1L shl 20)).text())
        val version = VERSION.matchEntire(o.words("tag_name").orEmpty())?.groupValues?.get(1) ?: return null
        if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null
        val name = "FindIt-$version.apk"
        val file = o.many("assets").firstOrNull { it.words("name") == name } ?: return null
        val sha = file.words("digest").orEmpty().removePrefix("sha256:").lowercase()
        val bytes = file.optLong("size")
        if (!SHA.matches(sha) || bytes !in 1..MOST_BYTES) return null
        // The address is made here, not taken from the answer.
        return AppRelease(version, "https://github.com/$REPO/releases/download/v$version/$name", bytes, sha)
    }

    /** Into [to]; what an earlier try left there is gone on with. A file that isn't exactly what was published is deleted. */
    fun fetch(r: AppRelease, to: File, keepGoing: () -> Unit, progress: (Long) -> Unit) {
        to.parentFile?.mkdirs()
        if (to.length() > r.bytes) to.delete()
        var done = to.length()
        if (done < r.bytes) try {
            ranges.from(r.url, done).use { input ->
                FileOutputStream(to, true).use { out ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        keepGoing()
                        val n = input.read(buffer)
                        if (n < 0) break
                        done += n
                        if (done > r.bytes) break
                        out.write(buffer, 0, n)
                        progress(done)
                    }
                    out.fd.sync()
                }
            }
        } catch (e: OnlineError) {
            throw e
        } catch (e: IOException) {
            throw OnlineError(OnlineError.Kind.NO_CONNECTION, cause = e)
        }
        if (done < r.bytes) throw OnlineError(OnlineError.Kind.NO_CONNECTION)
        if (sha(to) != r.sha256) {
            to.delete()
            throw OnlineError(OnlineError.Kind.BAD_DATA)
        }
    }

    private fun sha(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                d.update(buffer, 0, n)
            }
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val REPO = "SimonRafferty/FindIt"
        const val MOST_BYTES = 1L shl 30
        val VERSION = Regex("v(\\d{1,4}(?:\\.\\d{1,4}){1,3})")
        val SHA = Regex("[0-9a-f]{64}")
    }
}
