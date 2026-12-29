// JNI bridge: opens the RTL-SDR from an Android USB file descriptor, streams I/Q into the
// decoder of the selected receive mode (ADS-B, AIS or APRS) and exposes its table.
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
#include "ais_decoder.h"
#include "aprs_decoder.h"
#include "rtl-sdr.h"

#define TAG "zlpRTL"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

// Receive modes; the values are shared with ReceiveMode.kt.
constexpr int kModeAdsb = 0;
constexpr int kModeAis = 1;
constexpr int kModeAprs = 2;

constexpr uint32_t kAdsbFreqHz = 1090000000;
constexpr uint32_t kAdsbSampleRate = 2000000;
constexpr uint32_t kAdsbBufferBytes = 16 * 16384;
// The narrow-band modes run at a much lower sample rate: smaller transfers keep the delay short.
constexpr uint32_t kNarrowBufferBytes = 4 * 16384;

std::mutex g_lock;                 // guards start/stop
rtlsdr_dev_t *g_dev = nullptr;
std::thread g_reader;
std::atomic<bool> g_running{false};
std::atomic<uint64_t> g_bytes{0};
std::atomic<int> g_mode{kModeAdsb};
AdsbDecoder g_decoder;
AisDecoder g_ais;
AprsDecoder g_aprs;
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
    switch (g_mode.load()) {
        case kModeAis:
            g_ais.processIQ(buf, len, nowMs());
            break;
        case kModeAprs:
            g_aprs.processIQ(buf, len, nowMs());
            break;
        default:
            g_decoder.processIQ(buf, len, nowMs());
            break;
    }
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

// Where the dongle is tuned for the given mode. freqHz is the channel the user chose and
// only matters for APRS, whose frequency differs between regions.
uint32_t centerFreqHz(int mode, uint32_t freqHz) {
    switch (mode) {
        case kModeAis:
            return AisDecoder::kCenterFreqHz;
        case kModeAprs:
            return freqHz - AprsDecoder::kTuneOffsetHz;
        default:
            return kAdsbFreqHz;
    }
}

void appendField(std::string &out, const char *format, double value, bool present) {
    if (present) {
        char field[32];
        std::snprintf(field, sizeof(field), format, value);
        out += field;
    }
    out += '|';
}

// Free text goes into a '|'-separated line: drop control characters and the separator.
std::string sanitized(const std::string &text, bool keepSeparator) {
    std::string out = text;
    for (char &c : out) {
        const auto b = static_cast<unsigned char>(c);
        if (b < 0x20 || b == 0x7F || (!keepSeparator && c == '|')) c = ' ';
    }
    return out;
}

// One line per aircraft (empty field = unknown):
//   A|icaoHex|callsign|lat|lon|altFt|speedKt|headingDeg|vrateFpm|ageMs|msgs|
//     onGround(0/1)|squawk|emergency|speedIsAirspeed(0/1)
void appendAircraft(std::string &out, int64_t now) {
    char line[256];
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
}

// One line per vessel (empty field = unknown):
//   V|mmsi|kind(A/B/S/N)|name|callsign|lat|lon|sogKt|cogDeg|headingDeg|navStatus|shipType|
//     imo|destination|lengthM|beamM|draughtM|ageMs|msgs
void appendVessels(std::string &out, int64_t now) {
    char line[128];
    for (const Vessel &v : g_ais.snapshot(now)) {
        std::snprintf(line, sizeof(line), "V|%09u|%c|", v.mmsi, v.kind);
        out += line;
        out += sanitized(v.name, false) + '|' + sanitized(v.callsign, false) + '|';
        appendField(out, "%.5f", v.lat, v.hasPos);
        appendField(out, "%.5f", v.lon, v.hasPos);
        appendField(out, "%.1f", v.sogKt, v.hasSog);
        appendField(out, "%.1f", v.cogDeg, v.hasCog);
        appendField(out, "%.0f", v.headingDeg, v.hasHeading);
        appendField(out, "%.0f", v.navStatus, v.navStatus >= 0);
        appendField(out, "%.0f", v.shipType, v.shipType > 0);
        appendField(out, "%.0f", v.imo, v.imo > 0);
        out += sanitized(v.destination, false) + '|';
        appendField(out, "%.0f", v.lengthM, v.lengthM > 0);
        appendField(out, "%.0f", v.beamM, v.beamM > 0);
        appendField(out, "%.1f", v.draughtM, v.draughtM > 0);
        std::snprintf(line, sizeof(line), "%lld|%u\n",
                      static_cast<long long>(now - v.lastSeenMs), v.msgs);
        out += line;
    }
}

// One line per APRS station (empty field = unknown). The comment comes last because it is
// free text and may contain the separator:
//   P|name|lat|lon|symbolTable|symbolCode|courseDeg|speedKt|altFt|ageMs|msgs|destination|
//     path|comment
// The two symbol fields are character codes.
void appendStations(std::string &out, int64_t now) {
    char line[128];
    for (const AprsStation &s : g_aprs.snapshot(now)) {
        out += "P|" + sanitized(s.name, false) + '|';
        appendField(out, "%.5f", s.lat, s.hasPos);
        appendField(out, "%.5f", s.lon, s.hasPos);
        appendField(out, "%.0f", static_cast<unsigned char>(s.symbolTable), s.hasPos);
        appendField(out, "%.0f", static_cast<unsigned char>(s.symbolCode), s.hasPos);
        appendField(out, "%.0f", s.courseDeg, s.hasCourse);
        appendField(out, "%.1f", s.speedKt, s.hasSpeed);
        appendField(out, "%.0f", s.altFt, s.hasAlt);
        std::snprintf(line, sizeof(line), "%lld|%u|",
                      static_cast<long long>(now - s.lastSeenMs), s.msgs);
        out += line;
        out += sanitized(s.destination, false) + '|' + sanitized(s.path, false) + '|';
        out += sanitized(s.comment.substr(0, 200), true);
        out += '\n';
    }
}

}  // namespace

extern "C" {

// Returns 0 on success, negative on failure. mode is one of the kMode constants; freqHz and
// baud (1200 or 9600) are the APRS frequency and modem and are ignored by the other modes;
// gainTenthDb < 0 selects automatic gain.
JNIEXPORT jint JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_start(JNIEnv *, jobject, jint fd, jint mode,
                                               jint freqHz, jint baud, jint gainTenthDb,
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

    const bool narrow = mode == kModeAis || mode == kModeAprs;
    const uint32_t sampleRate = narrow ? static_cast<uint32_t>(FmChannel::kInputRate)
                                       : kAdsbSampleRate;
    const uint32_t center = centerFreqHz(mode, static_cast<uint32_t>(freqHz));
    bool ok = true;
    ok &= rtlsdr_set_sample_rate(g_dev, sampleRate) == 0;
    ok &= rtlsdr_set_center_freq(g_dev, center) == 0;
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
    LOGI("mode %d, %.4f MHz, %u S/s, bias tee %s", mode, center / 1e6, sampleRate,
         biasTee ? "on" : "off");

    rtlsdr_reset_buffer(g_dev);
    g_decoder.reset();
    g_ais.reset();
    g_aprs.reset();
    g_aprs.setBaud(baud);
    g_mode = mode;
    g_bytes = 0;
    g_running = true;
    const uint32_t bufferBytes = narrow ? kNarrowBufferBytes : kAdsbBufferBytes;
    g_reader = std::thread([bufferBytes] {
        int rc = rtlsdr_read_async(g_dev, onSamples, nullptr, 0, bufferBytes);
        LOGI("read loop ended: %d", rc);
        g_running = false;   // also reached when the dongle is unplugged
    });
    return 0;
}

JNIEXPORT void JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_stop(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_lock);
    stopLocked();
}

// Changes the gain while receiving; gainTenthDb < 0 selects automatic gain.
JNIEXPORT void JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_setGain(JNIEnv *, jobject, jint gainTenthDb) {
    std::lock_guard<std::mutex> lock(g_lock);
    applyGainLocked(gainTenthDb);
}

// Retunes to another APRS frequency while receiving; ignored in the other modes.
JNIEXPORT void JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_setFrequency(JNIEnv *, jobject, jint freqHz) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (!g_dev || g_mode.load() != kModeAprs) return;
    rtlsdr_set_center_freq(g_dev, centerFreqHz(kModeAprs, static_cast<uint32_t>(freqHz)));
    LOGI("APRS frequency: %.4f MHz", freqHz / 1e6);
}

// Switches the APRS modem between 1200 and 9600 baud; may be called while receiving.
JNIEXPORT void JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_setAprsBaud(JNIEnv *, jobject, jint baud) {
    g_aprs.setBaud(baud);
    LOGI("APRS modem: %d baud", g_aprs.baud());
}

// Gain steps of the opened tuner in tenths of a dB; empty until a device has been opened.
JNIEXPORT jintArray JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_gainSteps(JNIEnv *env, jobject) {
    std::lock_guard<std::mutex> lock(g_lock);
    jintArray out = env->NewIntArray(static_cast<jsize>(g_gains.size()));
    if (out && !g_gains.empty()) {
        env->SetIntArrayRegion(out, 0, static_cast<jsize>(g_gains.size()), g_gains.data());
    }
    return out;
}

// Tells the ADS-B decoder where the antenna is; NaN clears it.
JNIEXPORT void JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_setReceiverPosition(JNIEnv *, jobject, jdouble lat,
                                                             jdouble lon) {
    if (lat != lat || lon != lon) {
        g_decoder.clearReceiverPosition();
    } else {
        g_decoder.setReceiverPosition(lat, lon);
    }
}

// UTF-8 text. Line 1:  S|running|megabytesReceived|frames|deviceInfo
// Then one line per aircraft, vessel or APRS station, depending on the mode; see the
// append functions above. Returned as bytes because APRS comments are arbitrary text that
// is not always valid UTF-8.
JNIEXPORT jbyteArray JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_snapshot(JNIEnv *env, jobject) {
    const int64_t now = nowMs();
    const int mode = g_mode.load();
    uint64_t frames = g_decoder.frameCount();
    if (mode == kModeAis) frames = g_ais.frameCount();
    if (mode == kModeAprs) frames = g_aprs.frameCount();

    std::string out;
    char line[256];
    std::snprintf(line, sizeof(line), "S|%d|%.1f|%llu|", g_running.load() ? 1 : 0,
                  g_bytes.load() / 1048576.0, static_cast<unsigned long long>(frames));
    out += line;
    {
        std::lock_guard<std::mutex> lock(g_lock);
        out += sanitized(g_tunerInfo, true);
    }
    out += '\n';

    switch (mode) {
        case kModeAis:
            appendVessels(out, now);
            break;
        case kModeAprs:
            appendStations(out, now);
            break;
        default:
            appendAircraft(out, now);
            break;
    }

    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(out.size()));
    if (bytes) {
        env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(out.size()),
                                reinterpret_cast<const jbyte *>(out.data()));
    }
    return bytes;
}

}  // extern "C"
