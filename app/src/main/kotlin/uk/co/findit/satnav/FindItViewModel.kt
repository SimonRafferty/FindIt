package uk.co.findit.satnav

import uk.co.findit.satnav.guidance.Phrases
import uk.co.findit.satnav.core.SpokenCommand
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import uk.co.findit.satnav.core.BoundingBox
import uk.co.findit.satnav.core.BuildLabel
import uk.co.findit.satnav.core.Category
import uk.co.findit.satnav.core.Clock
import uk.co.findit.satnav.core.ClockReading
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.core.Fix
import uk.co.findit.satnav.core.Found
import uk.co.findit.satnav.core.Fuel
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Listed
import uk.co.findit.satnav.core.MotionState
import uk.co.findit.satnav.core.MotionTracker
import uk.co.findit.satnav.core.Place
import uk.co.findit.satnav.core.RoutingRefused
import uk.co.findit.satnav.core.Search
import uk.co.findit.satnav.core.SearchResult
import uk.co.findit.satnav.core.Sun
import uk.co.findit.satnav.core.Vehicle
import uk.co.findit.satnav.core.VehicleDraft
import uk.co.findit.satnav.core.VehicleFigures
import uk.co.findit.satnav.core.localAfter
import uk.co.findit.satnav.trails.MapPack
import uk.co.findit.satnav.trails.FileFinder
import uk.co.findit.satnav.trails.ReceivedFile
import uk.co.findit.satnav.trails.ReceivedKind
import uk.co.findit.satnav.ui.MapSigns

enum class Screen { MAIN, CHOOSER, SETTINGS, VEHICLE_FORM, PLANNING, FAVOURITES, TRAILS, TOUR, COPY, RECEIVED, NEARBY }

/** The sections of Settings, in their order there. */
enum class SettingsSection(val title: String) {
    VEHICLES("Vehicles"), FAVOURITES("Favourites"), ROUTE("Route options"), GUIDANCE("Guidance"), DISPLAY("Display"), NEAREST("Nearest-4"), TRAILS("Green lanes"), ONLINE("Online"),
    SHARE("Import and share"), PRIVACY("Privacy"), ABOUT("About")
}

/** An import of map data, from the look at the package to its end. */
sealed class ImportState {
    /** [done]: bytes of a maps file that have been checked. */
    class Looking(val done: Long = 0) : ImportState()
    /** What it would do: the user agrees before anything is copied. */
    class Ready(val plan: MapData.Plan) : ImportState()
    class Running(val what: String, val done: Long, val total: Long) : ImportState()
    class Finished(val text: String, val ok: Boolean) : ImportState()
}

/** All app state and position. It belongs to the application ([FindItApp]) and outlives the Activity: rotation loses nothing, and guidance goes on without a screen. */
class FindItViewModel(app: Application) : AndroidViewModel(app) {
    private val store = Store(app)
    private val data = MapData(app)
    private val pois = PoiRepository(app, data)
    private val search = SearchRepository(data)
    private val router: Router = Router(data, app.filesDir, { localNow().toLocalDate() }, { online.traffic }, { Instant.ofEpochMilli(nowUtcMillis()) },
        { viewModelScope.launch { trip.trafficNews() } }, { _, view -> viewModelScope.launch { trip.sawAhead(view) } },
    )
    private val motionTracker = MotionTracker()
    private val gps = GpsSource(app) { if (!testPosition) onFix(it) }
    private var feed: Job? = null
    /** True while positions come from the debug feed instead of the GPS. */
    var testPosition by mutableStateOf(false)
        private set

    var settings by mutableStateOf(store.loadSettings())
        private set
    var vehicles by mutableStateOf(store.loadVehicles())
        private set
    private var currentId by mutableStateOf(store.currentVehicleId)
    /** "Continue, no trailer" was chosen for this vehicle: it stays that way until chosen again or edited. */
    private var unhitched by mutableStateOf(store.unhitched)
    val vehicle: Vehicle?
        get() = (vehicles.firstOrNull { it.id == currentId } ?: vehicles.firstOrNull())
            ?.let { if (it.id == unhitched) it.copy(trailer = null) else it }

    var screen by mutableStateOf(Screen.MAIN)
        private set
    var draft by mutableStateOf(newDraft())
    /** Which page of the vehicle form is showing. */
    var formStep by mutableStateOf(1)
    /** A form closed because the vehicle moved off, kept so that nothing has to be typed twice. */
    private var heldDraft: VehicleDraft? = null
    /** The vehicle in use was deleted: the chooser stays until another is picked. */
    var mustChoose by mutableStateOf(false)
        private set

    var fix by mutableStateOf<Fix?>(null)
        private set
    var heading by mutableStateOf<Double?>(null)
        private set
    var speed by mutableStateOf<Double?>(null)
        private set
    var motion by mutableStateOf(MotionState.UNKNOWN)
        private set
    /** Moving, or not long ago with no positions since: see [MotionTracker.mayBeMoving]. */
    private var mayBeMoving by mutableStateOf(false)
    var gpsLost by mutableStateOf(false)
        private set
    var locationOff by mutableStateOf(false)
        private set
    var daytime by mutableStateOf(true)
        private set

    var panelOpen by mutableStateOf(false)
        private set
    /** The user has touched the screen at this junction: then what they do there stays in view. */
    private var touchedHere by mutableStateOf(false)
    /** The list is put aside while the map shows a junction close up. */
    val panelShown: Boolean get() = panelOpen && (!guide.atJunction || touchedHere || trails.page != null || trip.parkingOpen)
    var category by mutableStateOf(Category.FUEL)
        private set
    var filterBar by mutableStateOf(false)
        private set
    /** One each of fuel, toilets, coffee and fast food, instead of a single category. */
    var allKinds by mutableStateOf(false)
        private set
    /** What the user last pressed on the filter bar, if anything, since the panel was opened afresh. */
    private var filterChoice: Boolean? = null
    /** Settled when the panel opens, so it doesn't change at traffic lights. */
    var aheadFilter by mutableStateOf(false)
        private set
    var rows by mutableStateOf<List<Listed>>(emptyList())
        private set
    /** A result for what is being listed now has arrived. */
    var searched by mutableStateOf(false)
        private set
    var importState by mutableStateOf<ImportState?>(null)
        private set
    /** The import has already switched the roads or closures the route was checked against. */
    private var roadsChanged = false
    private var importJob: Job? = null
    /** What the last import was to install. */
    private var installing: MapData.Plan? = null
    /** A check or an import is under way. One that has been told to stop still counts until it has: there is only ever one. */
    private val importing: Boolean get() = importJob?.isCompleted == false
    var importStopping by mutableStateOf(false)
        private set
    /** Where the map file is, and the attribution to show; changes when a new map is installed. */
    var mapFile by mutableStateOf(mapPath())
        private set
    var installedParts by mutableStateOf(data.installed)
        private set
    /** What FindIt can't do its work without and hasn't got: on a new device all of it. */
    val missingParts: List<DataPart> get() = listOf(DataPart.MAP, DataPart.ROUTING, DataPart.SEARCH, DataPart.PLACES).filter { it !in installedParts }
    /** The main screen offers to fetch them, until the user says "Later" or starts again. */
    var offerMaps by mutableStateOf(true)
    var searchAttribution by mutableStateOf<String?>(null)
        private set
    /** The Recent list is what the panel shows. */
    var recentOpen by mutableStateOf(false)
    /** In place of them in that list: the nearest of what was asked for by voice, when it isn't a kind with a button of its own. */
    var foundPlaces by mutableStateOf<List<Place>>(emptyList())
        private set
    /** The previous destination touched in that list, while it is being asked what to do with it. */
    var recentChosen by mutableStateOf<Place?>(null)
        private set
    /** Green lanes are what the panel shows. */
    var trailsOpen by mutableStateOf(false)
        private set
    /** "On route", for lanes. */
    var onRoute by mutableStateOf(false)
        private set
    var details by mutableStateOf<Listed?>(null)
        private set
    var dataStatus by mutableStateOf(PoiRepository.Status(false, "Opening place data…"))
        private set
    var message by mutableStateOf<String?>(null)
        private set

    private var lastTouch = 0L
    private var messageUntil = 0L
    private var pickedAt = 0L
    private var pickedFrom: Fix? = null
    private var pickedFacing: Double? = null
    private var searchJob: Job? = null
    private var searchAgain = false
    /** Goes up when what is listed changes, so that an older search's result is thrown away. */
    private var generation = 0
    /** The Activity is on the screen. */
    private var visible = false
    /** The window that is visible. Opened twice at once, the new one starts before the old one stops. */
    private var window: Any? = null
    /** Positions and timers are running. */
    private var running = false
    private var serving = false
    private var hasGpsPermission = false
    private var followedMs = 0L
    /** When the vehicle last went faster than anyone walks, or the app was last looked at. */
    private var droveAt = 0L
    /** Guidance was ended because the vehicle stood still for long. */
    private var paused = false
    private var tickJob: Job? = null
    private val fixTimes = ArrayDeque<Long>()
    /** Positions a second from the GPS, over the last ten seconds. */
    var gpsRate by mutableStateOf<Double?>(null)
        private set
    private val log = DriveLog(File(app.filesDir, "drives"), app.getExternalFilesDir(null) ?: app.filesDir)
    val guide = GuidanceModel(app, viewModelScope, store, log) { tell(it) }

    val trails = TrailsModel(app, viewModelScope, data, search, router, { TrailsModel.Now(fix?.position ?: store.lastPosition, vehicle, localNow(), nowUtcMillis(), settings) }, ::tell, { openNearby(it) })

    val trip = TripModel(viewModelScope, store, router, search, pois, guide, trails) {
        TripModel.Now(fix, heading, motion, vehicle, localNow(), nowUtcMillis(), settings.route, ::tell, ::dropTrailer, clockNote)
    }
    /** Hands-free speech. */
    val talk = TalkModel(app, viewModelScope, guide, object : TalkModel.App {
        override val hasRoute get() = trip.active != null
        override val busy get() = screen != Screen.MAIN || trip.working != null || planning.ask != null || importing
        override suspend fun words() = search.spokenWords()
        override suspend fun match(c: SpokenCommand) = (fix?.position ?: store.lastPosition)?.let { search.match(c, it, trip.roadAhead()) }
        override val here get() = fix?.position ?: store.lastPosition
        override fun ahead() = trip.roadAhead()
        override suspend fun <T> step(what: (uk.co.findit.satnav.core.SpokenSteps) -> T) = search.step(what)
        override suspend fun likely() = (fix?.position ?: store.lastPosition)?.let { search.likely(it) }.orEmpty()
        override suspend fun nearest(c: Category): List<Pair<Place, String>> {
            openCategory(c)
            withTimeoutOrNull(8_000) { snapshotFlow { searched }.first { it } }
            return rows.sortedBy { it.found.distanceM }.map { row ->
                val poi = row.found.poi
                Place(poi.label(row.kind), poi.position, poi.address) to far(row.found.distanceM)
            }
        }
        override suspend fun nearestOther(kind: String): List<Pair<Place, String>> {
            val here = fix?.position ?: return emptyList()
            val r = (search.search(kind, here) as? SearchRepository.Answer.Results)?.rows.orEmpty()
            return r.sortedBy { it.metres }.map { Place(it.title, it.at, it.context, it.area) to far(it.metres) }.also { if (it.isNotEmpty()) openFound(it.map { p -> p.first }) }
        }
        override fun list(places: List<Place>) = openFound(places)
        override fun go(place: Place, instead: Boolean) = goTo(place, instead)
        override fun cancelRoute() = trip.cancelRoute()
        override fun mute(on: Boolean) = update(settings.copy(muted = on))
        override fun show(text: String) = showMessage(text, 8_000)
        override fun hush() {
            message = null
        }
        private fun far(metres: Double) = "${Phrases(settings.distanceUnit).distance(metres)} away"
    })

    /**
     * Any button, before it does what it does. The hand goes before the voice: a conversation ends there, or a yes meant for
     * what was pressed would be taken for what the voice had offered.
     */
    fun pressed() {
        talk.drop()
        feedback.press()
    }

    /** After a change of the setting or the right to use the microphone, and when the app comes or goes. */
    fun listenIfWanted() = talk.listen(visible && settings.handsFree && guide.hasVoice)

    val planning = PlanningModel(
        viewModelScope, store, search, trip, here = { fix?.position ?: store.lastPosition },
        close = { if (screen == Screen.PLANNING) screen = Screen.MAIN },
        tell = { if (screen == Screen.MAIN) showMessage(it) },
        confirm = { guide.confirm(it) },
        states = ::statesOf,
        lanesNear = { at -> if (showLanes) trails.near(at) else emptyList() },
        showLane = { row ->
            screen = Screen.MAIN
            openTrails()
            trails.open(row)
        },
    )
    /** API keys and favourites, to and from the user's other device. Its page being open is what keeps anything in it. */
    val copy by lazy { DeviceCopyModel(viewModelScope, online, planning, ::nowUtcMillis) }
    /** Files from other devices, found on this one. */
    val received = ReceivedModel(app, viewModelScope, data, ::nowUtcMillis)
    /** Other FindIts on the same Wi-Fi. */
    val nearby by lazy {
        NearbyModel(app, viewModelScope, data, online, planning, ::nowUtcMillis, object : NearbyModel.Receiver {
            override fun mapsBlocked() = if (importing || updates.swapping) "FindIt is busy with other map data. Wait for it, or stop it first." else null
            override fun maps(from: uk.co.findit.satnav.nearby.Session) = receiveMaps(from)
            override fun lanes(name: String, bytes: ByteArray) {
                val file = File(app.cacheDir, "nearby-${UUID.randomUUID()}")
                viewModelScope.launch {
                    if (runCatching { withContext(Dispatchers.IO) { file.writeBytes(bytes) } }.isFailure) return@launch tell("The lanes couldn't be saved: is there room on this device?")
                    trails.receive(listOf(Uri.fromFile(file)), !canChange, maps = {}, copy = {}, called = name) { file.delete() }
                }
            }
            override fun copy(file: ByteArray, code: String) {
                if (!canChange) return tell("Stop to take over keys and favourites, then have them sent again")
                copy.begin(file, code)
                screen = Screen.COPY
            }
        })
    }
    /** Another page covers the map, which goes on but isn't drawn. */
    val mapHidden: Boolean get() = screen != Screen.MAIN
    /** The section of Settings that is open. Null: none chosen, so an upright screen shows only the list. */
    var section by mutableStateOf<SettingsSection?>(null)
    /** Where the vehicles and My trails lead back to: the page they were opened from. */
    private var behind = Screen.MAIN
    private var receivedFrom = Screen.SETTINGS
    /** Road distances of the listed places. */
    val roads = RoadsModel(viewModelScope, router) { repick() }
    val feedback = Feedback(app) { guide.sounding }
    val closures: Router.Closures? get() = router.closures
    val online: OnlineModel = OnlineModel(app, viewModelScope, data, { Instant.ofEpochMilli(nowUtcMillis()) }, { settings }) { trip.trafficNews() }

    init {
        // However the page was left, also by driving off: what was on it goes. (Turning the device isn't leaving it.)
        viewModelScope.launch { snapshotFlow { screen == Screen.COPY }.collect { if (!it) copy.end() } }
        viewModelScope.launch { snapshotFlow { screen == Screen.RECEIVED }.collect { if (!it) received.end() } }
        // From there one goes to these and comes back.
        viewModelScope.launch { snapshotFlow { screen in NEARBY_SCREENS }.collect { if (!it && screen != Screen.NEARBY) closeNearby() } }
        guide.pace = trails.pace
        applyGuidance()
        updateDaylight()
        tidyDropped()
    }

    /** Android may kill the app while a vehicle is half typed: this much is kept by the Activity. */
    fun unsavedDraft(): ArrayList<String>? = (if (screen == Screen.VEHICLE_FORM) draft else heldDraft)?.let { ArrayList(it.toSaved()) }

    /** It comes back the next time that vehicle (or a new one) is opened. */
    fun restoreDraft(saved: List<String>) {
        if (heldDraft == null && screen != Screen.VEHICLE_FORM) heldDraft = VehicleDraft.fromSaved(saved)
    }

    /** The Activity is visible: run the timers and allow searches. */
    fun start(by: Any) {
        window = by
        visible = true
        listenIfWanted()
        if (running) return
        running = true
        if (paused) tell("Guidance stopped while the vehicle was parked. Press Resume to go on.")
        paused = false
        trails.start(hasGpsPermission)
        tickJob?.cancel()
        tickJob = viewModelScope.launch {
            launch {
                while (true) {
                    tick()
                    delay(500)
                }
            }
            while (true) {
                guide.tick(SystemClock.elapsedRealtime())
                delay(GUIDE_MS)
            }
        }
        startGps(hasGpsPermission)
    }

    /** Another app is in front, or the screen is off: only a route being followed goes on. */
    fun stop(by: Any) {
        // Another window has taken its place: that one needs the GPS and the timers.
        if (window !== by) return
        window = null
        visible = false
        listenIfWanted()
        searchAgain = false
        if (!testPosition) fix?.let { store.lastPosition = it.position }
        guide.keepTimes()
        droveAt = SystemClock.elapsedRealtime()
        if (trip.active == null) halt()
    }

    /** Out of sight and not driven for a while: parked, or given up. GPS must not run on for hours. */
    private fun parkedLong(now: Long): Boolean {
        if (visible || trip.active == null) return false
        val near = (trip.progress?.remainingM ?: Double.MAX_VALUE) < NEAR_END_M
        return now - droveAt > if (near) PARKED_NEAR_MS else PARKED_MS
    }

    private fun halt() {
        running = false
        tickJob?.cancel()
        gps.stop()
        guide.stopSensors()
        log.end()
        serve(false)
    }

    /** The app was swiped away while guiding: the route stays, and goes on when FindIt is next opened. */
    fun sweptAway() {
        visible = false
        guide.silence()
        guide.keepTimes()
        closed()
        halt()
    }

    /** [closed], unless another window has taken its place. */
    fun windowClosed() {
        if (window == null) closed()
    }

    /** The app's window is closed for good: what a copy page showed goes, also when Android keeps the app in memory. */
    fun closed() {
        if (screen == Screen.COPY) back()
        copy.end()
        closeNearby()
    }

    /** With [on], Android lets guidance carry on when the app is no longer in front. */
    private fun serve(on: Boolean) {
        if (on == serving) return
        if (on) GuidanceService.start(getApplication()) else GuidanceService.stop(getApplication())
        serving = on
    }

    /** The settings, vehicle or voices that guidance uses may have changed. */
    private fun applyGuidance() {
        guide.apply(settings, data.folder(DataPart.VOICE), vehicle?.id)
        listenIfWanted()
        feedback.on = settings.feedback
    }

    /** For the credits: null while the voices it belongs to aren't installed. */
    fun voiceLicence(): String? = Speaker.licence(data.folder(DataPart.VOICE))

    fun recordings(): Pair<Int, Long> = log.size()

    /** One file with every recording, where a cable can reach it. [done] gets its name, or null when it couldn't be made. */
    fun copyRecordings(done: (String?) -> Unit) = log.copyOut { name -> viewModelScope.launch { done(name) } }

    fun deleteRecordings(done: () -> Unit) = log.deleteAll { viewModelScope.launch { done() } }

    // ---- position ----

    private fun onFix(new: Fix) {
        val hadFix = fix != null
        val oldHeading = heading
        gpsLost = false
        motionTracker.update(new)
        // Some receivers don't say how fast they go: then it is taken from the positions. Looking ahead depends on it.
        fix = if (new.speedMps != null) new else new.copy(speedMps = motionTracker.speedMps)
        if ((new.speedMps ?: 0.0) > DRIVING_MPS) droveAt = new.elapsedMillis
        fixTimes.addLast(new.elapsedMillis)
        while (new.elapsedMillis - fixTimes.first() > 10_000) fixTimes.removeFirst()
        guide.onFix(new)
        followMotion()
        if (!hadFix) {
            updateDaylight()
            // The date is known now: the age of the closures is judged again.
            viewModelScope.launch { router.warmUp() }
        }
        trip.onFix()
        if (!hadFix || (aheadFilter && oldHeading == null && heading != null)) repick()
    }

    private fun followMotion() {
        motion = motionTracker.state
        mayBeMoving = motionTracker.mayBeMoving(SystemClock.elapsedRealtime())
        // By road, gyroscope and GPS together; none once the positions have stopped for a while.
        heading = guide.sureHeading?.takeIf { motion != MotionState.UNKNOWN || guide.state.estimating }
        speed = motionTracker.speedMps
        followPlanning()
        if (motion != MotionState.MOVING) return
        // A question the route doesn't need is answered with Cancel, and its keyboard goes too. Choices about the
        // route itself move to a strip under the map: see ui/Dialogs.kt.
        if (planning.ask != null) planning.dismiss()
        // Vehicle choice and settings close as soon as the vehicle moves off (§6b).
        if (screen != Screen.MAIN) {
            if (screen == Screen.VEHICLE_FORM) heldDraft = draft
            mustChoose = false
            planning.endSeek()
            screen = Screen.MAIN
        }
    }

    /** Moving pauses planning; stopping brings it back as it was. Only once it is known to have stopped. */
    private fun followPlanning() {
        if (planning.pause.draft == null || motion == MotionState.UNKNOWN) return
        val show = planning.update(motion == MotionState.MOVING, SystemClock.elapsedRealtime())
        if (show && screen == Screen.MAIN) screen = Screen.PLANNING
    }

    /** The top right button while stopped. */
    fun newRoute() = open(Screen.PLANNING)

    fun startGps(allowed: Boolean) {
        hasGpsPermission = allowed
        if (!allowed || !running) return
        gps.start()
        guide.startSensors()
    }

    /** Debug builds can replay positions; release builds ignore this. */
    fun handleDevIntent(intent: Intent) {
        val request = DevFeed.read(getApplication(), intent) ?: return
        endFeed()
        val positions = request.positions ?: return
        testPosition = true
        clearPosition()
        feed = viewModelScope.launch {
            positions.collect { onFix(it) }
            endFeed() // a GPX replay has run out: back to the real GPS
        }
    }

    private fun endFeed() {
        feed?.cancel()
        feed = null
        if (!testPosition) return
        testPosition = false
        clearPosition()
    }

    private fun clearPosition() {
        motionTracker.reset()
        fix = null
        gpsLost = false
        followMotion()
        if (panelOpen) restartList()
    }

    /** GPS time carried forward; the device clock before the first fix, or when the GPS date is impossible. */
    private fun clock(): ClockReading = Clock.read(
        fix?.let { it.utcMillis + (SystemClock.elapsedRealtime() - it.elapsedMillis) }, System.currentTimeMillis(),
        installedParts.values.mapNotNull { BuildLabel.date(it.build) }.maxOrNull() ?: dataStatus.builtOn,
    )

    private fun nowUtcMillis(): Long = clock().utcMillis

    /** What is wrong with the date, if anything. */
    val clockNote: String? get() = clock().note

    private fun localNow(): LocalDateTime =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(nowUtcMillis()), ZoneId.of("Europe/London"))

    /** The time the figures on the map belong to: once the GPS is lost, that of the last position. */
    fun figuresTime(): LocalDateTime =
        fix?.takeIf { gpsLost }?.let { localAfter(localNow(), (it.elapsedMillis - SystemClock.elapsedRealtime()) / 1000.0) } ?: localNow()

    /** UK time from the GPS, or null if there is none or the date isn't known. */
    fun trustedNow(): LocalDateTime? = localNow().takeIf { fix != null && clock().sure }

    private fun updateDaylight() {
        daytime = when (settings.theme) {
            ThemeChoice.DAY -> true
            ThemeChoice.NIGHT -> false
            ThemeChoice.AUTO -> (fix?.position ?: store.lastPosition)
                ?.let { Sun.isDaytime(nowUtcMillis(), it) } ?: true
        }
    }

    // ---- timers ----

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        fix?.let { gpsLost = now - it.elapsedMillis > 5000 }
        if (!guide.atJunction) touchedHere = false
        gpsRate = if (fixTimes.size < 2 || gpsLost) null else (fixTimes.size - 1) * 1000.0 / (fixTimes.last() - fixTimes.first()).coerceAtLeast(1)
        if (parkedLong(now)) {
            trip.pause()
            paused = true
        }
        if (trip.active != null) followedMs = now
        // Only started from the screen, as Android demands; ended once "You have arrived" has been said.
        if (visible && trip.active != null && hasGpsPermission) serve(true)
        else if (trip.active == null && now - followedMs > LAST_WORDS_MS) {
            serve(false)
            if (!visible) return halt()
        }
        motionTracker.tick(now)
        followMotion()
        locationOff = !testPosition && gps.switchedOff()
        updateDaylight()
        if (message != null && now > messageUntil) message = null
        if (details != null && !trip.parkingOpen && now - lastTouch > DETAILS_TIMEOUT_MS) details = null
        if (parkDetails != null && now - lastTouch > DETAILS_TIMEOUT_MS) parkDetails = null
        if (filterBar && now - lastTouch > BAR_TIMEOUT_MS) filterBar = false
        trip.tick(now)
        online.tick(now, visible, trip.active != null, vehicle?.fuel)
        updates.tick(now, idle = trip.active == null && trip.working == null && !importing && screen != Screen.PLANNING)
        trails.tick(now, canChange, visible) {
            if (motion == MotionState.STOPPED && screen == Screen.MAIN) {
                behind = Screen.MAIN
                screen = Screen.TRAILS
            }
        }
        val from = pickedFrom
        val here = fix
        if (panelOpen && here != null &&
            (now - pickedAt >= REPICK_MS || from == null || Geo.distanceMetres(from.position, here.position) >= REPICK_METRES || now - pickedAt >= TURNED_MS && hasTurned())
        ) {
            repick()
        }
    }

    fun touched() {
        if (guide.atJunction) touchedHere = true
        lastTouch = SystemClock.elapsedRealtime()
    }

    // ---- Nearest 4 ----

    /** Which way "Ahead" is: as the map is turned, by the compass too when nothing better is known. Routes and guidance go by [heading]. */
    val facing: Double? get() = guide.mapHeading

    /** Far enough since the last search for "Ahead" to list other places. */
    private fun hasTurned(): Boolean {
        val now = facing.takeIf { aheadFilter } ?: return false
        return pickedFacing?.let { Math.abs(Geo.relativeDegrees(now, it)) >= TURNED_DEG } ?: true
    }

    /** Searches, unless one is already running: then it is run again when that one finishes. */
    private fun repick() {
        val here = fix ?: return
        val car = vehicle ?: return
        if (!visible || !panelOpen || recentOpen || trip.parkingOpen) return
        if (trailsOpen) {
            pickedAt = SystemClock.elapsedRealtime()
            pickedFrom = here
            pickedFacing = facing
            val near = if (onRoute) trip.roadAhead() else null
            return trails.pick(if (aheadFilter && !onRoute) facing else null) { p -> near == null || near.any { Geo.distanceMetres(it, p) < ON_ROUTE_M } }
        }
        if (searchJob?.isActive == true) {
            searchAgain = true
            return
        }
        pickedAt = SystemClock.elapsedRealtime()
        pickedFrom = here
        pickedFacing = facing
        // With "Ahead" but no heading yet, every direction is listed.
        roads.useFor(runCatching { VehicleFigures.of(car) }.getOrNull(), settings.route)
        val search = Search(
            position = here.position,
            category = effective(category, car),
            vehicle = car,
            local = trustedNow(),
            aheadHeadingDeg = if (aheadFilter) pickedFacing else null,
            aheadHalfAngleDeg = settings.aheadAngle.toDouble(),
            stations = online::official,
            isOut = roads.check.let { check -> SystemClock.elapsedRealtime().let { at -> { p -> check.isOut(p, here.position, at) } } },
        )
        val wanted = generation
        val everyKind = allKinds
        searchJob = viewModelScope.launch {
            val answer = pois.search(search, everyKind)
            dataStatus = answer.status
            online.priced(answer.rows, car.fuel)
            if (wanted == generation) {
                rows = answer.rows
                searched = true
                lookAtRoads(if (everyKind) null else search)
            }
            searchJob = null
            if (searchAgain) {
                searchAgain = false
                repick()
            }
        }
    }

    /** Of places found by the search box: open or not, prices, heights. */
    private suspend fun statesOf(results: List<SearchResult>): Map<Long, PlaceState> {
        val car = vehicle ?: return emptyMap()
        if (results.isEmpty()) return emptyMap()
        val at = Search(results[0].at, Category.FUEL, car, trustedNow(), stations = online::official)
        val known = pois.known(results, at)
        val prices = online.tags(known.values.filter { it.row.kind == Category.FUEL }.map { it.row.found.poi }, car.fuel)
        return known.mapValues { (_, k) -> PlaceState(k.row, k.shut, prices[k.row.found.poi.id]) }
    }

    /** Behind the list, which is already on the screen: how far the places are by road. [search]: what the next nearest come from. */
    private fun lookAtRoads(search: Search? = null) {
        val here = fix ?: return
        roads.look(here.position, heading.takeIf { motion == MotionState.MOVING }, details?.found?.poi?.position, rows.map { it.found.poi.position }) {
            search?.let { s -> pois.search(s.copy(count = s.count + SPARES), false).rows.drop(s.count).map { it.found.poi.position } }.orEmpty()
        }
    }

    /** The Fuel button lists chargers for an electric vehicle. */
    fun effective(category: Category, car: Vehicle): Category =
        if (category == Category.FUEL && car.fuel == Fuel.ELECTRIC) Category.CHARGING else category

    /** Drops the old rows and searches again: used when what is being listed changes. */
    private fun restartList() {
        generation++
        rows = emptyList()
        searched = false
        details = null
        trails.forgetRows()
        repick()
    }

    private fun openPanel() {
        aheadFilter = filterChoice ?: (motion == MotionState.MOVING)
        panelOpen = true
    }

    /** Green lanes are switched on, and not hidden for this vehicle. */
    val showLanes: Boolean get() = settings.greenLanes && vehicle?.showTrails == true

    /** The nearest four lanes: the user's own, and those found. */
    fun openTrails() {
        touched()
        recentOpen = false
        trails.close()
        trip.closeParking()
        if (!panelOpen) {
            filterChoice = null
            openPanel()
        }
        trailsOpen = true
        onRoute = false
        filterBar = true
        restartList()
    }

    /** Not timed out: this is read before deciding. */
    fun openLane(row: uk.co.findit.satnav.trails.TrailRow) {
        touched()
        trails.open(row)
    }

    /** From a lane's page to the list it was chosen from: the nearest four, or the results of a search. */
    fun closeLane() {
        trails.close()
        if (planning.laneClosed() && canChange) newRoute()
    }

    /** Proceed: to the lane and along it. [last]: after the other lanes on the route. */
    fun driveLane(last: Boolean = false) {
        val page = trails.page?.takeIf { it.barred.isEmpty() } ?: return
        planning.laneDriven()
        closePanel()
        if (screen != Screen.VEHICLE_FORM) screen = Screen.MAIN
        trip.driveLane(page.lane, page.start, page.end, last)
    }

    /** A lane from My trails or a tour, on the map. */
    fun showLane(lane: uk.co.findit.satnav.trails.TourItem.Lane) {
        screen = Screen.MAIN
        openTrails()
        trails.open(lane)
    }

    fun driveTour(t: uk.co.findit.satnav.trails.Tour, from: TrailsModel.From, item: Int? = null) = trails.begin(t, from, item) {
        closePanel()
        screen = Screen.MAIN
        trip.driveTour(it)
    }

    fun record() {
        if (hasGpsPermission) trails.record() else tell("Recording needs the location permission")
    }

    fun toggleOwn() = update(settings.copy(ownTrails = !settings.ownTrails)).also { restartList() }
    fun toggleFound() = update(settings.copy(foundTrails = !settings.foundTrails)).also { restartList() }

    fun chooseOnRoute() {
        touched()
        onRoute = true
        restartList()
    }

    /** From the file chooser, or opened or shared from another app. Files are never trusted: see the trails module. */
    fun receive(files: List<Uri>) {
        if (files.isEmpty()) return
        received.taken = null
        trails.receive(files, !canChange, maps = { maps ->
            if (!canChange) return@receive tell("Stop to import maps, then open the file again")
            screen = Screen.SETTINGS
            section = SettingsSection.SHARE
            if (importing) return@receive tell("FindIt is busy with a maps file already. Wait for it, or stop it first.")
            // What another app offers can't be read again after a restart; a file that FindIt found can.
            store.importFrom = maps.toString().takeIf { maps.scheme == "file" }
            examine {
                val job = coroutineContext
                var shown = 0L
                val source = MapPack.read(
                    { data.openDocument(maps) }, { job.ensureActive() },
                ) { done ->
                    if (done - shown > 20_000_000) {
                        shown = done
                        viewModelScope.launch { if (importState is ImportState.Looking) importState = ImportState.Looking(done) }
                    }
                }
                data.examine(source, moving = false, today = localNow().toLocalDate())
            }
        }, copy = { file ->
            if (!canChange) return@receive tell("Stop to open this file, then open it again")
            copy.begin(file)
            screen = Screen.COPY
        }, lanes = {
            // What came in, or why not, is said there. From the map a message will do.
            if (screen == Screen.SETTINGS && canChange) {
                behind = Screen.SETTINGS
                screen = Screen.TRAILS
            }
        })
    }

    /** The page of received files, with only those of [kinds]. */
    fun openReceived(kinds: Set<ReceivedKind> = ReceivedKind.entries.toSet()) {
        if (!canChange) return tell("Stop to open files")
        if (screen != Screen.RECEIVED) receivedFrom = if (screen == Screen.TRAILS) Screen.TRAILS else Screen.SETTINGS
        if (screen == Screen.MAIN) section = SettingsSection.SHARE
        received.begin(kinds)
        screen = Screen.RECEIVED
    }

    /** One of them was chosen. */
    fun take(f: ReceivedFile) {
        // Where what comes of it is shown.
        screen = receivedFrom
        when {
            received.isDropped(f) -> {
                received.taken = null // it is moved into place, so nothing is left of it
                section = SettingsSection.SHARE
                lookAtDropped()
            }
            f.kind == ReceivedKind.PACKAGE -> {
                received.taken = null
                lookAtFolder(f.file)
            }
            else -> {
                receive(listOf(Uri.fromFile(f.file)))
                received.taken = f
            }
        }
    }

    /** Not while map data is being imported, or waits for a yes: it could be from this one. */
    fun deleteReceived(f: ReceivedFile) {
        if (importState == null || importState is ImportState.Finished) received.delete(f) else tell("Finish or cancel the import of map data first")
    }

    private var nearbyUsed = false

    /** The page of nearby devices, with [lanes] ready to be sent. */
    fun openNearby(lanes: List<uk.co.findit.satnav.trails.Parcel> = emptyList()) {
        if (!canChange) return tell("Stop to share with another device")
        nearbyUsed = true
        nearby.begin(lanes)
        screen = Screen.NEARBY
    }

    private fun closeNearby() {
        if (nearbyUsed && nearby.open) nearby.end()
    }

    /** Map data straight from another device: into the installer, with no copy in between. The user has agreed to it already. */
    private fun receiveMaps(s: uk.co.findit.satnav.nearby.Session) {
        // Asked before the yes already, but lanes and keys came first, and that can have taken a while.
        nearby.mapsBlocked()?.let {
            s.finish(false, "${nearby.name} is busy with other map data")
            return tell(it)
        }
        store.importFrom = null
        importState = ImportState.Looking()
        importJob = viewModelScope.launch {
            data.reading = java.io.Closeable { s.close() }
            importState = try {
                val plan = withContext(Dispatchers.IO) { data.examine(s.maps(), moving = false, today = localNow().toLocalDate()) }
                when {
                    plan.parts.isEmpty() -> ImportState.Finished("This device has all of that already, or newer", true).also { s.finish(true, "${nearby.name} has all of that already, or newer") }
                    plan.free < plan.needed -> {
                        val more = uk.co.findit.satnav.ui.size(plan.needed - plan.free)
                        ImportState.Finished("Not enough room: free $more more, then have it sent again.", false).also { s.finish(false, "${nearby.name} hasn't enough room: it needs $more more") }
                    }
                    else -> ImportState.Ready(plan)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                s.finish(false, "${nearby.name} couldn't take it in")
                ImportState.Finished("Can't import: ${e.message}", false)
            }
        }
        viewModelScope.launch {
            importJob?.join()
            if (importState is ImportState.Ready) startImport(s)
        }
    }

    private fun lookAtFolder(folder: File) {
        screen = Screen.SETTINGS
        section = SettingsSection.SHARE
        if (importing) return tell("FindIt is busy with other map data already. Wait for it, or stop it first.")
        store.importFrom = Uri.fromFile(folder).toString()
        examine { data.examine(data.folderSource(folder, movable = false), moving = false) }
    }

    fun openCategory(new: Category) {
        touched()
        recentOpen = false
        trailsOpen = false
        trails.close()
        trip.closeParking()
        category = new
        allKinds = false
        if (!panelOpen) {
            filterChoice = null
            openPanel()
        }
        filterBar = true
        restartList()
    }

    /** Double tap: the direction last chosen is kept. */
    fun togglePanel() {
        touched()
        if (panelOpen) {
            closePanel()
        } else {
            openPanel()
            filterBar = true
            restartList()
        }
    }

    fun closePanel() {
        panelOpen = false
        filterBar = false
        details = null
        parkDetails = null
        recentOpen = false
        recentChosen = null
        trailsOpen = false
        trails.close()
        trip.closeParking()
    }

    /** The nearest four of what was asked for by voice, as a tap on Fuel shows fuel stations. */
    private fun openFound(places: List<Place>) {
        openRecent()
        foundPlaces = places.take(4)
    }

    /** The last destinations: the one search-like thing allowed on the move. */
    fun openRecent() {
        foundPlaces = emptyList()
        touched()
        trip.closeParking()
        details = null
        recentChosen = null
        trailsOpen = false
        trails.close()
        recentOpen = true
        panelOpen = true
        filterBar = true
    }

    fun chooseRecent(place: Place?) {
        touched()
        recentChosen = place
    }

    /** Go, or with a route: the next waypoint, or [instead] of the present destination. */
    fun goTo(place: Place, instead: Boolean) {
        closePanel()
        if (instead) trip.goInstead(place) else trip.go(place)
    }

    // ---- a place's details ----

    fun go(row: Listed, instead: Boolean) {
        val poi = row.found.poi
        goTo(Place(poi.label(row.kind), poi.position, poi.address), instead)
    }

    fun parkNear(row: Listed) {
        touched()
        trip.parkNear(Place(row.found.poi.label(row.kind), row.found.poi.position))
    }

    /** From the "can't reach" choices. */
    fun openParkingChoices() {
        touched()
        details = null
        recentOpen = false
        trailsOpen = false
        trails.close()
        panelOpen = true
        trip.openParking()
    }

    /** The panel shows one place, not a list. */
    val onePlaceOpen: Boolean get() = details != null || parkDetails != null || recentChosen != null || trailsOpen && trails.page != null

    /** A car park on the Park nearby list. */
    var parkDetails by mutableStateOf<Found?>(null)
        private set

    fun showParkDetails(found: Found?) {
        touched()
        parkDetails = found
    }

    fun goToPark(found: Found, instead: Boolean) {
        parkDetails = null
        trip.goToPark(found, instead)
        closePanel()
    }

    /** Back from the list: to the place it was opened from, or to the choices. */
    fun leaveParking() {
        touched()
        parkDetails = null
        val wasStuck = trip.parking?.instead != null
        trip.closeParking()
        if (wasStuck) closePanel()
    }

    fun chooseFilter(ahead: Boolean) {
        onRoute = false
        filterChoice = ahead
        aheadFilter = ahead
        restartList()
    }

    fun toggleAllKinds() {
        touched()
        allKinds = !allKinds
        restartList()
    }

    fun showDetails(row: Listed?) {
        touched()
        details = row
        if (row != null) lookAtRoads()
    }

    // ---- vehicles, settings, data ----

    fun toggleMute() = update(settings.copy(muted = !settings.muted))

    fun update(new: Settings) {
        val lanesChanged = new.showUnverified != settings.showUnverified
        val angleChanged = new.aheadAngle != settings.aheadAngle
        val routeChanged = new.route != settings.route
        if (!new.greenLanes && settings.greenLanes && trailsOpen) closePanel()
        settings = new
        store.saveSettings(new)
        applyGuidance()
        updateDaylight()
        online.apply()
        if (lanesChanged) trails.lookAgain()
        if (angleChanged || lanesChanged) restartList()
        if (routeChanged) trip.replan()
    }

    /** Parked, as far as anybody can tell. */
    val canChange: Boolean get() = !mayBeMoving

    fun open(target: Screen) {
        when {
            // In a tunnel whoever is on one of these screens already may go on.
            motion == MotionState.MOVING || screen == Screen.MAIN && !canChange ->
                showMessage(
                    when (target) {
                        Screen.SETTINGS -> "Stop to change settings"
                        Screen.PLANNING -> "Stop to plan a route"
                        Screen.FAVOURITES -> "Stop to change favourites"
                        Screen.COPY, Screen.NEARBY -> "Stop to share with another device"
                        Screen.TRAILS, Screen.TOUR -> "Stop to look after your trails"
                        else -> "Stop to change vehicle"
                    },
                )
            else -> {
                if (target == Screen.PLANNING) {
                    closePanel()
                    planning.open()
                }
                if (target == Screen.NEARBY) return openNearby()
                // Map data first while there is none: nothing else works without it.
                if (target == Screen.SETTINGS) section = if (mapFile == null || importState != null) SettingsSection.SHARE else null
                if ((target == Screen.CHOOSER || target == Screen.TRAILS) && (screen == Screen.MAIN || screen == Screen.SETTINGS || screen == Screen.NEARBY)) behind = screen
                screen = target
            }
        }
    }

    private fun showMessage(text: String, ms: Long = 4000) {
        message = text
        messageUntil = SystemClock.elapsedRealtime() + ms
    }

    /** The map is on the screen and the position is known: not earlier, or it would be over before a slow device has drawn it. */
    fun mapSeen() {
        if (vehicle != Vehicle.ORDINARY || store.toldOrdinary) return
        tell("Set for an ordinary car. For a higher, wider or heavier vehicle: Settings, Vehicles.")
        store.toldOrdinary = true
    }

    /** From the route: a reason, which takes longer to read than what has just been pressed. */
    private fun tell(text: String) = showMessage(text, 10_000)

    fun back() {
        if (mustChoose) {
            screen = Screen.CHOOSER // a file may have opened another page
            return
        }
        if (screen == Screen.PLANNING || screen == Screen.FAVOURITES && (planning.ask != null || planning.seeking)) return planning.back()
        if (screen == Screen.VEHICLE_FORM) heldDraft = null // given up on purpose
        if ((screen == Screen.SETTINGS || screen == Screen.NEARBY) && importState is ImportState.Finished) closeImport()
        screen = when {
            screen == Screen.VEHICLE_FORM -> Screen.CHOOSER
            screen == Screen.TOUR -> Screen.TRAILS
            screen == Screen.COPY && nearbyUsed && nearby.open -> Screen.NEARBY
            screen == Screen.COPY || screen == Screen.NEARBY -> Screen.SETTINGS.also { section = SettingsSection.SHARE }
            screen == Screen.FAVOURITES -> Screen.SETTINGS
            screen == Screen.RECEIVED -> receivedFrom
            screen == Screen.CHOOSER || screen == Screen.TRAILS -> cameFrom()
            else -> Screen.MAIN
        }
    }

    private fun cameFrom(): Screen = behind.also { behind = Screen.MAIN }

    /** From a section of Settings to the list of them, on an upright screen. */
    fun closeSection() {
        if (importState is ImportState.Finished) closeImport()
        section = null
    }

    private fun newDraft(): VehicleDraft {
        val s = store.loadSettings()
        return VehicleDraft(UUID.randomUUID().toString(), lengthUnit = s.lengthUnit, weightUnit = s.weightUnit)
    }

    fun addVehicle() {
        draft = heldDraft?.takeIf { held -> vehicles.none { it.id == held.id } } ?: newDraft()
        formStep = 1
        open(Screen.VEHICLE_FORM)
    }

    fun editVehicle(v: Vehicle) {
        draft = heldDraft?.takeIf { it.id == v.id } ?: VehicleDraft.of(v, settings.lengthUnit, settings.weightUnit)
        formStep = 1
        open(Screen.VEHICLE_FORM)
    }

    fun saveVehicle(v: Vehicle) {
        val exists = vehicles.any { it.id == v.id }
        vehicles = if (exists) vehicles.map { if (it.id == v.id) v else it } else vehicles.filter { it != Vehicle.ORDINARY } + v
        store.saveVehicles(vehicles)
        heldDraft = null
        val inUse = v.id == currentId
        if (inUse) hitch()
        update(settings.copy(lengthUnit = draft.lengthUnit, weightUnit = draft.weightUnit))
        // A new vehicle is the one being used; editing another one doesn't switch to it.
        if (!exists) select(v) else {
            screen = cameFrom()
            restartList()
            // The route was checked against the old figures.
            if (inUse) trip.replan()
            trails.lookAgain()
        }
    }

    private fun hitch() {
        unhitched = null
        store.unhitched = null
    }

    /** "Continue, no trailer". */
    private fun dropTrailer() {
        unhitched = vehicle?.id
        store.unhitched = unhitched
        restartList()
    }

    fun select(v: Vehicle) {
        mustChoose = false
        val before = vehicle
        hitch()
        currentId = v.id
        store.currentVehicleId = v.id
        applyGuidance()
        screen = cameFrom()
        restartList()
        if (vehicle != before) trip.replan()
        trails.lookAgain()
    }

    fun delete(id: String) {
        val wasCurrent = id == vehicle?.id
        vehicles = vehicles.filterNot { it.id == id }.ifEmpty { listOf(Vehicle.ORDINARY) }
        store.saveVehicles(vehicles)
        heldDraft = null
        if (wasCurrent) {
            // Ask which to use. Until then (or if the vehicle moves off) assume the tallest.
            val tallest = vehicles.maxBy { it.effectiveHeightM }
            currentId = tallest.id
            store.currentVehicleId = tallest.id
            mustChoose = vehicles.size > 1
            hitch()
            applyGuidance()
            trip.replan()
        }
        screen = Screen.CHOOSER
        restartList()
    }

    fun refreshData() {
        viewModelScope.launch {
            dataStatus = pois.refresh()
            restartList()
            if (searchAttribution == null) searchAttribution = search.attribution()
            router.warmUp()
        }
    }

    // ---- map data ----

    private fun mapPath(): String? = data.folder(DataPart.MAP)?.let { File(it, MapData.MAP).path }

    /** A folder picked by the user. It is remembered, so that an interrupted import can carry on. */
    fun lookAtPackage(tree: Uri) {
        if (importing) return
        store.importFrom = tree.toString()
        examine { data.examine(data.treeSource(tree), moving = false) }
    }

    /** A package copied into the app's own folder, by adb or a file manager. */
    val droppedPackage: Boolean get() = data.dropped() != null
    val unfinishedImport: Boolean get() = data.unfinished()

    /** What a computer put here and is in use already needn't be offered again. */
    fun tidyDropped() {
        if (!importing) viewModelScope.launch(Dispatchers.IO) { data.tidyDropped() }
    }

    /** New map data from a computer, that is waiting to be installed. */
    suspend fun waitingData(): List<String> = withContext(Dispatchers.IO) { data.droppedFile(FileFinder({ null }))?.let(data::news).orEmpty() }

    fun lookAtDropped() = examine {
        data.dropped()?.let { data.examine(data.folderSource(it, movable = true), moving = true) } ?: throw IOException("the package has gone")
    }

    fun carryOnImport() {
        val from = store.importFrom
        val uri = from?.let(Uri::parse)
        val file = uri?.takeIf { it.scheme == "file" }?.path?.let(::File)
        if (droppedPackage) lookAtDropped()
        else if (file != null) when {
            file.isDirectory -> lookAtFolder(file)
            file.isFile -> receive(listOf(uri))
            else -> importState = ImportState.Finished("${file.name} isn't there any more. If it was on a USB stick or a card, put that in again and press Carry on.", false)
        }
        else if (uri != null) lookAtPackage(uri)
        else importState = ImportState.Finished("Send or open the same maps again: FindIt carries on where it stopped.", false)
    }

    private fun examine(look: suspend CoroutineScope.() -> MapData.Plan) {
        if (importing) return
        importState = ImportState.Looking()
        importJob = viewModelScope.launch {
            importState = try {
                val plan = withContext(Dispatchers.IO) { look() }
                when {
                    plan.parts.isNotEmpty() -> ImportState.Ready(plan)
                    plan.older.isNotEmpty() -> ImportState.Finished("This data is older than what is installed, so it isn't used: ${plan.older.joinToString(", ")}", false)
                    else -> ImportState.Finished("This map data is already installed", true)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                ImportState.Finished("Can't import: ${e.message}", false)
            }
        }
    }

    /** [from]: the nearby device it comes from, which is told how it goes. */
    fun startImport(from: uk.co.findit.satnav.nearby.Session? = null) {
        val plan = (importState as? ImportState.Ready)?.plan
        if (plan == null || importing || plan.free < plan.needed || updates.swapping) {
            from?.finish(false, "${nearby.name} is busy with other map data")
            return
        }
        installing = plan
        importState = ImportState.Running("Starting", 0, plan.bytes)
        importJob = viewModelScope.launch {
            val job = coroutineContext
            importState = try {
                withContext(Dispatchers.IO) {
                    var shown = 0L
                    var last = ""
                    var told = 0L
                    data.install(plan, { job.ensureActive() }, { what, done ->
                        val now = SystemClock.elapsedRealtime()
                        if (what != last || now - shown > 300) { // not for every block
                            shown = now
                            last = what
                            if (from != null && now - told > 1000) {
                                told = now
                                from.report(done, plan.bytes, what)
                            }
                            viewModelScope.launch { if (importState is ImportState.Running) importState = ImportState.Running(what, done, plan.bytes) }
                        }
                    }) { part -> runBlocking { reopened(part) } }
                    if (plan.moving) data.clearDropFolder()
                }
                store.importFrom = null
                from?.finish(true, "Installed on ${nearby.name}: ${plan.parts.joinToString(", ")}")
                installed(plan)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("FindIt", "Import failed", e)
                from?.finish(false, "${nearby.name} couldn't take all of it in: ${e.message}")
                ImportState.Finished("Import stopped: ${e.message}. What was finished is in use; for the rest, the data you had.", false)
            } finally {
                // Finished, stopped or paused: the route was checked against roads or closures that have gone.
                if (roadsChanged) trip.replan()
                roadsChanged = false
            }
            installedParts = data.installed
            refreshData()
        }
    }

    /** What has been copied is kept: the import can carry on later. */
    fun pauseImport() = stopImport {
        installedParts = data.installed
        refreshData()
        // Pressed at the very end: all of it is in.
        installing?.takeIf { p -> withContext(Dispatchers.IO) { data.installer.wanted(p.manifest).isEmpty() } }?.let { p ->
            if (p.moving) withContext(Dispatchers.IO) { data.clearDropFolder() }
            store.importFrom = null
            return@stopImport installed(p)
        }
        val how = if (store.importFrom != null || droppedPackage) "press Carry on" else "send or open the same maps again"
        ImportState.Finished("Import paused. Nothing has been lost: $how to finish it.", false)
    }

    private fun installed(plan: MapData.Plan) =
        ImportState.Finished("Map data installed: ${plan.parts.joinToString(", ")}", true)

    fun cancelLooking() = stopImport { null }

    /** Only shown as stopped, and anything else let begin, once it really has. */
    private fun stopImport(then: suspend () -> ImportState?) {
        val job = importJob?.takeIf { it.isActive } ?: return
        importStopping = true
        job.cancel()
        // The app that the file comes from may not be answering: a closed stream ends the waiting for it.
        val reading = data.reading
        viewModelScope.launch(Dispatchers.IO) { runCatching { reading?.close() } }
        viewModelScope.launch {
            job.join()
            importStopping = false
            if (job.isCancelled) importState = then()
        }
    }

    fun discardImport() {
        if (importing) return
        store.importFrom = null
        importState = null
        importJob = viewModelScope.launch(Dispatchers.IO) { data.discardUnfinished() }
    }

    fun closeImport() {
        if (!importing) importState = null
    }

    /** New data by internet. Does nothing at all unless the build says so. */
    val updates = UpdatesModel(viewModelScope, data, online, store, { localNow().toLocalDate() }, { Instant.ofEpochMilli(nowUtcMillis()) }, { part ->
        reopened(part)
        // The old files have only been let go of so far: can the new ones be opened?
        val good = when (part) {
            DataPart.PLACES -> pois.refresh().ready
            DataPart.SEARCH -> search.opens()
            DataPart.ROUTING, DataPart.CLOSURES -> router.opens()
            DataPart.ZONES -> router.zonesOpen()
            DataPart.TRAILS -> trails.opens()
            DataPart.MAP, DataPart.VOICE -> true // read and checked just before
        }
        refreshData()
        good
    }) {
        // A route asked for during the swap may have been worked out on the old roads.
        if (roadsChanged) trip.replan()
        roadsChanged = false
    }

    /** A part has been switched over: whatever was using the old one lets go of it. */
    private suspend fun reopened(part: DataPart) {
        when (part) {
            DataPart.PLACES -> pois.reload()
            DataPart.SEARCH -> search.reload()
            DataPart.ROUTING, DataPart.CLOSURES -> {
                router.reload()
                withContext(Dispatchers.Main) { roads.forget() }
            }
            DataPart.MAP -> withContext(Dispatchers.Main) { mapFile = mapPath() }
            DataPart.TRAILS -> trails.reload()
            DataPart.ZONES -> router.reloadZones()
            DataPart.VOICE -> withContext(Dispatchers.Main) { applyGuidance() }
        }
        withContext(Dispatchers.Main) {
            installedParts = data.installed
            if (part == DataPart.ROUTING || part == DataPart.CLOSURES || part == DataPart.ZONES) roadsChanged = true
        }
    }

    // ---- the map ----

    /** What is closed or slow now for this vehicle, in a box of south, west, north, east. */
    suspend fun closedIn(box: DoubleArray): Router.Roads? {
        val figures = try {
            VehicleFigures.of(vehicle ?: return null)
        } catch (e: RoutingRefused) {
            return null
        }
        return router.closedIn(box, figures, localNow())
    }

    private val limitSigns = LimitSigns(data, app.cacheDir)
    val roadsVersion: Any? get() = installedParts[DataPart.ROUTING]?.build to installedParts[DataPart.CLOSURES]?.build

    /** The size and weight limits in a box of south, west, north, east, and which of them matter to this vehicle. */
    suspend fun signsIn(box: DoubleArray): MapSigns? {
        val figures = try {
            VehicleFigures.of(vehicle ?: return null)
        } catch (e: RoutingRefused) {
            return null
        }
        val unit = settings.lengthUnit
        val inTiles = limitSigns.inBox(BoundingBox(box[0], box[2], box[1], box[3]))
        val others = router.signsIn(box, figures, localNow())
        return withContext(Dispatchers.Default) {
            MapSigns((inTiles.signs + others.orEmpty()).map { LimitSigns.face(it, figures, unit) to it.at }, inTiles.complete && others != null)
        }
    }

    /** Goes up with new zone rules. */
    val zonesVersion: Any? get() = installedParts[DataPart.ZONES]?.build

    suspend fun zoneTints() = vehicle?.let { router.tints(it, localNow()) }.orEmpty()

    /** Where the map opens before there is a position. */
    fun homePosition(): LatLon = store.lastPosition ?: LatLon(52.5, -1.5)

    fun localTime(): LocalDateTime = localNow()

    fun setTilt(tilted: Boolean) {
        if (tilted != settings.tilted) update(settings.copy(tilted = tilted))
    }

    /** Long press on the map, stopped only: save that point as a favourite. */
    fun pressedMap(at: LatLon) {
        if (!canChange) return
        viewModelScope.launch {
            val name = search.describe(at)?.label ?: "Point on the map"
            if (canChange) planning.askSlot(Place(name, at), pressedOnMap = true)
        }
    }

    fun attribution(): String = (listOfNotNull(pois.attribution(), searchAttribution) + trails.credits + router.zoneCredits).distinct().joinToString("\n")

    private companion object {
        /** How often the position moves on between GPS positions. */
        const val GUIDE_MS = 130L
        /** While one of these is open the connection to a nearby device stays. */
        val NEARBY_SCREENS = setOf(Screen.NEARBY, Screen.TRAILS, Screen.TOUR, Screen.COPY)
        /** 9 mph: nobody walks that fast. */
        const val DRIVING_MPS = 4.0
        const val NEAR_END_M = 300.0
        const val PARKED_NEAR_MS = 300_000L
        const val PARKED_MS = 1_800_000L
        const val LAST_WORDS_MS = 10_000L
        const val BAR_TIMEOUT_MS = 60_000L
        const val DETAILS_TIMEOUT_MS = 10_000L
        const val REPICK_MS = 5_000L
        const val TURNED_MS = 700L
        const val TURNED_DEG = 15.0
        /** Places looked at besides the four: one of them may be out of reach. */
        const val SPARES = 4
        const val REPICK_METRES = 100.0
        /** How far from the route a lane may start to be "On route". */
        const val ON_ROUTE_M = 3_000.0
    }
}
