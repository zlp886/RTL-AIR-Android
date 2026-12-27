package com.example.zlprtl.sdr

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import androidx.annotation.StringRes
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.example.zlprtl.R
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Owns the RTL-SDR dongle for the whole process: USB permission, opening the device,
 * running the native receiver and publishing the decoded aircraft table.
 */
object AdsbReceiver {

    data class Status(
        val running: Boolean,
        @StringRes val messageRes: Int,
        val detail: String = "",
    )

    data class Stats(val megabytes: Double, val frames: Long, val framesPerSecond: Double)

    /** [auto] lets the tuner choose its gain; otherwise [tenthDb] (tenths of a dB) is used. */
    data class GainSetting(val auto: Boolean, val tenthDb: Int)

    private const val ACTION_USB_PERMISSION = "com.example.zlprtl.USB_PERMISSION"
    private const val VENDOR_REALTEK = 0x0bda
    private val PRODUCT_IDS = setOf(0x2838, 0x2832)
    private const val POLL_INTERVAL_MS = 1000L
    private const val RATE_WINDOW_POLLS = 10
    private const val MAX_TRAIL_POINTS = 600

    private const val PREFS_NAME = "adsb_receiver"
    // "v2": the default changed from automatic to maximum manual gain.
    private const val PREF_GAIN_AUTO = "gain_auto_v2"
    private const val PREF_GAIN_TENTH_DB = "gain_tenth_db_v2"
    private const val PREF_RECEIVER_LAT = "receiver_lat"
    private const val PREF_RECEIVER_LON = "receiver_lon"

    /** Gain steps of the R828D tuner in the RTL-SDR Blog V4, shown until a device reports its own. */
    private val DEFAULT_GAIN_STEPS = listOf(
        0, 9, 14, 27, 37, 77, 87, 125, 144, 157, 166, 197, 207, 229, 254,
        280, 297, 328, 338, 364, 372, 386, 402, 421, 434, 439, 445, 480, 496
    )

    /**
     * Maximum manual gain is the usual choice for ADS-B: the tuner's automatic gain reacts to
     * the total power in its passband, so strong broadcast and mobile signals make it back
     * off and the weak, short ADS-B bursts are lost.
     */
    private val DEFAULT_GAIN = GainSetting(false, DEFAULT_GAIN_STEPS.last())

    private val _status = MutableLiveData(Status(false, R.string.status_idle))
    val status: LiveData<Status> = _status

    private val _aircraft = MutableLiveData<List<Aircraft>>(emptyList())
    val aircraft: LiveData<List<Aircraft>> = _aircraft

    private val _trails = MutableLiveData<Map<String, List<GeoPoint>>>(emptyMap())

    /** Positions each aircraft has reported since it was first heard, oldest first. */
    val trails: LiveData<Map<String, List<GeoPoint>>> = _trails

    private val _stats = MutableLiveData(Stats(0.0, 0, 0.0))
    val stats: LiveData<Stats> = _stats

    private val _gainSteps = MutableLiveData(DEFAULT_GAIN_STEPS)
    val gainSteps: LiveData<List<Int>> = _gainSteps

    private val _gain = MutableLiveData(DEFAULT_GAIN)
    val gain: LiveData<GainSetting> = _gain

    private val _receiverLocation = MutableLiveData<GeoPoint?>(null)

    /** Where the antenna is; null until located or set by hand. */
    val receiverLocation: LiveData<GeoPoint?> = _receiverLocation

    // Read by the worker thread.
    @Volatile
    private var gainSetting = DEFAULT_GAIN

    @Volatile
    private var receiverPoint: GeoPoint? = null
    private var settingsLoaded = false

    // Everything below is only touched on the worker thread.
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private var connection: UsbDeviceConnection? = null
    private var poll: ScheduledFuture<*>? = null
    private val trailPoints = HashMap<String, ArrayList<GeoPoint>>()
    private val recentFrameCounts = ArrayDeque<Long>()

    private var permissionReceiverRegistered = false

    /** Restores the saved settings; safe to call repeatedly. */
    fun loadSettings(context: Context) {
        if (settingsLoaded) return
        settingsLoaded = true
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        gainSetting = GainSetting(
            prefs.getBoolean(PREF_GAIN_AUTO, DEFAULT_GAIN.auto),
            prefs.getInt(PREF_GAIN_TENTH_DB, DEFAULT_GAIN.tenthDb),
        )
        _gain.value = gainSetting
        if (prefs.contains(PREF_RECEIVER_LAT) && prefs.contains(PREF_RECEIVER_LON)) {
            applyReceiverLocation(
                GeoPoint(
                    prefs.getFloat(PREF_RECEIVER_LAT, 0f).toDouble(),
                    prefs.getFloat(PREF_RECEIVER_LON, 0f).toDouble(),
                )
            )
        }
    }

    /** Saves the gain setting and applies it immediately if the receiver is running. */
    fun setGain(context: Context, setting: GainSetting) {
        if (setting == gainSetting) return
        gainSetting = setting
        _gain.value = setting
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(PREF_GAIN_AUTO, setting.auto)
            .putInt(PREF_GAIN_TENTH_DB, setting.tenthDb)
            .apply()
        worker.execute {
            if (connection != null) RtlAdsbNative.setGain(nativeGain(gainSetting))
        }
    }

    private fun nativeGain(setting: GainSetting) = if (setting.auto) -1 else setting.tenthDb

    /** Saves where the antenna is. Distances, range checks and ground positions depend on it. */
    fun setReceiverLocation(context: Context, location: GeoPoint) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat(PREF_RECEIVER_LAT, location.lat.toFloat())
            .putFloat(PREF_RECEIVER_LON, location.lon.toFloat())
            .apply()
        applyReceiverLocation(location)
    }

    private fun applyReceiverLocation(location: GeoPoint) {
        receiverPoint = location
        _receiverLocation.value = location
        worker.execute { RtlAdsbNative.setReceiverPosition(location.lat, location.lon) }
    }

    fun start(context: Context) {
        val app = context.applicationContext
        loadSettings(app)
        val usbManager = app.getSystemService(UsbManager::class.java)
        val device = usbManager.deviceList.values.firstOrNull {
            it.vendorId == VENDOR_REALTEK && it.productId in PRODUCT_IDS
        }
        if (device == null) {
            _status.postValue(Status(false, R.string.status_no_device))
            return
        }
        if (!usbManager.hasPermission(device)) {
            registerPermissionReceiver(app)
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(app.packageName)
            val pending = PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_MUTABLE)
            usbManager.requestPermission(device, pending)
            _status.postValue(Status(false, R.string.status_waiting_permission))
            return
        }
        open(app, usbManager, device)
    }

    fun stop() {
        worker.execute { stopOnWorker(Status(false, R.string.status_idle)) }
    }

    private fun open(app: Context, usbManager: UsbManager, device: UsbDevice) {
        worker.execute {
            if (connection != null) return@execute
            _status.postValue(Status(false, R.string.status_starting))
            AircraftDatabase.open(app)
            val conn = usbManager.openDevice(device)
            if (conn == null) {
                _status.postValue(Status(false, R.string.status_open_failed))
                return@execute
            }
            // Bias tee stays off: only passive antennas are used with this receiver.
            val rc = RtlAdsbNative.start(conn.fileDescriptor, nativeGain(gainSetting), false)
            if (rc != 0) {
                conn.close()
                _status.postValue(Status(false, R.string.status_open_failed, "($rc)"))
                return@execute
            }
            connection = conn
            RtlAdsbNative.gainSteps().takeIf { it.isNotEmpty() }?.let {
                _gainSteps.postValue(it.sorted())
            }
            _status.postValue(Status(true, R.string.status_running))
            poll = worker.scheduleWithFixedDelay(
                ::pollOnWorker, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS
            )
        }
    }

    private fun stopOnWorker(finalStatus: Status) {
        poll?.cancel(false)
        poll = null
        RtlAdsbNative.stop()
        // The native side borrows the descriptor, so close it only after stop() returns.
        connection?.close()
        connection = null
        trailPoints.clear()
        recentFrameCounts.clear()
        _aircraft.postValue(emptyList())
        _trails.postValue(emptyMap())
        _status.postValue(finalStatus)
    }

    private fun pollOnWorker() {
        if (connection == null) return
        val lines = RtlAdsbNative.snapshot().lineSequence().filter { it.isNotEmpty() }.toList()
        val header = lines.firstOrNull()?.split('|', limit = 5) ?: return
        if (header.size < 5 || header[0] != "S") return

        if (header[1] != "1") {
            // The read loop ended by itself: the dongle was unplugged.
            stopOnWorker(Status(false, R.string.status_disconnected))
            return
        }

        val frames = header[3].toLongOrNull() ?: 0
        recentFrameCounts.addLast(frames)
        if (recentFrameCounts.size > RATE_WINDOW_POLLS + 1) recentFrameCounts.removeFirst()
        val seconds = (recentFrameCounts.size - 1) * POLL_INTERVAL_MS / 1000.0
        val rate = if (seconds > 0) (frames - recentFrameCounts.first()) / seconds else 0.0
        _stats.postValue(Stats(header[2].toDoubleOrNull() ?: 0.0, frames, rate))
        _status.postValue(Status(true, R.string.status_running, header[4]))

        val receiver = receiverPoint
        val list = lines.drop(1).mapNotNull { parseAircraft(it, receiver) }.sortedBy { it.icao }
        _aircraft.postValue(list)
        updateTrails(list)
    }

    private fun parseAircraft(line: String, receiver: GeoPoint?): Aircraft? {
        val f = line.split('|')
        if (f.size != 15 || f[0] != "A") return null
        val lat = f[3].toDoubleOrNull()
        val lon = f[4].toDoubleOrNull()
        val position = if (lat != null && lon != null) GeoPoint(lat, lon) else null
        return Aircraft(
            icao = f[1],
            callsign = f[2],
            lat = lat,
            lon = lon,
            altitudeFt = f[5].toIntOrNull(),
            speedKt = f[6].toIntOrNull(),
            headingDeg = f[7].toIntOrNull(),
            verticalRateFpm = f[8].toIntOrNull(),
            ageMs = f[9].toLongOrNull() ?: 0,
            messages = f[10].toIntOrNull() ?: 0,
            onGround = f[11] == "1",
            squawk = f[12].ifEmpty { null },
            emergency = f[13].toIntOrNull() ?: 0,
            speedIsAirspeed = f[14] == "1",
            distanceKm = if (receiver != null && position != null) {
                receiver.distanceKmTo(position)
            } else {
                null
            },
            bearingDeg = if (receiver != null && position != null) {
                receiver.bearingTo(position).roundToInt() % 360
            } else {
                null
            },
            info = AircraftDatabase.lookup(f[1]),
        )
    }

    private fun updateTrails(list: List<Aircraft>) {
        trailPoints.keys.retainAll(list.mapTo(HashSet()) { it.icao })
        for (aircraft in list) {
            val position = aircraft.position ?: continue
            val points = trailPoints.getOrPut(aircraft.icao) { ArrayList() }
            if (points.lastOrNull() != position) {
                points.add(position)
                if (points.size > MAX_TRAIL_POINTS) points.removeAt(0)
            }
        }
        _trails.postValue(trailPoints.mapValues { it.value.toList() })
    }

    private fun registerPermissionReceiver(app: Context) {
        if (permissionReceiverRegistered) return
        permissionReceiverRegistered = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    start(app)
                } else {
                    _status.postValue(Status(false, R.string.status_permission_denied))
                }
            }
        }
        app.registerReceiver(
            receiver, IntentFilter(ACTION_USB_PERMISSION), Context.RECEIVER_NOT_EXPORTED
        )
    }
}
