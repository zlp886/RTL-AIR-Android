// AIS (marine Automatic Identification System, 161.975 / 162.025 MHz) demodulator and decoder.
// Pure C++ with no Android dependencies so it can be tested on the host.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <unordered_map>
#include <vector>

#include "fm_channel.h"
#include "hdlc.h"

struct Vessel {
    uint32_t mmsi = 0;
    // 'A' / 'B' = class A / B ship, 'S' = base station, 'N' = aid to navigation.
    // Every accepted message sets it; 0 only until then.
    char kind = 0;
    char name[21] = {0};
    char callsign[8] = {0};
    char destination[21] = {0};

    bool hasPos = false;
    double lat = 0, lon = 0;
    bool hasSog = false;
    double sogKt = 0;             // speed over ground
    bool hasCog = false;
    double cogDeg = 0;            // course over ground
    bool hasHeading = false;
    int headingDeg = 0;           // true heading

    int navStatus = -1;           // navigational status 0..15, -1 = not received
    int shipType = 0;             // ship and cargo type, 0 = not received
    uint32_t imo = 0;
    int lengthM = 0, beamM = 0;
    double draughtM = 0;

    int64_t lastSeenMs = 0;
    uint32_t msgs = 0;
};

class AisDecoder {
public:
    // Tuned halfway between the two AIS channels, which sit 25 kHz either side.
    static constexpr uint32_t kCenterFreqHz = 162000000;
    static constexpr uint32_t kSampleRate = FmChannel::kInputRate;

    AisDecoder();

    // Feed interleaved unsigned 8-bit I/Q samples captured at kSampleRate around kCenterFreqHz.
    void processIQ(const uint8_t *iq, size_t len, int64_t nowMs);

    // Decode one message as it came out of the HDLC layer (bytes least significant bit
    // first, without the checksum). Handles position reports (types 1-3, 18, 19), static
    // data (5, 24), base stations (4) and aids to navigation (21).
    // Returns true if it was accepted.
    bool decodeFrame(const uint8_t *frame, size_t bytes, int64_t nowMs);

    // Thread-safe copy of the vessel table; drops vessels not heard for timeoutMs.
    std::vector<Vessel> snapshot(int64_t nowMs, int64_t timeoutMs = 600000);

    uint64_t frameCount() const { return frames_; }
    void reset();

private:
    static constexpr int kSamplesPerBit = FmChannel::kOutputRate / 9600;

    struct Channel {
        explicit Channel(int offsetHz) : fm(offsetHz, 11000) {}

        FmChannel fm;
        float h1 = 0, h2 = 0;                    // previous two discriminator samples
        int phase = 0;
        // The symbol clock is not recovered: one deframer runs at every sample phase and
        // whichever lands near the middle of the bits delivers the frame.
        HdlcDeframer deframers[kSamplesPerBit];
        std::vector<uint8_t> lastFrame;
        uint64_t lastFrameSample = 0;
        uint64_t samples = 0;
    };

    void onSample(Channel &channel, float d, int64_t nowMs);

    Channel channels_[2];

    std::mutex mutex_;
    std::unordered_map<uint32_t, Vessel> vessels_;
    std::atomic<uint64_t> frames_{0};
};
