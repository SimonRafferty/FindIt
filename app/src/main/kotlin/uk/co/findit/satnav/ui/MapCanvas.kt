package uk.co.findit.satnav.ui

import android.app.ActivityManager
import android.graphics.PointF
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.Layer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory.fillAntialias
import org.maplibre.android.style.layers.PropertyFactory.fillColor
import org.maplibre.android.style.layers.PropertyFactory.fillOpacity
import org.maplibre.android.style.layers.PropertyFactory.lineOpacity
import uk.co.findit.satnav.zones.ZoneAdvice
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.layers.PropertyFactory.iconAllowOverlap
import org.maplibre.android.style.layers.PropertyFactory.iconIgnorePlacement
import org.maplibre.android.style.layers.PropertyFactory.iconImage
import org.maplibre.android.style.layers.PropertyFactory.iconOpacity
import org.maplibre.android.style.layers.PropertyFactory.lineCap
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.lineDasharray
import org.maplibre.android.style.layers.PropertyFactory.lineJoin
import org.maplibre.android.style.layers.PropertyFactory.lineWidth
import org.maplibre.android.style.layers.PropertyFactory.textAllowOverlap
import org.maplibre.android.style.layers.PropertyFactory.textColor
import org.maplibre.android.style.layers.PropertyFactory.textField
import org.maplibre.android.style.layers.PropertyFactory.textFont
import org.maplibre.android.style.layers.PropertyFactory.textHaloColor
import org.maplibre.android.style.layers.PropertyFactory.textHaloWidth
import org.maplibre.android.style.layers.PropertyFactory.textIgnorePlacement
import org.maplibre.android.style.layers.PropertyFactory.textOffset
import org.maplibre.android.style.layers.PropertyFactory.textSize
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import uk.co.findit.satnav.ActiveRoute
import uk.co.findit.satnav.Router
import uk.co.findit.satnav.LanePage
import uk.co.findit.satnav.LimitSigns
import uk.co.findit.satnav.TrailsModel
import uk.co.findit.satnav.core.AutoZoom
import uk.co.findit.satnav.core.BoundingBox
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.LatLon

/** The part of the map not under the panel, and where in it the vehicle sits. In pixels. */
data class MapFrame(
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    /** At least so much is needed below the vehicle's position, for its rear half and the label along the bottom. */
    val clear: Float = 0f,
) {
    /** The vehicle is low on the map: what is behind it hardly matters. */
    val focus: Offset get() = Offset((left + right) / 2, minOf(top + (bottom - top) * 0.9f, maxOf(bottom - clear, (top + bottom) / 2)))
}

/** What the camera should be showing. */
data class CameraWish(
    val at: LatLon?, val headingDeg: Double, val zoom: Double, val tilted: Boolean, val frame: MapFrame, val moving: Boolean,
    /** Show the whole of this instead, north up. */
    val look: BoundingBox? = null,
    /** Get there quickly: a junction is coming. */
    val quick: Boolean = false,
)

/** The green lanes on the map: those in a box, asked again when [version] changes (null: draw none), and the one whose page is open. */
class MapLanes(val inBox: suspend (BoundingBox) -> TrailsModel.Drawn?, val version: Any?, val open: LanePage?)

/** Signs to draw. [complete]: false when there is more to come. */
class MapSigns(val signs: List<Pair<LimitSigns.Face, LatLon>>, val complete: Boolean)

/** The waypoint being driven to, and the distance to show by it. */
data class NextStop(val at: LatLon, val distance: String)

/**
 * The map view's camera and gestures. The camera glides between GPS fixes instead of jumping once
 * a second, and stands still (so nothing is drawn) when there is nothing to follow.
 */
class MapCamera {
    var map: MapLibreMap? = null
    private var at: LatLon? = null
    private var bearing = 0.0
    private var zoom = AutoZoom.forSpeed(0.0)
    private var tilt = 0.0
    /** As close as the junction being driven through was shown: that stays until the vehicle is out of it. */
    val closeZoom: Double get() = zoom - pinched

    /** Added to the automatic zoom by a pinch, for a minute. */
    private var pinched = 0.0
    var density = 1f
    private var looking = false
    /** The zoom, without a pinch, when the user began to move the map: it stays, and so does the way it is turned. */
    private var heldZoom = 0.0
    /** The user has moved the map. */
    var panned by mutableStateOf(false)
        private set
    var adjusted by mutableStateOf(false)
        private set
    private var touchedAt = 0L
    /** Where the vehicle is on the screen: the focus point, unless the map has been moved. */
    var vehicleAt by mutableStateOf<Offset?>(null)
        private set
    /** Which way up the map is. */
    var shownBearing by mutableStateOf(0.0)
        private set

    /** How far the map is tipped back, in degrees. */
    var shownTilt by mutableStateOf(0.0)
        private set

    fun pinch(factor: Float) {
        pinched = (pinched + ln(factor.toDouble()) / ln(2.0)).coerceIn(-9.0, 4.0)
        touch()
    }

    fun pan(dx: Float, dy: Float) {
        map?.scrollBy(dx, dy, 0)
        if (!panned) heldZoom = zoom - pinched
        panned = true
        touch()
    }

    private fun touch() {
        touchedAt = SystemClock.elapsedRealtime()
        adjusted = true
    }

    fun recentre() {
        panned = false
        pinched = 0.0
        adjusted = false
    }

    fun place(point: Offset): LatLon? = map?.projection?.fromScreenLocation(PointF(point.x, point.y))?.let { LatLon(it.latitude, it.longitude) }

    /** One step towards [wish]. Returns false once there is nothing more to do. */
    fun step(wish: CameraWish, seconds: Double, home: LatLon): Boolean {
        val m = map ?: return true
        if (adjusted && SystemClock.elapsedRealtime() - touchedAt > REVERT_MS) recentre()
        if (looking != (wish.look != null)) {
            looking = wish.look != null
            recentre()
            at = null
        }
        wish.look?.let { return lookAt(m, it, wish) }
        val target = wish.at ?: home
        val old = at
        // Far away: jump. Near: glide. The position itself already moves smoothly, so stay close behind it.
        val ease = if (old == null || Geo.distanceMetres(old, target) > 500) 1.0 else 1 - exp(-seconds * 7)
        val next = if (old == null) target else LatLon(old.lat + (target.lat - old.lat) * ease, old.lon + (target.lon - old.lon) * ease)
        val turn = if (panned) 0.0 else Geo.relativeDegrees(wish.headingDeg, bearing)
        val auto = (if (panned) heldZoom else if (wish.at == null) HOME_ZOOM else wish.zoom) + pinched
        val slow = if (old == null) 1.0 else 1 - exp(-seconds * 1.5)
        val quick = if (old == null) 1.0 else 1 - exp(-seconds * 6)
        bearing = Geo.normalise(bearing + turn * (if (old == null) 1.0 else 1 - exp(-seconds * 6)))
        zoom += (auto - zoom) * if (adjusted || wish.quick) quick.coerceAtMost(1 - exp(-seconds * if (adjusted) 6.0 else 3.0)) else slow
        val wantedTilt = if (wish.tilted) TILT else 0.0
        tilt += (wantedTilt - tilt) * quick
        if (abs(wantedTilt - tilt) < 0.2) tilt = wantedTilt
        at = next
        val f = wish.frame
        // The camera's centre is put where the vehicle belongs by padding, not by resizing the map.
        val below = m.height - f.focus.y
        val padTop = (f.focus.y - below).coerceAtLeast(0f)
        // Under an upright panel the vehicle belongs above the middle of the map view.
        val padBottom = (below - f.focus.y).coerceAtLeast(0f)
        val padLeft = f.left
        val builder = CameraPosition.Builder().zoom(zoom.coerceIn(4.0, 18.5)).bearing(bearing).tilt(tilt)
            .padding(padLeft.toDouble(), padTop.toDouble(), (m.width - f.right).coerceAtLeast(0f).toDouble(), padBottom.toDouble())
        if (panned) builder.target(m.cameraPosition.target) else builder.target(LatLng(next.lat, next.lon))
        m.moveCamera(CameraUpdateFactory.newCameraPosition(builder.build()))
        shownBearing = bearing
        shownTilt = tilt
        vehicleAt = when {
            wish.at == null -> null
            !panned -> f.focus
            else -> m.projection.toScreenLocation(LatLng(wish.at.lat, wish.at.lon)).let { Offset(it.x, it.y) }
        }
        return adjusted || wish.moving || abs(turn) > 0.3 || abs(auto - zoom) > 0.01 || tilt != wantedTilt ||
            Geo.distanceMetres(next, target) > 0.3
    }

    /** All of a lane in the visible part of the map. */
    private fun lookAt(m: MapLibreMap, box: BoundingBox, wish: CameraWish): Boolean {
        // Above the buttons at the bottom.
        val f = wish.frame.run { copy(bottom = bottom - (bottom - top) * 0.24f) }
        val lat = (box.minLat + box.maxLat) / 2
        val k = cos(Math.toRadians(lat))
        // Room round it for the buttons and the marks at its ends.
        val wide = (box.maxLon - box.minLon) * 111_320 * k / ((f.right - f.left) / density * 0.75)
        val high = (box.maxLat - box.minLat) * 111_320 / ((f.bottom - f.top) / density * 0.75)
        val fit = (ln(78_271.5 * k / maxOf(wide, high, 0.3)) / ln(2.0)).coerceIn(5.0, 16.5)
        bearing = 0.0
        tilt = 0.0
        zoom = fit
        val camera = CameraPosition.Builder().zoom((fit + pinched).coerceIn(4.0, 18.5)).bearing(0.0).tilt(0.0)
            .padding(f.left.toDouble(), f.top.toDouble(), (m.width - f.right).coerceAtLeast(0f).toDouble(), (m.height - f.bottom).coerceAtLeast(0f).toDouble())
        camera.target(if (panned) m.cameraPosition.target else LatLng(lat, (box.minLon + box.maxLon) / 2))
        m.moveCamera(CameraUpdateFactory.newCameraPosition(camera.build()))
        shownBearing = 0.0
        shownTilt = 0.0
        vehicleAt = wish.at?.let { m.projection.toScreenLocation(LatLng(it.lat, it.lon)) }?.let { Offset(it.x, it.y) }
        return adjusted || wish.moving
    }

    private companion object {
        const val REVERT_MS = 60_000L
        const val TILT = 50.0
        const val HOME_ZOOM = 9.0
    }
}

/** The map itself: drawing only. Every gesture is handled by the layer above it. */
@Composable
fun MapCanvas(
    camera: MapCamera, wish: CameraWish, home: LatLon, mapFile: String?, day: Boolean, route: ActiveRoute?, next: NextStop?, live: Boolean,
    /** Covered by another page: it keeps its surface, but leaves no hole in the window. */
    hidden: Boolean,
    /** What is closed or slow in a box of south, west, north, east; asked again when [closuresVersion] changes. */
    closedIn: suspend (DoubleArray) -> Router.Roads?, closuresVersion: Any?,
    /** The limit signs in such a box; asked again when [signsVersion] changes. */
    signsIn: suspend (DoubleArray) -> MapSigns?, signsVersion: Any?,
    lanes: MapLanes, zones: suspend () -> List<ZoneAdvice.Tint>, zonesVersion: Any?, onProblem: (String?) -> Unit, modifier: Modifier,
    /** The map has shown nothing for [patienceMs] with the app in front: it wants to be made afresh. */
    patienceMs: Long, onStuck: () -> Unit,
) {
    val context = LocalContext.current
    // An old head unit may not have it. Everything but the map picture still works then.
    val canDraw = remember {
        context.getSystemService(ActivityManager::class.java).deviceConfigurationInfo.reqGlEsVersion >= 0x30000
    }
    if (!canDraw) {
        LaunchedEffect(Unit) { onProblem("This device can't draw the map: it needs OpenGL ES 3.0, and has an older one.") }
        return
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var ready by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    val view = remember {
        MapLibre.getInstance(context)
        MapLibre.setConnected(false) // everything is on the device
        val options = MapLibreMapOptions.createFromAttributes(context)
            .compassEnabled(false).logoEnabled(false).attributionEnabled(false)
            .rotateGesturesEnabled(false).tiltGesturesEnabled(false).scrollGesturesEnabled(false).zoomGesturesEnabled(false)
            .doubleTapGesturesEnabled(false).quickZoomGesturesEnabled(false)
        MapView(context, options).apply {
            onCreate(null)
            addOnDidFailLoadingMapListener { Log.w("FindIt", "Map: $it") }
            getMapAsync {
                it.uiSettings.setAllGesturesEnabled(false)
                camera.map = it
                camera.density = context.resources.displayMetrics.density
                ready = it
            }
        }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer) // catches up with the present state at once
        onDispose {
            lifecycle.removeObserver(observer)
            camera.map = null
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onPause()
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) view.onStop()
            view.onDestroy()
        }
    }
    AndroidView({ view }, modifier) { it.visibility = if (hidden) View.INVISIBLE else View.VISIBLE }

    LaunchedEffect(ready, mapFile, day) {
        val map = ready ?: return@LaunchedEffect
        style = null
        if (mapFile == null) {
            onProblem("There is no map yet. Press here to get it.")
            // Lanes and the arrow are of use without it.
            val plain = """{"version":8,"glyphs":"asset://style/glyphs/{fontstack}/{range}.pbf","sources":{},"layers":[{"id":"land","type":"background","paint":{"background-color":"${if (day) "#e9ece4" else "#11181c"}"}}]}"""
            map.setStyle(Style.Builder().fromJson(plain)) {
                addRouteLayers(it, day)
                style = it
            }
            return@LaunchedEffect
        }
        onProblem(null)
        val began = SystemClock.elapsedRealtime()
        val json = context.assets.open(if (day) "style/day.json" else "style/night.json").use { it.readBytes().decodeToString() }
            .replace("__PMTILES__", "file://$mapFile").replace("__ASSETS__", "asset://style")
        map.setStyle(Style.Builder().fromJson(json)) {
            Log.i("FindIt", "Map drawn from after ${SystemClock.elapsedRealtime() - began} ms")
            addRouteLayers(it, day)
            style = it
        }
    }
    // Seen once in 0.15, when the screen changed its size while the app was starting: black, until the app was started again.
    LaunchedEffect(style == null, mapFile, hidden) {
        if (style == null && mapFile != null && !hidden) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(patienceMs)
            Log.w("FindIt", "Map: nothing after $patienceMs ms (${if (ready == null) "no surface" else "no style"}), view ${view.width}x${view.height}")
            onStuck()
        }
    }
    LaunchedEffect(style, route) { style?.let { showRoute(it, route) } }
    LaunchedEffect(style, route, route?.guidance) { style?.let { showQueues(it, route) } }
    LaunchedEffect(style, zonesVersion) {
        val s = style ?: return@LaunchedEffect
        val all = zones()
        s.put(ZONES, withContext(Dispatchers.Default) { zonesJson(all) })
    }
    LaunchedEffect(style, next) { style?.let { showNext(it, next) } }
    LaunchedEffect(style, lanes.open) { style?.let { showLane(it, lanes.open) } }
    LaunchedEffect(style, live, lanes.version) {
        val s = style ?: return@LaunchedEffect
        if (lanes.version == null) s.put(LANES, EMPTY)
        var done: BoundingBox? = null
        while (live && lanes.version != null) {
            val b = ready?.takeIf { it.cameraPosition.zoom >= LANES_ZOOM }?.projection?.visibleRegion?.latLngBounds
            val old = done
            if (b != null && (old == null || b.latitudeSouth < old.minLat || b.longitudeWest < old.minLon || b.latitudeNorth > old.maxLat || b.longitudeEast > old.maxLon)) {
                val y = (b.latitudeNorth - b.latitudeSouth) / 2
                val x = (b.longitudeEast - b.longitudeWest) / 2
                val box = BoundingBox(b.latitudeSouth - y, b.latitudeNorth + y, b.longitudeWest - x, b.longitudeEast + x)
                lanes.inBox(box)?.let { found ->
                    s.put(LANES, withContext(Dispatchers.Default) { lanesJson(found) })
                    done = box
                }
            }
            delay(2_000)
        }
    }

    LaunchedEffect(style, live, closuresVersion) {
        val s = style ?: return@LaunchedEffect
        var done: DoubleArray? = null
        var doneAt = 0L
        while (live) {
            val b = ready?.takeIf { it.cameraPosition.zoom >= CLOSED_ZOOM }?.projection?.visibleRegion?.latLngBounds
            val old = done
            if (b != null) {
                val inside = old != null && b.latitudeSouth >= old[0] && b.longitudeWest >= old[1] && b.latitudeNorth <= old[2] && b.longitudeEast <= old[3]
                if (!inside || SystemClock.elapsedRealtime() - doneAt > CLOSED_MS) {
                    // Half as much again on every side, for the road ahead.
                    val y = (b.latitudeNorth - b.latitudeSouth) / 2
                    val x = (b.longitudeEast - b.longitudeWest) / 2
                    val box = doubleArrayOf(b.latitudeSouth - y, b.longitudeWest - x, b.latitudeNorth + y, b.longitudeEast + x)
                    closedIn(box)?.let { roads ->
                        val json = withContext(Dispatchers.Default) { closedJson(roads) }
                        s.put(CLOSED, json)
                        done = box.takeIf { roads.complete }
                        doneAt = SystemClock.elapsedRealtime()
                    }
                }
            }
            delay(2_000)
        }
    }

    LaunchedEffect(style, live, signsVersion) {
        val s = style ?: return@LaunchedEffect
        val drawn = HashSet<String>()
        var done: DoubleArray? = null
        while (live) {
            val b = ready?.takeIf { it.cameraPosition.zoom >= SIGNS_ZOOM }?.projection?.visibleRegion?.latLngBounds
            val old = done
            if (b != null && (old == null || b.latitudeSouth < old[0] || b.longitudeWest < old[1] || b.latitudeNorth > old[2] || b.longitudeEast > old[3])) {
                val y = (b.latitudeNorth - b.latitudeSouth) / 2
                val x = (b.longitudeEast - b.longitudeWest) / 2
                val box = doubleArrayOf(b.latitudeSouth - y, b.longitudeWest - x, b.latitudeNorth + y, b.longitudeEast + x)
                signsIn(box)?.let { found ->
                    if (!s.isFullyLoaded) return@LaunchedEffect // replaced meanwhile, as in [put]
                    for (face in found.signs.map { it.first }.toSet()) if (drawn.add(face.name)) s.addImage(face.name, signPicture(face, context.resources.displayMetrics))
                    s.put(SIGNS, withContext(Dispatchers.Default) { signsJson(found) })
                    done = box.takeIf { found.complete }
                }
            }
            delay(2_000)
        }
    }

    val latest = remember { mutableStateOf(wish) }
    latest.value = wish
    LaunchedEffect(ready, live, wish, camera.adjusted) {
        if (ready == null || !live) return@LaunchedEffect
        var last = 0L
        var working = true
        while (working) {
            withFrameNanos { now ->
                // About 30 pictures a second is smooth, and half the work of 60.
                if (last == 0L) last = now - 33_000_000
                if (now - last >= 30_000_000) {
                    working = camera.step(latest.value, ((now - last) / 1e9).coerceAtMost(0.5), home)
                    last = now
                }
            }
        }
    }
}

/**
 * Draws [json], unless the map has changed to another style (day or night) while it was being made. The old style
 * is dead at once, but the effects that use it are only cancelled with the next picture; touching it in between
 * throws and would close the app. The effects start again with the new style, so nothing is lost.
 */
private fun Style.put(source: String, json: String) {
    if (isFullyLoaded) getSourceAs<GeoJsonSource>(source)?.setGeoJson(json)
}

private const val SIGNS = "findit-signs"
/** From here on the limits that matter to this vehicle are drawn, and much closer in the others too. */
private const val SIGNS_ZOOM = 12.0
private const val QUIET_SIGNS_ZOOM = 15.0f

private fun signsJson(found: MapSigns) = found.signs.joinToString(",", """{"type":"FeatureCollection","features":[""", "]}") { (face, p) ->
    """{"type":"Feature","properties":{"face":"${face.name}","loud":${face.loud}},"geometry":{"type":"Point","coordinates":[${p.lon},${p.lat}]}}"""
}

private fun addSignLayers(style: Style) {
    style.addSource(GeoJsonSource(SIGNS, EMPTY))
    for (loud in listOf(false, true)) {
        val layer = SymbolLayer("$SIGNS-$loud", SIGNS).withProperties(
            iconImage(Expression.get("face")), iconAllowOverlap(loud), iconIgnorePlacement(false), iconOpacity(if (loud) 1f else 0.6f),
        ).withFilter(Expression.eq(Expression.get("loud"), Expression.literal(loud)))
        layer.minZoom = if (loud) SIGNS_ZOOM.toFloat() else QUIET_SIGNS_ZOOM
        style.addLayer(layer)
    }
}

private const val ZONES = "findit-zones"

private fun zonesJson(all: List<ZoneAdvice.Tint>): String {
    val features = all.flatMap { t -> t.polygons.map { """{"type":"Feature","properties":{"matters":${t.matters}},"geometry":{"type":"Polygon","coordinates":[${it.joinToString(",") { ring -> coordinates(ring) }}]}}""" } }
    return """{"type":"FeatureCollection","features":[${features.joinToString(",")}]}"""
}

/** A tint under all roads, hardly there for a zone that costs this vehicle nothing. */
private fun addZoneLayers(style: Style, day: Boolean) {
    style.addSource(GeoJsonSource(ZONES, EMPTY))
    val matters = Expression.eq(Expression.get("matters"), Expression.literal(true))
    fun strength(high: Float, low: Float) = Expression.switchCase(matters, Expression.literal(high), Expression.literal(low))
    val colour = if (day) "#7a5cc4" else "#a58be0"
    val fill = FillLayer(ZONES, ZONES).withProperties(fillColor(colour), fillOpacity(strength(0.13f, 0.04f)), fillAntialias(false))
    val edge = LineLayer("$ZONES-edge", ZONES).withProperties(lineColor(colour), lineOpacity(strength(0.55f, 0.18f)), lineWidth(1.5f))
    val below = ROADS_FROM.takeIf { style.getLayer(it) != null }
    for (layer in listOf(fill, edge)) if (below != null) style.addLayerBelow(layer, below) else style.addLayer(layer)
}

/** The lowest road layer of the style. */
private const val ROADS_FROM = "tunnel-service-casing"

private const val LANES = "findit-lanes"
private const val LANE = "findit-lane"
private const val LANES_ZOOM = 9.5

private fun coordinates(line: List<LatLon>) = line.joinToString(",", "[", "]") { "[${it.lon},${it.lat}]" }

private fun lanesJson(d: TrailsModel.Drawn): String {
    fun feature(lines: List<List<LatLon>>, kind: String) =
        """{"type":"Feature","properties":{"kind":"$kind"},"geometry":{"type":"MultiLineString","coordinates":[${lines.joinToString(",") { coordinates(it) }}]}}"""
    val all = d.lanes.map { feature(it.lines, if (it.closed) "closed" else if (it.mine) "mine" else "found") } + (if (d.recording.isEmpty()) emptyList() else listOf(feature(d.recording, "recording")))
    return """{"type":"FeatureCollection","features":[${all.joinToString(",")}]}"""
}

/** Quiet: thin dashes, under the route. A closed lane is red with wide gaps. */
private fun addLaneLayers(style: Style, day: Boolean) {
    // The map's own tracks and byways stay plain: a colour there would look like a lane to drive, and nobody has judged them.
    for (l in style.layers) if (l is LineLayer && l.id.startsWith("lane-") && !l.id.endsWith("-casing")) l.setProperties(lineColor(if (day) "#a09a8c" else "#59615c"))
    style.addSource(GeoJsonSource(LANES, EMPTY))
    style.addSource(GeoJsonSource(LANE, EMPTY))
    val below = "road-label".takeIf { style.getLayer(it) != null }
    fun add(layer: Layer) = if (below != null) style.addLayerBelow(layer, below) else style.addLayer(layer)
    val kinds = listOf(Triple("mine", if (day) "#8a4b12" else "#e0a060", arrayOf(2f, 1f)), Triple("found", if (day) "#6a1fb0" else "#c79bff", arrayOf(2f, 1f)), Triple("closed", if (day) "#b3101a" else "#ff8a80", arrayOf(1f, 2f)), Triple("recording", "#d3121b", null))
    for ((kind, colour, dashes) in kinds) {
        val layer = LineLayer("$LANES-$kind", LANES).withProperties(lineColor(colour), lineWidth(if (dashes == null) 4f else 3f))
        dashes?.let { layer.setProperties(lineDasharray(it)) }
        layer.setFilter(Expression.eq(Expression.get("kind"), Expression.literal(kind)))
        if (kind != "recording") layer.minZoom = LANES_ZOOM.toFloat()
        add(layer)
    }
    val line = Expression.eq(Expression.geometryType(), Expression.literal("LineString"))
    val point = Expression.eq(Expression.geometryType(), Expression.literal("Point"))
    val round = arrayOf(lineCap("round"), lineJoin("round"))
    add(LineLayer("$LANE-casing", LANE).withProperties(*round, lineColor(if (day) "#ffffff" else "#0a0e11"), lineWidth(11f)).withFilter(line))
    add(LineLayer(LANE, LANE).withProperties(*round, lineColor(if (day) "#6a1fb0" else "#c79bff"), lineWidth(7f)).withFilter(line))
    style.addLayer(CircleLayer("$LANE-ends", LANE).withProperties(circleRadius(15f), circleColor(if (day) "#0d1216" else "#f2f5f6"), circleStrokeColor(if (day) "#ffffff" else "#0a0e11"), circleStrokeWidth(3f)).withFilter(point))
    style.addLayer(
        SymbolLayer("$LANE-letters", LANE).withProperties(
            textField(Expression.get("letter")), textFont(arrayOf("Overpass Bold")), textSize(18f), textColor(if (day) "#ffffff" else "#0a0e11"), textAllowOverlap(true), textIgnorePlacement(true),
        ).withFilter(point),
    )
}

private fun showLane(style: Style, lane: LanePage?) {
    val source = style.getSourceAs<GeoJsonSource>(LANE) ?: return
    if (lane == null) return source.setGeoJson(EMPTY)
    val lines = lane.lines.map { """{"type":"Feature","properties":{},"geometry":{"type":"LineString","coordinates":${coordinates(it)}}}""" }
    val ends = listOf("E" to lane.end, "S" to lane.start).map { (letter, p) -> """{"type":"Feature","properties":{"letter":"$letter"},"geometry":{"type":"Point","coordinates":[${p.lon},${p.lat}]}}""" }
    source.setGeoJson("""{"type":"FeatureCollection","features":[${(lines + ends).joinToString(",")}]}""")
}

private const val ROUTE = "findit-route"
private const val QUEUES = "findit-queues"
private const val STOPS = "findit-stops"
private const val NEXT = "findit-next"
private const val WARNING = "!"
private const val CLOSED = "findit-closed"
/** Farther out there would be too many to tell apart. */
private const val CLOSED_ZOOM = 11.0
/** Closures begin and end with the time of day. */
private const val CLOSED_MS = 60_000L

private fun closedJson(roads: Router.Roads): String {
    fun feature(line: List<LatLon>, shut: Boolean) =
        """{"type":"Feature","properties":{"shut":$shut},"geometry":{"type":"LineString","coordinates":[${line.joinToString(",") { "[${it.lon},${it.lat}]" }}]}}"""
    return """{"type":"FeatureCollection","features":[${(roads.slow.map { feature(it, false) } + roads.closed.map { feature(it, true) }).joinToString(",")}]}"""
}

private fun addRouteLayers(style: Style, day: Boolean) {
    addZoneLayers(style, day)
    addLaneLayers(style, day)
    style.addSource(GeoJsonSource(ROUTE, EMPTY, GeoJsonOptions().withTolerance(0.5f)))
    style.addSource(GeoJsonSource(STOPS, EMPTY))
    val round = arrayOf(lineCap("round"), lineJoin("round"))
    val casing = LineLayer("$ROUTE-casing", ROUTE).withProperties(*round, lineColor(if (day) "#ffffff" else "#0a0e11"), lineWidth(13f))
    val line = LineLayer(ROUTE, ROUTE).withProperties(*round, lineColor(if (day) "#0f5fe0" else "#5aa2ff"), lineWidth(8.5f))
    // Queues are a part of the route in another colour.
    style.addSource(GeoJsonSource(QUEUES, EMPTY))
    val queues = LineLayer(QUEUES, QUEUES).withProperties(*round, lineColor(if (day) "#c2410c" else "#ff7a45"), lineWidth(8.5f))
    // Closures on top of the route, but quiet: thin and dashed.
    style.addSource(GeoJsonSource(CLOSED, EMPTY))
    val isShut = Expression.eq(Expression.get("shut"), Expression.literal(true))
    val closed = LineLayer(CLOSED, CLOSED).withProperties(
        lineColor(Expression.switchCase(isShut, Expression.literal(if (day) "#b3101a" else "#ff8a80"), Expression.literal(if (day) "#b86e00" else "#e8b90c"))),
        lineWidth(3f), lineDasharray(arrayOf(1.6f, 1.2f)),
    )
    closed.minZoom = CLOSED_ZOOM.toFloat()
    // Under the road names, so that they stay readable.
    if (style.getLayer("road-label") != null) {
        style.addLayerBelow(casing, "road-label")
        style.addLayerBelow(line, "road-label")
        style.addLayerBelow(queues, "road-label")
        style.addLayerBelow(closed, "road-label")
    } else {
        style.addLayer(casing)
        style.addLayer(line)
        style.addLayer(queues)
        style.addLayer(closed)
    }
    addSignLayers(style)
    val isWarning = Expression.eq(Expression.get("letter"), Expression.literal(WARNING))
    style.addLayer(
        CircleLayer("$STOPS-circle", STOPS).withProperties(
            circleRadius(15f), circleColor(Expression.switchCase(isWarning, Expression.literal("#ffd21f"), Expression.literal(if (day) "#0d1216" else "#f2f5f6"))),
            circleStrokeColor(if (day) "#ffffff" else "#0a0e11"), circleStrokeWidth(3f),
        ),
    )
    style.addLayer(
        SymbolLayer("$STOPS-letter", STOPS).withProperties(
            textField(Expression.get("letter")), textFont(arrayOf("Overpass Bold")), textSize(18f),
            textColor(Expression.switchCase(isWarning, Expression.literal("#0d1216"), Expression.literal(if (day) "#ffffff" else "#0a0e11"))),
            textAllowOverlap(true), textIgnorePlacement(true),
        ),
    )
    style.addSource(GeoJsonSource(NEXT, EMPTY))
    style.addLayer(
        SymbolLayer(NEXT, NEXT).withProperties(
            textField(Expression.get("far")), textFont(arrayOf("Overpass Bold")), textSize(20f), textOffset(arrayOf(0f, 1.6f)),
            textColor(if (day) "#0d1216" else "#f2f5f6"), textHaloColor(if (day) "#ffffff" else "#0a0e11"), textHaloWidth(2.5f),
            textAllowOverlap(true), textIgnorePlacement(true),
        ),
    )
}

private const val EMPTY = """{"type":"FeatureCollection","features":[]}"""

private fun showNext(style: Style, next: NextStop?) {
    style.getSourceAs<GeoJsonSource>(NEXT)?.setGeoJson(
        if (next == null) EMPTY
        else """{"type":"Feature","properties":{"far":"${next.distance}"},"geometry":{"type":"Point","coordinates":[${next.at.lon},${next.at.lat}]}}""",
    )
}

private fun showRoute(style: Style, route: ActiveRoute?) {
    val line = style.getSourceAs<GeoJsonSource>(ROUTE) ?: return
    val stops = style.getSourceAs<GeoJsonSource>(STOPS) ?: return
    if (route == null) {
        line.setGeoJson(EMPTY)
        stops.setGeoJson(EMPTY)
        return
    }
    val coordinates = StringBuilder()
    for (p in route.route.points) coordinates.append(if (coordinates.isEmpty()) "[" else ",[").append(p.lon).append(',').append(p.lat).append(']')
    line.setGeoJson("""{"type":"Feature","properties":{},"geometry":{"type":"LineString","coordinates":[$coordinates]}}""")
    // Where the road trip really ends, not the place that was tapped.
    val ends = route.route.legs.mapIndexed { i, leg -> (if (i == route.route.legs.lastIndex) "X" else stopLetter(route.first + i)) to leg.points.last() }
    val marks = (route.warnings.map { WARNING to it.at } + ends).map { (letter, p) ->
        """{"type":"Feature","properties":{"letter":"$letter"},"geometry":{"type":"Point","coordinates":[${p.lon},${p.lat}]}}"""
    }
    stops.setGeoJson("""{"type":"FeatureCollection","features":[${marks.joinToString(",")}]}""")
}

private fun showQueues(style: Style, route: ActiveRoute?) {
    val lines = route?.queues().orEmpty().joinToString(",") { line ->
        """{"type":"Feature","properties":{},"geometry":{"type":"LineString","coordinates":[${line.joinToString(",") { "[${it.lon},${it.lat}]" }}]}}"""
    }
    style.getSourceAs<GeoJsonSource>(QUEUES)?.setGeoJson("""{"type":"FeatureCollection","features":[$lines]}""")
}

fun stopLetter(index: Int): String = ('A' + index % 26).toString()
