package com.example.zlprtl.sdr

import android.content.ContentValues
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Plays the audio of the airband receiver and, on request, records it to a WAV file.
 * One thread takes the samples from the native side and hands them to both.
 */
internal object AirbandAudio {

    const val SAMPLE_RATE = 16000
    private const val TAG = "AirbandAudio"

    /** Where finished recordings appear: Recordings/zlpRTL on the shared storage. */
    val RECORDINGS_PATH = Environment.DIRECTORY_RECORDINGS + "/zlpRTL"

    @Volatile
    private var running = false
    private var thread: Thread? = null

    private val recorderLock = Any()
    private var recorder: WavWriter? = null

    /** Starts playback of whatever the native receiver demodulates. */
    @Synchronized
    fun start() {
        if (thread != null) return
        running = true
        thread = Thread(::run, "airband-audio").also { it.start() }
    }

    /** Stops playback. A recording in progress has to be finished first. */
    @Synchronized
    fun stop() {
        running = false
        thread?.join(1000)
        thread = null
    }

    private fun run() {
        var track: AudioTrack? = null
        try {
            val format = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val minimum = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            // A fifth of a second absorbs the bursts in which USB delivers the samples.
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minimum, SAMPLE_RATE * 2 / 5))
                .build()
            track.play()
        } catch (e: Exception) {
            // Recording still works without a speaker.
            Log.w(TAG, "no audio output", e)
            track = null
        }

        val samples = ShortArray(1024)
        while (running) {
            val n = RtlSdrNative.readAudio(samples)
            if (n <= 0) continue
            // Never wait for the speaker: the dongle's clock and the tablet's differ a
            // little, and waiting would let the sound fall further and further behind.
            // Samples that do not fit are dropped instead.
            track?.write(samples, 0, n, AudioTrack.WRITE_NON_BLOCKING)
            synchronized(recorderLock) {
                try {
                    recorder?.write(samples, n)
                } catch (e: Exception) {
                    Log.w(TAG, "recording failed", e)
                    recorder?.closeQuietly()
                    recorder = null
                }
            }
        }
        track?.release()
    }

    /** Starts writing the audio to [file]. Returns false if the file cannot be created. */
    fun startRecording(file: File): Boolean = synchronized(recorderLock) {
        if (recorder != null) return false
        try {
            recorder = WavWriter(file)
            true
        } catch (e: Exception) {
            Log.w(TAG, "cannot record to $file", e)
            false
        }
    }

    /** Finishes the recording. Returns false if it failed while being written. */
    fun stopRecording(): Boolean = synchronized(recorderLock) {
        val writer = recorder ?: return false
        recorder = null
        try {
            writer.close()
            true
        } catch (e: Exception) {
            Log.w(TAG, "cannot finish recording", e)
            false
        }
    }

    /**
     * Moves a finished recording into [RECORDINGS_PATH], where the system's file and music
     * apps can see it. Returns false, leaving [file] in place, if that fails.
     */
    fun publish(context: Context, file: File): Boolean {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/x-wav")
            put(MediaStore.Audio.Media.RELATIVE_PATH, RECORDINGS_PATH)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = try {
            resolver.insert(
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
            )
        } catch (e: Exception) {
            Log.w(TAG, "cannot create ${file.name} in the media store", e)
            null
        } ?: return false
        return try {
            resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            file.delete()
            true
        } catch (e: Exception) {
            Log.w(TAG, "cannot publish ${file.name}", e)
            resolver.delete(uri, null, null)
            false
        }
    }

    /** 16-bit mono WAV file; the sizes in its header are filled in when it is closed. */
    private class WavWriter(private val file: File) {
        private val out = BufferedOutputStream(FileOutputStream(file))
        private val bytes = ByteBuffer.allocate(2 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        private var dataBytes = 0L

        init {
            out.write(header(0))
        }

        fun write(samples: ShortArray, count: Int) {
            var offset = 0
            while (offset < count) {
                val n = minOf(count - offset, bytes.capacity() / 2)
                bytes.clear()
                bytes.asShortBuffer().put(samples, offset, n)
                out.write(bytes.array(), 0, n * 2)
                dataBytes += n * 2
                offset += n
            }
        }

        fun close() {
            out.close()
            RandomAccessFile(file, "rw").use { it.write(header(dataBytes)) }
        }

        fun closeQuietly() {
            try {
                close()
            } catch (_: Exception) {
            }
        }

        private fun header(dataBytes: Long): ByteArray =
            ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt((36 + dataBytes).toInt())
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)                 // size of this chunk
                putShort(1)                // PCM
                putShort(1)                // mono
                putInt(SAMPLE_RATE)
                putInt(SAMPLE_RATE * 2)    // bytes per second
                putShort(2)                // bytes per sample
                putShort(16)               // bits per sample
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataBytes.toInt())
            }.array()
    }
}
