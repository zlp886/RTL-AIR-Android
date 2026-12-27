package com.example.zlprtl.sdr

/** JNI entry points implemented in `src/main/cpp/native_bridge.cpp`. */
object RtlAdsbNative {

    init {
        System.loadLibrary("zlprtl")
    }

    /**
     * Opens the dongle behind [fd] (from `UsbDeviceConnection.getFileDescriptor()`) and starts
     * receiving on 1090 MHz. A negative [gainTenthDb] selects automatic gain.
     * Returns 0 on success.
     */
    external fun start(fd: Int, gainTenthDb: Int, biasTee: Boolean): Int

    /** Changes the gain while receiving. A negative [gainTenthDb] selects automatic gain. */
    external fun setGain(gainTenthDb: Int)

    /** Gain steps of the opened tuner in tenths of a dB; empty until a device was opened. */
    external fun gainSteps(): IntArray

    /**
     * Tells the decoder where the antenna is, which lets it place aircraft on the ground and
     * reject impossible positions. Pass NaN to clear it.
     */
    external fun setReceiverPosition(lat: Double, lon: Double)

    external fun stop()

    /** Text snapshot of receiver statistics and the aircraft table; see native_bridge.cpp. */
    external fun snapshot(): String
}
