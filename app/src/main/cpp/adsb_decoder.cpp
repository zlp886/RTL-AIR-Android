#include "adsb_decoder.h"

#include <cmath>
#include <cstdlib>
#include <cstring>

namespace {

constexpr int kPreambleSamples = 16;   // 8 us at 2 MS/s
constexpr int kFrameBits = 112;
constexpr int kFrameBytes = kFrameBits / 8;
constexpr int kFrameSamples = kFrameBits * 2;
constexpr int kWindow = kPreambleSamples + kFrameSamples;
constexpr uint32_t kCrcPoly = 0xFFF409;

constexpr int64_t kCprPairMaxAgeMs = 10000;
constexpr int64_t kPositionReferenceMaxAgeMs = 60000;  // how long an own fix stays a reference
constexpr double kMaxSpeedKmPerS = 0.6;                // ~1170 kt, above any airliner
constexpr double kPositionSlackKm = 3.0;
constexpr double kMaxRangeKm = 700.0;                  // beyond the radio horizon at 1090 MHz
constexpr int kMaxRejectedPositions = 3;
constexpr double kCprScale = 131072.0;

constexpr int kShortFrameBytes = 7;
constexpr int64_t kAltitudeReferenceMaxAgeMs = 30000;
constexpr int64_t kPendingAltitudeMaxAgeMs = 15000;
constexpr int kAltitudeSlackFt = 1500;
constexpr int kMaxClimbFtPerS = 100;                   // 6000 ft/min
constexpr int kPendingAltitudeToleranceFt = 1000;

uint32_t g_crcTable[256];

struct CrcTableInit {
    CrcTableInit() {
        for (uint32_t i = 0; i < 256; i++) {
            uint32_t c = i << 16;
            for (int b = 0; b < 8; b++) {
                c = (c & 0x800000) ? ((c << 1) ^ kCrcPoly) : (c << 1);
            }
            g_crcTable[i] = c & 0xFFFFFF;
        }
    }
} g_crcTableInit;

double mod(double a, double b) {
    double r = std::fmod(a, b);
    return r < 0 ? r + b : r;
}

// Number of longitude zones for a given latitude (CPR "NL" function).
int cprNL(double lat) {
    lat = std::fabs(lat);
    if (lat < 1e-9) return 59;
    if (lat >= 87.0) return lat > 87.0 ? 1 : 2;
    const double nz = 15.0;
    double a = 1.0 - std::cos(M_PI / (2.0 * nz));
    double c = std::cos(M_PI / 180.0 * lat);
    return static_cast<int>(std::floor(2.0 * M_PI / std::acos(1.0 - a / (c * c))));
}

double normalizeLon(double lon) {
    lon = mod(lon + 180.0, 360.0) - 180.0;
    return lon;
}

// Great-circle distance in kilometres.
double distanceKm(double lat1, double lon1, double lat2, double lon2) {
    const double rad = M_PI / 180.0;
    double dLat = (lat2 - lat1) * rad, dLon = (lon2 - lon1) * rad;
    double h = std::sin(dLat / 2) * std::sin(dLat / 2) +
               std::cos(lat1 * rad) * std::cos(lat2 * rad) * std::sin(dLon / 2) * std::sin(dLon / 2);
    return 2.0 * 6371.0 * std::asin(std::sqrt(h < 1.0 ? h : 1.0));
}

// Globally unambiguous airborne CPR decoding from an even/odd pair.
bool cprGlobalAirborne(const int *cprLat, const int *cprLon, bool latestIsOdd,
                       double &lat, double &lon) {
    double lat0 = cprLat[0], lat1 = cprLat[1];
    double lon0 = cprLon[0], lon1 = cprLon[1];

    double j = std::floor((59.0 * lat0 - 60.0 * lat1) / kCprScale + 0.5);
    double rlat0 = 360.0 / 60.0 * (mod(j, 60.0) + lat0 / kCprScale);
    double rlat1 = 360.0 / 59.0 * (mod(j, 59.0) + lat1 / kCprScale);
    if (rlat0 >= 270.0) rlat0 -= 360.0;
    if (rlat1 >= 270.0) rlat1 -= 360.0;
    if (rlat0 < -90.0 || rlat0 > 90.0 || rlat1 < -90.0 || rlat1 > 90.0) return false;
    if (cprNL(rlat0) != cprNL(rlat1)) return false;  // pair straddles a zone boundary

    int nl = cprNL(latestIsOdd ? rlat1 : rlat0);
    int ni = latestIsOdd ? nl - 1 : nl;
    if (ni < 1) ni = 1;
    double mm = std::floor((lon0 * (nl - 1) - lon1 * nl) / kCprScale + 0.5);
    lon = 360.0 / ni * (mod(mm, ni) + (latestIsOdd ? lon1 : lon0) / kCprScale);
    lat = latestIsOdd ? rlat1 : rlat0;
    lon = normalizeLon(lon);
    return true;
}

// Locally unambiguous CPR decoding of a single frame relative to a nearby reference.
bool cprLocal(double refLat, double refLon, int cprLat, int cprLon, int odd, bool surface,
              double &lat, double &lon) {
    double span = surface ? 90.0 : 360.0;
    double dLat = span / (60 - odd);
    double j = std::floor(refLat / dLat) +
               std::floor(0.5 + mod(refLat, dLat) / dLat - cprLat / kCprScale);
    lat = dLat * (j + cprLat / kCprScale);
    if (lat < -90.0 || lat > 90.0) return false;

    int nl = cprNL(lat) - odd;
    if (nl < 1) nl = 1;
    double dLon = span / nl;
    double mm = std::floor(refLon / dLon) +
                std::floor(0.5 + mod(refLon, dLon) / dLon - cprLon / kCprScale);
    lon = normalizeLon(dLon * (mm + cprLon / kCprScale));
    return true;
}

// Ground speed in knots from the surface "movement" field; negative if not available.
double surfaceSpeedKt(int movement) {
    if (movement <= 0 || movement >= 125) return -1.0;
    if (movement == 1) return 0.0;
    if (movement <= 8) return 0.125 + (movement - 2) * 0.125;
    if (movement <= 12) return 1.0 + (movement - 9) * 0.25;
    if (movement <= 38) return 2.0 + (movement - 13) * 0.5;
    if (movement <= 93) return 15.0 + (movement - 39) * 1.0;
    if (movement <= 108) return 70.0 + (movement - 94) * 2.0;
    if (movement <= 123) return 100.0 + (movement - 109) * 5.0;
    return 175.0;
}

// Transponder code from the 13-bit identity field (bits C1 A1 C2 A2 C4 A4 X B1 D1 B2 D2 B4 D4).
int squawkFromId13(int id) {
    int a = ((id >> 11) & 1) | ((id >> 9) & 1) << 1 | ((id >> 7) & 1) << 2;
    int b = ((id >> 5) & 1) | ((id >> 3) & 1) << 1 | ((id >> 1) & 1) << 2;
    int c = ((id >> 12) & 1) | ((id >> 10) & 1) << 1 | ((id >> 8) & 1) << 2;
    int d = ((id >> 4) & 1) | ((id >> 2) & 1) << 1 | (id & 1) << 2;
    return a * 1000 + b * 100 + c * 10 + d;
}

// Barometric altitude in feet from the 13-bit altitude code of DF4/20. Returns false when
// the altitude is absent or in an encoding that is not handled (metric, 100 ft Gillham).
bool altitudeFromAc13(int ac, int &altFt) {
    if (ac == 0 || (ac & 0x40) || !(ac & 0x10)) return false;
    int n = ((ac & 0x1F80) >> 2) | ((ac & 0x20) >> 1) | (ac & 0x0F);
    altFt = n * 25 - 1000;
    return true;
}

// Eight 6-bit characters following the first byte of an identification message.
// Returns false if any of them is not a letter, digit or space, or if all are blank.
bool decodeCallsign(const uint8_t *me, char *out) {
    static const char kCharset[] =
        "#ABCDEFGHIJKLMNOPQRSTUVWXYZ##### ###############0123456789######";
    uint64_t bits = 0;
    for (int i = 1; i <= 6; i++) bits = (bits << 8) | me[i];
    bool valid = true;
    for (int i = 0; i < 8; i++) {
        out[i] = kCharset[(bits >> (42 - 6 * i)) & 0x3F];
        if (out[i] == '#') valid = false;
    }
    out[8] = 0;
    for (int i = 7; i >= 0 && (out[i] == ' ' || out[i] == '#'); i--) out[i] = 0;
    return valid && out[0] != 0;
}

}  // namespace

AdsbDecoder::AdsbDecoder() {
    for (int i = 0; i < 256; i++) {
        for (int q = 0; q < 256; q++) {
            double di = i - 127.5, dq = q - 127.5;
            magLut_[i * 256 + q] = static_cast<uint16_t>(std::lround(std::sqrt(di * di + dq * dq) * 360.0));
        }
    }
    // Syndromes of every one- and two-bit error in a 112-bit frame. The Mode S CRC keeps them
    // all distinct. Errors in the DF field (first 5 bits) are never repaired: that is how
    // noise becomes a frame.
    uint32_t single[kFrameBits];
    for (int bit = 0; bit < kFrameBits; bit++) {
        uint8_t m[kFrameBytes] = {0};
        m[bit / 8] = static_cast<uint8_t>(0x80 >> (bit % 8));
        single[bit] = crc24(m, kFrameBytes);
    }
    for (int a = 5; a < kFrameBits; a++) {
        syndromeToBits_[single[a]] = static_cast<uint16_t>(a << 8 | 0xFF);
        for (int b = a + 1; b < kFrameBits; b++) {
            syndromeToBits_[single[a] ^ single[b]] = static_cast<uint16_t>(a << 8 | b);
        }
    }
}

uint32_t AdsbDecoder::crc24(const uint8_t *msg, int bytes) {
    // Over a whole frame including its parity field: 0 for an intact DF17/18.
    // Over the frame without its last three bytes: the parity those bytes should hold.
    uint32_t crc = 0;
    for (int i = 0; i < bytes; i++) {
        crc = ((crc << 8) ^ g_crcTable[((crc >> 16) ^ msg[i]) & 0xFF]) & 0xFFFFFF;
    }
    return crc;
}

void AdsbDecoder::reset() {
    std::lock_guard<std::mutex> lock(mutex_);
    aircraft_.clear();
    frames_ = 0;
    carried_ = 0;
}

void AdsbDecoder::setReceiverPosition(double lat, double lon) {
    std::lock_guard<std::mutex> lock(mutex_);
    hasReceiver_ = true;
    receiverLat_ = lat;
    receiverLon_ = lon;
}

void AdsbDecoder::clearReceiverPosition() {
    std::lock_guard<std::mutex> lock(mutex_);
    hasReceiver_ = false;
}

// Slices the 112 data bits. The signal is rarely aligned with the sample clock: `phase` is
// how far (0..1 sample) it lags, so every sample mixes the current half-bit with the previous
// one. Each bit is decided by which hypothesis explains its two samples best, using the
// already decided previous bit to remove that leakage.
void AdsbDecoder::demodulate(const uint16_t *data, float phase, float amplitude, float noise,
                             uint8_t *frame) const {
    std::memset(frame, 0, kFrameBytes);
    float previousChip = 0.0f;  // the last half-bit before the data is preamble silence
    for (int bit = 0; bit < kFrameBits; bit++) {
        float s0 = (data[2 * bit] - noise) / amplitude;
        float s1 = (data[2 * bit + 1] - noise) / amplitude;

        // Expected sample values if the bit is 1 (chips 1,0) or 0 (chips 0,1).
        float one0 = (1.0f - phase) + phase * previousChip, one1 = phase;
        float zero0 = phase * previousChip, zero1 = 1.0f - phase;
        float costOne = (s0 - one0) * (s0 - one0) + (s1 - one1) * (s1 - one1);
        float costZero = (s0 - zero0) * (s0 - zero0) + (s1 - zero1) * (s1 - zero1);

        if (costOne < costZero) {
            frame[bit / 8] |= static_cast<uint8_t>(0x80 >> (bit % 8));
            previousChip = 0.0f;
        } else {
            previousChip = 1.0f;
        }
    }
}

void AdsbDecoder::processIQ(const uint8_t *iq, size_t len, int64_t nowMs) {
    size_t n = len / 2;
    mag_.resize(carried_ + n);
    uint16_t *m = mag_.data();
    for (size_t i = 0; i < n; i++) {
        m[carried_ + i] = magLut_[iq[2 * i] * 256 + iq[2 * i + 1]];
    }
    size_t total = carried_ + n;
    if (total < static_cast<size_t>(kWindow)) {
        carried_ = total;
        return;
    }

    size_t limit = total - kWindow;
    size_t j = 0;
    while (j <= limit) {
        const uint16_t *p = m + j;

        // Preamble: four half-microsecond pulses at 0, 1, 3.5 and 4.5 us. With an arbitrary
        // sub-sample delay each pulse lands in a pair of samples: (0,1) (2,3) (7,8) (9,10).
        // Samples 4-6 and 11-14 stay silent.
        uint32_t pair0 = p[0] + p[1], pair1 = p[2] + p[3], pair2 = p[7] + p[8], pair3 = p[9] + p[10];
        uint32_t pulses = pair0 + pair1 + pair2 + pair3;
        uint32_t quiet = p[4] + p[5] + p[6] + p[11] + p[12] + p[13] + p[14];
        // Cheap integer test first: the pulses must clearly stand out of the silence.
        if (7 * pulses <= 16 * quiet) {
            j++;
            continue;
        }
        float noise = quiet / 7.0f;
        float amplitude = (pulses - 8.0f * noise) / 4.0f;
        float minPulse = 2.0f * noise + 0.2f * amplitude;
        float maxQuiet = noise + 0.7f * amplitude;
        if (pair0 < minPulse || pair1 < minPulse || pair2 < minPulse || pair3 < minPulse ||
            p[4] > maxQuiet || p[5] > maxQuiet || p[6] > maxQuiet ||
            p[11] > maxQuiet || p[12] > maxQuiet || p[13] > maxQuiet || p[14] > maxQuiet) {
            j++;
            continue;
        }

        // Share of the pulse energy that spilled into the second sample of each pair.
        float phase = (p[1] + p[3] + p[8] + p[10] - 4.0f * noise) / (4.0f * amplitude);
        phase = phase < 0.0f ? 0.0f : (phase > 1.0f ? 1.0f : phase);

        // The phase estimate is noisy on weak signals, so neighbouring values and plain
        // sample alignment are tried as well; the CRC tells which one was right.
        const float candidates[] = {phase, phase - 0.15f, phase + 0.15f, 0.0f};
        uint8_t frame[kFrameBytes];
        bool ok = false;
        for (float candidate : candidates) {
            if (candidate < 0.0f || candidate > 1.0f) continue;
            demodulate(p + kPreambleSamples, candidate, amplitude, noise, frame);
            ok = decodeFrame(frame, nowMs);
            if (ok) break;
        }
        // Skip the frame just decoded; short formats occupy only half the window.
        j += ok ? kPreambleSamples + 2 * frameBits(frame[0] >> 3) - 2 : 1;
    }

    // The loop exits with fewer than kWindow samples left unscanned.
    carried_ = j < total ? total - j : 0;
    std::memmove(m, m + (total - carried_), carried_ * sizeof(uint16_t));
}

bool AdsbDecoder::decodeFrame(const uint8_t *frame, int64_t nowMs) {
    switch (frame[0] >> 3) {
        case 17:
        case 18:
            return decodeExtendedSquitter(frame, nowMs);
        case 11:
            return decodeAllCallReply(frame, nowMs);
        case 4:
        case 5:
        case 20:
        case 21:
            return decodeAddressedReply(frame, nowMs);
        default:
            return false;
    }
}

// DF11: sent about once a second by every Mode S transponder, also by aircraft without
// ADS-B. It carries nothing but the address, which is enough to list the aircraft.
bool AdsbDecoder::decodeAllCallReply(const uint8_t *m, int64_t nowMs) {
    // Spontaneous squitters have a plain checksum. Replies to a ground radar have its
    // 7-bit interrogator code mixed into the checksum, so they cannot be verified as well
    // and are only taken from aircraft that are already confirmed.
    uint32_t syndrome = crc24(m, kShortFrameBytes - 3) ^ ((m[4] << 16) | (m[5] << 8) | m[6]);
    if (syndrome & 0xFFFF80) return false;
    uint32_t icao = (m[1] << 16) | (m[2] << 8) | m[3];

    std::lock_guard<std::mutex> lock(mutex_);
    auto it = aircraft_.find(icao);
    if (syndrome != 0) {
        if (it == aircraft_.end() || it->second.cleanMsgs < 2) return false;
    } else if (it == aircraft_.end()) {
        it = aircraft_.emplace(icao, Aircraft{}).first;
        it->second.icao = icao;
    }
    Aircraft &a = it->second;
    a.lastSeenMs = nowMs;
    a.msgs++;
    if (syndrome == 0) a.cleanMsgs++;
    frames_++;
    return true;
}

// DF4/20 (altitude) and DF5/21 (transponder code): replies to a ground radar. Their
// checksum is combined with the aircraft address, so the address is what is left over
// after the checksum - and any noise yields some address. Such a frame is believed only
// if that address belongs to a confirmed aircraft, and its content only once it fits
// what is known or a second reply repeats it.
bool AdsbDecoder::decodeAddressedReply(const uint8_t *m, int64_t nowMs) {
    int df = m[0] >> 3;
    int bytes = frameBits(df) / 8;
    uint32_t icao = crc24(m, bytes - 3) ^
                    ((m[bytes - 3] << 16) | (m[bytes - 2] << 8) | m[bytes - 1]);

    std::lock_guard<std::mutex> lock(mutex_);
    auto it = aircraft_.find(icao);
    if (it == aircraft_.end() || it->second.cleanMsgs < 2) return false;
    Aircraft &a = it->second;

    int field = ((m[2] & 0x1F) << 8) | m[3];
    bool accepted = false;
    if (df == 4 || df == 20) {
        int altFt;
        if (altitudeFromAc13(field, altFt)) accepted = acceptAltitude(a, altFt, nowMs);
    } else if (field != 0) {
        accepted = acceptSquawk(a, squawkFromId13(field));
    }
    if (accepted) {
        a.lastSeenMs = nowMs;
        // Comm-B register 2,0 is the callsign; ADS-B identification takes precedence.
        char cs[9];
        if (df >= 20 && m[4] == 0x20 && a.callsign[0] == 0 && decodeCallsign(m + 4, cs)) {
            std::memcpy(a.callsign, cs, sizeof(cs));
        }
    }
    a.msgs++;
    frames_++;
    return true;
}

bool AdsbDecoder::acceptAltitude(Aircraft &a, int altFt, int64_t nowMs) {
    bool fits = false;
    if (a.hasAlt && nowMs - a.altTimeMs < kAltitudeReferenceMaxAgeMs) {
        int64_t allowed = kAltitudeSlackFt + (nowMs - a.altTimeMs) * kMaxClimbFtPerS / 1000;
        fits = std::abs(altFt - a.altFt) <= allowed;
    }
    if (!fits && a.hasPendingAlt && nowMs - a.pendingAltTimeMs < kPendingAltitudeMaxAgeMs) {
        fits = std::abs(altFt - a.pendingAltFt) <= kPendingAltitudeToleranceFt;
    }
    if (!fits) {
        a.hasPendingAlt = true;
        a.pendingAltFt = altFt;
        a.pendingAltTimeMs = nowMs;
        return false;
    }
    a.altFt = altFt;
    a.altTimeMs = nowMs;
    a.hasAlt = true;
    a.hasPendingAlt = false;
    return true;
}

bool AdsbDecoder::acceptSquawk(Aircraft &a, int squawk) {
    if (a.hasSquawk && a.squawk == squawk) return true;
    if (a.pendingSquawk != squawk) {
        a.pendingSquawk = squawk;
        return false;
    }
    a.squawk = squawk;
    a.hasSquawk = true;
    a.pendingSquawk = -1;
    return true;
}

bool AdsbDecoder::decodeExtendedSquitter(const uint8_t *frame, int64_t nowMs) {
    uint8_t m[kFrameBytes];
    std::memcpy(m, frame, kFrameBytes);

    bool repaired = false;
    uint32_t syndrome = crc24(m, kFrameBytes);
    if (syndrome != 0) {
        auto it = syndromeToBits_.find(syndrome);
        if (it == syndromeToBits_.end()) return false;
        int first = it->second >> 8, second = it->second & 0xFF;
        m[first / 8] ^= static_cast<uint8_t>(0x80 >> (first % 8));
        if (second != 0xFF) m[second / 8] ^= static_cast<uint8_t>(0x80 >> (second % 8));
        repaired = true;
    }

    uint32_t icao = (m[1] << 16) | (m[2] << 8) | m[3];
    int tc = m[4] >> 3;

    std::lock_guard<std::mutex> lock(mutex_);
    auto it = aircraft_.find(icao);
    if (repaired) {
        // A repaired frame may only update an aircraft already confirmed by intact ones.
        if (it == aircraft_.end() || it->second.cleanMsgs < 2) return false;
    } else if (it == aircraft_.end()) {
        it = aircraft_.emplace(icao, Aircraft{}).first;
        it->second.icao = icao;
    }
    Aircraft &a = it->second;
    a.lastSeenMs = nowMs;
    a.msgs++;
    if (!repaired) a.cleanMsgs++;
    frames_++;

    if (tc >= 1 && tc <= 4) {
        char cs[9];
        decodeCallsign(m + 4, cs);
        std::memcpy(a.callsign, cs, sizeof(cs));
    } else if (tc >= 5 && tc <= 8) {
        decodeSurfacePosition(a, m, nowMs);
    } else if ((tc >= 9 && tc <= 18) || (tc >= 20 && tc <= 22)) {
        decodeAirbornePosition(a, m, nowMs);
    } else if (tc == 19) {
        decodeVelocity(a, m);
    } else if (tc == 28) {
        decodeStatus(a, m);
    }
    return true;
}

// Accepts a decoded position only if the aircraft could plausibly be there.
void AdsbDecoder::updatePosition(Aircraft &a, double lat, double lon, int64_t nowMs) {
    bool plausible = true;
    if (hasReceiver_ && distanceKm(receiverLat_, receiverLon_, lat, lon) > kMaxRangeKm) {
        plausible = false;
    }
    if (plausible && a.hasPos && nowMs - a.posTimeMs < kPositionReferenceMaxAgeMs) {
        double seconds = (nowMs - a.posTimeMs) / 1000.0;
        double allowedKm = seconds * kMaxSpeedKmPerS + kPositionSlackKm;
        if (distanceKm(a.lat, a.lon, lat, lon) > allowedKm) plausible = false;
    }
    if (!plausible) {
        // A run of rejections means the stored position is the wrong one: start over.
        if (++a.rejectedPositions >= kMaxRejectedPositions) {
            a.hasPos = false;
            a.rejectedPositions = 0;
            a.cprValid[0] = a.cprValid[1] = false;
        }
        return;
    }
    a.lat = lat;
    a.lon = lon;
    a.hasPos = true;
    a.posTimeMs = nowMs;
    a.rejectedPositions = 0;
}

void AdsbDecoder::decodeAirbornePosition(Aircraft &a, const uint8_t *m, int64_t nowMs) {
    int tc = m[4] >> 3;
    a.onGround = false;
    int altCode = (m[5] << 4) | (m[6] >> 4);
    if (tc <= 18) {
        // Barometric altitude, 25 ft steps when the Q bit is set.
        if (altCode & 0x10) {
            int n = ((altCode & 0xFE0) >> 1) | (altCode & 0x0F);
            a.altFt = n * 25 - 1000;
            a.altTimeMs = nowMs;
            a.hasAlt = true;
        }
    } else if (altCode != 0) {
        // GNSS height in metres.
        a.altFt = static_cast<int>(std::lround(altCode * 3.28084));
        a.altTimeMs = nowMs;
        a.hasAlt = true;
    }

    int odd = (m[6] >> 2) & 1;
    a.cprLat[odd] = ((m[6] & 3) << 15) | (m[7] << 7) | (m[8] >> 1);
    a.cprLon[odd] = ((m[8] & 1) << 16) | (m[9] << 8) | m[10];
    a.cprTimeMs[odd] = nowMs;
    a.cprValid[odd] = true;
    a.cprSurface[odd] = false;

    double lat, lon;
    int64_t pairAge = a.cprTimeMs[0] - a.cprTimeMs[1];
    if (pairAge < 0) pairAge = -pairAge;
    bool havePair = a.cprValid[0] && a.cprValid[1] && pairAge <= kCprPairMaxAgeMs &&
                    !a.cprSurface[0] && !a.cprSurface[1];
    if (havePair) {
        if (cprGlobalAirborne(a.cprLat, a.cprLon, odd != 0, lat, lon)) {
            updatePosition(a, lat, lon, nowMs);
        }
    } else if (a.hasPos && nowMs - a.posTimeMs < kPositionReferenceMaxAgeMs) {
        // No fresh pair, but the aircraft cannot have moved far from its last fix.
        if (cprLocal(a.lat, a.lon, a.cprLat[odd], a.cprLon[odd], odd, false, lat, lon)) {
            updatePosition(a, lat, lon, nowMs);
        }
    }
}

void AdsbDecoder::decodeSurfacePosition(Aircraft &a, const uint8_t *m, int64_t nowMs) {
    a.onGround = true;

    double speed = surfaceSpeedKt(((m[4] & 7) << 4) | (m[5] >> 4));
    if (speed >= 0) {
        a.speedKt = speed;
        a.speedIsAirspeed = false;
        a.hasVel = true;
        a.hasVrate = false;
        if (m[5] & 0x08) {  // ground track valid
            a.headingDeg = (((m[5] & 7) << 4) | (m[6] >> 4)) * 360.0 / 128.0;
        }
    }

    int odd = (m[6] >> 2) & 1;
    a.cprLat[odd] = ((m[6] & 3) << 15) | (m[7] << 7) | (m[8] >> 1);
    a.cprLon[odd] = ((m[8] & 1) << 16) | (m[9] << 8) | m[10];
    a.cprTimeMs[odd] = nowMs;
    a.cprValid[odd] = true;
    a.cprSurface[odd] = true;

    // Surface positions repeat every 90 degrees, so they need a reference within ~80 km:
    // the aircraft's own recent fix, or else the receiver.
    double refLat, refLon;
    if (a.hasPos && nowMs - a.posTimeMs < kPositionReferenceMaxAgeMs) {
        refLat = a.lat;
        refLon = a.lon;
    } else if (hasReceiver_) {
        refLat = receiverLat_;
        refLon = receiverLon_;
    } else {
        return;
    }
    double lat, lon;
    if (cprLocal(refLat, refLon, a.cprLat[odd], a.cprLon[odd], odd, true, lat, lon)) {
        updatePosition(a, lat, lon, nowMs);
    }
}

void AdsbDecoder::decodeVelocity(Aircraft &a, const uint8_t *m) {
    int subtype = m[4] & 7;
    if (subtype < 1 || subtype > 4) return;
    int mult = (subtype == 2 || subtype == 4) ? 4 : 1;  // supersonic variants

    if (subtype <= 2) {
        // Ground speed as east/west and north/south components.
        int ewRaw = ((m[5] & 3) << 8) | m[6];
        int nsRaw = ((m[7] & 0x7F) << 3) | (m[8] >> 5);
        if (ewRaw != 0 && nsRaw != 0) {
            double vx = (ewRaw - 1) * mult * ((m[5] & 4) ? -1.0 : 1.0);    // east positive
            double vy = (nsRaw - 1) * mult * ((m[7] & 0x80) ? -1.0 : 1.0); // north positive
            a.speedKt = std::sqrt(vx * vx + vy * vy);
            a.headingDeg = mod(std::atan2(vx, vy) * 180.0 / M_PI, 360.0);
            a.speedIsAirspeed = false;
            a.hasVel = true;
        }
    } else {
        // Airspeed and magnetic heading, sent when no ground velocity is available.
        int airspeedRaw = ((m[7] & 0x7F) << 3) | (m[8] >> 5);
        if ((m[5] & 4) && airspeedRaw != 0) {
            a.headingDeg = (((m[5] & 3) << 8) | m[6]) * 360.0 / 1024.0;
            a.speedKt = (airspeedRaw - 1) * mult;
            a.speedIsAirspeed = true;
            a.hasVel = true;
        }
    }

    int vrRaw = ((m[8] & 7) << 6) | (m[9] >> 2);
    if (vrRaw != 0) {
        a.vrateFpm = (vrRaw - 1) * 64 * ((m[8] & 8) ? -1 : 1);
        a.hasVrate = true;
    }
}

void AdsbDecoder::decodeStatus(Aircraft &a, const uint8_t *m) {
    if ((m[4] & 7) != 1) return;  // subtype 1: emergency / priority status and Mode A code
    a.emergency = m[5] >> 5;
    int id13 = ((m[5] & 0x1F) << 8) | m[6];
    if (id13 != 0) {
        a.squawk = squawkFromId13(id13);
        a.hasSquawk = true;
    }
}

std::vector<Aircraft> AdsbDecoder::snapshot(int64_t nowMs, int64_t timeoutMs,
                                            uint32_t minCleanMessages) {
    std::lock_guard<std::mutex> lock(mutex_);
    std::vector<Aircraft> out;
    for (auto it = aircraft_.begin(); it != aircraft_.end();) {
        if (nowMs - it->second.lastSeenMs > timeoutMs) {
            it = aircraft_.erase(it);
        } else {
            if (it->second.cleanMsgs >= minCleanMessages) out.push_back(it->second);
            ++it;
        }
    }
    return out;
}
