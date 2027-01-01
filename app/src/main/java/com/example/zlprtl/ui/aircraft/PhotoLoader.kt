package com.example.zlprtl.ui.aircraft

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Downloads aircraft photos and keeps the most recent ones in memory. */
internal object PhotoLoader {

    private const val TAG = "PhotoLoader"
    private const val TIMEOUT_MS = 8000
    private const val MAX_BYTES = 4 * 1024 * 1024

    private val photos = LruCache<String, Bitmap>(24)
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /**
     * Hands the photo at [url] to [onLoaded] on the main thread, or null if it cannot be
     * downloaded. Call it from the main thread.
     */
    fun load(url: String, onLoaded: (Bitmap?) -> Unit) {
        photos.get(url)?.let {
            onLoaded(it)
            return
        }
        executor.execute {
            val photo = download(url)
            main.post {
                if (photo != null) photos.put(url, photo)
                onLoaded(photo)
            }
        }
    }

    private fun download(url: String): Bitmap? {
        if (!url.startsWith("https://")) return null
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", "zlpRTL")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            if (connection.contentLengthLong > MAX_BYTES) return null
            connection.inputStream.use { BitmapFactory.decodeStream(it) }
        } catch (e: Exception) {
            Log.w(TAG, "photo failed: $e")
            null
        } finally {
            connection?.disconnect()
        }
    }
}
