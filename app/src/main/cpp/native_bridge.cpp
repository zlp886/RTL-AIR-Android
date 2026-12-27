// JNI bridge: opens the RTL-SDR from an Android USB file descriptor, streams
// I/Q at 1090 MHz into the ADS-B decoder and exposes the aircraft table.
#include <jni.h>

#include <android/log.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstdio>
#include <mutex>
#include <cstdlib>
#include <string>
#include <thread>
#include <vector>

#include "adsb_decoder.h"
#include "rtl-sdr.h"

#define TAG "zlpRTL"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

constexpr uint32_t kAdsbFreqHz = 1090000000;
constexpr uint32_t kSampleRate = 2000000;
constexpr uint32_t kBufferBytes = 16 * 16384;

std::mutex g_lock;                 // guards start/stop
rtlsdr_dev_t *g_dev = nullptr;
std::thread g_reader;
std::atomic<bool> g_running{false};
std::atomic<uint64_t> g_bytes{0};
AdsbDecoder g_decoder;
std::string g_tunerInfo;
std::vector<int> g_gains;          // tuner gain steps in tenths of a dB, ascending

int64_t nowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

// librtlsdr reports everything on stderr, which Android discards: forward it to logcat.
void redirectStderrToLogcat() {
    static std::once_flag once;
    std::call_once(once, [] {
        int fds[2];
        if (pipe(fds) != 0) return;
        dup2(fds[1], STDERR_FILENO);
        close(fds[1]);
        setvbuf(stderr, nullptr, _IOLBF, 0);
        std::thread([fd = fds[0]] {
            FILE *in = fdopen(fd, "r");
            char line[512];
            while (in && fgets(line, sizeof(line), in)) {
                __android_log_write(ANDROID_LOG_INFO, "librtlsdr", line);
            }
        }).detach();
    });
}

void onSamples(unsigned char *buf, uint32_t len, void *) {
    g_bytes += len;
    g_decoder.processIQ(buf, len, nowMs());
}

// gainTenthDb < 0 hands gain control to the tuner (AGC); otherwise the nearest step is used.
void applyGainLocked(int gainTenthDb) {
    if (!g_dev) return;
    if (gainTenthDb < 0) {
        rtlsdr_set_tuner_gain_mode(g_dev, 0);
        LOGI("gain: automatic");
        return;
    }
    int gain = gainTenthDb;
    if (!g_gains.empty()) {
        gain = g_gains.front();
        for (int step : g_gains) {
            if (std::abs(step - gainTenthDb) < std::abs(gain - gainTenthDb)) gain = step;
        }
    }
    rtlsdr_set_tuner_gain_mode(g_dev, 1);
    rtlsdr_set_tuner_gain(g_dev, gain);
    LOGI("gain: %.1f dB", gain / 10.0);
}

void stopLocked() {
    if (g_dev) rtlsdr_cancel_async(g_dev);
    if (g_reader.joinable()) g_reader.join();
    if (g_dev) {
        // The dongle keeps the antenna feed on after it is closed: never leave it powered.
        rtlsdr_set_bias_tee(g_dev, 0);
        rtlsdr_close(g_dev);
        g_dev = nullptr;
    }
    g_running = false;
}

}  // namespace

extern "C" {

// Returns 0 on success, negative on failure. gainTenthDb < 0 selects automatic gain.
JNIEXPORT jint JNICALL
Java_com_example_zlprtl_sdr_RtlAdsbNative_start(JNIEnv *, jobject, jint fd, jint gainTenthDb,
                                                jboolean biasTee) {
    std::lock_guard<std::mutex> lock(g_lock);
    redirectStderrToLogcat();
    stopLocked();

    int r = rtlsdr_open(&g_dev, static_cast<uint32_t>(fd));
    if (r < 0 || !g_dev) {
        LOGE("rtlsdr_open failed: %d", r);
        g_dev = nullptr;
        return -1;
    }

    char manufact[256] = {0}, product[256] = {0}, serial[256] = {0};
    rtlsdr_get_usb_strings(g_dev, manufact, product, serial);
    g_tunerInfo = std::string(manufact) + " " + product +
                  " (tuner " + std::to_string(rtlsdr_get_tuner_type(g_dev)) + ")";
    LOGI("opened: %s", g_tunerInfo.c_str());

    bool ok = true;
    ok &= rtlsdr_set_sample_rate(g_dev, kSampleRate) == 0;
    ok &= rtlsdr_set_center_freq(g_dev, kAdsbFreqHz) == 0;
    if (!ok) {
        LOGE("failed to set sample rate / frequency");
        stopLocked();
        return -2;
    }

    rtlsdr_set_agc_mode(g_dev, 0);
    int gains[128];
    int n = rtlsdr_get_tuner_gains(g_dev, gains);
    g_gains.assign(gains, gains + (n > 0 ? n : 0));
    applyGainLocked(gainTenthDb);
    rtlsdr_set_bias_tee(g_dev, biasTee ? 1 : 0);
    LOGI("1090 MHz, 2 MS/s, bias tee %s", biasTee ? "on" : "off");

    rtlsdr_reset_buffer(g_dev);
    g_decoder.reset();
    g_bytes = 0;
    g_running = true;
    g_reader = std::thread([] {
        int rc = rtlsdr_read_async(g_dev, onSamples, nullptr, 0, kBufferBytes);
        LOGI("read loop ended: %d", rc);
        g_running = false;   // also reached when the dongle is unplugged
    });
    return 0;
}

JNIEXPORT void JNICALL
Java_com_example_zlprtl_sdr_RtlAdsbNative_stop(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_lock);
    stopLocked();
}

// Changes the gain while receiving; gainTenthDb < 0 selects automatic gain.
JNIEXPORT void JNICALL
Java_com_example_zlprtl_sdr_RtlAdsbNative_setGain(JNIEnv *, jobject, jint gainTenthDb) {
    std::lock_guard<std::mutex> lock(g_lock);
    applyGainLocked(gainTenthDb);
}

// Gain steps of the opened tuner in tenths of a dB; empty until a device has been opened.
JNIEXPORT jintArray JNICALL
Java_com_example_zlprtl_sdr_RtlAdsbNative_gainSteps(JNIEnv *env, jobject) {
    std::lock_guard<std::mutex> lock(g_lock);
    jintArray out = env->NewIntArray(static_cast<jsize>(g_gains.size()));
    if (out && !g_gains.empty()) {
        env->SetIntArrayRegion(out, 0, static_cast<jsize>(g_gains.size()), g_gains.data());
    }
    return out;
}

// Tells the decoder where the antenna is; NaN clears it.
JNIEXPORT void JNICALL
Java_com_example_zlprtl_sdr_RtlAdsbNative_setReceiverPosition(JNIEnv *, jobject, jdouble lat,
                                                              jdouble lon) {
    if (lat != lat || lon != lon) {
        g_decoder.clearReceiverPosition();
    } else {
        g_decoder.setReceiverPosition(lat, lon);
    }
}

// Line 1:  S|running|megabytesReceived|frames|deviceInfo
// Then one line per aircraft (empty field = unknown):
//   A|icaoHex|callsign|lat|lon|altFt|speedKt|headingDeg|vrateFpm|ageMs|msgs|
//     onGround(0/1)|squawk|emergency|speedIsAirspeed(0/1)
JNIEXPORT jstring JNICALL
Java_com_example_zlprtl_sdr_RtlAdsbNative_snapshot(JNIEnv *env, jobject) {
    int64_t now = nowMs();
    std::string out;
    char line[256];
    std::snprintf(line, sizeof(line), "S|%d|%.1f|%llu|", g_running.load() ? 1 : 0,
                  g_bytes.load() / 1048576.0,
                  static_cast<unsigned long long>(g_decoder.frameCount()));
    out += line;
    {
        std::lock_guard<std::mutex> lock(g_lock);
        out += g_tunerInfo;
    }
    out += '\n';

    for (const Aircraft &a : g_decoder.snapshot(now)) {
        std::snprintf(line, sizeof(line), "A|%06X|%s|", a.icao, a.callsign);
        out += line;
        if (a.hasPos) {
            std::snprintf(line, sizeof(line), "%.5f|%.5f|", a.lat, a.lon);
            out += line;
        } else {
            out += "||";
        }
        if (a.hasAlt) out += std::to_string(a.altFt);
        out += '|';
        if (a.hasVel) {
            std::snprintf(line, sizeof(line), "%.0f|%.0f|", a.speedKt, a.headingDeg);
            out += line;
        } else {
            out += "||";
        }
        if (a.hasVrate) out += std::to_string(a.vrateFpm);
        std::snprintf(line, sizeof(line), "|%lld|%u|%d|",
                      static_cast<long long>(now - a.lastSeenMs), a.msgs, a.onGround ? 1 : 0);
        out += line;
        if (a.hasSquawk) {
            std::snprintf(line, sizeof(line), "%04d", a.squawk);
            out += line;
        }
        std::snprintf(line, sizeof(line), "|%d|%d\n", a.emergency, a.speedIsAirspeed ? 1 : 0);
        out += line;
    }
    return env->NewStringUTF(out.c_str());
}

}  // extern "C"
