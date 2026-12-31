package uk.co.findit.satnav.online.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import uk.co.findit.satnav.core.DataInstaller
import uk.co.findit.satnav.online.AppReleases
import uk.co.findit.satnav.online.ClosureUpdates
import uk.co.findit.satnav.online.DataUpdates
import uk.co.findit.satnav.online.Feed
import uk.co.findit.satnav.online.FlowSpeeds
import uk.co.findit.satnav.online.FuelPrices
import uk.co.findit.satnav.online.GithubRanges
import uk.co.findit.satnav.online.HttpsFetcher
import uk.co.findit.satnav.online.KeyName
import uk.co.findit.satnav.online.KeyVault
import uk.co.findit.satnav.online.LiveTraffic
import uk.co.findit.satnav.online.NationalHighways
import uk.co.findit.satnav.online.Schedule
import uk.co.findit.satnav.online.Secret
import uk.co.findit.satnav.online.TfL
import uk.co.findit.satnav.online.TrafficWales

/**
 * Users' own keys, encrypted with a key that never leaves Android's Keystore, in the folder that
 * Android leaves out of backups and transfers to a new phone.
 */
class AndroidKeyVault(context: Context) : KeyVault {
    private val folder = File(context.noBackupFilesDir, "keys")

    @Synchronized
    override fun get(name: KeyName): Secret? {
        return try {
            val bytes = File(folder, name.id).takeIf { it.isFile }?.readBytes() ?: return null
            val cipher = Cipher.getInstance(HOW)
            cipher.init(Cipher.DECRYPT_MODE, master(), GCMParameterSpec(128, bytes, 0, IV))
            Secret(String(cipher.doFinal(bytes, IV, bytes.size - IV), Charsets.UTF_8))
        } catch (e: GeneralSecurityException) {
            null // the Keystore was reset: the user has to enter it again
        } catch (e: ProviderException) {
            null // a fault in the device's own Keystore, which isn't a GeneralSecurityException
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null // the file is cut short
        }
    }

    @Synchronized
    override fun set(name: KeyName, key: Secret?) {
        val file = File(folder, name.id)
        if (key == null) {
            file.delete()
            return
        }
        folder.mkdirs()
        val cipher = Cipher.getInstance(HOW)
        cipher.init(Cipher.ENCRYPT_MODE, master())
        // Beside the old one, which stays whole until the new one is: the storage may be full.
        val fresh = File(folder, "${name.id}.new")
        try {
            FileOutputStream(fresh).use {
                it.write(cipher.iv + cipher.doFinal(key.reveal().toByteArray()))
                it.fd.sync()
            }
            Files.move(fresh.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            fresh.delete()
        }
    }

    private fun master(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    private companion object {
        const val ALIAS = "findit-online"
        const val HOW = "AES/GCM/NoPadding"
        const val IV = 12
    }
}

/** Everything of this module, ready to use. Make one, off the main thread: it reads what was saved last time. */
class Online(context: Context, installer: DataInstaller, downloads: DataInstaller, freeBytes: () -> Long, extraFeeds: List<Feed> = emptyList()) {
    private val folder = File(context.noBackupFilesDir, "online").apply { mkdirs() }
    private val http = HttpsFetcher()
    private val schedule = Schedule(File(folder, "schedule.json"))
    private val threads = Executors.newFixedThreadPool(3) { Thread(it, "online").apply { isDaemon = true } }

    val keys: KeyVault = AndroidKeyVault(context)
    val traffic = LiveTraffic(File(folder, "traffic"), http, keys, schedule, threads, listOf(NationalHighways(), TrafficWales(), TfL()) + extraFeeds)
    /** On threads of its own: a route being planned waits for it. */
    val flow = FlowSpeeds(File(folder, "tomtom-count.json"), http, keys, schedule, Executors.newFixedThreadPool(6) { Thread(it, "flow").apply { isDaemon = true } })
    val fuel = FuelPrices(File(folder, "fuel"), http, keys, schedule)
    val app = AppReleases(http, GithubRanges())
    // These two ask nothing of anyone until they are told to. The app uses [data] only: it brings the closures too.
    val closures = ClosureUpdates(installer, File(folder, "closures"), http, schedule)
    val data = DataUpdates(downloads, File(folder, "data").apply { mkdirs() }, http, GithubRanges(), schedule, freeBytes)
}
