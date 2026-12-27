// Mode S / ADS-B (1090 MHz) demodulator and decoder.
// Pure C++ with no Android dependencies so it can be tested on the host.
#pragma once

#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

struct Aircraft {
    uint32_t icao = 0;
    char callsign[9] = {0};

    bool hasPos = false;
    double lat = 0, lon = 0;
    int64_t posTimeMs = 0;
    int rejectedPositions = 0;   // consecutive positions that failed the plausibility check

    bool hasAlt = false;
    int altFt = 0;
    int64_t altTimeMs = 0;
    bool onGround = false;

    // Altitude and transponder code from replies that carry no checksum of their own
    // (DF4/5/20/21) wait here until a second reply agrees.
    bool hasPendingAlt = false;
    int pendingAltFt = 0;
    int64_t pendingAltTimeMs = 0;
    int pendingSquawk = -1;

    bool hasVel = false;
    double speedKt = 0, headingDeg = 0;
    bool speedIsAirspeed = false; // speed/heading are airspeed and magnetic heading, not ground
    bool hasVrate = false;
    int vrateFpm = 0;

    bool hasSquawk = false;
    int squawk = 0;               // four octal digits read as decimal, e.g. 7700
    int emergency = 0;            // ADS-B emergency state, 0 = none

    int64_t lastSeenMs = 0;
    uint32_t msgs = 0;            // accepted frames, including repaired ones
    uint32_t cleanMsgs = 0;       // frames that passed the CRC without repair

    // CPR state for global position decoding: [0] = even frame, [1] = odd frame.
    int cprLat[2] = {0, 0};
    int cprLon[2] = {0, 0};
    bool cprValid[2] = {false, false};
    int64_t cprTimeMs[2] = {0, 0};
    bool cprSurface[2] = {false, false};
};

class AdsbDecoder {
public:
    AdsbDecoder();

    // Feed interleaved unsigned 8-bit I/Q samples captured at 2 MS/s.
    void processIQ(const uint8_t *iq, size_t len, int64_t nowMs);

    // Decode one frame; the buffer must hold 14 bytes even for the short (56-bit) formats,
    // whose length follows from the downlink format in the first five bits.
    // Handles DF17/18 (ADS-B), DF11 (all-call reply / acquisition squitter) and
    // DF4/5/20/21 (altitude and identity replies). Returns true if it was accepted.
    bool decodeFrame(const uint8_t *frame, int64_t nowMs);

    // Length in bits of a frame with the given downlink format.
    static int frameBits(int df) { return df >= 16 ? 112 : 56; }

    // Where the antenna is. Needed to place aircraft on the ground and used to reject
    // positions that are impossibly far away.
    void setReceiverPosition(double lat, double lon);
    void clearReceiverPosition();

    // Thread-safe copy of the aircraft table; drops aircraft not heard for timeoutMs.
    // Aircraft are only reported once minCleanMessages intact frames were received from
    // them, which keeps the occasional noise frame with a valid checksum off the list.
    std::vector<Aircraft> snapshot(int64_t nowMs, int64_t timeoutMs = 60000,
                                   uint32_t minCleanMessages = 2);

    uint64_t frameCount() const { return frames_; }
    void reset();

    static uint32_t crc24(const uint8_t *msg, int bytes);

private:
    void demodulate(const uint16_t *data, float phase, float amplitude, float noise,
                    uint8_t *frame) const;
    bool decodeExtendedSquitter(const uint8_t *frame, int64_t nowMs);
    bool decodeAllCallReply(const uint8_t *m, int64_t nowMs);
    bool decodeAddressedReply(const uint8_t *m, int64_t nowMs);
    bool acceptAltitude(Aircraft &a, int altFt, int64_t nowMs);
    bool acceptSquawk(Aircraft &a, int squawk);
    void decodeAirbornePosition(Aircraft &a, const uint8_t *m, int64_t nowMs);
    void decodeSurfacePosition(Aircraft &a, const uint8_t *m, int64_t nowMs);
    void decodeVelocity(Aircraft &a, const uint8_t *m);
    void decodeStatus(Aircraft &a, const uint8_t *m);
    void updatePosition(Aircraft &a, double lat, double lon, int64_t nowMs);

    uint16_t magLut_[256 * 256];
    std::vector<uint16_t> mag_;      // magnitude buffer: carried-over tail + new samples
    size_t carried_ = 0;

    // CRC syndrome -> the one or two bit positions to flip (high byte, low byte; 0xFF = none).
    std::unordered_map<uint32_t, uint16_t> syndromeToBits_;

    std::mutex mutex_;
    std::unordered_map<uint32_t, Aircraft> aircraft_;
    uint64_t frames_ = 0;
    bool hasReceiver_ = false;
    double receiverLat_ = 0, receiverLon_ = 0;
};
