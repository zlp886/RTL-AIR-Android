package com.example.zlprtl.iss

import android.content.Context
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Keeps the orbit of the International Space Station: downloads its element set from
 * CelesTrak (https://celestrak.org), remembers it, and fetches a newer one when it gets
 * old. Everything else is computed on the device, so nothing about the user is sent.
 */
object IssTracker {

    data class State(
        /** Null until an element set has been downloaded once. */
        val orbit: Orbit?,
        val loading: Boolean = false,
        /** True if the last download failed; an older orbit may still be in use. */
        val failed: Boolean = false,
    )

    private const val TAG = "IssTracker"
    private const val URL_TLE = "https://celestrak.org/NORAD/elements/gp.php?CATNR=25544&FORMAT=TLE"
    private const val TIMEOUT_MS = 10_000
    private const val PREFS_NAME = "iss"
    private const val PREF_TLE = "tle"
    private const val PREF_FETCHED_AT = "fetched_at"

    // The publisher updates the elements a few times a day and asks not to be polled
    // more often than they change.
    private const val REFRESH_AFTER_MS = 12 * 3600_000L
    private const val RETRY_AFTER_MS = 60_000L

    private val _state = MutableLiveData(State(null))
    val state: LiveData<State> = _state

    private val network = Executors.newSingleThreadExecutor()
    private var loaded = false
    private var fetchedAtMs = 0L
    private var lastAttemptMs = 0L

    /**
     * Loads the remembered orbit and downloads a newer one if it is due, or at once when
     * [force] is set. Call it from the main thread; safe to call often.
     */
    fun refresh(context: Context, force: Boolean = false) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!loaded) {
            loaded = true
            fetchedAtMs = prefs.getLong(PREF_FETCHED_AT, 0)
            prefs.getString(PREF_TLE, null)?.let(Orbit::parse)?.let { _state.value = State(it) }
        }
        val current = _state.value ?: State(null)
        val now = System.currentTimeMillis()
        val due = current.orbit == null || now - fetchedAtMs > REFRESH_AFTER_MS
        if (current.loading) return
        if (!force && (!due || now - lastAttemptMs < RETRY_AFTER_MS)) return
        lastAttemptMs = now
        _state.value = current.copy(loading = true, failed = false)
        network.execute {
            val text = download()
            val orbit = text?.let(Orbit::parse)
            if (orbit != null) {
                fetchedAtMs = System.currentTimeMillis()
                prefs.edit().putString(PREF_TLE, text).putLong(PREF_FETCHED_AT, fetchedAtMs).apply()
                _state.postValue(State(orbit))
            } else {
                _state.postValue(State(current.orbit, failed = true))
            }
        }
    }

    private fun download(): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(URL_TLE).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", "zlpRTL")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "HTTP ${connection.responseCode}")
                return null
            }
            connection.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            Log.w(TAG, "download failed: $e")
            null
        } finally {
            connection?.disconnect()
        }
    }
}
