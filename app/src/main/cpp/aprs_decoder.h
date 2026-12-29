// APRS (amateur radio position reporting) demodulator and AX.25 / APRS packet decoder.
// Two modems are supported: 1200 baud AFSK (Bell 202 tones over narrow-band FM) and
// 9600 baud FSK (G3RUH, scrambled).
// Pure C++ with no Android dependencies so it can be tested on the host.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "fm_channel.h"
#include "hdlc.h"

struct AprsStation {
    std::string name;             // callsign with SSID, or the name of an object or item
    std::string destination;
    std::string path;             // digipeaters, '*' marks the ones that repeated the packet
    std::string comment;

    bool hasPos = false;
    double lat = 0, lon = 0;
    char symbolTable = '/';
    char symbolCode = ' ';

    bool hasCourse = false;
    int courseDeg = 0;
    bool hasSpeed = false;
    double speedKt = 0;
    bool hasAlt = false;
    int altFt = 0;

    int64_t lastSeenMs = 0;
    uint32_t msgs = 0;
};

class AprsDecoder {
public:
    static constexpr uint32_t kSampleRate = FmChannel::kInputRate;
    // The dongle is tuned this far below the APRS frequency, which keeps the channel clear
    // of the receiver's own artefacts at the centre of the band.
    static constexpr int kTuneOffsetHz = 25000;

    AprsDecoder();

    // Selects the modem: 1200 (AFSK) or 9600 (G3RUH FSK). May be called while receiving.
    void setBaud(int baud) { baud_ = baud == 9600 ? 9600 : 1200; }
    int baud() const { return baud_; }

    // Feed interleaved unsigned 8-bit I/Q samples captured at kSampleRate, with the dongle
    // tuned kTuneOffsetHz below the APRS frequency.
    void processIQ(const uint8_t *iq, size_t len, int64_t nowMs);

    // Decode one AX.25 frame without its checksum. Returns true if it is a well-formed UI
    // frame; its APRS content, where understood, updates the station table.
    bool decodeFrame(const uint8_t *frame, size_t bytes, int64_t nowMs);

    // Thread-safe copy of the station table; drops stations not heard for timeoutMs.
    std::vector<AprsStation> snapshot(int64_t nowMs, int64_t timeoutMs = 3600000);

    uint64_t frameCount() const { return frames_; }
    void reset();

private:
    static constexpr int kSamplesPerBit = FmChannel::kOutputRate / 1200;
    static constexpr int kSlicers = 4;

    // Transmitters differ in how much they boost the high tone, so several decision
    // thresholds run side by side, each with its own bit clock.
    struct Slicer {
        float spaceGain = 1;
        uint32_t pll = 0;
        bool level = false;
        HdlcDeframer deframer;
    };

    // 9600 baud: the symbol clock is not recovered. One descrambler and deframer runs at
    // every sample phase and whichever lands near the middle of the bits delivers the frame.
    static constexpr int kFskSamplesPerBit = FmChannel::kOutputRate / 9600;
    struct FskPhase {
        uint32_t history = 0;      // received bits, newest in bit 0, for the descrambler
        HdlcDeframer deframer;
    };

    void onSample(float d, int64_t nowMs);
    void onFskSample(float d, int64_t nowMs);
    void onFrame(const std::vector<uint8_t> &frame, uint64_t window, int64_t nowMs);

    std::atomic<int> baud_{1200};
    FmChannel fm_;
    FmChannel fmWide_;                     // 9600 baud needs the wider channel filter
    float fskH1_ = 0, fskH2_ = 0;          // previous two discriminator samples
    float fskDc_ = 0;
    int fskPhase_ = 0;
    FskPhase fskPhases_[kFskSamplesPerBit];
    float dc_ = 0;
    float window_[kSamplesPerBit] = {0};   // the last bit period of audio
    int windowPos_ = 0;
    float markCos_[kSamplesPerBit], markSin_[kSamplesPerBit];     // 1200 Hz
    float spaceCos_[kSamplesPerBit], spaceSin_[kSamplesPerBit];   // 2200 Hz
    Slicer slicers_[kSlicers];
    std::vector<uint8_t> lastFrame_;
    uint64_t lastFrameSample_ = 0;
    uint64_t samples_ = 0;

    std::mutex mutex_;
    std::unordered_map<std::string, AprsStation> stations_;
    std::atomic<uint64_t> frames_{0};
};
