#include "aprs_decoder.h"

#include <cmath>
#include <cstdlib>

namespace {

// One bit period advances the bit clock by a full turn of this 32-bit phase.
constexpr uint32_t kPllStep = 4294967296.0 * 1200 / FmChannel::kOutputRate;
// How much of the clock's phase error survives each signal transition.
constexpr float kPllInertia = 0.7f;

struct Position {
    double lat = 0, lon = 0;
    char table = '/', code = ' ';
    bool hasCourse = false;
    int course = 0;
    bool hasSpeed = false;
    double speedKt = 0;
    bool hasAlt = false;
    int altFt = 0;
};

// Value of a decimal digit, or -1. Position ambiguity replaces digits by spaces.
int digit(char c, bool allowSpace = false) {
    if (c >= '0' && c <= '9') return c - '0';
    if (allowSpace && c == ' ') return 0;
    return -1;
}

bool allDigits(const std::string &s, size_t at, size_t count) {
    if (s.size() < at + count) return false;
    for (size_t i = at; i < at + count; i++) {
        if (digit(s[i]) < 0) return false;
    }
    return true;
}

bool isBase91(const std::string &s, size_t at, size_t count) {
    if (s.size() < at + count) return false;
    for (size_t i = at; i < at + count; i++) {
        if (s[i] < 33 || s[i] > 123) return false;
    }
    return true;
}

int base91(const std::string &s, size_t at, size_t count) {
    int value = 0;
    for (size_t i = at; i < at + count; i++) value = value * 91 + (s[i] - 33);
    return value;
}

std::string trim(const std::string &s) {
    size_t begin = 0, end = s.size();
    while (begin < end && s[begin] == ' ') begin++;
    while (end > begin && s[end - 1] == ' ') end--;
    return s.substr(begin, end - begin);
}

// "DDMM.hhN/DDDMM.hhE$" followed by an optional "CCC/SSS" course and speed.
bool parseUncompressed(const std::string &s, size_t at, Position &p, size_t &next) {
    if (s.size() < at + 19) return false;
    const char *q = s.data() + at;
    const int latDigits[] = {digit(q[0]), digit(q[1]), digit(q[2], true), digit(q[3], true),
                             digit(q[5], true), digit(q[6], true)};
    const int lonDigits[] = {digit(q[9]), digit(q[10]), digit(q[11]), digit(q[12], true),
                             digit(q[13], true), digit(q[15], true), digit(q[16], true)};
    for (int d : latDigits) if (d < 0) return false;
    for (int d : lonDigits) if (d < 0) return false;
    if (q[4] != '.' || q[14] != '.') return false;
    if ((q[7] != 'N' && q[7] != 'S') || (q[17] != 'E' && q[17] != 'W')) return false;

    const double latMin = latDigits[2] * 10 + latDigits[3] + (latDigits[4] * 10 + latDigits[5]) / 100.0;
    const double lonMin = lonDigits[3] * 10 + lonDigits[4] + (lonDigits[5] * 10 + lonDigits[6]) / 100.0;
    if (latMin >= 60 || lonMin >= 60) return false;
    p.lat = latDigits[0] * 10 + latDigits[1] + latMin / 60;
    p.lon = lonDigits[0] * 100 + lonDigits[1] * 10 + lonDigits[2] + lonMin / 60;
    if (q[7] == 'S') p.lat = -p.lat;
    if (q[17] == 'W') p.lon = -p.lon;
    p.table = q[8];
    p.code = q[18];
    next = at + 19;

    // For weather stations (symbol '_') the same field holds wind direction and speed.
    if (p.code != '_' && s.size() >= next + 7 && s[next + 3] == '/' &&
        allDigits(s, next, 3) && allDigits(s, next + 4, 3)) {
        const int course = std::atoi(s.substr(next, 3).c_str());
        p.hasCourse = course >= 1 && course <= 360;
        p.course = course % 360;
        p.hasSpeed = true;
        p.speedKt = std::atoi(s.substr(next + 4, 3).c_str());
        next += 7;
    }
    return true;
}

// "$YYYYXXXX$csT": base-91 latitude and longitude, then course/speed or altitude.
bool parseCompressed(const std::string &s, size_t at, Position &p, size_t &next) {
    if (s.size() < at + 13) return false;
    const char table = s[at];
    const bool tableOk = table == '/' || table == '\\' || (table >= 'A' && table <= 'Z') ||
                         (table >= 'a' && table <= 'j');
    if (!tableOk || !isBase91(s, at + 1, 8)) return false;
    p.lat = 90.0 - base91(s, at + 1, 4) / 380926.0;
    p.lon = -180.0 + base91(s, at + 5, 4) / 190463.0;
    p.table = table;
    p.code = s[at + 9];
    next = at + 13;

    if (s[at + 10] != ' ' && isBase91(s, at + 10, 3)) {
        const int c = s[at + 10] - 33;
        const int sp = s[at + 11] - 33;
        const int compression = s[at + 12] - 33;
        if ((compression & 0x18) == 0x10) {
            p.hasAlt = true;
            p.altFt = static_cast<int>(std::lround(std::pow(1.002, c * 91 + sp)));
        } else if (c <= 89) {
            p.hasCourse = c > 0;
            p.course = c * 4;
            p.hasSpeed = true;
            p.speedKt = std::pow(1.08, sp) - 1.0;
        }
    }
    return true;
}

bool parsePosition(const std::string &s, size_t at, Position &p, size_t &next) {
    if (at >= s.size()) return false;
    return digit(s[at]) >= 0 ? parseUncompressed(s, at, p, next) : parseCompressed(s, at, p, next);
}

// Mic-E packs the latitude into the destination address and the rest into the first
// nine bytes of the information field.
bool parseMicE(const std::string &dest, const std::string &info, Position &p, size_t &next) {
    if (dest.size() != 6 || info.size() < 9) return false;
    int digits[6];
    bool flags[6];
    for (int i = 0; i < 6; i++) {
        const char c = dest[i];
        if (c >= '0' && c <= '9') {
            digits[i] = c - '0';
            flags[i] = false;
        } else if (c >= 'A' && c <= 'K' && i < 3) {
            digits[i] = c == 'K' ? 0 : c - 'A';
            flags[i] = true;
        } else if (c == 'L') {
            digits[i] = 0;
            flags[i] = false;
        } else if (c >= 'P' && c <= 'Z') {
            digits[i] = c == 'Z' ? 0 : c - 'P';
            flags[i] = true;
        } else {
            return false;
        }
    }
    const bool north = flags[3], lonOffset = flags[4], west = flags[5];
    const double latMin = digits[2] * 10 + digits[3] + (digits[4] * 10 + digits[5]) / 100.0;
    if (latMin >= 60) return false;
    p.lat = digits[0] * 10 + digits[1] + latMin / 60;
    if (!north) p.lat = -p.lat;

    const auto byte = [&info](size_t i) { return static_cast<uint8_t>(info[i]) - 28; };
    int deg = byte(1);
    if (lonOffset) deg += 100;
    if (deg >= 180 && deg <= 189) deg -= 80;
    else if (deg >= 190 && deg <= 199) deg -= 190;
    int min = byte(2);
    if (min >= 60) min -= 60;
    const int hundredths = byte(3);
    if (deg < 0 || deg > 179 || min < 0 || min > 59 || hundredths < 0 || hundredths > 99) {
        return false;
    }
    p.lon = deg + (min + hundredths / 100.0) / 60;
    if (west) p.lon = -p.lon;

    const int sp = byte(4), dc = byte(5), se = byte(6);
    if (sp < 0 || dc < 0 || se < 0) return false;
    int speed = sp * 10 + dc / 10;
    int course = (dc % 10) * 100 + se;
    if (speed >= 800) speed -= 800;
    if (course >= 400) course -= 400;
    p.hasSpeed = true;
    p.speedKt = speed;
    p.hasCourse = course >= 1 && course <= 360;
    p.course = course % 360;
    p.code = info[7];
    p.table = info[8];
    next = 9;

    // Optional altitude "xxx}" in metres above -10000 m, possibly after one type byte.
    for (size_t start : {size_t{9}, size_t{10}}) {
        if (info.size() > start + 3 && info[start + 3] == '}' && isBase91(info, start, 3)) {
            p.hasAlt = true;
            p.altFt = static_cast<int>(std::lround((base91(info, start, 3) - 10000) * 3.28084));
            next = start + 4;
            break;
        }
    }
    return true;
}

// Takes an "/A=nnnnnn" altitude in feet out of the comment.
void extractAltitude(std::string &comment, Position &p) {
    const size_t at = comment.find("/A=");
    if (at == std::string::npos || comment.size() < at + 9) return;
    const bool negative = comment[at + 3] == '-';
    if (!allDigits(comment, at + (negative ? 4 : 3), negative ? 5 : 6)) return;
    p.hasAlt = true;
    p.altFt = std::atoi(comment.substr(at + 3, 6).c_str());
    comment.erase(at, 9);
}

}  // namespace

AprsDecoder::AprsDecoder() : fm_(kTuneOffsetHz, 8000), fmWide_(kTuneOffsetHz, 11000) {
    const double pi = std::acos(-1.0);
    for (int k = 0; k < kSamplesPerBit; k++) {
        const double t = static_cast<double>(k) / FmChannel::kOutputRate;
        markCos_[k] = static_cast<float>(std::cos(2 * pi * 1200 * t));
        markSin_[k] = static_cast<float>(std::sin(2 * pi * 1200 * t));
        spaceCos_[k] = static_cast<float>(std::cos(2 * pi * 2200 * t));
        spaceSin_[k] = static_cast<float>(std::sin(2 * pi * 2200 * t));
    }
    const float gains[kSlicers] = {1.0f, 0.75f, 0.55f, 1.4f};
    for (int i = 0; i < kSlicers; i++) slicers_[i].spaceGain = gains[i];
}

void AprsDecoder::reset() {
    fm_.reset();
    dc_ = 0;
    for (float &sample : window_) sample = 0;
    windowPos_ = 0;
    for (Slicer &slicer : slicers_) {
        slicer.pll = 0;
        slicer.level = false;
        slicer.deframer.reset();
    }
    fmWide_.reset();
    fskH1_ = fskH2_ = fskDc_ = 0;
    fskPhase_ = 0;
    for (FskPhase &phase : fskPhases_) {
        phase.history = 0;
        phase.deframer.reset();
    }
    lastFrame_.clear();
    lastFrameSample_ = 0;
    samples_ = 0;
    std::lock_guard<std::mutex> lock(mutex_);
    stations_.clear();
    frames_ = 0;
}

void AprsDecoder::processIQ(const uint8_t *iq, size_t len, int64_t nowMs) {
    if (baud_ == 9600) {
        fmWide_.process(iq, len, [&](float d) { onFskSample(d, nowMs); });
    } else {
        fm_.process(iq, len, [&](float d) { onSample(d, nowMs); });
    }
}

// The same transmission is decoded by several slicers or sample phases: report it once.
void AprsDecoder::onFrame(const std::vector<uint8_t> &frame, uint64_t window, int64_t nowMs) {
    const bool duplicate = frame == lastFrame_ && samples_ - lastFrameSample_ < window;
    lastFrame_ = frame;
    lastFrameSample_ = samples_;
    if (!duplicate) decodeFrame(frame.data(), frame.size(), nowMs);
}

// 9600 baud G3RUH: the frequency deviation itself carries the scrambled bit stream.
void AprsDecoder::onFskSample(float d, int64_t nowMs) {
    // The data is scrambled and therefore balanced, so its long-term mean is the offset
    // left by a dongle that is slightly off frequency.
    fskDc_ += (d - fskDc_) * 0.001f;
    const float x = d - fskDc_;
    const float smoothed = 0.25f * fskH2_ + 0.5f * fskH1_ + 0.25f * x;
    fskH2_ = fskH1_;
    fskH1_ = x;
    samples_++;

    FskPhase &phase = fskPhases_[fskPhase_];
    if (++fskPhase_ == kFskSamplesPerBit) fskPhase_ = 0;

    // Descrambler, polynomial x^17 + x^12 + 1; its output is the NRZI line signal.
    const uint32_t bit = smoothed > 0 ? 1u : 0u;
    const uint32_t level = bit ^ ((phase.history >> 11) & 1u) ^ ((phase.history >> 16) & 1u);
    phase.history = (phase.history << 1) | bit;
    if (phase.deframer.pushLevel(level != 0)) {
        onFrame(phase.deframer.frame(), 4 * kFskSamplesPerBit, nowMs);
    }
}

void AprsDecoder::onSample(float d, int64_t nowMs) {
    // The audio rides on a constant offset when the dongle is slightly off frequency.
    dc_ += (d - dc_) * 0.005f;
    window_[windowPos_] = d - dc_;
    if (++windowPos_ == kSamplesPerBit) windowPos_ = 0;
    samples_++;

    // Energy of the two tones over the last bit period.
    float markI = 0, markQ = 0, spaceI = 0, spaceQ = 0;
    for (int k = 0; k < kSamplesPerBit; k++) {
        int index = windowPos_ + k;
        if (index >= kSamplesPerBit) index -= kSamplesPerBit;
        const float v = window_[index];
        markI += v * markCos_[k];
        markQ += v * markSin_[k];
        spaceI += v * spaceCos_[k];
        spaceQ += v * spaceSin_[k];
    }
    const float mark = std::sqrt(markI * markI + markQ * markQ);
    const float space = std::sqrt(spaceI * spaceI + spaceQ * spaceQ);

    for (Slicer &slicer : slicers_) {
        const bool level = mark > slicer.spaceGain * space;

        // The clock samples a bit each time its phase passes the half-way point, and every
        // signal transition pulls the phase towards zero, i.e. towards the bit boundary.
        const uint32_t before = slicer.pll;
        slicer.pll += kPllStep;
        const bool sampleNow = before < 0x80000000u && slicer.pll >= 0x80000000u;
        const bool complete = sampleNow && slicer.deframer.pushLevel(level);
        if (level != slicer.level) {
            slicer.level = level;
            slicer.pll = static_cast<uint32_t>(
                static_cast<int32_t>(static_cast<float>(static_cast<int32_t>(slicer.pll)) *
                                     kPllInertia));
        }
        if (complete) onFrame(slicer.deframer.frame(), 8 * kSamplesPerBit, nowMs);
    }
}

bool AprsDecoder::decodeFrame(const uint8_t *frame, size_t bytes, int64_t nowMs) {
    if (bytes < 16) return false;

    // Address field: destination, source, then up to eight digipeaters.
    std::string destination, rawDestination, source, path;
    size_t pos = 0;
    int count = 0;
    bool last = false;
    while (!last) {
        if (count >= 10 || pos + 7 > bytes) return false;
        std::string call;
        for (int i = 0; i < 6; i++) {
            const uint8_t b = frame[pos + i];
            const char c = static_cast<char>(b >> 1);
            const bool ok = (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == ' ';
            if ((b & 1) || !ok) return false;
            if (c != ' ') call += c;
        }
        if (call.empty()) return false;
        const uint8_t tail = frame[pos + 6];
        const int ssid = (tail >> 1) & 0x0F;
        last = (tail & 1) != 0;
        if (count == 0) rawDestination = call;
        if (ssid != 0) call += "-" + std::to_string(ssid);
        if (count == 0) {
            destination = call;
        } else if (count == 1) {
            source = call;
        } else {
            if (!path.empty()) path += ',';
            path += call;
            if (tail & 0x80) path += '*';
        }
        pos += 7;
        count++;
    }
    // APRS uses unnumbered information frames without a layer 3 protocol.
    if (count < 2 || pos + 2 > bytes || frame[pos] != 0x03 || frame[pos + 1] != 0xF0) {
        return false;
    }
    const std::string info(frame + pos + 2, frame + bytes);
    frames_++;

    std::string name = source;
    std::string comment;
    Position p;
    bool hasPosition = false, hasComment = false;
    size_t next = 0;
    switch (info.empty() ? '\0' : info[0]) {
        case '!': case '=':                       // position
            hasPosition = parsePosition(info, 1, p, next);
            break;
        case '/': case '@':                       // position with a seven-character timestamp
            hasPosition = parsePosition(info, 8, p, next);
            break;
        case ';':                                 // object: nine-character name, '*' = live
            if (info.size() >= 18 && info[10] == '*') {
                hasPosition = parsePosition(info, 18, p, next);
                if (hasPosition) name = trim(info.substr(1, 9));
            }
            break;
        case ')': {                               // item: name of three to nine characters
            const size_t end = info.find_first_of("!_", 1);
            if (end != std::string::npos && end >= 4 && end <= 10 && info[end] == '!') {
                hasPosition = parsePosition(info, end + 1, p, next);
                if (hasPosition) name = trim(info.substr(1, end - 1));
            }
            break;
        }
        case '`': case '\'': case 0x1C: case 0x1D:   // Mic-E
            hasPosition = parseMicE(rawDestination, info, p, next);
            break;
        case '>':                                 // status text
            comment = info.substr(1);
            hasComment = true;
            break;
        default:
            break;
    }
    if (name.empty()) name = source;
    if (hasPosition) {
        comment = info.substr(next);
        extractAltitude(comment, p);
        hasComment = true;
        // Trackers without a GPS fix report 0, 0.
        if (std::fabs(p.lat) > 90 || std::fabs(p.lon) > 180 || (p.lat == 0 && p.lon == 0)) {
            hasPosition = false;
        }
    }
    comment = trim(comment);

    std::lock_guard<std::mutex> lock(mutex_);
    AprsStation &station = stations_[name];
    station.name = name;
    station.destination = destination;
    station.path = path;
    station.lastSeenMs = nowMs;
    station.msgs++;
    if (hasPosition) {
        station.hasPos = true;
        station.lat = p.lat;
        station.lon = p.lon;
        station.symbolTable = p.table;
        station.symbolCode = p.code;
        station.hasCourse = p.hasCourse;
        station.courseDeg = p.course;
        station.hasSpeed = p.hasSpeed;
        station.speedKt = p.speedKt;
        station.hasAlt = p.hasAlt;
        station.altFt = p.altFt;
    }
    if (hasComment && !comment.empty()) station.comment = comment;
    return true;
}

std::vector<AprsStation> AprsDecoder::snapshot(int64_t nowMs, int64_t timeoutMs) {
    std::lock_guard<std::mutex> lock(mutex_);
    std::vector<AprsStation> out;
    for (auto it = stations_.begin(); it != stations_.end();) {
        if (nowMs - it->second.lastSeenMs > timeoutMs) {
            it = stations_.erase(it);
        } else {
            out.push_back(it->second);
            ++it;
        }
    }
    return out;
}
