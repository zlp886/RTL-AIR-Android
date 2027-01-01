package com.example.zlprtl.sdr

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.content.ContentUris
import android.net.ConnectivityManager
import android.net.Uri
import android.graphics.Bitmap
import android.net.NetworkCapabilities
import android.os.Environment
import android.provider.MediaStore
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.example.zlprtl.R
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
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

    /** The airband channel: its power relative to full scale and whether someone transmits. */
    data class AirbandSignal(val levelDb: Float, val present: Boolean)

    /** How a recording ended: [name] is the saved file, or null when saving failed. */
    data class RecordingResult(val name: String?)

    /**
     * The space station picture channel: power, whether a signal is there, how far Doppler
     * has moved it from the channel frequency, and how many lines of a picture have arrived
     * (0 when none is being received).
     */
    data class SstvSignal(
        val levelDb: Float,
        val present: Boolean,
        val offsetHz: Int,
        val lines: Int,
    )

    /** A received picture; [name] is its file in the gallery, or null if saving failed. */
    data class SstvPicture(val bitmap: Bitmap, val name: String?, val timeMs: Long)

    /** A recording of a pass that can be decoded again. */
    data class SstvRecording(val uri: Uri, val name: String)

    /**
     * How decoding a recording ended: [pictures] is how many were found, or
     * [SSTV_DECODE_UNREADABLE] when the file is not a recording made by this app.
     */
    data class SstvDecodeResult(val pictures: Int)

    const val SSTV_DECODE_UNREADABLE = -1

    private const val ACTION_USB_PERMISSION = "com.example.zlprtl.USB_PERMISSION"
    private const val VENDOR_REALTEK = 0x0bda
    private val PRODUCT_IDS = setOf(0x2838, 0x2832)
    private const val POLL_INTERVAL_MS = 1000L
    // Voice has a signal indicator, which should follow the transmissions closely.
    private const val AIRBAND_POLL_INTERVAL_MS = 200L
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
    private const val PREF_ONLINE_AIRCRAFT = "online_aircraft"
    private const val PREF_AIRBAND_FREQUENCY_HZ = "airband_frequency_hz"
    private const val PREF_AIRBAND_SQUELCH = "airband_squelch"
    private const val PREF_SSTV_FREQUENCY_HZ = "sstv_frequency_hz"
    private const val PREF_SSTV_AUTO_RECORD = "sstv_auto_record"

    /** Where the space station sends pictures: UHF, and the VHF frequency of earlier events. */
    val SSTV_FREQUENCIES_HZ = listOf(437_550_000, 145_800_000)
    const val SSTV_WIDTH = 320
    const val SSTV_HEIGHT = 240
    private const val MAX_LISTED_RECORDINGS = 30
    private const val MAX_PICTURES_PER_RECORDING = 8

    // Twenty minutes of audio, more than the longest pass.
    private const val MAX_RECORDING_BYTES = 20 * 60 * 16000 * 2

    /** Where received pictures appear: Pictures/zlpRTL on the shared storage. */
    val SSTV_PICTURES_PATH = Environment.DIRECTORY_PICTURES + "/zlpRTL"

    // An automatic recording ends when the signal has been gone for this long.
    private const val AUTO_RECORD_TAIL_MS = 15_000L

    // The online service publishes no rate limit: ask slowly, one question at a time.
    private const val LOOKUP_SPACING_MS = 500L
    // A lookup that could not be made (no connection, server error) is tried again later.
    private const val LOOKUP_RETRY_MS = 60_000L
    private const val MAX_LOOKUPS_WAITING = 20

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

    private val _airbandFrequencyHz = MutableLiveData(AirbandChannels.DEFAULT.hz)

    /** The channel the airband receiver listens to. */
    val airbandFrequencyHz: LiveData<Int> = _airbandFrequencyHz

    private val _squelch = MutableLiveData(true)

    /** Whether airband audio is muted while nobody is transmitting. */
    val squelch: LiveData<Boolean> = _squelch

    private val _airbandSignal = MutableLiveData(AirbandSignal(NO_SIGNAL_DB, false))
    val airbandSignal: LiveData<AirbandSignal> = _airbandSignal

    private val _sstvFrequencyHz = MutableLiveData(SSTV_FREQUENCIES_HZ.first())

    /** The frequency on which pictures from the space station are received. */
    val sstvFrequencyHz: LiveData<Int> = _sstvFrequencyHz

    private val _sstvAutoRecord = MutableLiveData(true)

    /** Whether the audio is recorded whenever a signal is received in picture mode. */
    val sstvAutoRecord: LiveData<Boolean> = _sstvAutoRecord

    private val _sstvSignal = MutableLiveData(SstvSignal(NO_SIGNAL_DB, false, 0, 0))
    val sstvSignal: LiveData<SstvSignal> = _sstvSignal

    private val _sstvLive = MutableLiveData<Bitmap?>(null)

    /** The picture being received, as far as it has arrived; null when there is none. */
    val sstvLive: LiveData<Bitmap?> = _sstvLive

    private val _sstvPictures = MutableLiveData<List<SstvPicture>>(emptyList())

    /** The pictures received since the app was started, newest first. */
    val sstvPictures: LiveData<List<SstvPicture>> = _sstvPictures

    private val _sstvDecoding = MutableLiveData(false)

    /** True while a recording is being decoded. */
    val sstvDecoding: LiveData<Boolean> = _sstvDecoding

    private val _sstvDecodeResult = MutableLiveData<SstvDecodeResult?>(null)

    /** Set when decoding a recording has ended, until [clearSstvDecodeResult]. */
    val sstvDecodeResult: LiveData<SstvDecodeResult?> = _sstvDecodeResult

    private val _recordingSince = MutableLiveData<Long?>(null)

    /** When the running recording started ([SystemClock.elapsedRealtime]); null if none. */
    val recordingSince: LiveData<Long?> = _recordingSince

    private val _recordingResult = MutableLiveData<RecordingResult?>(null)

    /** Set when a recording ends, until [clearRecordingResult] is called. */
    val recordingResult: LiveData<RecordingResult?> = _recordingResult

    private val _onlineEnabled = MutableLiveData(false)

    /**
     * Whether the airframe, photo and route of received aircraft are looked up online. That
     * happens only on Wi-Fi and sends the address and callsign of each aircraft heard.
     */
    val onlineEnabled: LiveData<Boolean> = _onlineEnabled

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

    @Volatile
    private var airbandHz = AirbandChannels.DEFAULT.hz

    @Volatile
    private var squelchOn = true

    @Volatile
    private var sstvHz = SSTV_FREQUENCIES_HZ.first()

    @Volatile
    private var sstvAutoRecordOn = true
    private var settingsLoaded = false

    private const val NO_SIGNAL_DB = -100f

    @Volatile
    private var onlineOn = false
    private val network = Executors.newSingleThreadExecutor()

    // Everything below is only touched on the worker thread.
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private var connection: UsbDeviceConnection? = null
    private var runningMode = ReceiveMode.ADSB
    private var poll: ScheduledFuture<*>? = null
    private var pollIntervalMs = POLL_INTERVAL_MS
    private var recordingFile: java.io.File? = null
    private var recordingIsAutomatic = false
    private var signalLastPresentAt = 0L   // SystemClock.elapsedRealtime()
    private var sstvPicturesSaved = 0      // pictures of the running reception already fetched
    private var sstvLiveLines = 0
    private val sstvPixels = IntArray(SSTV_WIDTH * SSTV_HEIGHT)
    private val sstvReceived = ArrayList<SstvPicture>()
    private val trailPoints = HashMap<String, ArrayList<GeoPoint>>()
    private val recentFrameCounts = ArrayDeque<Long>()
    private var localTargets: List<Target> = emptyList()
    // Answers of the online service, by ICAO address and by callsign; null = it does not know.
    private val airframes = HashMap<String, OnlineAirframe?>()
    private val routes = HashMap<String, FlightRoute?>()
    private val lookupsWaiting = HashSet<String>()
    private val lookupRetryAt = HashMap<String, Long>()   // SystemClock.elapsedRealtime()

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
        airbandHz = prefs.getInt(PREF_AIRBAND_FREQUENCY_HZ, AirbandChannels.DEFAULT.hz)
            .takeIf { it in TUNING_RANGE_HZ } ?: AirbandChannels.DEFAULT.hz
        _airbandFrequencyHz.value = airbandHz
        squelchOn = prefs.getBoolean(PREF_AIRBAND_SQUELCH, true)
        _squelch.value = squelchOn
        sstvHz = prefs.getInt(PREF_SSTV_FREQUENCY_HZ, SSTV_FREQUENCIES_HZ.first())
            .takeIf { it in TUNING_RANGE_HZ } ?: SSTV_FREQUENCIES_HZ.first()
        _sstvFrequencyHz.value = sstvHz
        sstvAutoRecordOn = prefs.getBoolean(PREF_SSTV_AUTO_RECORD, true)
        _sstvAutoRecord.value = sstvAutoRecordOn
        onlineOn = prefs.getBoolean(PREF_ONLINE_AIRCRAFT, false)
        _onlineEnabled.value = onlineOn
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
        val app = context.applicationContext
        worker.execute {
            if (connection != null) stopOnWorker(app, Status(false, R.string.status_idle))
        }
        if (wasRunning) start(context)
    }

    /** Turns the online lookups on or off and remembers the choice. */
    fun setOnlineEnabled(context: Context, enabled: Boolean) {
        loadSettings(context)
        if (enabled == onlineOn) return
        onlineOn = enabled
        _onlineEnabled.value = enabled
        prefs(context).edit().putBoolean(PREF_ONLINE_AIRCRAFT, enabled).apply()
        if (!enabled) {
            // Switched off: stop showing what was looked up.
            worker.execute {
                airframes.clear()
                routes.clear()
                lookupRetryAt.clear()
            }
        }
    }

    /**
     * Asks the online service about the aircraft it has not been asked about yet, and
     * about the callsigns that have come in since. Runs on the worker thread.
     */
    private fun requestLookups(app: Context, aircraft: List<Aircraft>) {
        if (!onlineOn || !onWifi(app)) return
        for (a in aircraft) {
            lookUp("A:" + a.icao, a.icao, airframes, OnlineAircraftSource::fetchAirframe)
            if (a.callsign.isNotEmpty()) {
                lookUp("R:" + a.callsign, a.callsign, routes, OnlineAircraftSource::fetchRoute)
            }
        }
    }

    private fun <T> lookUp(
        key: String,
        id: String,
        answers: MutableMap<String, T?>,
        fetch: (String) -> OnlineAircraftSource.Lookup<T>,
    ) {
        if (answers.containsKey(id) || key in lookupsWaiting) return
        if (lookupsWaiting.size >= MAX_LOOKUPS_WAITING) return
        if (SystemClock.elapsedRealtime() < (lookupRetryAt[key] ?: 0L)) return
        lookupsWaiting += key
        network.execute {
            val result = try {
                fetch(id).also { Thread.sleep(LOOKUP_SPACING_MS) }
            } catch (e: Exception) {
                OnlineAircraftSource.Lookup.Failed
            }
            worker.execute {
                lookupsWaiting -= key
                // Answers that arrive after the lookups were switched off are dropped.
                if (!onlineOn) return@execute
                when (result) {
                    is OnlineAircraftSource.Lookup.Found -> answers[id] = result.value
                    OnlineAircraftSource.Lookup.Unknown -> answers[id] = null
                    OnlineAircraftSource.Lookup.Failed ->
                        lookupRetryAt[key] = SystemClock.elapsedRealtime() + LOOKUP_RETRY_MS
                }
            }
        }
    }

    /** True on an unmetered kind of network (Wi-Fi or Ethernet) that reaches the internet. */
    private fun onWifi(app: Context): Boolean {
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }

    /** Publishes what the antenna heard. Runs on the worker thread. */
    private fun publishTargets() {
        val list = localTargets.sortedBy { it.id }
        _targets.postValue(list)
        updateTrails(list)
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

    /**
     * Saves the airband channel and retunes immediately if it is being received.
     * Frequencies outside [TUNING_RANGE_HZ] are ignored.
     */
    fun setAirbandFrequency(context: Context, hz: Int) {
        if (hz == airbandHz || hz !in TUNING_RANGE_HZ) return
        airbandHz = hz
        _airbandFrequencyHz.value = hz
        prefs(context).edit().putInt(PREF_AIRBAND_FREQUENCY_HZ, hz).apply()
        worker.execute {
            if (connection != null && runningMode == ReceiveMode.AIRBAND) {
                RtlSdrNative.setFrequency(hz)
            }
        }
    }

    /**
     * Saves the frequency for space station pictures and retunes immediately if they are
     * being received. Frequencies outside [TUNING_RANGE_HZ] are ignored.
     */
    fun setSstvFrequency(context: Context, hz: Int) {
        if (hz == sstvHz || hz !in TUNING_RANGE_HZ) return
        sstvHz = hz
        _sstvFrequencyHz.value = hz
        prefs(context).edit().putInt(PREF_SSTV_FREQUENCY_HZ, hz).apply()
        worker.execute {
            if (connection != null && runningMode == ReceiveMode.SSTV) RtlSdrNative.setFrequency(hz)
        }
    }

    /** Saves whether the audio is recorded whenever a picture signal is received. */
    fun setSstvAutoRecord(context: Context, enabled: Boolean) {
        if (enabled == sstvAutoRecordOn) return
        sstvAutoRecordOn = enabled
        _sstvAutoRecord.value = enabled
        prefs(context).edit().putBoolean(PREF_SSTV_AUTO_RECORD, enabled).apply()
    }

    /** Saves whether airband audio is muted between transmissions and applies it. */
    fun setSquelch(context: Context, enabled: Boolean) {
        if (enabled == squelchOn) return
        squelchOn = enabled
        _squelch.value = enabled
        prefs(context).edit().putBoolean(PREF_AIRBAND_SQUELCH, enabled).apply()
        worker.execute { RtlSdrNative.setSquelch(enabled) }
    }

    /**
     * Starts recording what the airband receiver plays, or finishes the running recording
     * and saves it. Nothing can be recorded unless airband is being received; then
     * [recordingResult] reports a failure.
     */
    fun toggleRecording(context: Context) {
        val app = context.applicationContext
        worker.execute {
            if (recordingFile != null) {
                finishRecording(app)
            } else if (connection != null && runningMode == ReceiveMode.AIRBAND) {
                if (!startRecording(app, "airband", airbandHz, automatic = false)) {
                    _recordingResult.postValue(RecordingResult(null))
                }
            } else {
                _recordingResult.postValue(RecordingResult(null))
            }
        }
    }

    /** Acknowledges [recordingResult] once it has been shown. */
    fun clearRecordingResult() {
        _recordingResult.value = null
    }

    /** Starts recording the receiver's audio to a file named after [prefix]. Worker thread. */
    private fun startRecording(app: Context, prefix: String, hz: Int, automatic: Boolean): Boolean {
        val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = String.format(Locale.US, "%s_%.3fMHz_%s.wav", prefix, hz / 1e6, time)
        val file = java.io.File(app.getExternalFilesDir(null) ?: app.filesDir, name)
        if (!AirbandAudio.startRecording(file)) return false
        recordingFile = file
        recordingIsAutomatic = automatic
        _recordingSince.postValue(SystemClock.elapsedRealtime())
        return true
    }

    /** Closes the recording and moves it to the shared Recordings folder. Worker thread. */
    private fun finishRecording(app: Context) {
        val file = recordingFile ?: return
        recordingFile = null
        _recordingSince.postValue(null)
        val saved = AirbandAudio.stopRecording() && AirbandAudio.publish(app, file)
        _recordingResult.postValue(RecordingResult(file.name.takeIf { saved }))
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

    fun stop(context: Context) {
        val app = context.applicationContext
        worker.execute { stopOnWorker(app, Status(false, R.string.status_idle)) }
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
            val channelHz = when (mode) {
                ReceiveMode.AIRBAND -> airbandHz
                ReceiveMode.SSTV -> sstvHz
                else -> aprsHz
            }
            val rc = RtlSdrNative.start(
                conn.fileDescriptor, mode.nativeId, channelHz, aprsBaudRate,
                nativeGain(gainSetting), false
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
            if (mode == ReceiveMode.AIRBAND) {
                RtlSdrNative.setSquelch(squelchOn)
                // The channel may have been changed while the dongle was being opened.
                RtlSdrNative.setFrequency(airbandHz)
                AirbandAudio.start()
            }
            if (mode == ReceiveMode.SSTV) {
                RtlSdrNative.setFrequency(sstvHz)
                sstvPicturesSaved = 0
                sstvLiveLines = 0
                AirbandAudio.start()
            }
            val audible = mode == ReceiveMode.AIRBAND || mode == ReceiveMode.SSTV
            pollIntervalMs = if (audible) AIRBAND_POLL_INTERVAL_MS else POLL_INTERVAL_MS
            poll = worker.scheduleWithFixedDelay(
                { pollOnWorker(app) }, pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS
            )
        }
    }

    private fun stopOnWorker(app: Context, finalStatus: Status) {
        poll?.cancel(false)
        poll = null
        // A recording ends with the reception and is kept.
        finishRecording(app)
        AirbandAudio.stop()
        _airbandSignal.postValue(AirbandSignal(NO_SIGNAL_DB, false))
        _sstvSignal.postValue(SstvSignal(NO_SIGNAL_DB, false, 0, 0))
        _sstvLive.postValue(null)
        RtlSdrNative.stop()
        // The native side borrows the descriptor, so close it only after stop() returns.
        connection?.close()
        connection = null
        trailPoints.clear()
        recentFrameCounts.clear()
        localTargets = emptyList()
        publishTargets()
        _status.postValue(finalStatus)
    }

    /** What follows the status message while receiving: frequency, APRS modem, dongle. */
    private fun runningDetail(deviceInfo: String): String = when (runningMode) {
        ReceiveMode.APRS -> String.format(
            Locale.US, "%.4f MHz %d bps %s", aprsHz / 1e6, aprsBaudRate, deviceInfo
        ).trim()
        ReceiveMode.AIRBAND -> String.format(
            Locale.US, "%.3f MHz AM %s", airbandHz / 1e6, deviceInfo
        ).trim()
        ReceiveMode.SSTV -> String.format(
            Locale.US, "%.3f MHz FM %s", sstvHz / 1e6, deviceInfo
        ).trim()
        else -> deviceInfo
    }

    private fun pollOnWorker(app: Context) {
        if (connection == null) return
        val lines = String(RtlSdrNative.snapshot(), Charsets.UTF_8)
            .lineSequence().filter { it.isNotEmpty() }.toList()
        val header = lines.firstOrNull()?.split('|', limit = 5) ?: return
        if (header.size < 5 || header[0] != "S") return

        if (header[1] != "1") {
            // The read loop ended by itself: the dongle was unplugged.
            stopOnWorker(app, Status(false, R.string.status_disconnected))
            return
        }

        val frames = header[3].toLongOrNull() ?: 0
        recentFrameCounts.addLast(frames)
        if (recentFrameCounts.size > RATE_WINDOW_POLLS + 1) recentFrameCounts.removeFirst()
        val seconds = (recentFrameCounts.size - 1) * pollIntervalMs / 1000.0
        val rate = if (seconds > 0) (frames - recentFrameCounts.first()) / seconds else 0.0
        _stats.postValue(Stats(header[2].toDoubleOrNull() ?: 0.0, frames, rate))
        _status.postValue(Status(true, runningMode.runningRes, runningDetail(header[4])))

        if (runningMode == ReceiveMode.AIRBAND) {
            // Voice has nothing to list: a single line describes the channel.
            val signal = lines.getOrNull(1)?.split('|')?.takeIf { it.size == 3 && it[0] == "R" }
            if (signal != null) {
                _airbandSignal.postValue(
                    AirbandSignal(signal[1].toFloatOrNull() ?: NO_SIGNAL_DB, signal[2] == "1")
                )
            }
            return
        }

        if (runningMode == ReceiveMode.SSTV) {
            lines.getOrNull(1)?.split('|')?.takeIf { it.size == 6 && it[0] == "T" }
                ?.let { pollSstv(app, it) }
            return
        }

        val receiver = receiverPoint
        localTargets = lines.drop(1).mapNotNull { parseTarget(it, receiver) }
        if (runningMode == ReceiveMode.ADSB) {
            val aircraft = localTargets.filterIsInstance<Aircraft>()
            requestLookups(app, aircraft)
            localTargets = aircraft.map {
                it.copy(airframe = airframes[it.icao], route = routes[it.callsign])
            }
        }
        publishTargets()
    }

    /** Handles the state line of the picture receiver; see native_bridge.cpp. */
    private fun pollSstv(app: Context, f: List<String>) {
        val present = f[2] == "1"
        val liveLines = f[4].toIntOrNull() ?: 0
        val finished = f[5].toIntOrNull() ?: 0
        _sstvSignal.postValue(
            SstvSignal(
                f[1].toFloatOrNull() ?: NO_SIGNAL_DB, present,
                f[3].toDoubleOrNull()?.roundToInt() ?: 0, liveLines,
            )
        )

        // The audio of every pass is kept, so that a picture can be decoded again later.
        val now = SystemClock.elapsedRealtime()
        if (present) signalLastPresentAt = now
        if (recordingFile == null) {
            if (present && sstvAutoRecordOn) startRecording(app, "sstv", sstvHz, automatic = true)
        } else if (recordingIsAutomatic && now - signalLastPresentAt > AUTO_RECORD_TAIL_MS) {
            finishRecording(app)
        }

        if (finished > sstvPicturesSaved) {
            sstvPicturesSaved = finished
            if (RtlSdrNative.sstvPicture(sstvPixels, true) > 0) {
                val bitmap = Bitmap.createBitmap(
                    sstvPixels, SSTV_WIDTH, SSTV_HEIGHT, Bitmap.Config.ARGB_8888
                )
                val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val name = "sstv_$time.png"
                val saved = savePicture(app, bitmap, name)
                sstvReceived.add(0, SstvPicture(bitmap, name.takeIf { saved }, System.currentTimeMillis()))
                _sstvPictures.postValue(sstvReceived.toList())
            }
        }
        if (liveLines != sstvLiveLines) {
            sstvLiveLines = liveLines
            val live = if (liveLines > 0 && RtlSdrNative.sstvPicture(sstvPixels, false) > 0) {
                Bitmap.createBitmap(sstvPixels, SSTV_WIDTH, SSTV_HEIGHT, Bitmap.Config.ARGB_8888)
            } else {
                null
            }
            _sstvLive.postValue(live)
        }
    }

    /** The recordings of passes made by this app, newest first. */
    fun sstvRecordings(context: Context): List<SstvRecording> {
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val found = ArrayList<SstvRecording>()
        try {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME),
                "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ? AND " +
                    "${MediaStore.Audio.Media.DISPLAY_NAME} LIKE ?",
                arrayOf(AirbandAudio.RECORDINGS_PATH + "/%", "sstv%"),
                "${MediaStore.Audio.Media.DATE_ADDED} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && found.size < MAX_LISTED_RECORDINGS) {
                    found.add(
                        SstvRecording(
                            ContentUris.withAppendedId(collection, cursor.getLong(0)),
                            cursor.getString(1).orEmpty(),
                        )
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("SdrReceiver", "cannot list recordings", e)
        }
        return found
    }

    /**
     * Decodes the recording at [uri] in the background and adds the pictures found in it,
     * fragments included, to [sstvPictures]. The outcome appears in [sstvDecodeResult].
     * Works whether or not the receiver is running.
     */
    fun decodeSstvRecording(context: Context, uri: Uri) {
        if (_sstvDecoding.value == true) return
        _sstvDecoding.value = true
        val app = context.applicationContext
        Thread({
            val pictures = try {
                readRecording(app, uri)?.let { audio ->
                    val pixels = IntArray(SSTV_WIDTH * SSTV_HEIGHT * MAX_PICTURES_PER_RECORDING)
                    val count = RtlSdrNative.sstvDecodeRecording(audio, pixels)
                    List(count) { index ->
                        Bitmap.createBitmap(
                            pixels, index * SSTV_WIDTH * SSTV_HEIGHT, SSTV_WIDTH,
                            SSTV_WIDTH, SSTV_HEIGHT, Bitmap.Config.ARGB_8888,
                        )
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("SdrReceiver", "cannot decode $uri", e)
                null
            }
            // The list of pictures belongs to the worker thread.
            worker.execute {
                pictures?.forEachIndexed { index, bitmap ->
                    val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val name = "sstv_${time}_rec${index + 1}.png"
                    val saved = savePicture(app, bitmap, name)
                    sstvReceived.add(
                        0,
                        SstvPicture(bitmap, name.takeIf { saved }, System.currentTimeMillis() + index),
                    )
                }
                if (!pictures.isNullOrEmpty()) _sstvPictures.postValue(sstvReceived.toList())
                _sstvDecodeResult.postValue(
                    SstvDecodeResult(pictures?.size ?: SSTV_DECODE_UNREADABLE)
                )
                _sstvDecoding.postValue(false)
            }
        }, "sstv-decode").start()
    }

    fun clearSstvDecodeResult() {
        _sstvDecodeResult.value = null
    }

    /**
     * The samples of a WAV file as this app records them: 16-bit mono at the rate the
     * picture decoder works at. Null for anything else.
     */
    private fun readRecording(app: Context, uri: Uri): ShortArray? {
        val bytes = app.contentResolver.openInputStream(uri)?.use {
            it.readNBytes(MAX_RECORDING_BYTES)
        } ?: return null
        if (bytes.size < 12 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            return null
        }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var formatOk = false
        var position = 12
        while (position + 8 <= bytes.size) {
            val id = String(bytes, position, 4, Charsets.US_ASCII)
            val declared = buffer.getInt(position + 4).toLong() and 0xFFFFFFFFL
            val start = position + 8
            // A recording that was cut off has a size of 0 here: take what is there.
            val size = if (declared == 0L || declared > bytes.size - start) {
                bytes.size - start
            } else {
                declared.toInt()
            }
            when (id) {
                "fmt " -> formatOk = size >= 16 &&
                    buffer.getShort(start).toInt() == 1 &&                    // PCM
                    buffer.getShort(start + 2).toInt() == 1 &&                // mono
                    buffer.getInt(start + 4) == AirbandAudio.SAMPLE_RATE &&
                    buffer.getShort(start + 14).toInt() == 16                 // bits
                "data" -> {
                    if (!formatOk) return null
                    val samples = ShortArray(size / 2)
                    buffer.position(start)
                    buffer.asShortBuffer().get(samples)
                    return samples
                }
            }
            position = start + size + (size and 1)
        }
        return null
    }

    /** Writes a picture to [SSTV_PICTURES_PATH] as PNG. Returns false if that fails. */
    private fun savePicture(app: Context, bitmap: Bitmap, name: String): Boolean {
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, SSTV_PICTURES_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        return try {
            val uri = resolver.insert(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
            ) ?: return false
            resolver.openOutputStream(uri)!!.use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            android.util.Log.w("SdrReceiver", "cannot save $name", e)
            false
        }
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
