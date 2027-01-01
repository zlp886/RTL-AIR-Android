package com.example.zlprtl.ui.iss

import android.graphics.Color
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import com.example.zlprtl.R
import com.example.zlprtl.databinding.FragmentIssBinding
import com.example.zlprtl.databinding.ItemAircraftBinding
import com.example.zlprtl.iss.IssTracker
import com.example.zlprtl.iss.Orbit
import com.example.zlprtl.iss.Pass
import com.example.zlprtl.sdr.GeoPoint
import com.example.zlprtl.sdr.SdrReceiver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.acos
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource

/**
 * Where the International Space Station is and when it next passes over the receiver.
 * It needs no dongle: the orbit is downloaded and everything else is worked out here.
 */
class IssFragment : Fragment() {

    private var _binding: FragmentIssBinding? = null

    // This property is only valid between onCreateView and
    // onDestroyView.
    private val binding get() = _binding!!

    private var map: MapLibreMap? = null
    private var source: GeoJsonSource? = null
    private var usingFallbackStyle = false

    private var state = IssTracker.State(null)
    private var observer: GeoPoint? = null
    private var passes: List<Pass> = emptyList()
    private var passesFor: Pair<Orbit, GeoPoint>? = null
    private val adapter = PassAdapter()

    // Moves the station and the countdown once a second.
    private val ticker = object : Runnable {
        override fun run() {
            renderNow()
            _binding?.root?.postDelayed(this, 1000)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        // Must be initialised before the MapView is inflated.
        MapLibre.getInstance(requireContext())
        _binding = FragmentIssBinding.inflate(inflater, container, false)

        setUpMap(savedInstanceState)
        binding.recyclerviewPasses.adapter = adapter
        binding.recyclerviewPasses.itemAnimator = null
        binding.buttonRefresh.setOnClickListener { IssTracker.refresh(requireContext(), force = true) }

        SdrReceiver.loadSettings(requireContext())
        SdrReceiver.receiverLocation.observe(viewLifecycleOwner) {
            observer = it
            renderNow()
        }
        IssTracker.state.observe(viewLifecycleOwner) {
            state = it
            renderNow()
        }
        return binding.root
    }

    private fun setUpMap(savedInstanceState: Bundle?) {
        binding.mapView.onCreate(savedInstanceState)
        binding.mapView.addOnDidFailLoadingMapListener {
            // No network for the base map: fall back to a blank one.
            if (source == null && !usingFallbackStyle) {
                usingFallbackStyle = true
                map?.setStyle(Style.Builder().fromJson(FALLBACK_STYLE_JSON), ::addMapLayers)
            }
        }
        binding.mapView.getMapAsync { mapLibreMap ->
            map = mapLibreMap
            if (savedInstanceState == null) {
                val centre = SdrReceiver.receiverLocation.value
                mapLibreMap.cameraPosition = CameraPosition.Builder()
                    .target(centre?.let { LatLng(it.lat, it.lon) } ?: DEFAULT_CENTER)
                    .zoom(DEFAULT_ZOOM)
                    .build()
            }
            mapLibreMap.setStyle(Style.Builder().fromUri(MAP_STYLE_URL), ::addMapLayers)
            // Passes are worked out for the receiver's place: long-press to say where it is.
            mapLibreMap.addOnMapLongClickListener { point ->
                SdrReceiver.setReceiverLocation(
                    requireContext(), GeoPoint(point.latitude, point.longitude)
                )
                Toast.makeText(requireContext(), R.string.location_set_manually, Toast.LENGTH_SHORT)
                    .show()
                true
            }
        }
    }

    private fun addMapLayers(style: Style) {
        val geoJson = GeoJsonSource(SOURCE_ID)
        style.addSource(geoJson)
        val kind = { name: String -> Expression.eq(Expression.get(PROPERTY_KIND), Expression.literal(name)) }
        // Bottom to top: the area the station can be seen from, its path, receiver, station.
        style.addLayer(
            LineLayer("iss-footprint", SOURCE_ID).withProperties(
                PropertyFactory.lineColor(Color.DKGRAY),
                PropertyFactory.lineWidth(1f),
                PropertyFactory.lineOpacity(0.5f),
            ).withFilter(kind(KIND_FOOTPRINT))
        )
        style.addLayer(
            LineLayer("iss-track", SOURCE_ID).withProperties(
                PropertyFactory.lineColor(
                    ContextCompat.getColor(requireContext(), R.color.aircraft_marker_selected)
                ),
                PropertyFactory.lineWidth(2.5f),
                PropertyFactory.lineOpacity(0.8f),
            ).withFilter(kind(KIND_TRACK))
        )
        style.addLayer(
            CircleLayer("iss-receiver", SOURCE_ID).withProperties(
                PropertyFactory.circleRadius(6f),
                PropertyFactory.circleColor(ContextCompat.getColor(requireContext(), R.color.blue_600)),
                PropertyFactory.circleStrokeColor(Color.WHITE),
                PropertyFactory.circleStrokeWidth(2.5f),
            ).withFilter(kind(KIND_RECEIVER))
        )
        style.addLayer(
            CircleLayer("iss-station", SOURCE_ID).withProperties(
                PropertyFactory.circleRadius(9f),
                PropertyFactory.circleColor(
                    ContextCompat.getColor(requireContext(), R.color.aircraft_marker_selected)
                ),
                PropertyFactory.circleStrokeColor(Color.WHITE),
                PropertyFactory.circleStrokeWidth(3f),
            ).withFilter(kind(KIND_STATION))
        )
        source = geoJson
        renderNow()
    }

    /** Redraws everything that changes with time. */
    private fun renderNow() {
        val binding = _binding ?: return
        val now = System.currentTimeMillis()
        val orbit = state.orbit
        val observer = observer

        binding.textOrbit.text = orbitText(now)
        updatePasses(orbit, observer, now)
        binding.textEmpty.isVisible = passes.isEmpty()
        binding.textEmpty.setText(
            when {
                orbit == null -> R.string.iss_orbit_none
                observer == null -> R.string.iss_needs_location
                else -> R.string.iss_no_passes
            }
        )

        if (orbit == null) {
            binding.textHeadline.setText(R.string.iss_headline_none)
            binding.textNow.text = ""
            source?.setGeoJson(featureCollection(JSONArray()))
            return
        }

        val below = orbit.subPoint(now)
        val lines = ArrayList<String>()
        lines += getString(
            R.string.iss_now_position, below.position.lat, below.position.lon, below.altitudeKm
        )
        if (observer != null) {
            val look = orbit.look(observer, now)
            if (look.elevationDeg > 0) {
                lines += getString(
                    R.string.iss_now_look, look.elevationDeg, look.azimuthDeg,
                    direction(look.azimuthDeg), look.rangeKm
                )
                val uhf = look.dopplerHz(UHF_HZ)
                val vhf = look.dopplerHz(VHF_HZ)
                lines += getString(
                    R.string.iss_now_doppler,
                    (UHF_HZ + uhf) / 1e6, uhf / 1000, (VHF_HZ + vhf) / 1e6, vhf / 1000
                )
            } else {
                lines += getString(R.string.iss_now_below, look.elevationDeg, look.rangeKm)
            }
        }
        binding.textNow.text = lines.joinToString("\n")

        val current = passes.firstOrNull { it.endMs > now }
        binding.textHeadline.text = when {
            current == null -> getString(R.string.iss_headline_none)
            current.startMs <= now -> getString(
                R.string.iss_headline_overhead,
                DateUtils.formatElapsedTime((current.endMs - now) / 1000)
            )
            else -> getString(
                R.string.iss_headline_next,
                DateUtils.formatElapsedTime((current.startMs - now) / 1000)
            )
        }
        renderMap(orbit, observer, now)
    }

    private fun orbitText(now: Long): String {
        val orbit = state.orbit
        if (orbit == null) {
            return getString(if (state.loading) R.string.iss_orbit_loading else R.string.iss_orbit_none)
        }
        if (state.loading) return getString(R.string.iss_orbit_loading)
        val hours = ((now - orbit.epochMs) / 3600_000L).coerceAtLeast(0)
        val age = if (hours < 48) {
            getString(R.string.iss_orbit_age_hours, hours)
        } else {
            getString(R.string.iss_orbit_age_days, hours / 24)
        }
        return when {
            state.failed -> getString(R.string.iss_orbit_failed, age)
            hours > OLD_ORBIT_HOURS -> getString(R.string.iss_orbit_old, age)
            else -> age
        }
    }

    /** Works out the passes again when the orbit or the place changes, or one has ended. */
    private fun updatePasses(orbit: Orbit?, observer: GeoPoint?, now: Long) {
        if (orbit == null || observer == null) {
            if (passes.isNotEmpty()) {
                passes = emptyList()
                passesFor = null
                adapter.submit(passes, resources.getStringArray(R.array.compass_directions))
            }
            return
        }
        val key = orbit to observer
        val stale = passes.firstOrNull()?.let { it.endMs < now } ?: false
        if (key == passesFor && !stale) return
        passesFor = key
        passes = orbit.passes(observer, now, now + FORECAST_MS)
            .filter { it.maxElevationDeg >= MIN_PASS_ELEVATION_DEG }
        adapter.submit(passes, resources.getStringArray(R.array.compass_directions))
    }

    private fun direction(azimuthDeg: Double): String =
        resources.getStringArray(R.array.compass_directions)[((azimuthDeg + 22.5) / 45).toInt() % 8]

    private fun renderMap(orbit: Orbit, observer: GeoPoint?, now: Long) {
        val source = source ?: return
        val features = JSONArray()
        val below = orbit.subPoint(now)

        // The path from a little behind the station to one orbit ahead. A line that
        // crosses the edge of the map is cut there.
        var line = JSONArray()
        var previousLon: Double? = null
        var time = now - TRACK_BEHIND_MS
        while (time <= now + (orbit.periodMinutes * 60_000).toLong()) {
            val point = orbit.subPoint(time).position
            if (previousLon != null && kotlin.math.abs(point.lon - previousLon) > 180) {
                if (line.length() > 1) features.put(feature("LineString", line, KIND_TRACK))
                line = JSONArray()
            }
            line.put(point(point))
            previousLon = point.lon
            time += TRACK_STEP_MS
        }
        if (line.length() > 1) features.put(feature("LineString", line, KIND_TRACK))

        // The station is above the horizon for everyone inside this circle.
        val radiusKm = EARTH_RADIUS_KM * acos(EARTH_RADIUS_KM / (EARTH_RADIUS_KM + below.altitudeKm))
        var ring = JSONArray()
        previousLon = null
        for (step in 0..FOOTPRINT_SEGMENTS) {
            val point = below.position.destination(radiusKm, step * 360.0 / FOOTPRINT_SEGMENTS)
            val lon = ((point.lon + 540) % 360) - 180
            if (previousLon != null && kotlin.math.abs(lon - previousLon) > 180) {
                if (ring.length() > 1) features.put(feature("LineString", ring, KIND_FOOTPRINT))
                ring = JSONArray()
            }
            ring.put(JSONArray().put(lon).put(point.lat))
            previousLon = lon
        }
        if (ring.length() > 1) features.put(feature("LineString", ring, KIND_FOOTPRINT))

        observer?.let { features.put(feature("Point", point(it), KIND_RECEIVER)) }
        features.put(feature("Point", point(below.position), KIND_STATION))
        source.setGeoJson(featureCollection(features))
    }

    private fun point(location: GeoPoint) = JSONArray().put(location.lon).put(location.lat)

    private fun feature(type: String, coordinates: JSONArray, kind: String) = JSONObject()
        .put("type", "Feature")
        .put("geometry", JSONObject().put("type", type).put("coordinates", coordinates))
        .put("properties", JSONObject().put(PROPERTY_KIND, kind))

    private fun featureCollection(features: JSONArray) =
        JSONObject().put("type", "FeatureCollection").put("features", features).toString()

    override fun onStart() {
        super.onStart()
        binding.mapView.onStart()
        IssTracker.refresh(requireContext())
        ticker.run()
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
        binding.root.removeCallbacks(ticker)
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
        source = null
        map = null
        usingFallbackStyle = false
        binding.root.removeCallbacks(ticker)
        binding.mapView.onDestroy()
        super.onDestroyView()
        _binding = null
    }

    private class PassAdapter : RecyclerView.Adapter<PassViewHolder>() {
        private var passes: List<Pass> = emptyList()
        private var directions: Array<String> = emptyArray()

        fun submit(passes: List<Pass>, directions: Array<String>) {
            this.passes = passes
            this.directions = directions
            @Suppress("NotifyDataSetChanged")   // a handful of rows, replaced a few times a day
            notifyDataSetChanged()
        }

        override fun getItemCount() = passes.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PassViewHolder {
            val binding =
                ItemAircraftBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return PassViewHolder(binding)
        }

        override fun onBindViewHolder(holder: PassViewHolder, position: Int) {
            holder.bind(passes[position], directions)
        }
    }

    private class PassViewHolder(private val binding: ItemAircraftBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(pass: Pass, directions: Array<String>) {
            val context = binding.root.context
            val direction = { azimuth: Double -> directions[((azimuth + 22.5) / 45).toInt() % 8] }
            // In the tablet's own time zone.
            binding.textCallsign.text =
                SimpleDateFormat("M月d日 HH:mm:ss", Locale.CHINA).format(Date(pass.startMs))
            binding.textIcao.text = context.getString(R.string.iss_pass_max, pass.maxElevationDeg)
            val seconds = ((pass.endMs - pass.startMs) / 1000).toInt()
            val quality = when {
                pass.maxElevationDeg >= GOOD_PASS_ELEVATION_DEG -> R.string.iss_pass_good
                pass.maxElevationDeg >= FAIR_PASS_ELEVATION_DEG -> R.string.iss_pass_fair
                else -> R.string.iss_pass_low
            }
            binding.textDetails.text = context.getString(
                R.string.iss_pass_details, context.getString(quality), seconds / 60, seconds % 60,
                direction(pass.startAzimuthDeg), direction(pass.endAzimuthDeg)
            )
            // Passes worth setting the antenna up for stand out.
            binding.root.isActivated = pass.maxElevationDeg >= GOOD_PASS_ELEVATION_DEG
        }
    }

    private companion object {
        /** Free OpenStreetMap vector style that needs no API key. */
        const val MAP_STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"
        const val FALLBACK_STYLE_JSON =
            """{"version":8,"sources":{},"layers":[{"id":"background","type":"background","paint":{"background-color":"#DCE6EC"}}]}"""
        val DEFAULT_CENTER = LatLng(35.68, 139.76)
        const val DEFAULT_ZOOM = 1.8

        const val SOURCE_ID = "iss"
        const val PROPERTY_KIND = "kind"
        const val KIND_TRACK = "track"
        const val KIND_FOOTPRINT = "footprint"
        const val KIND_RECEIVER = "receiver"
        const val KIND_STATION = "station"

        const val EARTH_RADIUS_KM = 6371.0
        const val FOOTPRINT_SEGMENTS = 72
        const val TRACK_BEHIND_MS = 10 * 60_000L
        const val TRACK_STEP_MS = 30_000L

        const val FORECAST_MS = 3 * 86_400_000L
        const val MIN_PASS_ELEVATION_DEG = 10.0
        const val FAIR_PASS_ELEVATION_DEG = 20.0
        const val GOOD_PASS_ELEVATION_DEG = 30.0
        const val OLD_ORBIT_HOURS = 5 * 24

        // The frequencies the station's amateur radio sends on.
        const val UHF_HZ = 437_550_000.0
        const val VHF_HZ = 145_800_000.0
    }
}
