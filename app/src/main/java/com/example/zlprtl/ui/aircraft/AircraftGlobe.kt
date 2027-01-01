package com.example.zlprtl.ui.aircraft

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import androidx.annotation.ColorInt
import androidx.annotation.ColorRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import com.example.zlprtl.R
import com.example.zlprtl.sdr.Aircraft
import com.example.zlprtl.sdr.GeoPoint
import earth.worldwind.WorldWindow
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle
import earth.worldwind.geom.LookAt
import earth.worldwind.geom.Position
import earth.worldwind.gesture.SelectDragCallback
import earth.worldwind.layer.BackgroundLayer
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.layer.atmosphere.AtmosphereLayer
import earth.worldwind.layer.mvt.DefaultMvtStyle
import earth.worldwind.layer.mvt.MvtGeometryType
import earth.worldwind.layer.mvt.MvtStyle
import earth.worldwind.layer.mvt.MvtVectorLayer
import earth.worldwind.layer.mvt.UrlTemplateMvtTileSource
import earth.worldwind.render.Color
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.OrientationMode
import earth.worldwind.shape.Path
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import earth.worldwind.shape.ShapeAttributes
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.IdentityHashMap
import org.json.JSONObject

/**
 * The aircraft on a 3D globe: each one floats at the altitude it reports, with a line down
 * to the point on the ground below it. Drawn with WorldWind.
 *
 * All functions are to be called on the main thread.
 */
internal class AircraftGlobe(
    context: Context,
    /** An aircraft was tapped. */
    private val onSelect: (String) -> Unit,
    /** The ground was long-pressed: the user says the receiver is there. */
    private val onReceiverPlaced: (GeoPoint) -> Unit,
) {

    /** The view to put on screen. */
    val view = WorldWindow(context)

    /**
     * How many times higher than in reality the aircraft are drawn. Cruising altitude is a
     * six-hundredth of the Earth's radius, which is hard to see at true scale.
     */
    var altitudeScale = 1
        set(value) {
            field = value
            renderAircraft()
        }

    private val groundLayer = RenderableLayer("Receiver")
    private val trailLayer = RenderableLayer("Trails")
    private val aircraftLayer = RenderableLayer("Aircraft")
    private var streetMap: MvtVectorLayer? = null

    private val markers = HashMap<String, Placemark>()
    private val markerIds = IdentityHashMap<Any, String>()
    private var aircraft: List<Aircraft> = emptyList()
    private var trails: Map<String, List<GeoPoint>> = emptyMap()
    private var selectedId: String? = null

    private val lookAt = LookAt()
    private var cameraPlaced = false
    private var destroyed = false

    private val markerAttributes = markerAttributes(context, R.color.globe_marker)
    private val selectedAttributes = markerAttributes(context, R.color.aircraft_marker_selected)
    private val trailAttributes = lineAttributes(
        ContextCompat.getColor(context, R.color.globe_trail), 2f
    )
    private val selectedTrailAttributes = lineAttributes(
        ContextCompat.getColor(context, R.color.aircraft_marker_selected), 3.5f
    )
    private val ringAttributes = lineAttributes(RING_COLOR, 1.5f)
    private val receiverColor = color(ContextCompat.getColor(context, R.color.blue_600))

    init {
        // The picture of the Earth that comes with the library works without a network.
        view.engine.layers.apply {
            addLayer(BackgroundLayer())
            addLayer(AtmosphereLayer())
            addLayer(groundLayer)
            addLayer(trailLayer)
            addLayer(aircraftLayer)
        }
        // Only aircraft answer to taps; a long press anywhere else reaches the ground.
        groundLayer.isPickEnabled = false
        trailLayer.isPickEnabled = false

        view.selectDragDetector.callback = object : SelectDragCallback {
            override fun canPickObjects(userObject: Any) = markerIds.containsKey(userObject)

            override fun onObjectPicked(userObject: Any, position: Position) {
                markerIds[userObject]?.let(onSelect)
            }

            override fun onTerrainContext(position: Position) {
                onReceiverPlaced(
                    GeoPoint(position.latitude.inDegrees, position.longitude.inDegrees)
                )
            }
        }

        lookAt.set(
            Angle.fromDegrees(DEFAULT_CENTER.lat), Angle.fromDegrees(DEFAULT_CENTER.lon), 0.0,
            AltitudeMode.ABSOLUTE, DEFAULT_RANGE_M, Angle.ZERO, Angle.fromDegrees(DEFAULT_TILT_DEG),
            Angle.ZERO,
        )
        view.engine.cameraFromLookAt(lookAt)
        loadStreetMap()
    }

    /**
     * Adds coastlines, borders, roads and place names from OpenFreeMap on top of the picture
     * of the Earth, which is too coarse to find a city on. Without a network the globe simply
     * stays as it is.
     */
    private fun loadStreetMap() {
        Thread({
            val template = try {
                val connection = URL(TILE_INDEX_URL).openConnection() as HttpURLConnection
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                connection.setRequestProperty("User-Agent", USER_AGENT)
                try {
                    val text = connection.inputStream.bufferedReader().use { it.readText() }
                    JSONObject(text).getJSONArray("tiles").getString(0)
                        .takeIf { it.startsWith("https://") }
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                Log.w(TAG, "no street map for the globe", e)
                null
            } ?: return@Thread
            view.post {
                if (destroyed) return@post
                try {
                    val layer = MvtVectorLayer(
                        source = UrlTemplateMvtTileSource(
                            template, mapOf("User-Agent" to USER_AGENT)
                        ),
                        maxZoom = STREET_MAP_MAX_ZOOM,
                        style = PaleMapStyle,
                    )
                    // Above the picture of the Earth, below everything else.
                    view.engine.layers.addLayer(1, layer)
                    streetMap = layer
                    view.requestRedraw()
                } catch (e: Exception) {
                    Log.w(TAG, "cannot show the street map on the globe", e)
                }
            }
        }, "globe-map").start()
    }

    fun setAircraft(aircraft: List<Aircraft>) {
        this.aircraft = aircraft
        renderAircraft()
    }

    fun setSelected(id: String?) {
        selectedId = id
        renderAircraft()
        renderTrails()
    }

    /** The ground tracks; the aircraft themselves hang above their newest point. */
    fun setTrails(trails: Map<String, List<GeoPoint>>) {
        this.trails = trails
        renderTrails()
    }

    /** The receiver as a dot on the ground, with range rings at [ringsKm] around it. */
    fun setReceiver(location: GeoPoint?, ringsKm: List<Double>) {
        groundLayer.clearRenderables()
        if (location != null) {
            for (radiusKm in ringsKm) {
                val ring = (0..RING_SEGMENTS).map {
                    groundPosition(location.destination(radiusKm, it * 360.0 / RING_SEGMENTS))
                }
                groundLayer.addRenderable(groundPath(ring, ringAttributes))
            }
            groundLayer.addRenderable(
                Placemark.createWithColorAndSize(
                    groundPosition(location), receiverColor, RECEIVER_SIZE_PX
                ).apply { altitudeMode = AltitudeMode.CLAMP_TO_GROUND }
            )
            // The first time the receiver is known, look at where it is.
            if (!cameraPlaced) {
                cameraPlaced = true
                lookAt(location)
            }
        }
        view.requestRedraw()
    }

    /** Turns the globe so that [point] is in the centre, keeping distance and angle. */
    fun lookAt(point: GeoPoint) {
        readCamera()
        lookAt.position.set(Angle.fromDegrees(point.lat), Angle.fromDegrees(point.lon), 0.0)
        applyCamera()
    }

    /** Moves the eye nearer to (factor below 1) or further from what it looks at. */
    fun zoom(factor: Double) {
        readCamera()
        lookAt.range = (lookAt.range * factor).coerceIn(MIN_RANGE_M, MAX_RANGE_M)
        applyCamera()
    }

    /** Takes over what the user's gestures did to the camera since it was last set. */
    private fun readCamera() {
        // Before the first frame there is no terrain to find the looked-at point on.
        if (!view.engine.viewport.isEmpty) view.engine.cameraAsLookAt(lookAt)
    }

    private fun applyCamera() {
        view.engine.cameraFromLookAt(lookAt)
        view.requestRedraw()
    }

    private fun renderAircraft() {
        val shown = HashSet<String>()
        for (plane in aircraft) {
            val position = plane.position ?: continue
            shown += plane.id
            val marker = markers.getOrPut(plane.id) {
                newMarker().also {
                    aircraftLayer.addRenderable(it)
                    markerIds[it] = plane.id
                }
            }
            val altitudeM = if (plane.onGround) 0.0 else (plane.altitudeFt ?: 0) * METRES_PER_FOOT
            marker.position =
                Position.fromDegrees(position.lat, position.lon, altitudeM * altitudeScale)
            marker.imageRotation = Angle.fromDegrees((plane.headingDeg ?: 0).toDouble())
            marker.label = label(plane)
            marker.isHighlighted = plane.id == selectedId
        }
        val gone = markers.keys.filter { it !in shown }
        for (id in gone) {
            markers.remove(id)?.let {
                aircraftLayer.removeRenderable(it)
                markerIds.remove(it)
            }
        }
        view.requestRedraw()
    }

    /** Callsign and the altitude the aircraft reports. */
    private fun label(plane: Aircraft): String {
        val context = view.context
        val altitude = when {
            plane.onGround -> context.getString(R.string.aircraft_on_ground)
            plane.altitudeFt != null -> context.getString(R.string.aircraft_altitude, plane.altitudeFt)
            else -> null
        }
        return listOfNotNull(plane.title(), altitude).joinToString("  ")
    }

    private fun newMarker() = Placemark(Position(), markerAttributes).apply {
        altitudeMode = AltitudeMode.ABSOLUTE
        highlightAttributes = selectedAttributes
        // The silhouette lies flat, like the aircraft, and points where the aircraft flies.
        imageRotationReference = OrientationMode.RELATIVE_TO_GLOBE
        imageTiltReference = OrientationMode.RELATIVE_TO_GLOBE
    }

    private fun renderTrails() {
        trailLayer.clearRenderables()
        for ((id, points) in trails) {
            if (points.size < 2) continue
            val attributes = if (id == selectedId) selectedTrailAttributes else trailAttributes
            trailLayer.addRenderable(groundPath(points.map(::groundPosition), attributes))
        }
        view.requestRedraw()
    }

    private fun groundPosition(point: GeoPoint) = Position.fromDegrees(point.lat, point.lon, 0.0)

    private fun groundPath(positions: List<Position>, attributes: ShapeAttributes) =
        Path(positions, attributes).apply {
            altitudeMode = AltitudeMode.CLAMP_TO_GROUND
            isFollowTerrain = true
        }

    private fun markerAttributes(context: Context, @ColorRes tint: Int) = PlacemarkAttributes().apply {
        imageSource = ImageSource.fromBitmap(markerBitmap(context, tint))
        // The line from the aircraft down to the ground shows how high it is.
        isDrawLeader = true
        leaderAttributes = lineAttributes(LEADER_COLOR, 1.5f)
    }

    /** The silhouette in a bright colour with a dark edge, so it stands out on the pale map. */
    private fun markerBitmap(context: Context, @ColorRes tint: Int): Bitmap {
        val density = context.resources.displayMetrics.density
        val size = (MARKER_SIZE_DP * density).toInt()
        val edge = (MARKER_EDGE_DP * density).toInt().coerceAtLeast(1)
        val drawable = AppCompatResources.getDrawable(context, R.drawable.ic_plane)!!.mutate()
        val bitmap = Bitmap.createBitmap(size + 2 * edge, size + 2 * edge, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setTint(ContextCompat.getColor(context, R.color.globe_marker_edge))
        val dark = drawable.toBitmap(size, size)
        for (dx in -1..1) for (dy in -1..1) {
            if (dx != 0 || dy != 0) {
                canvas.drawBitmap(dark, (edge + dx * edge).toFloat(), (edge + dy * edge).toFloat(), null)
            }
        }
        drawable.setTint(ContextCompat.getColor(context, tint))
        canvas.drawBitmap(drawable.toBitmap(size, size), edge.toFloat(), edge.toFloat(), null)
        return bitmap
    }

    private fun lineAttributes(@ColorInt argb: Int, width: Float) = ShapeAttributes().apply {
        isDrawInterior = false
        outlineColor = color(argb)
        outlineWidth = width
    }

    private fun color(@ColorInt argb: Int) = Color(
        (argb shr 16 and 0xFF) / 255f, (argb shr 8 and 0xFF) / 255f, (argb and 0xFF) / 255f,
        (argb ushr 24) / 255f,
    )

    fun onResume() = view.onResume()

    fun onPause() = view.onPause()

    fun destroy() {
        destroyed = true
        view.selectDragDetector.callback = null
        streetMap?.let {
            view.engine.layers.removeLayer(it)
            it.close()
        }
        streetMap = null
    }

    /**
     * The library's street map colours, made paler, on a near-white ground: the map is only
     * there to show where things are, and the aircraft have to stand out against it.
     */
    private object PaleMapStyle : MvtStyle {
        // The library hands out the same few attribute objects again and again.
        private val pale = Collections.synchronizedMap(IdentityHashMap<ShapeAttributes, ShapeAttributes>())

        override val backgroundColor = Color(0.97f, 0.97f, 0.95f, 1f)

        override fun styleFor(
            layerName: String, geometryType: MvtGeometryType, properties: Map<String, Any?>,
        ): ShapeAttributes? {
            val original = DefaultMvtStyle.styleFor(layerName, geometryType, properties) ?: return null
            return pale.getOrPut(original) {
                ShapeAttributes(original).apply {
                    interiorColor = paler(interiorColor)
                    outlineColor = paler(outlineColor)
                }
            }
        }

        override fun zOrderFor(
            layerName: String, geometryType: MvtGeometryType, properties: Map<String, Any?>,
        ) = DefaultMvtStyle.zOrderFor(layerName, geometryType, properties)

        private fun paler(color: Color) = Color(
            color.red + (1f - color.red) * PALENESS,
            color.green + (1f - color.green) * PALENESS,
            color.blue + (1f - color.blue) * PALENESS,
            color.alpha,
        )

        /** How far each colour is moved towards white: 0 leaves it, 1 makes it white. */
        private const val PALENESS = 0.25f
    }

    private companion object {
        const val TAG = "AircraftGlobe"

        // Dark lines, to be seen on the pale map.
        const val RING_COLOR = 0x99455A64.toInt()
        const val LEADER_COLOR = 0xCC1F2A44.toInt()

        /** Lists the address of OpenFreeMap's current vector tiles, which changes weekly. */
        const val TILE_INDEX_URL = "https://tiles.openfreemap.org/planet"
        const val USER_AGENT = "zlpRTL"

        // Towns and main roads; finer detail is of no use from the height aircraft are seen at.
        const val STREET_MAP_MAX_ZOOM = 10

        val DEFAULT_CENTER = GeoPoint(35.68, 139.76)
        const val DEFAULT_RANGE_M = 450_000.0
        const val DEFAULT_TILT_DEG = 55.0
        const val MIN_RANGE_M = 20_000.0
        const val MAX_RANGE_M = 20_000_000.0

        const val METRES_PER_FOOT = 0.3048
        const val MARKER_SIZE_DP = 40
        const val MARKER_EDGE_DP = 1.5f
        const val RECEIVER_SIZE_PX = 18
        const val RING_SEGMENTS = 72
    }
}
