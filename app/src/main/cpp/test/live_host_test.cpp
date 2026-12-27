// Live reception check on the development machine, using the same vendored
// librtlsdr sources and decoder as the app (not part of the APK).
// Build and run from this directory:
//   R=../third_party/rtl-sdr-blog
//   for f in librtlsdr tuner_e4k tuner_fc0012 tuner_fc0013 tuner_fc2580 tuner_r82xx; do
//     cc -w -O2 -c -Drtlsdr_STATIC -I$R/include -I/opt/homebrew/include/libusb-1.0 $R/src/$f.c -o /tmp/$f.o; done
//   c++ -std=c++17 -O2 -Drtlsdr_STATIC -I.. -I$R/include live_host_test.cpp ../adsb_decoder.cpp /tmp/librtlsdr.o \
//     /tmp/tuner_*.o -L/opt/homebrew/lib -lusb-1.0 -o /tmp/live_host_test && /tmp/live_host_test 30
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <thread>

#include "adsb_decoder.h"
#include "rtl-sdr.h"

static AdsbDecoder g_decoder;
static uint64_t g_bytes = 0;
static uint64_t g_magSum = 0;
static int g_peak = 0;

static int64_t nowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

static void onSamples(unsigned char *buf, uint32_t len, void *) {
    g_bytes += len;
    for (uint32_t i = 0; i < len; i += 64) {
        int d = abs(buf[i] - 127);
        g_magSum += d;
        if (d > g_peak) g_peak = d;
    }
    g_decoder.processIQ(buf, len, nowMs());
}

int main(int argc, char **argv) {
    int seconds = argc > 1 ? atoi(argv[1]) : 30;
    rtlsdr_dev_t *dev = nullptr;
    if (rtlsdr_open(&dev, 0) < 0 || !dev) {
        std::printf("rtlsdr_open failed\n");
        return 1;
    }
    rtlsdr_set_sample_rate(dev, 2000000);
    rtlsdr_set_center_freq(dev, 1090000000);
    rtlsdr_set_agc_mode(dev, 0);
    rtlsdr_set_tuner_gain_mode(dev, 1);
    int gains[128];
    int n = rtlsdr_get_tuner_gains(dev, gains);
    rtlsdr_set_tuner_gain(dev, n > 0 ? gains[n - 1] : 496);
    std::printf("tuner type %d, gain %.1f dB, listening %d s\n", rtlsdr_get_tuner_type(dev),
                (n > 0 ? gains[n - 1] : 496) / 10.0, seconds);
    rtlsdr_reset_buffer(dev);

    std::thread stopper([&] {
        std::this_thread::sleep_for(std::chrono::seconds(seconds));
        rtlsdr_cancel_async(dev);
    });
    rtlsdr_read_async(dev, onSamples, nullptr, 0, 16 * 16384);
    stopper.join();
    rtlsdr_close(dev);

    std::printf("received %.1f MB (expected ~%.0f), mean |I-127| %.1f, peak %d\n",
                g_bytes / 1048576.0, seconds * 4000000.0 / 1048576.0,
                g_bytes ? g_magSum * 64.0 / g_bytes : 0.0, g_peak);
    std::printf("frames: %llu\n", static_cast<unsigned long long>(g_decoder.frameCount()));
    for (const Aircraft &a : g_decoder.snapshot(nowMs())) {
        std::printf("%06X %-8s msgs=%-4u", a.icao, a.callsign, a.msgs);
        if (a.hasAlt) std::printf(" alt=%dft", a.altFt);
        if (a.hasVel) std::printf(" %.0fkt %.0fdeg %+dfpm", a.speedKt, a.headingDeg, a.vrateFpm);
        if (a.hasPos) std::printf(" pos=%.4f,%.4f", a.lat, a.lon);
        std::printf("\n");
    }
    return 0;
}
