package com.example.zlprtl.sdr

/** JNI entry points implemented in `src/main/cpp/native_bridge.cpp`. */
object RtlSdrNative {

    init {
        System.loadLibrary("zlprtl")
    }

    /**
     * Opens the dongle behind [fd] (from `UsbDeviceConnection.getFileDescriptor()`) and starts
     * receiving in [mode], one of [ReceiveMode.nativeId]. [freqHz] is the APRS or airband
     * channel and [baud] (1200 or 9600) the APRS modem; modes they do not apply to ignore
     * them. A negative
     * [gainTenthDb] selects automatic gain. Returns 0 on success.
     */
    external fun start(
        fd: Int, mode: Int, freqHz: Int, baud: Int, gainTenthDb: Int, biasTee: Boolean,
    ): Int

    /** Changes the gain while receiving. A negative [gainTenthDb] selects automatic gain. */
    external fun setGain(gainTenthDb: Int)

    /** Retunes to another APRS or airband channel while receiving; ignored in the other modes. */
    external fun setFrequency(freqHz: Int)

    /** With the squelch on, airband audio is silent while nobody is transmitting. */
    external fun setSquelch(enabled: Boolean)

    /**
     * Fills [out] with airband audio (16 kHz mono) and returns the number of samples, which
     * is 0 when none arrived within a tenth of a second.
     */
    external fun readAudio(out: ShortArray): Int

    /**
     * Copies a space station picture into [out], which must hold 320 x 240 ARGB pixels. With
     * [completed] false it is the picture being received and the result is the number of
     * its lines that have arrived; with [completed] true it is the last finished picture
     * and the result is how many have been finished. 0 means there is no such picture.
     */
    external fun sstvPicture(out: IntArray, completed: Boolean): Int

    /**
     * Decodes a recording (16 kHz mono) and copies the pictures found in it into [out],
     * 320 x 240 ARGB pixels each, oldest first, as many as fit. Returns how many. Does not
     * need the receiver to be running.
     */
    external fun sstvDecodeRecording(audio: ShortArray, out: IntArray): Int

    /** Switches the APRS modem between 1200 and 9600 baud; allowed while receiving. */
    external fun setAprsBaud(baud: Int)

    /** Gain steps of the opened tuner in tenths of a dB; empty until a device was opened. */
    external fun gainSteps(): IntArray

    /**
     * Tells the ADS-B decoder where the antenna is, which lets it place aircraft on the ground
     * and reject impossible positions. Pass NaN to clear it.
     */
    external fun setReceiverPosition(lat: Double, lon: Double)

    external fun stop()

    /**
     * UTF-8 text snapshot of receiver statistics and the table of the current mode; see
     * native_bridge.cpp.
     */
    external fun snapshot(): ByteArray
}
