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
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Owns the RTL-SDR dongle for the whole process: USB permission, opening the device,
 * running the native receiver in the selected [ReceiveMode] and publishing what it decodes.
 */
object SdrReceiver {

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
    private const val PREF_MODE = "mode"
    private const val PREF_APRS_FREQUENCY_HZ = "aprs_frequency_hz"
    private const val PREF_APRS_BAUD = "aprs_baud"

    /** The APRS modems: 1200 baud AFSK and 9600 baud FSK. */
    val APRS_BAUD_RATES = listOf(1200, 9600)

    /** What the dongle can tune to, in Hz. */
    val TUNING_RANGE_HZ = 24_000_000..1_766_000_000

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

    private val _mode = MutableLiveData(ReceiveMode.ADSB)
    val mode: LiveData<ReceiveMode> = _mode

    private val _aprsFrequencyHz = MutableLiveData(AprsFrequency.DEFAULT.hz)

    /** The APRS frequency in use; it differs between regions. */
    val aprsFrequencyHz: LiveData<Int> = _aprsFrequencyHz

    private val _aprsBaud = MutableLiveData(APRS_BAUD_RATES.first())

    /** The APRS modem in use, one of [APRS_BAUD_RATES]. */
    val aprsBaud: LiveData<Int> = _aprsBaud

    private val _targets = MutableLiveData<List<Target>>(emptyList())

    /** Aircraft, vessels or APRS stations, depending on the mode, sorted by [Target.id]. */
    val targets: LiveData<List<Target>> = _targets

    private val _trails = MutableLiveData<Map<String, List<GeoPoint>>>(emptyMap())

    /** Positions each target has reported since it was first heard, oldest first. */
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

    @Volatile
    private var currentMode = ReceiveMode.ADSB

    @Volatile
    private var aprsHz = AprsFrequency.DEFAULT.hz

    @Volatile
    private var aprsBaudRate = APRS_BAUD_RATES.first()
    private var settingsLoaded = false

    // Everything below is only touched on the worker thread.
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private var connection: UsbDeviceConnection? = null
    private var runningMode = ReceiveMode.ADSB
    private var poll: ScheduledFuture<*>? = null
    private val trailPoints = HashMap<String, ArrayList<GeoPoint>>()
    private val recentFrameCounts = ArrayDeque<Long>()

    private var permissionReceiverRegistered = false

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Restores the saved settings; safe to call repeatedly. */
    fun loadSettings(context: Context) {
        if (settingsLoaded) return
        settingsLoaded = true
        val prefs = prefs(context)
        gainSetting = GainSetting(
            prefs.getBoolean(PREF_GAIN_AUTO, DEFAULT_GAIN.auto),
            prefs.getInt(PREF_GAIN_TENTH_DB, DEFAULT_GAIN.tenthDb),
        )
        _gain.value = gainSetting
        currentMode = ReceiveMode.entries.firstOrNull { it.name == prefs.getString(PREF_MODE, null) }
            ?: ReceiveMode.ADSB
        _mode.value = currentMode
        aprsHz = prefs.getInt(PREF_APRS_FREQUENCY_HZ, AprsFrequency.DEFAULT.hz)
            .takeIf { it in TUNING_RANGE_HZ } ?: AprsFrequency.DEFAULT.hz
        _aprsFrequencyHz.value = aprsHz
        aprsBaudRate = prefs.getInt(PREF_APRS_BAUD, APRS_BAUD_RATES.first())
            .takeIf { it in APRS_BAUD_RATES } ?: APRS_BAUD_RATES.first()
        _aprsBaud.value = aprsBaudRate
        if (prefs.contains(PREF_RECEIVER_LAT) && prefs.contains(PREF_RECEIVER_LON)) {
            applyReceiverLocation(
                GeoPoint(
                    prefs.getFloat(PREF_RECEIVER_LAT, 0f).toDouble(),
                    prefs.getFloat(PREF_RECEIVER_LON, 0f).toDouble(),
                )
            )
        }
    }

    /**
     * Switches what the dongle listens to. It can only do one thing at a time, so a running
     * receiver is restarted in the new mode and the list starts empty.
     */
    fun setMode(context: Context, mode: ReceiveMode) {
        loadSettings(context)
        if (mode == currentMode) return
        val wasRunning = _status.value?.running == true
        currentMode = mode
        _mode.value = mode
        prefs(context).edit().putString(PREF_MODE, mode.name).apply()
        _targets.value = emptyList()
        _trails.value = emptyMap()
        _stats.value = Stats(0.0, 0, 0.0)
        worker.execute {
            if (connection != null) stopOnWorker(Status(false, R.string.status_idle))
        }
        if (wasRunning) start(context)
    }

    /** Saves the APRS modem and switches immediately if APRS is being received. */
    fun setAprsBaud(context: Context, baud: Int) {
        if (baud == aprsBaudRate || baud !in APRS_BAUD_RATES) return
        aprsBaudRate = baud
        _aprsBaud.value = baud
        prefs(context).edit().putInt(PREF_APRS_BAUD, baud).apply()
        worker.execute {
            if (connection != null && runningMode == ReceiveMode.APRS) RtlSdrNative.setAprsBaud(baud)
        }
    }

    /**
     * Saves the APRS frequency and retunes immediately if APRS is being received.
     * Frequencies outside [TUNING_RANGE_HZ] are ignored.
     */
    fun setAprsFrequency(context: Context, hz: Int) {
        if (hz == aprsHz || hz !in TUNING_RANGE_HZ) return
        aprsHz = hz
        _aprsFrequencyHz.value = hz
        prefs(context).edit().putInt(PREF_APRS_FREQUENCY_HZ, hz).apply()
        worker.execute {
            if (connection != null && runningMode == ReceiveMode.APRS) RtlSdrNative.setFrequency(hz)
        }
    }

    /** Saves the gain setting and applies it immediately if the receiver is running. */
    fun setGain(context: Context, setting: GainSetting) {
        if (setting == gainSetting) return
        gainSetting = setting
        _gain.value = setting
        prefs(context).edit()
            .putBoolean(PREF_GAIN_AUTO, setting.auto)
            .putInt(PREF_GAIN_TENTH_DB, setting.tenthDb)
            .apply()
        worker.execute {
            if (connection != null) RtlSdrNative.setGain(nativeGain(gainSetting))
        }
    }

    private fun nativeGain(setting: GainSetting) = if (setting.auto) -1 else setting.tenthDb

    /** Saves where the antenna is. Distances, range checks and ground positions depend on it. */
    fun setReceiverLocation(context: Context, location: GeoPoint) {
        prefs(context).edit()
            .putFloat(PREF_RECEIVER_LAT, location.lat.toFloat())
            .putFloat(PREF_RECEIVER_LON, location.lon.toFloat())
            .apply()
        applyReceiverLocation(location)
    }

    private fun applyReceiverLocation(location: GeoPoint) {
        receiverPoint = location
        _receiverLocation.value = location
        worker.execute { RtlSdrNative.setReceiverPosition(location.lat, location.lon) }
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
            val mode = currentMode
            if (mode == ReceiveMode.ADSB) AircraftDatabase.open(app)
            val conn = usbManager.openDevice(device)
            if (conn == null) {
                _status.postValue(Status(false, R.string.status_open_failed))
                return@execute
            }
            // Bias tee stays off: only passive antennas are used with this receiver.
            val rc = RtlSdrNative.start(
                conn.fileDescriptor, mode.nativeId, aprsHz, aprsBaudRate, nativeGain(gainSetting),
                false
            )
            if (rc != 0) {
                conn.close()
                _status.postValue(Status(false, R.string.status_open_failed, "($rc)"))
                return@execute
            }
            connection = conn
            runningMode = mode
            RtlSdrNative.gainSteps().takeIf { it.isNotEmpty() }?.let {
                _gainSteps.postValue(it.sorted())
            }
            _status.postValue(Status(true, mode.runningRes, runningDetail("")))
            poll = worker.scheduleWithFixedDelay(
                ::pollOnWorker, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS
            )
        }
    }

    private fun stopOnWorker(finalStatus: Status) {
        poll?.cancel(false)
        poll = null
        RtlSdrNative.stop()
        // The native side borrows the descriptor, so close it only after stop() returns.
        connection?.close()
        connection = null
        trailPoints.clear()
        recentFrameCounts.clear()
        _targets.postValue(emptyList())
        _trails.postValue(emptyMap())
        _status.postValue(finalStatus)
    }

    /** What follows the status message while receiving: APRS frequency and modem, dongle. */
    private fun runningDetail(deviceInfo: String): String =
        if (runningMode == ReceiveMode.APRS) {
            String.format(
                Locale.US, "%.4f MHz %d bps %s", aprsHz / 1e6, aprsBaudRate, deviceInfo
            ).trim()
        } else {
            deviceInfo
        }

    private fun pollOnWorker() {
        if (connection == null) return
        val lines = String(RtlSdrNative.snapshot(), Charsets.UTF_8)
            .lineSequence().filter { it.isNotEmpty() }.toList()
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
        _status.postValue(Status(true, runningMode.runningRes, runningDetail(header[4])))

        val receiver = receiverPoint
        val list = lines.drop(1).mapNotNull { parseTarget(it, receiver) }.sortedBy { it.id }
        _targets.postValue(list)
        updateTrails(list)
    }

    private fun parseTarget(line: String, receiver: GeoPoint?): Target? = when (line.firstOrNull()) {
        'A' -> parseAircraft(line, receiver)
        'V' -> parseVessel(line, receiver)
        'P' -> parseStation(line, receiver)
        else -> null
    }

    private fun distanceKm(receiver: GeoPoint?, position: GeoPoint?): Double? =
        if (receiver != null && position != null) receiver.distanceKmTo(position) else null

    private fun bearingDeg(receiver: GeoPoint?, position: GeoPoint?): Int? =
        if (receiver != null && position != null) {
            receiver.bearingTo(position).roundToInt() % 360
        } else {
            null
        }

    private fun position(lat: Double?, lon: Double?): GeoPoint? =
        if (lat != null && lon != null) GeoPoint(lat, lon) else null

    private fun parseAircraft(line: String, receiver: GeoPoint?): Aircraft? {
        val f = line.split('|')
        if (f.size != 15 || f[0] != "A") return null
        val lat = f[3].toDoubleOrNull()
        val lon = f[4].toDoubleOrNull()
        val position = position(lat, lon)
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
            distanceKm = distanceKm(receiver, position),
            bearingDeg = bearingDeg(receiver, position),
            info = AircraftDatabase.lookup(f[1]),
        )
    }

    private fun parseVessel(line: String, receiver: GeoPoint?): Vessel? {
        val f = line.split('|')
        if (f.size != 19 || f[0] != "V") return null
        val lat = f[5].toDoubleOrNull()
        val lon = f[6].toDoubleOrNull()
        val position = position(lat, lon)
        return Vessel(
            mmsi = f[1],
            kind = f[2].firstOrNull() ?: 'A',
            name = f[3],
            callsign = f[4],
            lat = lat,
            lon = lon,
            speedKt = f[7].toDoubleOrNull(),
            courseDeg = f[8].toDoubleOrNull(),
            trueHeadingDeg = f[9].toIntOrNull(),
            navStatus = f[10].toIntOrNull(),
            shipType = f[11].toIntOrNull(),
            imo = f[12].toLongOrNull(),
            destination = f[13],
            lengthM = f[14].toIntOrNull(),
            beamM = f[15].toIntOrNull(),
            draughtM = f[16].toDoubleOrNull(),
            ageMs = f[17].toLongOrNull() ?: 0,
            messages = f[18].toIntOrNull() ?: 0,
            distanceKm = distanceKm(receiver, position),
            bearingDeg = bearingDeg(receiver, position),
        )
    }

    private fun parseStation(line: String, receiver: GeoPoint?): AprsStation? {
        // The comment is the last field and may itself contain the separator.
        val f = line.split('|', limit = 14)
        if (f.size != 14 || f[0] != "P" || f[1].isEmpty()) return null
        val lat = f[2].toDoubleOrNull()
        val lon = f[3].toDoubleOrNull()
        val position = position(lat, lon)
        return AprsStation(
            name = f[1],
            lat = lat,
            lon = lon,
            symbolTable = f[4].toIntOrNull()?.toChar(),
            symbolCode = f[5].toIntOrNull()?.toChar(),
            courseDeg = f[6].toIntOrNull(),
            speedKt = f[7].toDoubleOrNull(),
            altitudeFt = f[8].toIntOrNull(),
            ageMs = f[9].toLongOrNull() ?: 0,
            messages = f[10].toIntOrNull() ?: 0,
            destination = f[11],
            path = f[12],
            comment = f[13],
            distanceKm = distanceKm(receiver, position),
            bearingDeg = bearingDeg(receiver, position),
        )
    }

    private fun updateTrails(list: List<Target>) {
        trailPoints.keys.retainAll(list.mapTo(HashSet()) { it.id })
        for (target in list) {
            val position = target.position ?: continue
            val points = trailPoints.getOrPut(target.id) { ArrayList() }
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
