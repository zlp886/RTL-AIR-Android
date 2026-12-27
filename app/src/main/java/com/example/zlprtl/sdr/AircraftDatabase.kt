package com.example.zlprtl.sdr

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.util.Log
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Static facts about one airframe from the offline database. Empty strings mean unknown. */
data class AircraftInfo(
    val registration: String,
    val typeCode: String,
    val typeDescription: String,
    val owner: String,
    val year: String,
    val military: Boolean,
)

/**
 * Offline aircraft database bundled in the APK, built from tar1090-db (Mictronics data) by
 * `tools/build_aircraft_db.py`; see that script for the file formats.
 *
 * Only the index (7 bytes per aircraft) is held in memory; records are read from the
 * uncompressed asset on demand. Not thread safe: use it from a single thread.
 */
object AircraftDatabase {

    private const val TAG = "AircraftDatabase"
    private const val INDEX_ASSET = "aircraft_index.idx"
    private const val DATA_ASSET = "aircraft_data.bin"
    private const val TYPES_ASSET = "aircraft_types.tsv"
    private const val ENTRY_BYTES = 7

    private var index = ByteArray(0)
    private var types: Map<String, String> = emptyMap()
    private var dataFd: AssetFileDescriptor? = null
    private var dataChannel: FileChannel? = null
    private var opened = false

    private val cache = HashMap<String, AircraftInfo?>()

    /** Number of aircraft in the database, 0 if it could not be opened. */
    val size: Int get() = (index.size / ENTRY_BYTES - 1).coerceAtLeast(0)

    fun open(context: Context) {
        if (opened) return
        opened = true
        try {
            val assets = context.applicationContext.assets
            index = assets.open(INDEX_ASSET).use { it.readBytes() }
            types = assets.open(TYPES_ASSET).bufferedReader().useLines { lines ->
                lines.mapNotNull { line ->
                    val tab = line.indexOf('\t')
                    if (tab <= 0) null else line.substring(0, tab) to line.substring(tab + 1)
                }.toMap()
            }
            val fd = assets.openFd(DATA_ASSET)
            dataFd = fd
            dataChannel = FileInputStream(fd.fileDescriptor).channel
            Log.i(TAG, "opened: $size aircraft, ${types.size} types")
        } catch (e: Exception) {
            Log.e(TAG, "aircraft database unavailable", e)
            index = ByteArray(0)
        }
    }

    /** Looks up a 24-bit ICAO address given as hex, e.g. "851914". */
    fun lookup(icaoHex: String): AircraftInfo? =
        cache.getOrPut(icaoHex) { icaoHex.toIntOrNull(16)?.let(::read) }

    private fun addressAt(entry: Int): Int {
        val i = entry * ENTRY_BYTES
        return (index[i].toInt() and 0xFF shl 16) or (index[i + 1].toInt() and 0xFF shl 8) or
            (index[i + 2].toInt() and 0xFF)
    }

    private fun offsetAt(entry: Int): Long {
        val i = entry * ENTRY_BYTES + 3
        return (index[i].toLong() and 0xFF shl 24) or (index[i + 1].toLong() and 0xFF shl 16) or
            (index[i + 2].toLong() and 0xFF shl 8) or (index[i + 3].toLong() and 0xFF)
    }

    private fun read(address: Int): AircraftInfo? {
        val fd = dataFd ?: return null
        val channel = dataChannel ?: return null

        // Binary search over the sorted addresses; the last entry is an end sentinel.
        var low = 0
        var high = size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val value = addressAt(mid)
            when {
                value < address -> low = mid + 1
                value > address -> high = mid - 1
                else -> {
                    found = mid
                    break
                }
            }
        }
        if (found < 0) return null

        val start = offsetAt(found)
        val length = (offsetAt(found + 1) - start).toInt()
        if (length <= 0 || start + length > fd.length) return null
        val buffer = ByteBuffer.allocate(length)
        var position = fd.startOffset + start
        while (buffer.hasRemaining()) {
            val n = channel.read(buffer, position)
            if (n <= 0) return null
            position += n
        }

        // registration;typeCode;flags;year;owner;descriptionOverride
        val fields = String(buffer.array(), Charsets.UTF_8).split(';')
        if (fields.size < 6) return null
        return AircraftInfo(
            registration = fields[0],
            typeCode = fields[1],
            typeDescription = fields[5].ifEmpty { types[fields[1]].orEmpty() },
            owner = fields[4],
            year = fields[3],
            military = fields[2].startsWith("1"),
        )
    }
}
