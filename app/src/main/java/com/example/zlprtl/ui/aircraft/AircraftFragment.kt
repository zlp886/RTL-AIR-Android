package com.example.zlprtl.ui.aircraft

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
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
import com.example.zlprtl.sdr.Aircraft
import com.example.zlprtl.sdr.AprsFrequency
import com.example.zlprtl.sdr.AprsStation
import com.example.zlprtl.sdr.GeoPoint
import com.example.zlprtl.sdr.ReceiveMode
import com.example.zlprtl.sdr.SdrReceiver
import com.example.zlprtl.sdr.Target
import com.example.zlprtl.sdr.Vessel
import java.util.Locale
import kotlin.math.roundToInt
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
 * The receiver screen shared by all receive modes: a map of what was heard in the centre and
 * the list of it, with the receiver controls, on the right. Depending on the mode it shows
 * aircraft (ADS-B), vessels (AIS) or amateur radio stations (APRS).
 */
class AircraftFragment : Fragment() {

    private var _binding: FragmentAircraftBinding? = null

    // This property is only valid between onCreateView and
    // onDestroyView.
    private val binding get() = _binding!!

    private lateinit var viewModel: AircraftViewModel

    private var map: MapLibreMap? = null
    private var targetSource: GeoJsonSource? = null
    private var trailSource: GeoJsonSource? = null
    private var receiverSource: GeoJsonSource? = null
    private var usingFallbackStyle = false

    // The 3D globe exists only while it is switched on; it holds a lot of graphics memory.
    private var globe: AircraftGlobe? = null

    private var mode = ReceiveMode.ADSB
    private var targets: List<Target> = emptyList()
    private var selectedId: String? = null
    private var gainSteps: List<Int> = emptyList()
    private var trails: Map<String, List<GeoPoint>> = emptyMap()
    private var receiverLocation: GeoPoint? = null

    // The user asked where they are: the location found next moves the map there.
    private var centreOnNextLocation = false
    private var shownPhotoUrl: String? = null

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
        setUpFrequencyControl()
        setUpOnlineControl()
        setUpGlobe()

        viewModel.trails.observe(viewLifecycleOwner) {
            trails = it
            renderTrailsOnMap()
            globe?.setTrails(it)
        }
        viewModel.receiverLocation.observe(viewLifecycleOwner) {
            receiverLocation = it
            renderReceiverOnMap()
        }
        // First launch: find out where the receiver is, for distances and range rings.
        if (savedInstanceState == null && viewModel.receiverLocation.value == null) {
            requestReceiverLocation()
        }

        val adapter = TargetAdapter(::onTargetClicked)
        binding.recyclerviewAircraft.adapter = adapter
        binding.recyclerviewAircraft.itemAnimator = null

        viewModel.mode.observe(viewLifecycleOwner) {
            if (it != mode) viewModel.select(null)
            mode = it
            renderMode()
        }
        viewModel.targets.observe(viewLifecycleOwner) {
            targets = it
            adapter.submitList(it)
            binding.emptyView.isVisible = it.isEmpty()
            renderTargetsOnMap()
            globe?.setAircraft(it.filterIsInstance<Aircraft>())
            renderDetails()
            renderStats()
        }
        viewModel.selectedId.observe(viewLifecycleOwner) {
            selectedId = it
            adapter.selectedId = it
            renderTargetsOnMap()
            renderTrailsOnMap()
            globe?.setSelected(it)
            renderDetails()
        }
        binding.buttonCloseDetails.setOnClickListener { viewModel.select(null) }
        viewModel.stats.observe(viewLifecycleOwner) { renderStats() }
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
                if (status.running) {
                    SdrReceiver.stop(requireContext())
                } else {
                    SdrReceiver.start(requireContext())
                }
            }
        }
        return root
    }

    private fun setUpMap(savedInstanceState: Bundle?) {
        binding.mapView.onCreate(savedInstanceState)
        binding.mapView.addOnDidFailLoadingMapListener {
            // No network for the base map: fall back to a blank one so targets still show.
            if (targetSource == null && !usingFallbackStyle) {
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
                val tapped = mapLibreMap.queryRenderedFeatures(screenPoint, TARGET_LAYER_ID)
                    .firstOrNull()?.getStringProperty(PROPERTY_ID)
                if (tapped != null) viewModel.select(tapped)
                tapped != null
            }
            // Fallback when the tablet cannot locate itself: long-press where the antenna is.
            mapLibreMap.addOnMapLongClickListener { point ->
                placeReceiver(GeoPoint(point.latitude, point.longitude))
                true
            }
        }
        binding.buttonLocate.setOnClickListener {
            receiverLocation?.let {
                map?.animateCamera(CameraUpdateFactory.newLatLng(LatLng(it.lat, it.lon)))
                globe?.lookAt(it)
            }
            centreOnNextLocation = true
            requestReceiverLocation()
        }
        binding.buttonZoomIn.setOnClickListener {
            globe?.zoom(GLOBE_ZOOM_STEP) ?: map?.animateCamera(CameraUpdateFactory.zoomIn())
        }
        binding.buttonZoomOut.setOnClickListener {
            globe?.zoom(1 / GLOBE_ZOOM_STEP) ?: map?.animateCamera(CameraUpdateFactory.zoomOut())
        }
    }

    /** The user pointed at where the antenna is, on the map or on the globe. */
    private fun placeReceiver(point: GeoPoint) {
        SdrReceiver.setReceiverLocation(requireContext(), point)
        Toast.makeText(requireContext(), R.string.location_set_manually, Toast.LENGTH_SHORT).show()
    }

    /**
     * ADS-B can show the aircraft on a 3D globe, each at the altitude it reports, instead
     * of on the flat map.
     */
    private fun setUpGlobe() {
        binding.buttonGlobe.setOnClickListener {
            viewModel.showGlobe(viewModel.globeShown.value != true)
        }
        binding.buttonAltitudeScale.setOnClickListener {
            viewModel.nextAltitudeScale()
            val scale = viewModel.altitudeScale.value ?: 1
            val message = if (scale == 1) {
                getString(R.string.globe_altitude_scale_true)
            } else {
                getString(R.string.globe_altitude_scale_notice, scale)
            }
            Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
        }
        viewModel.globeShown.observe(viewLifecycleOwner) { renderMapKind() }
        viewModel.altitudeScale.observe(viewLifecycleOwner) {
            binding.buttonAltitudeScale.text = getString(R.string.globe_altitude_scale, it)
            globe?.altitudeScale = it
        }
    }

    /** Shows the flat map or the globe. Only aircraft have an altitude to show on a globe. */
    private fun renderMapKind() {
        val available = mode == ReceiveMode.ADSB
        val show = available && viewModel.globeShown.value == true
        binding.buttonGlobe.isVisible = available
        binding.buttonGlobe.setText(if (show) R.string.globe_show_2d else R.string.globe_show_3d)
        binding.buttonAltitudeScale.isVisible = show
        binding.globeContainer.isVisible = show
        binding.mapView.isVisible = !show
        if (!show) {
            removeGlobe()
        } else if (globe == null) {
            globe = AircraftGlobe(
                requireContext(), onSelect = { viewModel.select(it) }, onReceiverPlaced = ::placeReceiver
            ).also {
                binding.globeContainer.addView(it.view)
                it.altitudeScale = viewModel.altitudeScale.value ?: 1
                it.setReceiver(receiverLocation, ModeUi.of(mode).rangeRingsKm)
                it.setTrails(trails)
                it.setSelected(selectedId)
                it.setAircraft(targets.filterIsInstance<Aircraft>())
                if (isResumed) it.onResume()
            }
            // Opening the globe puts the place the tablet is at in the middle.
            centreOnNextLocation = true
            requestReceiverLocation()
        }
    }

    private fun removeGlobe() {
        val globe = globe ?: return
        this.globe = null
        globe.onPause()
        _binding?.globeContainer?.removeView(globe.view)
        globe.destroy()
    }

    private fun setUpGainControls() {
        SdrReceiver.loadSettings(requireContext())

        binding.checkboxAutoGain.setOnCheckedChangeListener { _, checked ->
            val current = viewModel.gain.value ?: return@setOnCheckedChangeListener
            SdrReceiver.setGain(requireContext(), current.copy(auto = checked))
        }
        binding.sliderGain.addOnChangeListener { _, value, fromUser ->
            val current = viewModel.gain.value
            val step = gainSteps.getOrNull(value.toInt())
            if (fromUser && current != null && step != null) {
                SdrReceiver.setGain(requireContext(), current.copy(tenthDb = step))
            }
        }
        viewModel.gainSteps.observe(viewLifecycleOwner) {
            gainSteps = it
            renderGain()
        }
        viewModel.gain.observe(viewLifecycleOwner) { renderGain() }
    }

    /**
     * APRS uses a different frequency in each region and two modem speeds, so the user picks
     * the frequency from a list or types it in, and switches the speed with a button.
     */
    private fun setUpFrequencyControl() {
        viewModel.aprsFrequencyHz.observe(viewLifecycleOwner) {
            binding.buttonFrequency.text = getString(R.string.aprs_frequency_value, formatMhz(it))
        }
        binding.buttonFrequency.setOnClickListener { showFrequencyChoices() }

        viewModel.aprsBaud.observe(viewLifecycleOwner) {
            binding.buttonBaud.text = getString(R.string.aprs_baud_value, it)
        }
        binding.buttonBaud.setOnClickListener {
            val rates = SdrReceiver.APRS_BAUD_RATES
            val next = rates[(rates.indexOf(viewModel.aprsBaud.value) + 1) % rates.size]
            SdrReceiver.setAprsBaud(requireContext(), next)
        }
    }

    /**
     * ADS-B can look up online what the aircraft do not transmit: airframe, photo and route.
     */
    private fun setUpOnlineControl() {
        viewModel.onlineEnabled.observe(viewLifecycleOwner) {
            binding.checkboxOnline.isChecked = it
        }
        binding.checkboxOnline.setOnCheckedChangeListener { _, checked ->
            if (checked == viewModel.onlineEnabled.value) return@setOnCheckedChangeListener
            SdrReceiver.setOnlineEnabled(requireContext(), checked)
            if (checked) {
                // Say what leaves the device.
                Toast.makeText(requireContext(), R.string.online_notice, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** The common frequencies, with manual entry as the last choice. */
    private fun showFrequencyChoices() {
        val presets = AprsFrequency.ALL
        val items = presets.map {
            getString(R.string.aprs_frequency_item, formatMhz(it.hz), getString(it.regionRes))
        } + getString(R.string.aprs_frequency_custom)
        // A frequency that was typed in matches no preset and selects the manual entry.
        val current = presets.indexOfFirst { it.hz == viewModel.aprsFrequencyHz.value }
            .let { if (it < 0) presets.size else it }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.action_aprs_frequency)
            .setSingleChoiceItems(items.toTypedArray(), current) { dialog, which ->
                dialog.dismiss()
                if (which < presets.size) {
                    SdrReceiver.setAprsFrequency(requireContext(), presets[which].hz)
                } else {
                    showFrequencyInput()
                }
            }
            .show()
    }

    private fun showFrequencyInput() {
        val context = requireContext()
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setHint(R.string.aprs_frequency_input_hint)
            setText(viewModel.aprsFrequencyHz.value?.let(::formatMhz).orEmpty())
            setSelectAllOnFocus(true)
        }
        val margin = resources.getDimensionPixelSize(R.dimen.pane_padding)
        val container = FrameLayout(context).apply {
            setPadding(margin, margin, margin, 0)
            addView(input)
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.aprs_frequency_input_title)
            .setView(container)
            .setPositiveButton(R.string.action_ok) { _, _ ->
                val range = SdrReceiver.TUNING_RANGE_HZ
                val hz = input.text.toString().trim().toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it < Int.MAX_VALUE / 1e6 }
                    ?.let { (it * 1e6).roundToInt() }
                if (hz != null && hz in range) {
                    SdrReceiver.setAprsFrequency(context, hz)
                } else {
                    Toast.makeText(
                        context,
                        getString(
                            R.string.aprs_frequency_invalid,
                            range.first / 1_000_000, range.last / 1_000_000
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
        input.requestFocus()
    }

    /** Megahertz with three decimals, or four when the frequency needs them. */
    private fun formatMhz(hz: Int): String =
        String.format(Locale.US, "%.4f", hz / 1e6).let { if (it.endsWith("0")) it.dropLast(1) else it }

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

    /** Adapts the parts of the screen that are worded or scaled differently in each mode. */
    private fun renderMode() {
        val ui = ModeUi.of(mode)
        binding.buttonFrequency.isVisible = mode == ReceiveMode.APRS
        binding.buttonBaud.isVisible = mode == ReceiveMode.APRS
        binding.checkboxOnline.isVisible = mode == ReceiveMode.ADSB
        binding.emptyIcon.setImageResource(ui.icon)
        // The aircraft silhouette points up; lay it on its side as if in level flight.
        binding.emptyIcon.rotation = if (mode == ReceiveMode.ADSB) 90f else 0f
        binding.emptyTitle.setText(ui.emptyTitle)
        binding.emptySubtitle.setText(ui.emptySubtitle)
        renderMapKind()
        renderReceiverOnMap()
        renderStats()
    }

    private fun renderStats() {
        val stats = viewModel.stats.value ?: return
        binding.textStats.text = getString(
            ModeUi.of(mode).stats, targets.size, stats.frames, stats.framesPerSecond, stats.megabytes
        )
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
        // Both the last known place and the fresh one move the map, if that was asked for.
        val centre = centreOnNextLocation
        centreOnNextLocation = false
        last?.let { onReceiverLocated(it, centre) }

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
                onReceiverLocated(it, centre)
            } else if (last == null) {
                Toast.makeText(context, R.string.location_unavailable, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun onReceiverLocated(location: Location, centreAsked: Boolean) {
        val centre = receiverLocation == null || centreAsked
        val point = GeoPoint(location.latitude, location.longitude)
        SdrReceiver.setReceiverLocation(requireContext(), point)
        if (centre) {
            map?.animateCamera(CameraUpdateFactory.newLatLng(LatLng(point.lat, point.lon)))
            globe?.lookAt(point)
        }
    }

    private fun addMapLayers(style: Style, withLabels: Boolean) {
        // Bottom to top: range rings and receiver, trails, targets.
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

        // One marker per kind of target, each in a normal and a selected colour.
        for (ui in ModeUi.entries) {
            style.addImage(ui.markerName(false), markerBitmap(ui.icon, R.color.aircraft_marker))
            style.addImage(
                ui.markerName(true), markerBitmap(ui.icon, R.color.aircraft_marker_selected)
            )
        }

        val source = GeoJsonSource(TARGET_SOURCE_ID)
        style.addSource(source)

        val layer = SymbolLayer(TARGET_LAYER_ID, TARGET_SOURCE_ID).withProperties(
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

        targetSource = source
        renderReceiverOnMap()
        renderTrailsOnMap()
        renderTargetsOnMap()
    }

    private fun point(location: GeoPoint) = JSONArray().put(location.lon).put(location.lat)

    private fun feature(type: String, coordinates: JSONArray, properties: JSONObject = JSONObject()) =
        JSONObject()
            .put("type", "Feature")
            .put("geometry", JSONObject().put("type", type).put("coordinates", coordinates))
            .put("properties", properties)

    private fun featureCollection(features: JSONArray) =
        JSONObject().put("type", "FeatureCollection").put("features", features).toString()

    /** The receiver as a dot, with range rings around it at distances that suit the mode. */
    private fun renderReceiverOnMap() {
        globe?.setReceiver(receiverLocation, ModeUi.of(mode).rangeRingsKm)
        val source = receiverSource ?: return
        val features = JSONArray()
        receiverLocation?.let { receiver ->
            features.put(feature("Point", point(receiver)))
            for (radiusKm in ModeUi.of(mode).rangeRingsKm) {
                val ring = JSONArray()
                for (step in 0..RING_SEGMENTS) {
                    ring.put(point(receiver.destination(radiusKm, step * 360.0 / RING_SEGMENTS)))
                }
                features.put(feature("LineString", ring))
            }
        }
        source.setGeoJson(featureCollection(features))
    }

    /** The path each target has travelled since it was first heard. */
    private fun renderTrailsOnMap() {
        val source = trailSource ?: return
        val features = JSONArray()
        for ((id, points) in trails) {
            if (points.size < 2) continue
            val line = JSONArray()
            points.forEach { line.put(point(it)) }
            features.put(
                feature("LineString", line, JSONObject().put(PROPERTY_SELECTED, id == selectedId))
            )
        }
        source.setGeoJson(featureCollection(features))
    }

    private fun markerBitmap(@DrawableRes icon: Int, @ColorRes color: Int): Bitmap {
        val drawable = AppCompatResources.getDrawable(requireContext(), icon)!!.mutate()
        drawable.setTint(ContextCompat.getColor(requireContext(), color))
        val size = (MARKER_SIZE_DP * resources.displayMetrics.density).toInt()
        return drawable.toBitmap(size, size)
    }

    /** Pushes every target with a known position to the map as GeoJSON points. */
    private fun renderTargetsOnMap() {
        val source = targetSource ?: return
        val features = JSONArray()
        for (target in targets) {
            val position = target.position ?: continue
            val ui = ModeUi.of(target)
            features.put(
                feature(
                    "Point",
                    point(position),
                    JSONObject()
                        .put(PROPERTY_ID, target.id)
                        .put(PROPERTY_LABEL, target.title())
                        .put(PROPERTY_HEADING, if (ui.rotates) target.headingDeg ?: 0 else 0)
                        .put(PROPERTY_ICON, ui.markerName(target.id == selectedId))
                )
            )
        }
        source.setGeoJson(featureCollection(features))
    }

    /** Shows what is known about the selected target: static facts first, then live data. */
    private fun renderDetails() {
        val selected = targets.firstOrNull { it.id == selectedId }
        binding.detailsPanel.isVisible = selected != null
        val aircraft = selected as? Aircraft
        renderPhoto(aircraft?.airframe?.let { it.thumbnailUrl ?: it.photoUrl })
        // The sources of the online lookup are credited wherever its answers are shown.
        binding.textOnlineCredit.isVisible = aircraft?.airframe != null || aircraft?.route != null
        if (selected == null) return

        binding.textDetailTitle.text = selected.title()
        binding.textDetailSubtitle.text = selected.detailSubtitle(requireContext())
        binding.textDetailSubtitle.isVisible = binding.textDetailSubtitle.text.isNotEmpty()

        val rows = selected.detailRows(requireContext())

        // Reuse the row views: this runs every second while a target is selected.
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

    /** Shows the photo at [url] in the details panel; null hides it. */
    private fun renderPhoto(url: String?) {
        if (url == shownPhotoUrl) return
        shownPhotoUrl = url
        binding.imagePhoto.isVisible = false
        binding.imagePhoto.setImageDrawable(null)
        if (url == null) return
        PhotoLoader.load(url) { photo ->
            // By now another aircraft may be selected, or the screen gone.
            val binding = _binding ?: return@load
            if (photo != null && url == shownPhotoUrl) {
                binding.imagePhoto.setImageBitmap(photo)
                binding.imagePhoto.isVisible = true
            }
        }
    }

    private fun onTargetClicked(clicked: Target) {
        viewModel.select(clicked.id)
        val position = clicked.position
        if (position == null) {
            Toast.makeText(
                requireContext(),
                getString(R.string.aircraft_no_position_yet, clicked.title()),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        globe?.lookAt(position)
        val map = map ?: return
        val zoom = maxOf(map.cameraPosition.zoom, FOCUS_MIN_ZOOM)
        map.animateCamera(
            CameraUpdateFactory.newLatLngZoom(LatLng(position.lat, position.lon), zoom)
        )
    }

    override fun onStart() {
        super.onStart()
        binding.mapView.onStart()
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
        globe?.onResume()
    }

    override fun onPause() {
        globe?.onPause()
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
        targetSource = null
        trailSource = null
        receiverSource = null
        map = null
        usingFallbackStyle = false
        shownPhotoUrl = null
        removeGlobe()
        binding.mapView.onDestroy()
        super.onDestroyView()
        _binding = null
    }

    /** What differs between the receive modes on this screen. */
    private enum class ModeUi(
        @DrawableRes val icon: Int,
        /** Whether the map marker has a direction and turns with the target's heading. */
        val rotates: Boolean,
        @StringRes val stats: Int,
        @StringRes val emptyTitle: Int,
        @StringRes val emptySubtitle: Int,
        val rangeRingsKm: List<Double>,
    ) {
        AIRCRAFT(
            R.drawable.ic_plane, true, R.string.stats_format,
            R.string.empty_title, R.string.empty_subtitle, listOf(50.0, 100.0, 150.0, 200.0),
        ),
        VESSEL(
            R.drawable.ic_ship, true, R.string.stats_format_ais,
            R.string.empty_title_ais, R.string.empty_subtitle_ais, listOf(10.0, 20.0, 40.0, 60.0),
        ),
        STATION(
            R.drawable.ic_station, false, R.string.stats_format_aprs,
            R.string.empty_title_aprs, R.string.empty_subtitle_aprs, listOf(10.0, 25.0, 50.0, 100.0),
        );

        /** Name of this kind's marker image in the map style. */
        fun markerName(selected: Boolean) = name.lowercase() + if (selected) "-selected" else ""

        companion object {
            fun of(mode: ReceiveMode) = when (mode) {
                ReceiveMode.ADSB -> AIRCRAFT
                ReceiveMode.AIS -> VESSEL
                ReceiveMode.APRS -> STATION
                // Voice and pictures have their own screens; this one is on its way out
                // when they are chosen.
                ReceiveMode.AIRBAND, ReceiveMode.SSTV -> AIRCRAFT
            }

            fun of(target: Target) = when (target) {
                is Aircraft -> AIRCRAFT
                is Vessel -> VESSEL
                is AprsStation -> STATION
            }
        }
    }

    class TargetAdapter(private val onClick: (Target) -> Unit) :
        ListAdapter<Target, TargetViewHolder>(object : DiffUtil.ItemCallback<Target>() {

            override fun areItemsTheSame(oldItem: Target, newItem: Target): Boolean =
                oldItem::class == newItem::class && oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: Target, newItem: Target): Boolean =
                oldItem == newItem
        }) {

        var selectedId: String? = null
            set(value) {
                if (field == value) return
                val previous = field
                field = value
                currentList.forEachIndexed { index, target ->
                    if (target.id == previous || target.id == value) {
                        notifyItemChanged(index)
                    }
                }
            }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TargetViewHolder {
            val binding =
                ItemAircraftBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return TargetViewHolder(binding, onClick)
        }

        override fun onBindViewHolder(holder: TargetViewHolder, position: Int) {
            val target = getItem(position)
            holder.bind(target, target.id == selectedId)
        }
    }

    class TargetViewHolder(
        private val binding: ItemAircraftBinding,
        private val onClick: (Target) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(target: Target, selected: Boolean) {
            binding.textCallsign.text = target.title()
            binding.textIcao.text = target.code()
            binding.textDetails.text = target.summary(binding.root.context)
            binding.root.isActivated = selected
            binding.root.setOnClickListener { onClick(target) }
        }
    }

    private companion object {
        /** Free OpenStreetMap vector style that needs no API key. */
        const val MAP_STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"
        const val LABEL_FONT = "Noto Sans Regular"
        const val FALLBACK_STYLE_JSON =
            """{"version":8,"sources":{},"layers":[{"id":"background","type":"background","paint":{"background-color":"#DCE6EC"}}]}"""

        val DEFAULT_CENTER = LatLng(35.68, 139.76)
        const val DEFAULT_ZOOM = 7.5
        const val FOCUS_MIN_ZOOM = 9.0
        const val MARKER_SIZE_DP = 32

        /** The zoom buttons bring the eye this much nearer to the globe, or further away. */
        const val GLOBE_ZOOM_STEP = 0.6

        const val TARGET_SOURCE_ID = "targets"
        const val TARGET_LAYER_ID = "target-layer"
        const val PROPERTY_ID = "id"
        const val PROPERTY_LABEL = "label"
        const val PROPERTY_HEADING = "heading"
        const val PROPERTY_ICON = "icon"
        const val PROPERTY_SELECTED = "selected"

        const val RECEIVER_SOURCE_ID = "receiver"
        const val RECEIVER_LAYER_ID = "receiver-layer"
        const val RANGE_RING_LAYER_ID = "range-ring-layer"
        const val TRAIL_SOURCE_ID = "trails"
        const val TRAIL_LAYER_ID = "trail-layer"
        const val RING_SEGMENTS = 72
    }
}
