package uk.co.findit.satnav

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import uk.co.findit.satnav.trails.android.IncomingFiles
import uk.co.findit.satnav.ui.FindItScreen

class MainActivity : ComponentActivity() {
    private val model: FindItViewModel by lazy { (application as FindItApp).model }
    private var hasLocation by mutableStateOf(false)
    private var asked = false
    private var started = false

    private var tapped = false
    private var rationaleBefore = false
    private var askedBefore = false

    /** Whatever the answer, guidance runs; without it only its notification doesn't show. */
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { given ->
        // Refused for good: Android shows nothing when asked again, so go to the app's settings.
        if (!given && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        }
        model.listenIfWanted()
    }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        checkPermission()
        // Refused for good: Android shows nothing when asked again, so go to the app's settings.
        if (tapped && askedBefore && !hasLocation && !rationaleBefore && !rationale()) {
            openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        }
    }

    /** To look for received files, up to Android 10. */
    private val readFiles = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answers ->
        val given = answers.isNotEmpty() && answers.values.all { it }
        // Refused for good: Android shows nothing when asked again, so go to the app's settings.
        if (!given && !shouldShowRequestPermissionRationale(Manifest.permission.READ_EXTERNAL_STORAGE) && filesRefusedBefore) {
            openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        }
        filesRefusedBefore = !given
        model.received.recheck()
    }
    private var filesRefusedBefore = false

    // Registered here, not on the settings page, so that a result still arrives if Android
    // restarted the app while the picker was open.
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            // Kept, so that an import can carry on after a restart. Not every provider allows it.
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            model.lookAtPackage(uri)
        }
    }

    private val pickFiles = registerForActivityResult(PickReceived()) { model.receive(it) }

    /** Opens where Quick Share puts what it receives, or else in Downloads. A picker that can't do that opens where it likes. */
    private class PickReceived : ActivityResultContracts.OpenMultipleDocuments() {
        override fun createIntent(context: Context, input: Array<String>): Intent {
            val quickShare = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Quick Share")
            val folder = if (quickShare.isDirectory) "Download/Quick Share" else "Download"
            return super.createIntent(context, input)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$folder"))
        }
    }

    /** Lane files or maps opened or shared from another app. Not again when Android brings an old screen back. */
    private fun receive(intent: Intent) {
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            val files = IncomingFiles.from(this, intent)
            // Old file managers only say where it is: FindIt then needs the right to read there itself.
            if (files.any { it.scheme == "file" } && !model.received.allowed) model.openReceived() else model.receive(files)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        asked = savedInstanceState?.getBoolean("asked") == true
        savedInstanceState?.getStringArrayList("vehicleForm")?.let { model.restoreDraft(it) }
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (savedInstanceState == null) {
            model.handleDevIntent(intent)
            receive(intent)
        }
        val device = object : DeviceActions {
            override fun askForLocation() = this@MainActivity.askForLocation(tappedByUser = true)
            override fun askForNotifications() = this@MainActivity.askForNotifications()
            override fun openLocationSettings() = openSettings(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            // Some head units ship without a file picker.
            override fun pickDataFolder(): Boolean = launched { pickFolder.launch(null) }
            // Every kind: few apps know what a GPX or MaPi file is.
            override fun pickFiles(): Boolean = launched { pickFiles.launch(arrayOf("*/*")) }
            override fun askForFiles(): Boolean {
                if (Build.VERSION.SDK_INT < 30) {
                    readFiles.launch(ReceivedModel.RIGHTS)
                    return true
                }
                return launched { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", packageName, null))) } ||
                    launched { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            }
            override fun openWifi() {
                // Not every head unit has the first.
                launched { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } || launched { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) } || launched { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }
            override fun openPage(address: String): Boolean = launched { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address))) }
            override fun askForMicrophone() = microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
        setContent {
            FindItScreen(model, hasLocation, device, onVehicleReady = ::askOnce)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        model.handleDevIntent(intent)
        receive(intent)
    }

    override fun onStart() {
        super.onStart()
        started = true
        model.start(this)
        checkPermission()
        model.received.recheck() // the right to look for files may just have been given
        model.refreshData() // picks up a database pushed or copied while we were away
    }

    override fun onStop() {
        started = false
        model.stop(this)
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) model.windowClosed()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("asked", asked)
        outState.putStringArrayList("vehicleForm", model.unsavedDraft())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            // Full screen: head units have little height to spare.
            WindowCompat.getInsetsController(window, window.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    /** The touches going on now are a two-finger movement of the map. */
    private var twoFingers = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        model.touched()
        val before = twoFingers
        twoFingers = model.fingers.take(event, active = model.screen == Screen.MAIN)
        if (!twoFingers) return super.dispatchTouchEvent(event)
        if (!before) {
            // From here on it is the map's alone: what was touched first must not act when the finger lifts.
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }
        return true
    }

    private fun checkPermission() {
        hasLocation = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (started) model.startGps(hasLocation)
    }

    /** Once, with the first route: Android 13 and later show guidance's notification only if allowed. */
    private fun askForNotifications() {
        val prefs = getPreferences(MODE_PRIVATE)
        if (Build.VERSION.SDK_INT < 33 || prefs.getBoolean("askedNotifications", false)) return
        prefs.edit().putBoolean("askedNotifications", true).apply()
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Asked once, after the first vehicle has been entered; the screen offers it again if refused. */
    private fun askOnce() {
        if (!asked && !hasLocation) askForLocation(tappedByUser = false)
    }

    private fun askForLocation(tappedByUser: Boolean) {
        asked = true
        tapped = tappedByUser
        rationaleBefore = rationale()
        val prefs = getPreferences(MODE_PRIVATE)
        askedBefore = prefs.getBoolean("askedLocation", false)
        prefs.edit().putBoolean("askedLocation", true).apply()
        permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    private fun rationale() = shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun openSettings(action: String, data: Uri? = null) {
        launched { startActivity(Intent(action, data)) }
    }

    private fun launched(start: () -> Unit): Boolean = try {
        start()
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}

/** What the screens need the Activity to do for them. */
interface DeviceActions {
    fun askForLocation()
    fun askForNotifications()
    fun openLocationSettings()
    /** False if the device has no file picker. */
    fun pickDataFolder(): Boolean
    /** For the right to look for received files. False if this device has no page for it. */
    fun askForFiles(): Boolean
    /** Android's own picker, for whatever another device or person sent. */
    fun pickFiles(): Boolean
    /** Android's Wi-Fi settings. */
    fun openWifi()
    /** In the browser. False if there is none. */
    fun openPage(address: String): Boolean
    /** For hands-free speech. */
    fun askForMicrophone()
}
