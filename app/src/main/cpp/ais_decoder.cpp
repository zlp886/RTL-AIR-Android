#include "ais_decoder.h"

#include <cmath>
#include <cstring>

namespace {

// Reads the bit fields of an AIS message. Bytes go over the air least significant bit first
// and the HDLC layer has already reassembled them; the fields are defined most significant
// bit first, so message bit i is bit (7 - i % 8) of byte i / 8.
class Bits {
public:
    Bits(const uint8_t *data, size_t bytes) : data_(data), bits_(bytes * 8) {}

    uint32_t u(size_t start, size_t len) const {
        uint32_t value = 0;
        for (size_t i = start; i < start + len; i++) {
            const uint32_t bit = i < bits_ ? (data_[i / 8] >> (7 - i % 8)) & 1u : 0u;
            value = (value << 1) | bit;
        }
        return value;
    }

    int32_t s(size_t start, size_t len) const {
        const uint32_t value = u(start, len);
        const uint32_t sign = 1u << (len - 1);
        return static_cast<int32_t>(value ^ sign) - static_cast<int32_t>(sign);
    }

    // Six-bit text; out must hold chars + 1 bytes. '@' ends the text, trailing spaces go.
    void text(size_t start, size_t chars, char *out) const {
        size_t n = 0;
        for (; n < chars; n++) {
            const uint32_t c = u(start + n * 6, 6);
            if (c == 0) break;
            out[n] = static_cast<char>(c < 32 ? c + 64 : c);
        }
        while (n > 0 && out[n - 1] == ' ') n--;
        out[n] = 0;
    }

private:
    const uint8_t *data_;
    size_t bits_;
};

// Longitude and latitude are in 1/10000 minute; 181 and 91 degrees mean "not available".
bool readPosition(const Bits &bits, size_t lonStart, double &lat, double &lon) {
    const double newLon = bits.s(lonStart, 28) / 600000.0;
    const double newLat = bits.s(lonStart + 28, 27) / 600000.0;
    if (std::fabs(newLon) > 180.0 || std::fabs(newLat) > 90.0) return false;
    lat = newLat;
    lon = newLon;
    return true;
}

void readMotion(const Bits &bits, size_t sogStart, size_t cogStart, Vessel &v) {
    const uint32_t sog = bits.u(sogStart, 10);
    v.hasSog = sog < 1023;
    if (v.hasSog) v.sogKt = sog / 10.0;
    const uint32_t cog = bits.u(cogStart, 12);
    v.hasCog = cog < 3600;
    if (v.hasCog) v.cogDeg = cog / 10.0;
    const uint32_t heading = bits.u(cogStart + 12, 9);
    v.hasHeading = heading < 360;
    if (v.hasHeading) v.headingDeg = static_cast<int>(heading);
}

// Distances from the position reference to bow, stern, port and starboard.
void readDimensions(const Bits &bits, size_t start, Vessel &v) {
    const int length = static_cast<int>(bits.u(start, 9) + bits.u(start + 9, 9));
    const int beam = static_cast<int>(bits.u(start + 18, 6) + bits.u(start + 24, 6));
    if (length > 0) v.lengthM = length;
    if (beam > 0) v.beamM = beam;
}

void copyIfPresent(char *dest, const char *src, size_t size) {
    if (src[0] != 0) std::strncpy(dest, src, size);
}

}  // namespace

AisDecoder::AisDecoder() : channels_{Channel(-25000), Channel(25000)} {}

void AisDecoder::reset() {
    for (Channel &channel : channels_) {
        channel.fm.reset();
        channel.h1 = channel.h2 = 0;
        channel.phase = 0;
        for (HdlcDeframer &deframer : channel.deframers) deframer.reset();
        channel.lastFrame.clear();
        channel.lastFrameSample = 0;
        channel.samples = 0;
    }
    std::lock_guard<std::mutex> lock(mutex_);
    vessels_.clear();
    frames_ = 0;
}

void AisDecoder::processIQ(const uint8_t *iq, size_t len, int64_t nowMs) {
    for (Channel &channel : channels_) {
        channel.fm.process(iq, len, [&](float d) { onSample(channel, d, nowMs); });
    }
}

void AisDecoder::onSample(Channel &channel, float d, int64_t nowMs) {
    // Light smoothing; GMSK carries one bit in the sign of the frequency deviation.
    const float smoothed = 0.25f * channel.h2 + 0.5f * channel.h1 + 0.25f * d;
    channel.h2 = channel.h1;
    channel.h1 = d;
    channel.samples++;

    HdlcDeframer &deframer = channel.deframers[channel.phase];
    if (++channel.phase == kSamplesPerBit) channel.phase = 0;
    if (!deframer.pushLevel(smoothed > 0)) return;

    // Neighbouring sample phases decode the same transmission: report it once.
    const std::vector<uint8_t> &frame = deframer.frame();
    const bool duplicate = frame == channel.lastFrame &&
                           channel.samples - channel.lastFrameSample < 4 * kSamplesPerBit;
    channel.lastFrame = frame;
    channel.lastFrameSample = channel.samples;
    if (!duplicate) decodeFrame(frame.data(), frame.size(), nowMs);
}

bool AisDecoder::decodeFrame(const uint8_t *frame, size_t bytes, int64_t nowMs) {
    if (bytes < 12) return false;
    const Bits bits(frame, bytes);
    const uint32_t type = bits.u(0, 6);
    const uint32_t mmsi = bits.u(8, 30);

    // Each message type has a fixed length, which also weeds out noise that happens to
    // carry a valid checksum.
    switch (type) {
        case 1: case 2: case 3: case 4: case 18:
            if (bytes != 21) return false;
            break;
        case 5:
            if (bytes != 53 && bytes != 54) return false;
            break;
        case 19:
            if (bytes != 39) return false;
            break;
        case 21:
            if (bytes < 34 || bytes > 45) return false;
            break;
        case 24:
            if (bytes != 20 && bytes != 21) return false;
            break;
        default:
            return false;
    }

    std::lock_guard<std::mutex> lock(mutex_);
    Vessel &v = vessels_[mmsi];
    v.mmsi = mmsi;
    v.lastSeenMs = nowMs;
    v.msgs++;
    frames_++;

    char text[21];
    switch (type) {
        case 1: case 2: case 3:   // class A position report
            v.kind = 'A';
            v.navStatus = static_cast<int>(bits.u(38, 4));
            readMotion(bits, 50, 116, v);
            if (readPosition(bits, 61, v.lat, v.lon)) v.hasPos = true;
            break;
        case 4:                   // base station report
            v.kind = 'S';
            if (readPosition(bits, 79, v.lat, v.lon)) v.hasPos = true;
            break;
        case 5:                   // class A static and voyage data
            v.kind = 'A';
            v.imo = bits.u(40, 30);
            bits.text(70, 7, text);
            copyIfPresent(v.callsign, text, sizeof(v.callsign));
            bits.text(112, 20, text);
            copyIfPresent(v.name, text, sizeof(v.name));
            v.shipType = static_cast<int>(bits.u(232, 8));
            readDimensions(bits, 240, v);
            v.draughtM = bits.u(294, 8) / 10.0;
            bits.text(302, 20, text);
            copyIfPresent(v.destination, text, sizeof(v.destination));
            break;
        case 18:                  // class B position report
            if (v.kind != 'A') v.kind = 'B';
            readMotion(bits, 46, 112, v);
            if (readPosition(bits, 57, v.lat, v.lon)) v.hasPos = true;
            break;
        case 19:                  // class B extended position report
            if (v.kind != 'A') v.kind = 'B';
            readMotion(bits, 46, 112, v);
            if (readPosition(bits, 57, v.lat, v.lon)) v.hasPos = true;
            bits.text(143, 20, text);
            copyIfPresent(v.name, text, sizeof(v.name));
            v.shipType = static_cast<int>(bits.u(263, 8));
            readDimensions(bits, 271, v);
            break;
        case 21:                  // aid to navigation
            v.kind = 'N';
            bits.text(43, 20, text);
            copyIfPresent(v.name, text, sizeof(v.name));
            if (readPosition(bits, 164, v.lat, v.lon)) v.hasPos = true;
            break;
        case 24:                  // class B static data, sent in two parts
            if (v.kind != 'A') v.kind = 'B';
            if (bits.u(38, 2) == 0) {
                bits.text(40, 20, text);
                copyIfPresent(v.name, text, sizeof(v.name));
            } else {
                v.shipType = static_cast<int>(bits.u(40, 8));
                bits.text(90, 7, text);
                copyIfPresent(v.callsign, text, sizeof(v.callsign));
                readDimensions(bits, 132, v);
            }
            break;
        default:
            break;
    }
    return true;
}

std::vector<Vessel> AisDecoder::snapshot(int64_t nowMs, int64_t timeoutMs) {
    std::lock_guard<std::mutex> lock(mutex_);
    std::vector<Vessel> out;
    for (auto it = vessels_.begin(); it != vessels_.end();) {
        if (nowMs - it->second.lastSeenMs > timeoutMs) {
            it = vessels_.erase(it);
        } else {
            out.push_back(it->second);
            ++it;
        }
    }
    return out;
}
