// JNI bridge: opens the RTL-SDR from an Android USB file descriptor, streams I/Q into the
// decoder of the selected receive mode (ADS-B, AIS, APRS, airband voice or space station
// pictures) and exposes its table, audio or pictures.
#include <jni.h>

#include <android/log.h>
#include <unistd.h>

#include <algorithm>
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
#include "am_receiver.h"
#include "aprs_decoder.h"
#include "rtl-sdr.h"
#include "sstv_receiver.h"

#define TAG "zlpRTL"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

// Receive modes; the values are shared with ReceiveMode.kt.
constexpr int kModeAdsb = 0;
constexpr int kModeAis = 1;
constexpr int kModeAprs = 2;
constexpr int kModeAirband = 3;
constexpr int kModeSstv = 4;

constexpr uint32_t kAdsbFreqHz = 1090000000;
constexpr uint32_t kAdsbSampleRate = 2000000;
constexpr uint32_t kAdsbBufferBytes = 16 * 16384;
// The narrow-band modes run at a much lower sample rate: smaller transfers keep the delay short.
constexpr uint32_t kNarrowBufferBytes = 4 * 16384;
// Voice is heard live, so it gets the shortest transfers: 28 ms each.
constexpr uint32_t kVoiceBufferBytes = 16384;

std::mutex g_lock;                 // guards start/stop
rtlsdr_dev_t *g_dev = nullptr;
std::thread g_reader;
std::atomic<bool> g_running{false};
std::atomic<uint64_t> g_bytes{0};
std::atomic<int> g_mode{kModeAdsb};
AdsbDecoder g_decoder;
AisDecoder g_ais;
AprsDecoder g_aprs;
AmReceiver g_am;
SstvReceiver g_sstv;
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
        case kModeAirband:
            g_am.processIQ(buf, len);
            break;
        case kModeSstv:
            g_sstv.processIQ(buf, len);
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
// only matters for the modes in which the user picks it: APRS, airband voice and pictures.
uint32_t centerFreqHz(int mode, uint32_t freqHz) {
    switch (mode) {
        case kModeAis:
            return AisDecoder::kCenterFreqHz;
        case kModeAprs:
            return freqHz - AprsDecoder::kTuneOffsetHz;
        case kModeAirband:
            return freqHz - AmReceiver::kTuneOffsetHz;
        case kModeSstv:
            return freqHz - SstvReceiver::kTuneOffsetHz;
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

// Returns 0 on success, negative on failure. mode is one of the kMode constants; freqHz is
// the APRS, airband or picture channel and baud (1200 or 9600) the APRS modem, both ignored by the
// modes they do not apply to; gainTenthDb < 0 selects automatic gain.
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

    const bool voice = mode == kModeAirband || mode == kModeSstv;
    const bool narrow = mode == kModeAis || mode == kModeAprs || voice;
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
    g_am.reset();
    g_sstv.reset();
    g_mode = mode;
    g_bytes = 0;
    g_running = true;
    const uint32_t bufferBytes = voice ? kVoiceBufferBytes
                                 : narrow ? kNarrowBufferBytes : kAdsbBufferBytes;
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

// Retunes to another APRS, airband or picture channel while receiving; ignored in the
// other modes.
JNIEXPORT void JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_setFrequency(JNIEnv *, jobject, jint freqHz) {
    std::lock_guard<std::mutex> lock(g_lock);
    const int mode = g_mode.load();
    if (!g_dev || (mode != kModeAprs && mode != kModeAirband && mode != kModeSstv)) return;
    rtlsdr_set_center_freq(g_dev, centerFreqHz(mode, static_cast<uint32_t>(freqHz)));
    LOGI("frequency: %.4f MHz", freqHz / 1e6);
}

// With the squelch on, airband audio is silent while nobody is transmitting.
JNIEXPORT void JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_setSquelch(JNIEnv *, jobject, jboolean enabled) {
    g_am.setSquelch(enabled);
}

// Fills the array with the audio of the airband or picture receiver (16 kHz mono) and
// returns the number of samples, which is 0 if none arrived within a tenth of a second.
JNIEXPORT jint JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_readAudio(JNIEnv *env, jobject, jshortArray out) {
    int16_t samples[2048];
    const size_t capacity = std::min<size_t>(env->GetArrayLength(out), 2048);
    const size_t n = g_mode.load() == kModeSstv ? g_sstv.readAudio(samples, capacity, 100)
                                                : g_am.readAudio(samples, capacity, 100);
    if (n > 0) env->SetShortArrayRegion(out, 0, static_cast<jsize>(n), samples);
    return static_cast<jint>(n);
}

// Copies a space station picture into the array, which must hold 320 x 240 pixels
// (0xAARRGGBB). With completed false it is the picture being received and the result is
// the number of its lines that have arrived; with completed true it is the last finished
// picture and the result is how many have been finished. A result of 0 means there is no
// such picture and nothing was copied.
JNIEXPORT jint JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_sstvPicture(JNIEnv *env, jobject, jintArray out,
                                                     jboolean completed) {
    constexpr int kPixels = SstvDecoder::kWidth * SstvDecoder::kHeight;
    if (env->GetArrayLength(out) < kPixels) return 0;
    std::vector<uint32_t> pixels(kPixels);
    const int result = completed ? g_sstv.decoder().copyCompleted(pixels.data())
                                 : g_sstv.decoder().copyCurrent(pixels.data());
    if (result > 0) {
        env->SetIntArrayRegion(out, 0, kPixels, reinterpret_cast<const jint *>(pixels.data()));
    }
    return result;
}

// Decodes a recording (16 kHz mono) and copies the pictures found in it into the array,
// 320 x 240 pixels each, oldest first, as many as fit. Returns how many were copied.
// Works on its own decoder, so it can run while the receiver is doing something else.
JNIEXPORT jint JNICALL
Java_com_example_zlprtl_sdr_RtlSdrNative_sstvDecodeRecording(JNIEnv *env, jobject,
                                                             jshortArray audio, jintArray out) {
    constexpr int kPixels = SstvDecoder::kWidth * SstvDecoder::kHeight;
    const auto capacity = static_cast<size_t>(env->GetArrayLength(out) / kPixels);
    const auto count = static_cast<size_t>(env->GetArrayLength(audio));
    if (capacity == 0 || count == 0) return 0;
    std::vector<int16_t> samples(count);
    env->GetShortArrayRegion(audio, 0, static_cast<jsize>(count), samples.data());
    const auto pictures = SstvDecoder::decodeRecording(samples.data(), count, capacity);
    for (size_t k = 0; k < pictures.size(); k++) {
        env->SetIntArrayRegion(out, static_cast<jsize>(k * kPixels), kPixels,
                               reinterpret_cast<const jint *>(pictures[k].data()));
    }
    return static_cast<jint>(pictures.size());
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
// append functions above. Airband voice has a single line instead:
//   R|channelLevelDb|carrierPresent(0/1)
// and so have space station pictures:
//   T|levelDb|signalPresent(0/1)|signalOffsetHz|linesOfPictureInProgress|picturesFinished
// Returned as bytes because APRS comments are arbitrary text that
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
        case kModeAirband:
            std::snprintf(line, sizeof(line), "R|%.1f|%d\n", g_am.levelDb(),
                          g_am.signalPresent() ? 1 : 0);
            out += line;
            break;
        case kModeSstv:
            std::snprintf(line, sizeof(line), "T|%.1f|%d|%.0f|%d|%d\n", g_sstv.levelDb(),
                          g_sstv.signalPresent() ? 1 : 0, g_sstv.offsetHz(),
                          g_sstv.decoder().currentLines(), g_sstv.decoder().completedCount());
            out += line;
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
