package com.example.zlprtl.sdr

/** JNI entry points implemented in `src/main/cpp/native_bridge.cpp`. */
object RtlSdrNative {

    init {
        System.loadLibrary("zlprtl")
    }

    /**
     * Opens the dongle behind [fd] (from `UsbDeviceConnection.getFileDescriptor()`) and starts
     * receiving in [mode], one of [ReceiveMode.nativeId]. [freqHz] and [baud] (1200 or 9600)
     * are the APRS frequency and modem and are ignored by the other modes. A negative
     * [gainTenthDb] selects automatic gain. Returns 0 on success.
     */
    external fun start(
        fd: Int, mode: Int, freqHz: Int, baud: Int, gainTenthDb: Int, biasTee: Boolean,
    ): Int

    /** Changes the gain while receiving. A negative [gainTenthDb] selects automatic gain. */
    external fun setGain(gainTenthDb: Int)

    /** Retunes to another APRS frequency while receiving; ignored in the other modes. */
    external fun setFrequency(freqHz: Int)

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
