package uk.co.findit.satnav.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import uk.co.findit.satnav.BuildInfo
import uk.co.findit.satnav.DeviceActions
import uk.co.findit.satnav.DriveLog
import uk.co.findit.satnav.FindItViewModel
import uk.co.findit.satnav.ImportState
import uk.co.findit.satnav.OnlineModel
import uk.co.findit.satnav.UpdatesModel
import uk.co.findit.satnav.core.BuildLabel
import uk.co.findit.satnav.online.DataUpdates
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.core.ZonePlanner
import uk.co.findit.satnav.Screen
import uk.co.findit.satnav.SettingsSection as Section
import uk.co.findit.satnav.ThemeChoice
import uk.co.findit.satnav.VoiceChoice
import uk.co.findit.satnav.core.DistanceUnit
import uk.co.findit.satnav.core.LengthUnit
import uk.co.findit.satnav.core.Units
import uk.co.findit.satnav.core.BaseType
import uk.co.findit.satnav.core.Vehicle
import uk.co.findit.satnav.core.WeightUnit
import uk.co.findit.satnav.guidance.SoundMode

/** Saved vehicles as big cards (mock-up 04): one touch picks and returns. */
@Composable
fun Chooser(model: FindItViewModel) {
    val palette = LocalPalette.current
    Page(
        if (model.mustChoose) "Which vehicle now?" else "Which vehicle?", back = null,
        actions = if (model.mustChoose) listOf(HeaderAction("Add new") { model.addVehicle() }) else listOf(
            HeaderAction("Edit") { model.vehicle?.let { model.editVehicle(it) } },
            HeaderAction("Add new") { model.addVehicle() },
            HeaderAction("Back") { model.back() },
        ),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val columns = if (maxWidth > 600.dp) 2 else 1
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (pair in model.vehicles.chunked(columns)) {
                    Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (vehicle in pair) {
                            val selected = !model.mustChoose && vehicle.id == model.vehicle?.id
                            val ink = if (selected) palette.onInk else palette.ink
                            Row(
                                Modifier.weight(1f).fillMaxHeight().heightIn(min = 120.dp).clip(RoundedCornerShape(14.dp))
                                    .background(if (selected) palette.on else palette.ui)
                                    .border(3.dp, if (selected) palette.on else palette.line, RoundedCornerShape(14.dp))
                                    .press { model.select(vehicle) }.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                VehiclePicture(vehicle, Modifier.size(52.dp, 84.dp))
                                Column {
                                    Text(vehicle.name, color = ink, fontSize = 26.sp, fontWeight = FontWeight.Black)
                                    Text(summary(vehicle, model.settings.lengthUnit), color = ink, fontSize = 18.sp)
                                    if (vehicle.baseType.motor) Text(vehicle.fuel.name.lowercase().replaceFirstChar { it.uppercase() }, color = ink, fontSize = 18.sp)
                                }
                            }
                        }
                        if (pair.size < columns) Box(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/** "2.05 m · 1.79 m · 2.5 t": the figures that are checked against restrictions. */
private fun summary(v: Vehicle, unit: LengthUnit): String {
    if (!v.baseType.motor) return (if (v.baseType == BaseType.BICYCLE) (if (v.quiet) "Quiet routes · " else "Direct routes · ") else "") + "${Math.round(v.cruiseMph)} mph"
    fun length(metres: Double) = if (unit == LengthUnit.METRES) {
        String.format(Locale.UK, "%.2f m", metres)
    } else {
        Units.metresToFeetInches(metres).let { "${it.first}′${it.second}″" }
    }
    val width = maxOf(v.widthM, v.trailer?.widthM ?: 0.0)
    val weight = v.trailer?.let { "${Units.tonnesText(it.trainWeightKg)} t train" } ?: "${Units.tonnesText(v.grossWeightKg)} t"
    return "${length(v.effectiveHeightM)} · ${length(width)} · $weight"
}

/**
 * Settings (mock-up 08): sections down the left, their rows on the right. An upright screen has room for one of them: first
 * the list, then the section, with Back to the list.
 */
@Composable
fun SettingsPage(model: FindItViewModel, device: DeviceActions) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val palette = LocalPalette.current
    val wide = maxWidth > 600.dp
    val section = model.section ?: if (wide) Section.ROUTE else null
    val inSection = !wide && section != null
    BackHandler(enabled = inSection) { model.closeSection() }
    Page(if (inSection) section!!.title else "Settings", back = HeaderAction("Back") { if (inSection) model.closeSection() else model.back() }) {
        val tab = @Composable { s: Section ->
            Box(
                Modifier.fillMaxWidth().heightIn(min = 62.dp).background(if (s == section) palette.on else palette.ui)
                    .press {
                        when (s) {
                            Section.VEHICLES -> model.open(Screen.CHOOSER)
                            Section.FAVOURITES -> model.open(Screen.FAVOURITES)
                            else -> model.section = s
                        }
                    }
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(s.title, color = if (s == section) palette.onInk else palette.ink, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
            }
            Box(Modifier.fillMaxWidth().height(2.dp).background(palette.line))
        }
        val list = @Composable { modifier: Modifier ->
            Column(modifier.verticalScroll(rememberScrollState())) { for (s in Section.entries) tab(s) }
        }
        Box(Modifier.fillMaxSize()) {
            val rows = @Composable { modifier: Modifier ->
                // Each begins at its top.
                Column(modifier.verticalScroll(key(section) { rememberScrollState() })) {
                    when (section) {
                        null, Section.VEHICLES, Section.FAVOURITES -> Unit // open their own pages instead
                        Section.ROUTE -> RouteRows(model)
                        Section.GUIDANCE -> GuidanceRows(model, device)
                        Section.PRIVACY -> Privacy(model)
                        Section.DISPLAY -> Display(model)
                        Section.NEAREST -> Nearest(model)
                        Section.ONLINE -> OnlineRows(model, device)
                        Section.TRAILS -> LaneSettings(model)
                        Section.SHARE -> ShareRows(model)
                        Section.ABOUT -> {
                            Setting("FindIt", BuildInfo.VERSION) {}
                            Setting("Map", "© OpenMapTiles © OpenStreetMap contributors") {}
                            Setting("Data", model.attribution()) {}
                            Setting("Routing", "Valhalla (MIT). Map drawing: MapLibre Native (BSD). Font: Overpass (OFL).") {}
                            val kokoro = remember { model.voiceLicence() }
                            Setting(
                                "Voice",
                                "sherpa-onnx (Apache 2.0) with eSpeak NG (GPL 3). " +
                                    if (kokoro != null) "Cori: from Piper (public domain). All other voices: Kokoro v1.0 by hexgrad (Apache 2.0)."
                                    else "Voices from Piper: Cori (public domain); Northern English Male, recordings by Google (CC BY-SA 4.0).",
                            ) {
                                if (kokoro != null) {
                                    var open by remember { mutableStateOf(false) }
                                    BigButton(if (open) "Hide the licence of Kokoro" else "Licence of Kokoro") { open = !open }
                                    if (open) Note(kokoro)
                                }
                            }
                            Setting("Online", model.online.sources.map { it.credit }.distinct().joinToString("\n")) {}
                            fun has(it: Boolean) = if (it) "yes" else "not in this device"
                            Setting(
                                "Sensors",
                                "Gyroscope: ${has(model.guide.hasGyroscope)}\nCompass: ${has(model.guide.hasCompass)}\n" +
                                    "GPS: " + (model.gpsRate?.let { String.format(Locale.UK, "%.1f positions a second", it) } ?: "no positions now"),
                            ) {}
                        }
                    }
                }
            }
            if (wide) {
                Row {
                    list(Modifier.width(230.dp).fillMaxHeight())
                    Box(Modifier.width(2.dp).fillMaxHeight().background(palette.line))
                    rows(Modifier.weight(1f).fillMaxHeight())
                }
            } else if (section == null) list(Modifier.fillMaxSize())
            else rows(Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun Setting(title: String, note: String? = null, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Heading(title)
        if (note != null) Note(note)
        content()
    }
    Box(Modifier.fillMaxWidth().height(2.dp).background(LocalPalette.current.line))
}

@Composable
private fun Display(model: FindItViewModel) {
    val s = model.settings
    Setting("Day / night") {
        PickOne(listOf(ThemeChoice.AUTO to "Automatic", ThemeChoice.DAY to "Day", ThemeChoice.NIGHT to "Night"), s.theme) {
            model.update(s.copy(theme = it))
        }
    }
    Setting("Distances") {
        PickOne(listOf(DistanceUnit.MILES to "miles + yards", DistanceUnit.KILOMETRES to "km + m"), s.distanceUnit) {
            model.update(s.copy(distanceUnit = it))
        }
    }
    Setting("Sizes and weights") {
        PickOne(listOf(LengthUnit.FEET_INCHES to "ft and in", LengthUnit.METRES to "metres"), s.lengthUnit) {
            model.update(s.copy(lengthUnit = it))
        }
        PickOne(listOf(WeightUnit.KILOGRAMS to "kg", WeightUnit.TONNES to "tonnes"), s.weightUnit) {
            model.update(s.copy(weightUnit = it))
        }
    }
    Setting("Button feedback", "A short vibration when a button is pressed, if Android's own touch vibration is on. A device that can't vibrate gives a short quiet blip.") {
        PickOne(listOf(true to "On", false to "Off"), s.feedback) { model.update(s.copy(feedback = it)) }
    }
    Setting("Display scale: ${(s.displayScale * 100).roundToInt()} %", "Turn it up if buttons look small: some head units report the wrong screen size.") {
        PickOne(listOf(0.8f, 0.9f, 1f, 1.15f, 1.3f, 1.5f).map { it to "${(it * 100).roundToInt()} %" }, s.displayScale) {
            model.update(s.copy(displayScale = it))
        }
    }
}

@Composable
private fun GuidanceRows(model: FindItViewModel, device: DeviceActions) {
    val s = model.settings
    val voice = model.guide.hasVoice
    Setting(
        "Sound",
        if (voice) null else "There is no voice data on this device, so guidance uses chimes and the screen only. Import it in Import and share.",
    ) {
        PickOne(
            listOf(SoundMode.CHIMES_AND_VOICE to "Chimes + voice", SoundMode.CHIMES to "Chimes", SoundMode.VOICE to "Voice", SoundMode.SILENT to "Silent"), s.soundMode,
        ) { model.update(s.copy(soundMode = it)) }
    }
    if (voice) {
        val status = model.guide.voice
        Setting("Voice", status?.let { "In use: ${it.used}." + it.why?.let { why -> " $why" }.orEmpty() }) {
            for (v in VoiceChoice.entries) Choices {
                BigButton(v.title, Modifier.widthIn(min = 210.dp), selected = v == s.voice, note = v.note) {
                    model.update(s.copy(voice = v))
                    model.guide.voicePicked()
                }
                BigButton("Hear it") { model.guide.hear(v) }
            }
        }
    }
    Setting(
        "Hands-free: “Hey Findit”",
        "Say “Hey Findit”, wait for the two rising notes, then say what you want: “Take me to High Street, Exeter”, “Add a stop at Taunton”, " +
            "“Nearest fuel”, “Cancel the route”. FindIt asks before it changes anything, and only a clear “yes” does. " +
            "The microphone is open while FindIt is on the screen. All of it is done on this device: nothing said is sent anywhere. " +
            "What it understood is kept only in drive recordings, if you have turned those on.",
    ) {
        PickOne(listOf(false to "Off", true to "On"), s.handsFree) {
            model.update(s.copy(handsFree = it))
            if (it && !model.talk.allowed) device.askForMicrophone()
        }
        if (s.handsFree) {
            if (!voice) Note("It needs the voices: import them in Import and share.")
            else if (!model.talk.allowed) BigButton("Allow the microphone") { device.askForMicrophone() }
            model.talk.trouble?.let { Note(it) }
        }
    }
    var reset by remember { mutableStateOf(false) }
    Setting("Journey times", "FindIt learns how fast each vehicle usually goes on each kind of road, and corrects the arrival time.") {
        BigButton(if (reset) "Forgotten" else "Forget what it has learned", enabled = !reset) {
            model.guide.forgetTimes()
            reset = true
        }
    }
    var kept by remember { mutableStateOf(model.recordings()) }
    var sure by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf<String?>(null) }
    Setting(
        "Record drives, for fault finding",
        "Off unless you turn it on. It saves the exact places, times and speeds of every drive, the routes, and what guidance said, " +
            "in FindIt's own storage on this device, where no other app can read them. FindIt sends them nowhere. " +
            "Copy out puts them all in one file that a cable can reach: Android/data/uk.co.findit.satnav/files/${DriveLog.COPY}. " +
            "On Android 10 and older, other apps may be able to read that file; Delete removes it too. " +
            "Anyone given a file can see where you have been, your home included. Together they stay under ${size(DriveLog.ALL_BYTES)}: the oldest go first.",
    ) {
        PickOne(listOf(false to "Off", true to "Record"), s.recordDrives) {
            model.update(s.copy(recordDrives = it))
            kept = model.recordings()
        }
        Note(if (kept.first == 0) "No recordings" else "Recordings: ${kept.first}, ${String.format(Locale.UK, "%.1f", kept.second / 1e6)} MB")
        copied?.let { Note(it) }
        Choices {
            BigButton("Copy out", enabled = kept.first > 0) {
                model.copyRecordings { copied = if (it == null) "The copy could not be made. Is there room?" else "Copied. Connect the cable and take $it." }
            }
            BigButton(if (sure) "Press again to delete" else "Delete all recordings", enabled = kept.first > 0) {
                if (sure) model.deleteRecordings {
                    kept = model.recordings()
                    copied = null
                }
                sure = !sure
            }
        }
    }
}

@Composable
private fun Nearest(model: FindItViewModel) {
    val s = model.settings
    Setting("\"Ahead\" angle", "Within this much either side of where you're heading.") {
        PickOne(listOf(30, 45, 60, 75, 90).map { it to "±$it°" }, s.aheadAngle) { model.update(s.copy(aheadAngle = it)) }
    }
}

@Composable
private fun LaneSettings(model: FindItViewModel) {
    val s = model.settings
    Setting(
        "Green lanes", "Lanes and byways on the map, with a button for the nearest and one to record your own." +
            if (s.greenLanes && model.vehicle?.showTrails == false) " They are hidden for ${model.vehicle?.name}: see its page in Vehicles." else "",
    ) { PickOne(listOf(false to "Off", true to "On"), s.greenLanes) { model.update(s.copy(greenLanes = it)) } }
    if (!s.greenLanes) return
    Setting("My trails and tours", "Recorded, imported or shared with you.") { BigButton("Open") { model.open(Screen.TRAILS) } }
    Setting("Unverified lanes", "Nothing says that vehicles may use these, and they may be private. They are marked ??.") {
        PickOne(listOf(false to "Leave out", true to "Show"), s.showUnverified) { model.update(s.copy(showUnverified = it)) }
    }
    Setting("Lanes and closures", "The lanes on the map and in the panel are those that no order known to FindIt shuts to this vehicle now. That never means a lane may be used: check the signs, and the council's own list.") {}
}

@Composable
private fun RouteRows(model: FindItViewModel) {
    val s = model.settings
    val r = s.route
    fun set(new: uk.co.findit.satnav.core.RouteOptions) = model.update(s.copy(route = new))
    val vehicle = model.vehicle
    if (vehicle?.baseType == BaseType.BICYCLE) Setting("Cycling", "Quiet routes prefer cycle paths and small roads. Direct routes take the shorter way along busier roads.") {
        PickOne(QUIET_OR_DIRECT, vehicle.quiet) { model.cycleQuietly(it) }
    }
    if (vehicle?.baseType?.motor == false) {
        Setting("Other choices", "Tolls, motorways and charging zones are only for motor vehicles. Ferries are avoided where there is another way.") {}
        return
    }
    Setting("Routes", "Whatever is chosen here, roads the vehicle is too big for, or not allowed on, are never used.") {
        PickOne(listOf(false to "Fastest", true to "Shortest"), r.shortest) { set(r.copy(shortest = it)) }
    }
    val use = listOf(false to "Use", true to "Avoid where possible")
    Setting("Toll roads") { PickOne(use, r.avoidTolls) { set(r.copy(avoidTolls = it)) } }
    Setting("Clean air zones and other charges", "A zone with a charge is avoided if the way round takes no more than half as long again, and at most ${(ZonePlanner.MOST_DETOUR_S / 60).toInt()} minutes more. Otherwise the route page says what it costs and how to pay. FindIt never pays. A zone your vehicle is banned from is never used.") {
        PickOne(listOf(false to "Avoid charges", true to "Allow charges"), r.allowCharges) { set(r.copy(allowCharges = it)) }
    }
    Setting("Motorways") { PickOne(use, r.avoidMotorways) { set(r.copy(avoidMotorways = it)) } }
    Setting("Ferries") { PickOne(use, r.avoidFerries) { set(r.copy(avoidFerries = it)) } }
}

/** Each source: on or off, how it is doing, and the user's own key where it needs one. */
@Composable
private fun OnlineRows(model: FindItViewModel, device: DeviceActions) {
    val s = model.settings
    LaunchedEffect(Unit) {
        while (true) {
            model.online.show()
            delay(5_000)
        }
    }
    Setting(
        "Online", "FindIt works without a connection. With one, it goes round roads that have just been closed and allows for lanes that are shut. " +
            "With a TomTom key it also goes round queues and corrects the arrival time. TomTom then sees which parts of the map you drive through, but never your route or destination. " +
            "Planned closures come with the map data and cover England only. Where a source knows nothing, that never means a road is open.",
    ) {}
    for (source in model.online.sources) {
        val fuel = source.id == OnlineModel.FUEL
        Setting(source.title, source.state) {
            PickOne(listOf(true to "On", false to "Off"), source.on) { on ->
                model.update(if (fuel) s.copy(fuelPrices = on) else s.copy(trafficOff = if (on) s.trafficOff - source.id else s.trafficOff + source.id))
            }
            for (key in source.keys) KeyRow(model, key)
            if (source.on) {
                var result by remember { mutableStateOf<String?>(null) }
                Choices {
                    if (source.keys.all { it.saved }) BigButton("Test") {
                        result = "Trying…"
                        model.online.test(source.id) { result = it }
                    }
                    source.register?.let { page -> if (source.keys.any { !it.saved }) BigButton("Get a free key") { if (!device.openPage(page)) result = "Open this on another device: $page" } }
                }
                result?.let { Note(it) }
            }
            if (source.keys.any { !it.saved }) source.register?.let { Note("Register at ${it.removePrefix("https://")}, then enter what you are given here.") }
            Note(source.credit)
        }
    }
}

/** A key can be entered or removed, never seen again. What is typed is hidden, and kept nowhere else. */
@Composable
private fun KeyRow(model: FindItViewModel, key: OnlineModel.Key) {
    val palette = LocalPalette.current
    var typed by remember(key.saved) { mutableStateOf("") }
    var wrong by remember { mutableStateOf<String?>(null) }
    Heading(key.title + if (key.saved) ": saved on this device, encrypted" else "")
    if (key.saved) BigButton("Remove it") { model.online.removeKey(key.name) { wrong = it } } else {
        BasicTextField(
            typed, { typed = it }, Modifier.fillMaxWidth().border(2.dp, palette.line, RoundedCornerShape(10.dp)).padding(14.dp), singleLine = true,
            textStyle = TextStyle(color = palette.ink, fontSize = 20.sp), cursorBrush = SolidColor(palette.ink), visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        )
        BigButton("Save", enabled = typed.isNotBlank()) {
            model.online.saveKey(key.name, typed) { wrong = it }
            typed = ""
        }
    }
    wrong?.let { Note(it) }
}

@Composable
private fun Privacy(model: FindItViewModel) {
    // The second press does it.
    var sure by remember { mutableStateOf<String?>(null) }
    Setting("Everything stays on this device", "When there is a connection, FindIt fetches the lists of closures and fuel prices chosen in Online, always for the whole country or region. When you open Import and share, it asks GitHub for the newest version of FindIt. No request holds your position, your route or anything about this device or you. The services see your internet address, and a key identifies you to the service that gave it. Where you have been is not recorded, except for the lists below, and drives if you turn on recording in Guidance${if (model.settings.recordDrives) " (it is on now)" else ""}.") {}
    Setting("Previous destinations: ${model.trip.recents.size}") {
        BigButton(if (sure == "recent") "Press again to clear" else "Clear previous destinations", enabled = model.trip.recents.isNotEmpty()) {
            if (sure == "recent") model.trip.forgetAll()
            sure = if (sure == "recent") null else "recent"
        }
    }
    Setting("Favourites") {
        BigButton(if (sure == "favourites") "Press again to clear" else "Clear favourites", enabled = model.planning.favourites.any { it.place != null }) {
            if (sure == "favourites") model.planning.forgetFavourites()
            sure = if (sure == "favourites") null else "favourites"
        }
    }
}

internal fun size(bytes: Long): String =
    if (bytes >= 1_000_000_000) String.format(Locale.UK, "%.1f GB", bytes / 1e9) else if (bytes >= 1_000_000) "${bytes / 1_000_000} MB" else "${(bytes + 999) / 1000} kB"

@Composable
internal fun ProgressBar(done: Long, total: Long) {
    Box(Modifier.fillMaxWidth().height(18.dp).clip(RoundedCornerShape(9.dp)).background(LocalPalette.current.line)) {
        Box(
            Modifier.fillMaxHeight().fillMaxWidth((done.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f))
                .background(LocalPalette.current.route),
        )
    }
}

/** Map data by internet: from the first time on a new device to the monthly update. */
@Composable
internal fun DownloadRow(model: FindItViewModel) {
    Setting("Maps & Data by internet", model.updates.state ?: "All of Great Britain, about 2.3 GB, or only what is new. You choose what to import. Use Wi-Fi and keep FindIt open.") {
        DownloadButtons(model, urge = model.mapFile == null) {}
    }
}

/** How far it is, and what can be done about it. [more]: other buttons beside "Download". */
@Composable
private fun DownloadButtons(model: FindItViewModel, urge: Boolean, more: @Composable () -> Unit) {
    val updates = model.updates
    updates.progress?.let { (done, total) ->
        ProgressBar(done, total)
        Note("${size(done)} of ${size(total)}")
    }
    when {
        updates.swapping || updates.stopping -> Unit
        updates.asked -> Choices {
            if (updates.costs) BigButton("Use it anyway") { updates.start(costly = true) }
            BigButton("Stop") { updates.stop() }
        }
        else -> Choices {
            BigButton("Download", selected = urge) { model.openDownload() }
            more()
        }
    }
}

/** What there is on the internet: the user ticks what is to be imported, as with a nearby device. */
@Composable
fun DownloadPage(model: FindItViewModel) {
    val updates = model.updates
    val choices = updates.choices
    Page("Maps & Data by internet", HeaderAction("Back") { model.back() }) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(12.dp), Arrangement.spacedBy(12.dp)) {
                updates.state?.let { Heading(it) }
                if (updates.busy) {
                    DownloadButtons(model, urge = false) {}
                    Note("You can leave this page. After a break in the connection, or another start of FindIt, it goes on where it stopped. Stop deletes what isn't finished.")
                } else {
                    if (updates.looking) Heading("Looking at what there is…")
                    for (c in choices.orEmpty()) {
                        val together = c.all.size > 1
                        val title = if (together) "Roads, search, green lanes, closures and zones" else c.all[0].part.part.title
                        val about = when (c.state) {
                            DataUpdates.Choice.State.SAME -> "Already on this device"
                            DataUpdates.Choice.State.OLDER -> "Yours is newer"
                            DataUpdates.Choice.State.NEW -> "${BuildLabel.words(c.build)}, ${size(c.bytes)} to download." + (if (together) " They belong together." else "") +
                                if (updates.tight(c)) " Not enough room for both: yours is deleted first." else ""
                        }
                        TickRow(title, about, c.ids.any { it in updates.ticked }.takeIf { c.state == DataUpdates.Choice.State.NEW }) { updates.tick(c) }
                    }
                    if (!updates.looking) Choices { BigButton("Look again") { updates.look() } }
                }
            }
            if (!updates.busy && choices != null) {
                Box(Modifier.fillMaxWidth().height(2.dp).background(LocalPalette.current.line))
                Box(Modifier.padding(12.dp)) {
                    val some = choices.any { c -> c.state == DataUpdates.Choice.State.NEW && c.ids.any { it in updates.ticked } }
                    BigButton("Import", Modifier.fillMaxWidth(), selected = some, enabled = some) { updates.import() }
                }
            }
        }
    }
}

/** On the main screen of a device without maps, or without a part of them. */
@Composable
internal fun MapsNeeded(model: FindItViewModel, modifier: Modifier) {
    val missing = model.missingParts
    val all = missing.size == 4
    Column(modifier.widthIn(max = 560.dp).clip(RoundedCornerShape(12.dp)).background(LocalPalette.current.ui).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Heading(if (all) "FindIt needs its maps" else "Missing: ${missing.joinToString(", ") { it.title }}")
        Note(model.updates.state ?: "All of Great Britain, about 2.3 GB. Use Wi-Fi and keep FindIt open. After that it works without internet.")
        DownloadButtons(model, urge = true) {
            BigButton("From another device") { model.open(Screen.SETTINGS) }
            BigButton("Later") { model.offerMaps = false }
        }
    }
}

/** An import of map data that is under way or has just ended. */
@Composable
internal fun ImportRows(model: FindItViewModel) {
    when (val state = model.importState) {
        is ImportState.Looking -> Setting(
            if (model.importStopping) "Stopping…" else "Checking the package…", (if (state.done > 0) "${size(state.done)} checked. " else "") + "Big files take minutes.",
        ) { BigButton("Cancel", enabled = !model.importStopping) { model.cancelLooking() } }
        is ImportState.Ready -> {
            val p = state.plan
            val room = p.free >= p.needed
            Setting(
                "Data to install",
                (if (p.latest == null) "" else "This file comes from another person's device. FindIt can check that it arrived whole, but not that what is in it is true. Only go on if you trust whoever sent it.\n") +
                    p.lines.joinToString("\n") + "\n" +
                    (if (p.older.isEmpty()) "" else "Older than what is installed, so left out: ${p.older.joinToString(", ")}\n") +
                    if (p.moving) "${size(p.bytes)}, already on this device. It is checked and moved into place."
                else "${size(p.bytes)} to copy. Needs ${size(p.needed)} free; this device has ${size(p.free)}. " +
                    "The old data stays in use until the new has been checked.",
            ) {
                if (!room) Heading("Not enough room: free ${size(p.needed - p.free)} more, then try again.")
                Choices {
                    BigButton("Start", selected = room, enabled = room) { model.startImport() }
                    BigButton("Cancel") { model.closeImport() }
                }
            }
        }
        is ImportState.Running -> Setting("Importing: ${state.what}", "${size(state.done)} of ${size(state.total)}. You can carry on using FindIt.") {
            ProgressBar(state.done, state.total)
            BigButton(if (model.importStopping) "Stopping…" else "Pause", enabled = !model.importStopping) { model.pauseImport() }
        }
        is ImportState.Finished -> Setting(state.text) { if (state.ok) DeleteTaken(model, uk.co.findit.satnav.trails.ReceivedKind.MAPS) } // until Settings is left
        null -> Unit
    }
    val idle = model.importState == null || model.importState is ImportState.Finished
    if (idle) {
        if (model.unfinishedImport && !model.nearbyGoing) {
            Setting("An import was interrupted", "What has been copied is kept.") {
                Choices {
                    BigButton("Carry on", selected = true) { model.carryOnImport() }
                    BigButton("Discard") { model.discardImport() }
                }
            }
        }
    }
}

/** What there is on this device, at the end of the page for importing and sharing. */
@Composable
internal fun InstalledRows(model: FindItViewModel) {
    val installed = model.installedParts
    // Again after every change to the map data.
    val free = remember(installed, model.importState, model.updates.progress, model.updates.state) { model.freeStorage }
    Setting("Map data on this device", "Free storage: ${size(free)}\n" + DataPart.entries.joinToString("\n") { "${it.title}: ${installed[it]?.build?.let(BuildLabel::words) ?: if (it == DataPart.PLACES) model.dataStatus.text.removePrefix("Places: ") else "none"}" }) {}
    model.closures?.let { Setting("Closures and orders", (listOf(it.text) + it.messages + listOfNotNull(model.clockNote)).joinToString("\n")) {} }
}
