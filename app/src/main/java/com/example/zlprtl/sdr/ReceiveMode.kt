package com.example.zlprtl.sdr

import androidx.annotation.StringRes
import com.example.zlprtl.R

/** What the dongle listens to. [nativeId] is shared with native_bridge.cpp. */
enum class ReceiveMode(val nativeId: Int, @StringRes val runningRes: Int) {
    /** Aircraft on 1090 MHz. */
    ADSB(0, R.string.status_running),

    /** Ships on 161.975 and 162.025 MHz. */
    AIS(1, R.string.status_running_ais),

    /** Amateur radio stations; the frequency depends on the region. */
    APRS(2, R.string.status_running_aprs),

    /** Air traffic control voice (AM) on a channel the user picks. */
    AIRBAND(3, R.string.status_running_airband),

    /** Slow-scan television pictures (FM) from the International Space Station. */
    SSTV(4, R.string.status_running_sstv),
}

/** A commonly used APRS frequency and the region that uses it; 1200 baud unless noted. */
data class AprsFrequency(val hz: Int, @StringRes val regionRes: Int) {

    companion object {
        val ALL = listOf(
            AprsFrequency(144_640_000, R.string.aprs_region_japan_china),
            AprsFrequency(144_660_000, R.string.aprs_region_japan_9600),
            AprsFrequency(144_390_000, R.string.aprs_region_north_america),
            AprsFrequency(144_800_000, R.string.aprs_region_europe),
            AprsFrequency(145_175_000, R.string.aprs_region_australia),
            AprsFrequency(144_575_000, R.string.aprs_region_new_zealand),
        )
        val DEFAULT = ALL.first()
    }
}
