package uk.co.findit.satnav

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.co.findit.satnav.online.AppRelease
import uk.co.findit.satnav.online.OnlineError
import uk.co.findit.satnav.trails.android.ShareSheet

/**
 * A newer FindIt from its own GitHub page. Looked for only when the page "Import and share" is opened, and told of only there: the
 * owner's wish. Downloaded when the user says so; Android itself then asks, and installs it only if it is
 * signed with the same key. Main thread only.
 */
class AppUpdateModel(
    private val context: Context, private val scope: CoroutineScope, private val internet: OnlineModel,
    /** The page is still in front of the user: Android may ask about it now. */
    private val mayInstall: () -> Boolean,
) {
    /** The newer version there is; null: none, or not known. */
    var newer by mutableStateOf<AppRelease?>(null)
        private set
    /** What went wrong with a download. */
    var state by mutableStateOf<String?>(null)
        private set
    /** Bytes here, while it is being downloaded. */
    var progress by mutableStateOf<Long?>(null)
        private set
    /** It has arrived whole. */
    var ready by mutableStateOf(false)
        private set
    private var job: Job? = null
    private var looking = false
    private var lookedAt = 0L
    private val folder = File(context.cacheDir, "update")
    private fun file(r: AppRelease) = File(folder, "FindIt-${r.version}.apk")

    fun look(elapsed: Long) {
        if (looking || progress != null || lookedAt != 0L && elapsed - lookedAt < AGAIN_MS) return
        val releases = internet.online?.app
        if (releases == null || internet.metered() == null) return
        looking = true
        scope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    releases.latest()?.takeIf { it.newerThan(BuildInfo.VERSION) }.also { r -> folder.listFiles()?.filter { r == null || it != file(r) }?.forEach { it.delete() } }
                }
                newer = found
                ready = found != null && file(found).length() == found.bytes
                state = null
                lookedAt = elapsed
            } catch (e: OnlineError) {
                Log.i("FindIt", "No look for a newer app: ${e.kind}") // the next time the page is opened
            } finally {
                looking = false
            }
        }
    }

    /** One press for all of it: downloads what isn't here yet, and installs. */
    fun update() {
        if (ready) return install()
        val r = newer ?: return
        val releases = internet.online?.app ?: return
        if (progress != null) return
        progress = file(r).length()
        state = null
        job = scope.launch {
            val job = coroutineContext
            var told = 0L
            try {
                withContext(Dispatchers.IO) {
                    releases.fetch(r, file(r), { job.ensureActive() }) { done ->
                        val now = System.nanoTime() / 1_000_000
                        if (now - told > 300) {
                            told = now
                            scope.launch { if (progress != null) progress = done }
                        }
                    }
                    // Android would refuse it as well, but with less to say about it.
                    val what = context.packageManager.getPackageArchiveInfo(file(r).path, 0)
                    if (what?.packageName != context.packageName) {
                        file(r).delete()
                        throw OnlineError(OnlineError.Kind.BAD_DATA)
                    }
                }
                ready = true
                progress = null
                if (mayInstall()) install()
            } catch (e: CancellationException) {
                throw e
            } catch (e: OnlineError) {
                state = "${e.kind.words}. What has arrived is kept: try again to go on.".takeIf { e.kind != OnlineError.Kind.BAD_DATA } ?: "It didn't arrive as it was published, so it has been deleted. Try again later."
            } catch (e: IOException) {
                Log.w("FindIt", "App update: ${e.javaClass.simpleName}")
                state = "This device couldn't save it."
            } finally {
                progress = null
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    /** Android asks the user, the first time also whether FindIt may install apps. The app ends while it is replaced. */
    private fun install() {
        val f = newer?.let(::file) ?: return
        if (!f.isFile) {
            ready = false // Android clears this folder when the storage is short
            return update()
        }
        if (!ShareSheet.install(context, f)) state = "This device has no page for installing apps."
    }

    private companion object {
        const val AGAIN_MS = 5 * 60_000L
    }
}
