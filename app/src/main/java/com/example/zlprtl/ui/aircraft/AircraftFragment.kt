package com.example.zlprtl.ui.aircraft

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ColorRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.zlprtl.R
import com.example.zlprtl.databinding.FragmentAircraftBinding
import com.example.zlprtl.databinding.ItemAircraftBinding
import com.example.zlprtl.databinding.ItemDetailRowBinding
import com.example.zlprtl.sdr.AdsbReceiver
import com.example.zlprtl.sdr.Aircraft
import com.example.zlprtl.sdr.GeoPoint
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource

/**
 * The ADS-B feature: a map of the aircraft heard on 1090 MHz in the centre and the list of
 * received aircraft, with the receiver controls, on the right.
 */
class AircraftFragment : Fragment() {

    private var _binding: FragmentAircraftBinding? = null

    // This property is only valid between onCreateView and
    // onDestroyView.
    private val binding get() = _binding!!

    private lateinit var viewModel: AircraftViewModel

    private var map: MapLibreMap? = null
    private var aircraftSource: GeoJsonSource? = null
    private var trailSource: GeoJsonSource? = null
    private var receiverSource: GeoJsonSource? = null
    private var usingFallbackStyle = false

    private var aircraft: List<Aircraft> = emptyList()
    private var selectedIcao: String? = null
    private var gainSteps: List<Int> = emptyList()
    private var trails: Map<String, List<GeoPoint>> = emptyMap()
    private var receiverLocation: GeoPoint? = null

    private val locationPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.any { it }) {
            locateReceiver()
        } else {
            Toast.makeText(requireContext(), R.string.location_denied, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        // Must be initialised before the MapView is inflated.
        MapLibre.getInstance(requireContext())

        viewModel = ViewModelProvider(this).get(AircraftViewModel::class.java)
        _binding = FragmentAircraftBinding.inflate(inflater, container, false)
        val root: View = binding.root

        setUpMap(savedInstanceState)
        setUpGainControls()

        viewModel.trails.observe(viewLifecycleOwner) {
            trails = it
            renderTrailsOnMap()
        }
        viewModel.receiverLocation.observe(viewLifecycleOwner) {
            receiverLocation = it
            renderReceiverOnMap()
        }
        // First launch: find out where the receiver is, for distances and range rings.
        if (savedInstanceState == null && viewModel.receiverLocation.value == null) {
            requestReceiverLocation()
        }

        val adapter = AircraftAdapter(::onAircraftClicked)
        binding.recyclerviewAircraft.adapter = adapter
        binding.recyclerviewAircraft.itemAnimator = null

        viewModel.aircraft.observe(viewLifecycleOwner) {
            aircraft = it
            adapter.submitList(it)
            binding.emptyView.isVisible = it.isEmpty()
            renderAircraftOnMap()
            renderDetails()
        }
        viewModel.selectedIcao.observe(viewLifecycleOwner) {
            selectedIcao = it
            adapter.selectedIcao = it
            renderAircraftOnMap()
            renderTrailsOnMap()
            renderDetails()
        }
        binding.buttonCloseDetails.setOnClickListener { viewModel.select(null) }
        viewModel.stats.observe(viewLifecycleOwner) {
            binding.textStats.text =
                getString(
                    R.string.stats_format, aircraft.size, it.frames, it.framesPerSecond, it.megabytes
                )
        }
        viewModel.status.observe(viewLifecycleOwner) { status ->
            binding.textStatus.text =
                listOf(getString(status.messageRes), status.detail).filter { it.isNotEmpty() }
                    .joinToString(" ")
            binding.buttonToggle.setText(
                if (status.running) R.string.action_stop else R.string.action_start
            )
            // Reception lives in this process, so keep the tablet awake while it runs.
            root.keepScreenOn = status.running
            binding.buttonToggle.setOnClickListener {
                if (status.running) AdsbReceiver.stop() else AdsbReceiver.start(requireContext())
            }
        }
        return root
    }

    private fun setUpMap(savedInstanceState: Bundle?) {
        binding.mapView.onCreate(savedInstanceState)
        binding.mapView.addOnDidFailLoadingMapListener {
            // No network for the base map: fall back to a blank one so aircraft still show.
            if (aircraftSource == null && !usingFallbackStyle) {
                usingFallbackStyle = true
                map?.setStyle(Style.Builder().fromJson(FALLBACK_STYLE_JSON)) { style ->
                    addMapLayers(style, withLabels = false)
                }
            }
        }
        binding.mapView.getMapAsync { mapLibreMap ->
            map = mapLibreMap
            if (savedInstanceState == null) {
                mapLibreMap.cameraPosition = CameraPosition.Builder()
                    .target(DEFAULT_CENTER)
                    .zoom(DEFAULT_ZOOM)
                    .build()
            }
            mapLibreMap.setStyle(Style.Builder().fromUri(MAP_STYLE_URL)) { style ->
                addMapLayers(style, withLabels = true)
            }
            mapLibreMap.addOnMapClickListener { point ->
                val screenPoint = mapLibreMap.projection.toScreenLocation(point)
                val tapped = mapLibreMap.queryRenderedFeatures(screenPoint, AIRCRAFT_LAYER_ID)
                    .firstOrNull()?.getStringProperty(PROPERTY_ICAO)
                if (tapped != null) viewModel.select(tapped)
                tapped != null
            }
            // Fallback when the tablet cannot locate itself: long-press where the antenna is.
            mapLibreMap.addOnMapLongClickListener { point ->
                AdsbReceiver.setReceiverLocation(
                    requireContext(), GeoPoint(point.latitude, point.longitude)
                )
                Toast.makeText(requireContext(), R.string.location_set_manually, Toast.LENGTH_SHORT)
                    .show()
                true
            }
        }
        binding.buttonLocate.setOnClickListener {
            receiverLocation?.let {
                map?.animateCamera(CameraUpdateFactory.newLatLng(LatLng(it.lat, it.lon)))
            }
            requestReceiverLocation()
        }
        binding.buttonZoomIn.setOnClickListener {
            map?.animateCamera(CameraUpdateFactory.zoomIn())
        }
        binding.buttonZoomOut.setOnClickListener {
            map?.animateCamera(CameraUpdateFactory.zoomOut())
        }
    }

    private fun setUpGainControls() {
        AdsbReceiver.loadSettings(requireContext())

        binding.checkboxAutoGain.setOnCheckedChangeListener { _, checked ->
            val current = viewModel.gain.value ?: return@setOnCheckedChangeListener
            AdsbReceiver.setGain(requireContext(), current.copy(auto = checked))
        }
        binding.sliderGain.addOnChangeListener { _, value, fromUser ->
            val current = viewModel.gain.value
            val step = gainSteps.getOrNull(value.toInt())
            if (fromUser && current != null && step != null) {
                AdsbReceiver.setGain(requireContext(), current.copy(tenthDb = step))
            }
        }
        viewModel.gainSteps.observe(viewLifecycleOwner) {
            gainSteps = it
            renderGain()
        }
        viewModel.gain.observe(viewLifecycleOwner) { renderGain() }
    }

    private fun renderGain() {
        val setting = viewModel.gain.value ?: return
        if (gainSteps.size < 2) return
        val index = gainSteps.indices.minBy { kotlin.math.abs(gainSteps[it] - setting.tenthDb) }

        // Keep the value inside the range while the range itself changes.
        binding.sliderGain.value = 0f
        binding.sliderGain.valueTo = (gainSteps.size - 1).toFloat()
        binding.sliderGain.value = index.toFloat()
        binding.sliderGain.isEnabled = !setting.auto
        binding.checkboxAutoGain.isChecked = setting.auto
        binding.textGain.text = if (setting.auto) {
            getString(R.string.gain_value_auto)
        } else {
            getString(R.string.gain_value, gainSteps[index] / 10.0)
        }
    }

    private fun requestReceiverLocation() {
        val context = requireContext()
        val granted = listOf(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION
        ).any {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (granted) {
            locateReceiver()
        } else {
            locationPermission.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    /** Uses the last known location straight away, then asks the system for a fresh one. */
    @SuppressLint("MissingPermission")
    private fun locateReceiver() {
        val context = requireContext()
        val manager = context.getSystemService(LocationManager::class.java)
        val providers = manager.getProviders(true)
        val last = providers.mapNotNull { manager.getLastKnownLocation(it) }.maxByOrNull { it.time }
        last?.let(::onReceiverLocated)

        val provider = listOf(
            LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER,
            LocationManager.GPS_PROVIDER
        ).firstOrNull { it in providers }
        if (provider == null) {
            if (last == null) {
                Toast.makeText(context, R.string.location_unavailable, Toast.LENGTH_LONG).show()
            }
            return
        }
        manager.getCurrentLocation(provider, null, ContextCompat.getMainExecutor(context)) {
            if (!isAdded) return@getCurrentLocation
            if (it != null) {
                onReceiverLocated(it)
            } else if (last == null) {
                Toast.makeText(context, R.string.location_unavailable, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun onReceiverLocated(location: Location) {
        val firstFix = receiverLocation == null
        val point = GeoPoint(location.latitude, location.longitude)
        AdsbReceiver.setReceiverLocation(requireContext(), point)
        if (firstFix) {
            map?.animateCamera(CameraUpdateFactory.newLatLng(LatLng(point.lat, point.lon)))
        }
    }

    private fun addMapLayers(style: Style, withLabels: Boolean) {
        // Bottom to top: range rings and receiver, trails, aircraft.
        val receiver = GeoJsonSource(RECEIVER_SOURCE_ID)
        style.addSource(receiver)
        style.addLayer(
            LineLayer(RANGE_RING_LAYER_ID, RECEIVER_SOURCE_ID).withProperties(
                PropertyFactory.lineColor(Color.DKGRAY),
                PropertyFactory.lineWidth(1f),
                PropertyFactory.lineOpacity(0.45f),
            ).withFilter(Expression.eq(Expression.geometryType(), Expression.literal("LineString")))
        )
        style.addLayer(
            CircleLayer(RECEIVER_LAYER_ID, RECEIVER_SOURCE_ID).withProperties(
                PropertyFactory.circleRadius(7f),
                PropertyFactory.circleColor(
                    ContextCompat.getColor(requireContext(), R.color.blue_600)
                ),
                PropertyFactory.circleStrokeColor(Color.WHITE),
                PropertyFactory.circleStrokeWidth(2.5f),
            ).withFilter(Expression.eq(Expression.geometryType(), Expression.literal("Point")))
        )
        receiverSource = receiver

        val trail = GeoJsonSource(TRAIL_SOURCE_ID)
        style.addSource(trail)
        style.addLayer(
            LineLayer(TRAIL_LAYER_ID, TRAIL_SOURCE_ID).withProperties(
                PropertyFactory.lineColor(
                    Expression.switchCase(
                        Expression.eq(Expression.get(PROPERTY_SELECTED), Expression.literal(true)),
                        Expression.color(
                            ContextCompat.getColor(requireContext(), R.color.aircraft_marker_selected)
                        ),
                        Expression.color(ContextCompat.getColor(requireContext(), R.color.blue_600)),
                    )
                ),
                PropertyFactory.lineWidth(
                    Expression.switchCase(
                        Expression.eq(Expression.get(PROPERTY_SELECTED), Expression.literal(true)),
                        Expression.literal(3.5f),
                        Expression.literal(2f),
                    )
                ),
                PropertyFactory.lineOpacity(0.8f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            )
        )
        trailSource = trail

        style.addImage(ICON_NORMAL, planeBitmap(R.color.aircraft_marker))
        style.addImage(ICON_SELECTED, planeBitmap(R.color.aircraft_marker_selected))

        val source = GeoJsonSource(AIRCRAFT_SOURCE_ID)
        style.addSource(source)

        val layer = SymbolLayer(AIRCRAFT_LAYER_ID, AIRCRAFT_SOURCE_ID).withProperties(
            PropertyFactory.iconImage(Expression.get(PROPERTY_ICON)),
            PropertyFactory.iconRotate(Expression.get(PROPERTY_HEADING)),
            PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true),
        )
        if (withLabels) {
            // Labels need the glyphs that come with the online style.
            layer.setProperties(
                PropertyFactory.textField(Expression.get(PROPERTY_LABEL)),
                PropertyFactory.textFont(arrayOf(LABEL_FONT)),
                PropertyFactory.textSize(12f),
                PropertyFactory.textAnchor(Property.TEXT_ANCHOR_TOP),
                PropertyFactory.textOffset(arrayOf(0f, 1.4f)),
                PropertyFactory.textOptional(true),
                PropertyFactory.textColor(Color.BLACK),
                PropertyFactory.textHaloColor(Color.WHITE),
                PropertyFactory.textHaloWidth(1.5f),
            )
        }
        style.addLayer(layer)

        aircraftSource = source
        renderReceiverOnMap()
        renderTrailsOnMap()
        renderAircraftOnMap()
    }

    private fun point(location: GeoPoint) = JSONArray().put(location.lon).put(location.lat)

    private fun feature(type: String, coordinates: JSONArray, properties: JSONObject = JSONObject()) =
        JSONObject()
            .put("type", "Feature")
            .put("geometry", JSONObject().put("type", type).put("coordinates", coordinates))
            .put("properties", properties)

    private fun featureCollection(features: JSONArray) =
        JSONObject().put("type", "FeatureCollection").put("features", features).toString()

    /** The receiver as a dot, with range rings every 50 km around it. */
    private fun renderReceiverOnMap() {
        val source = receiverSource ?: return
        val features = JSONArray()
        receiverLocation?.let { receiver ->
            features.put(feature("Point", point(receiver)))
            for (radiusKm in RANGE_RINGS_KM) {
                val ring = JSONArray()
                for (step in 0..RING_SEGMENTS) {
                    ring.put(point(receiver.destination(radiusKm, step * 360.0 / RING_SEGMENTS)))
                }
                features.put(feature("LineString", ring))
            }
        }
        source.setGeoJson(featureCollection(features))
    }

    /** The path each aircraft has flown since it was first heard. */
    private fun renderTrailsOnMap() {
        val source = trailSource ?: return
        val features = JSONArray()
        for ((icao, points) in trails) {
            if (points.size < 2) continue
            val line = JSONArray()
            points.forEach { line.put(point(it)) }
            features.put(
                feature(
                    "LineString", line, JSONObject().put(PROPERTY_SELECTED, icao == selectedIcao)
                )
            )
        }
        source.setGeoJson(featureCollection(features))
    }

    private fun planeBitmap(@ColorRes color: Int): Bitmap {
        val drawable = AppCompatResources.getDrawable(requireContext(), R.drawable.ic_plane)!!.mutate()
        drawable.setTint(ContextCompat.getColor(requireContext(), color))
        val size = (MARKER_SIZE_DP * resources.displayMetrics.density).toInt()
        return drawable.toBitmap(size, size)
    }

    /** Pushes every aircraft with a known position to the map as GeoJSON points. */
    private fun renderAircraftOnMap() {
        val source = aircraftSource ?: return
        val features = JSONArray()
        for (a in aircraft) {
            if (a.lat == null || a.lon == null) continue
            features.put(
                JSONObject()
                    .put("type", "Feature")
                    .put(
                        "geometry",
                        JSONObject().put("type", "Point")
                            .put("coordinates", JSONArray().put(a.lon).put(a.lat))
                    )
                    .put(
                        "properties",
                        JSONObject()
                            .put(PROPERTY_ICAO, a.icao)
                            .put(PROPERTY_LABEL, a.displayName())
                            .put(PROPERTY_HEADING, a.headingDeg ?: 0)
                            .put(
                                PROPERTY_ICON,
                                if (a.icao == selectedIcao) ICON_SELECTED else ICON_NORMAL
                            )
                    )
            )
        }
        source.setGeoJson(
            JSONObject().put("type", "FeatureCollection").put("features", features).toString()
        )
    }

    /** Shows what is known about the selected aircraft: database facts first, then live data. */
    private fun renderDetails() {
        val selected = aircraft.firstOrNull { it.icao == selectedIcao }
        binding.detailsPanel.isVisible = selected != null
        if (selected == null) return

        val info = selected.info
        binding.textDetailTitle.text = selected.displayName()
        binding.textDetailSubtitle.text = when {
            info == null -> getString(R.string.aircraft_not_in_database)
            info.typeDescription.isNotEmpty() -> info.typeDescription
            else -> info.typeCode
        }
        binding.textDetailSubtitle.isVisible = binding.textDetailSubtitle.text.isNotEmpty()

        val type = info?.let {
            when {
                it.typeCode.isEmpty() -> it.typeDescription
                it.typeDescription.isEmpty() -> it.typeCode
                else -> getString(R.string.aircraft_type, it.typeCode, it.typeDescription)
            }
        }
        val rows = listOf(
            R.string.detail_icao to selected.icao,
            R.string.detail_callsign to selected.callsign,
            R.string.detail_registration to info?.registration,
            R.string.detail_type to type,
            R.string.detail_owner to info?.owner,
            R.string.detail_year to info?.year,
            R.string.detail_category to
                getString(R.string.aircraft_military).takeIf { info?.military == true },
            R.string.detail_squawk to selected.squawk,
            R.string.detail_emergency to resources.getStringArray(R.array.emergency_states)
                .getOrNull(selected.emergency).takeIf { selected.emergency != 0 },
            R.string.detail_state to
                getString(R.string.aircraft_on_ground).takeIf { selected.onGround },
            R.string.detail_distance to selected.distanceKm?.let {
                getString(R.string.aircraft_distance_bearing, it, selected.bearingDeg ?: 0)
            },
            R.string.detail_altitude to
                selected.altitudeFt?.takeIf { !selected.onGround }
                    ?.let { getString(R.string.aircraft_altitude, it) },
            (if (selected.speedIsAirspeed) R.string.detail_airspeed else R.string.detail_speed) to
                selected.speedKt?.let { getString(R.string.aircraft_speed, it) },
            R.string.detail_heading to
                selected.headingDeg?.let { getString(R.string.aircraft_heading, it) },
            R.string.detail_vertical_rate to
                selected.verticalRateFpm?.let { getString(R.string.aircraft_vertical_rate, it) },
            R.string.detail_position to if (selected.lat != null && selected.lon != null) {
                getString(R.string.aircraft_position, selected.lat, selected.lon)
            } else {
                getString(R.string.aircraft_no_position)
            },
            R.string.detail_messages to selected.messages.toString(),
            R.string.detail_seen to getString(R.string.aircraft_seen, selected.ageMs / 1000),
        ).filter { !it.second.isNullOrEmpty() }

        // Reuse the row views: this runs every second while an aircraft is selected.
        val container = binding.detailsRows
        while (container.childCount > rows.size) container.removeViewAt(container.childCount - 1)
        while (container.childCount < rows.size) {
            ItemDetailRowBinding.inflate(layoutInflater, container, true)
        }
        rows.forEachIndexed { index, (label, value) ->
            val row = ItemDetailRowBinding.bind(container.getChildAt(index))
            row.textLabel.setText(label)
            if (row.textValue.text.toString() != value) row.textValue.text = value
        }
    }

    private fun onAircraftClicked(clicked: Aircraft) {
        viewModel.select(clicked.icao)
        if (clicked.lat == null || clicked.lon == null) {
            Toast.makeText(
                requireContext(),
                getString(
                    R.string.aircraft_no_position_yet, clicked.displayName()
                ),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val map = map ?: return
        val zoom = maxOf(map.cameraPosition.zoom, FOCUS_MIN_ZOOM)
        map.animateCamera(
            CameraUpdateFactory.newLatLngZoom(LatLng(clicked.lat, clicked.lon), zoom)
        )
    }

    override fun onStart() {
        super.onStart()
        binding.mapView.onStart()
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
    }

    override fun onPause() {
        binding.mapView.onPause()
        super.onPause()
    }

    override fun onStop() {
        binding.mapView.onStop()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        _binding?.mapView?.onSaveInstanceState(outState)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        _binding?.mapView?.onLowMemory()
    }

    override fun onDestroyView() {
        aircraftSource = null
        trailSource = null
        receiverSource = null
        map = null
        usingFallbackStyle = false
        binding.mapView.onDestroy()
        super.onDestroyView()
        _binding = null
    }

    class AircraftAdapter(private val onClick: (Aircraft) -> Unit) :
        ListAdapter<Aircraft, AircraftViewHolder>(object : DiffUtil.ItemCallback<Aircraft>() {

            override fun areItemsTheSame(oldItem: Aircraft, newItem: Aircraft): Boolean =
                oldItem.icao == newItem.icao

            override fun areContentsTheSame(oldItem: Aircraft, newItem: Aircraft): Boolean =
                oldItem == newItem
        }) {

        var selectedIcao: String? = null
            set(value) {
                if (field == value) return
                val previous = field
                field = value
                currentList.forEachIndexed { index, aircraft ->
                    if (aircraft.icao == previous || aircraft.icao == value) {
                        notifyItemChanged(index)
                    }
                }
            }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AircraftViewHolder {
            val binding =
                ItemAircraftBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return AircraftViewHolder(binding, onClick)
        }

        override fun onBindViewHolder(holder: AircraftViewHolder, position: Int) {
            val aircraft = getItem(position)
            holder.bind(aircraft, aircraft.icao == selectedIcao)
        }
    }

    class AircraftViewHolder(
        private val binding: ItemAircraftBinding,
        private val onClick: (Aircraft) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(aircraft: Aircraft, selected: Boolean) {
            val context = binding.root.context
            binding.textCallsign.text = aircraft.displayName()
            binding.textIcao.text = aircraft.icao
            binding.textDetails.text = listOfNotNull(
                (context.getString(R.string.aircraft_emergency) + " " + aircraft.squawk.orEmpty())
                    .trim().takeIf { aircraft.isEmergency },
                aircraft.info?.typeCode?.takeIf { it.isNotEmpty() },
                if (aircraft.onGround) {
                    context.getString(R.string.aircraft_on_ground)
                } else {
                    aircraft.altitudeFt?.let { context.getString(R.string.aircraft_altitude, it) }
                },
                aircraft.distanceKm?.let { context.getString(R.string.aircraft_distance, it) },
                aircraft.speedKt?.let { context.getString(R.string.aircraft_speed, it) },
                aircraft.headingDeg?.let { context.getString(R.string.aircraft_heading, it) },
                context.getString(R.string.aircraft_no_position)
                    .takeIf { aircraft.lat == null || aircraft.lon == null },
            ).joinToString(" · ")
            binding.root.isActivated = selected
            binding.root.setOnClickListener { onClick(aircraft) }
        }
    }

    private companion object {
        /** Callsign if the aircraft has sent one, else its registration, else the ICAO address. */
        fun Aircraft.displayName(): String =
            callsign.ifEmpty { info?.registration.orEmpty() }.ifEmpty { icao }

        /** Free OpenStreetMap vector style that needs no API key. */
        const val MAP_STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"
        const val LABEL_FONT = "Noto Sans Regular"
        const val FALLBACK_STYLE_JSON =
            """{"version":8,"sources":{},"layers":[{"id":"background","type":"background","paint":{"background-color":"#DCE6EC"}}]}"""

        val DEFAULT_CENTER = LatLng(35.68, 139.76)
        const val DEFAULT_ZOOM = 7.5
        const val FOCUS_MIN_ZOOM = 9.0
        const val MARKER_SIZE_DP = 32

        const val AIRCRAFT_SOURCE_ID = "aircraft"
        const val AIRCRAFT_LAYER_ID = "aircraft-layer"
        const val ICON_NORMAL = "plane"
        const val ICON_SELECTED = "plane-selected"
        const val PROPERTY_ICAO = "icao"
        const val PROPERTY_LABEL = "label"
        const val PROPERTY_HEADING = "heading"
        const val PROPERTY_ICON = "icon"
        const val PROPERTY_SELECTED = "selected"

        const val RECEIVER_SOURCE_ID = "receiver"
        const val RECEIVER_LAYER_ID = "receiver-layer"
        const val RANGE_RING_LAYER_ID = "range-ring-layer"
        const val TRAIL_SOURCE_ID = "trails"
        const val TRAIL_LAYER_ID = "trail-layer"
        val RANGE_RINGS_KM = listOf(50.0, 100.0, 150.0, 200.0)
        const val RING_SEGMENTS = 72
    }
}
