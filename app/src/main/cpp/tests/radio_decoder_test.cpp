// Host test for the AIS and APRS decoders: synthesises the radio signals a dongle would
// deliver and checks what the decoders make of them. Not part of the Android build.
//
//   cd app/src/main/cpp
//   mkdir -p ../../../build/hosttest
//   c++ -std=c++17 -O2 -I. tests/radio_decoder_test.cpp ais_decoder.cpp aprs_decoder.cpp \
//       -o ../../../build/hosttest/radio_decoder_test && ../../../build/hosttest/radio_decoder_test
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <random>
#include <string>
#include <vector>

#include "ais_decoder.h"
#include "aprs_decoder.h"

namespace {

int g_failures = 0;
const double kPi = std::acos(-1.0);

void check(bool ok, const char *what) {
    std::printf("%s  %s\n", ok ? "ok  " : "FAIL", what);
    if (!ok) g_failures++;
}

bool near(double a, double b, double tolerance) { return std::fabs(a - b) <= tolerance; }

// --- framing -------------------------------------------------------------------------

// HDLC line bits for one frame: preamble, flag, stuffed data with checksum, flag.
std::vector<int> hdlcBits(std::vector<uint8_t> frame, const std::vector<int> &preamble) {
    const uint16_t fcs = static_cast<uint16_t>(~HdlcDeframer::crc16(frame.data(), frame.size()));
    frame.push_back(fcs & 0xFF);
    frame.push_back(fcs >> 8);

    std::vector<int> bits = preamble;
    const auto flag = [&bits] { for (int b : {0, 1, 1, 1, 1, 1, 1, 0}) bits.push_back(b); };
    flag();
    int ones = 0;
    for (uint8_t byte : frame) {
        for (int i = 0; i < 8; i++) {
            const int bit = (byte >> i) & 1;
            bits.push_back(bit);
            ones = bit ? ones + 1 : 0;
            if (ones == 5) {
                bits.push_back(0);
                ones = 0;
            }
        }
    }
    flag();
    flag();
    return bits;
}

// NRZI: a 0 toggles the level, a 1 keeps it.
std::vector<int> nrzi(const std::vector<int> &bits) {
    std::vector<int> levels;
    int level = 0;
    for (int bit : bits) {
        if (!bit) level ^= 1;
        levels.push_back(level);
    }
    return levels;
}

// --- radio ---------------------------------------------------------------------------

// Turns a frequency track (Hz relative to the tuned centre, one value per I/Q sample)
// into unsigned 8-bit I/Q with noise, the way the dongle delivers it.
std::vector<uint8_t> toIq(const std::vector<double> &freqHz, double sampleRate, double amplitude,
                          double noise, unsigned seed) {
    std::mt19937 rng(seed);
    std::normal_distribution<double> gauss(0.0, noise);
    std::vector<uint8_t> iq;
    double phase = 0;
    const auto quantise = [](double v) {
        return static_cast<uint8_t>(std::fmin(255.0, std::fmax(0.0, std::round(127.5 + v))));
    };
    for (double f : freqHz) {
        phase += 2 * kPi * f / sampleRate;
        iq.push_back(quantise(amplitude * std::cos(phase) + gauss(rng)));
        iq.push_back(quantise(amplitude * std::sin(phase) + gauss(rng)));
    }
    return iq;
}

// Noise only, as received between transmissions.
std::vector<double> silence(size_t samples, double channelHz) {
    return std::vector<double>(samples, channelHz);
}

void append(std::vector<double> &to, const std::vector<double> &from) {
    to.insert(to.end(), from.begin(), from.end());
}

// GMSK-like 9600 baud signal on a channel offset from the centre.
std::vector<double> aisSignal(const std::vector<uint8_t> &frame, double channelHz) {
    std::vector<int> preamble;
    for (int i = 0; i < 24; i++) preamble.push_back(i & 1);
    const std::vector<int> levels = nrzi(hdlcBits(frame, preamble));
    const int samplesPerBit = AisDecoder::kSampleRate / 9600;

    std::vector<double> deviation;
    for (int level : levels) {
        for (int i = 0; i < samplesPerBit; i++) deviation.push_back(level ? 2400.0 : -2400.0);
    }
    // Two passes of a moving average approximate the Gaussian pulse shaping.
    for (int pass = 0; pass < 2; pass++) {
        const int width = samplesPerBit * 2 / 3;
        std::vector<double> smooth(deviation.size());
        double sum = 0;
        for (size_t i = 0; i < deviation.size(); i++) {
            sum += deviation[i];
            if (i >= static_cast<size_t>(width)) sum -= deviation[i - width];
            smooth[i] = sum / width;
        }
        deviation = smooth;
    }
    for (double &d : deviation) d += channelHz;
    return deviation;
}

// 1200 baud AFSK (1200 / 2200 Hz) frequency-modulated onto a channel offset from the centre.
// spaceBoost is the extra amplitude of the 2200 Hz tone, as left by transmitter
// pre-emphasis; baudError stretches the bit clock.
std::vector<double> aprsSignal(const std::vector<uint8_t> &frame, double channelHz,
                               double spaceBoost, double baudError) {
    std::vector<int> preamble;
    for (int i = 0; i < 40; i++) for (int b : {0, 1, 1, 1, 1, 1, 1, 0}) preamble.push_back(b);
    const std::vector<int> levels = nrzi(hdlcBits(frame, preamble));
    const double samplesPerBit = AprsDecoder::kSampleRate / (1200.0 * (1.0 + baudError));

    std::vector<double> freq;
    double audioPhase = 0;
    const size_t total = static_cast<size_t>(levels.size() * samplesPerBit);
    for (size_t i = 0; i < total; i++) {
        const int level = levels[static_cast<size_t>(i / samplesPerBit)];
        audioPhase += 2 * kPi * (level ? 1200.0 : 2200.0) / AprsDecoder::kSampleRate;
        const double amplitude = level ? 1.0 : spaceBoost;
        freq.push_back(channelHz + 3000.0 / spaceBoost * amplitude * std::sin(audioPhase));
    }
    return freq;
}

// 9600 baud G3RUH FSK on a channel offset from the centre: the NRZI signal is scrambled
// (x^17 + x^12 + 1) and sent as the frequency deviation itself.
std::vector<double> aprsFskSignal(const std::vector<uint8_t> &frame, double channelHz) {
    std::vector<int> preamble;
    for (int i = 0; i < 40; i++) for (int b : {0, 1, 1, 1, 1, 1, 1, 0}) preamble.push_back(b);
    const std::vector<int> levels = nrzi(hdlcBits(frame, preamble));
    const int samplesPerBit = AprsDecoder::kSampleRate / 9600;

    std::vector<double> deviation;
    uint32_t history = 0;
    for (int level : levels) {
        const uint32_t bit = static_cast<uint32_t>(level) ^ ((history >> 11) & 1u) ^
                             ((history >> 16) & 1u);
        history = (history << 1) | bit;
        for (int i = 0; i < samplesPerBit; i++) deviation.push_back(bit ? 3000.0 : -3000.0);
    }
    // A moving average stands in for the transmitter's baseband filter.
    const int width = samplesPerBit * 2 / 3;
    std::vector<double> smooth(deviation.size());
    double sum = 0;
    for (size_t i = 0; i < deviation.size(); i++) {
        sum += deviation[i];
        if (i >= static_cast<size_t>(width)) sum -= deviation[i - width];
        smooth[i] = sum / width + channelHz;
    }
    return smooth;
}

// Feeds the samples in uneven blocks, as USB transfers arrive.
template <class Decoder>
void feed(Decoder &decoder, const std::vector<uint8_t> &iq) {
    size_t pos = 0;
    size_t block = 16384;
    while (pos < iq.size()) {
        const size_t n = std::min(block, iq.size() - pos);
        decoder.processIQ(iq.data() + pos, n, 1000);
        pos += n;
        block = block == 16384 ? 6144 : 16384;
    }
}

// --- message construction ------------------------------------------------------------

// AIS message from its NMEA payload, in the byte layout the HDLC layer produces.
std::vector<uint8_t> aisFromNmea(const std::string &payload, size_t bytes) {
    std::vector<uint8_t> frame(bytes, 0);
    size_t bit = 0;
    for (char c : payload) {
        int value = c - 48;
        if (value > 40) value -= 8;
        for (int i = 5; i >= 0; i--, bit++) {
            if (bit / 8 < bytes && ((value >> i) & 1)) frame[bit / 8] |= 1u << (bit % 8);
        }
    }
    return frame;
}

// Writes the bit fields of an AIS message in the byte layout the HDLC layer produces.
class AisWriter {
public:
    explicit AisWriter(size_t bytes) : frame_(bytes, 0) {}

    AisWriter &u(size_t start, size_t len, uint32_t value) {
        for (size_t i = 0; i < len; i++) {
            const size_t bit = start + i;
            if ((value >> (len - 1 - i)) & 1) frame_[bit / 8] |= 1u << (bit % 8);
        }
        return *this;
    }

    // Six-bit text, padded with '@'.
    AisWriter &text(size_t start, size_t chars, const std::string &value) {
        for (size_t i = 0; i < chars; i++) {
            const char c = i < value.size() ? value[i] : '@';
            u(start + i * 6, 6, static_cast<uint32_t>(c >= 64 ? c - 64 : c));
        }
        return *this;
    }

    const std::vector<uint8_t> &frame() const { return frame_; }

private:
    std::vector<uint8_t> frame_;
};

void ax25Address(std::vector<uint8_t> &frame, const std::string &call, int ssid, bool last) {
    for (size_t i = 0; i < 6; i++) {
        frame.push_back(static_cast<uint8_t>((i < call.size() ? call[i] : ' ') << 1));
    }
    frame.push_back(static_cast<uint8_t>(0x60 | (ssid << 1) | (last ? 1 : 0)));
}

std::vector<uint8_t> ax25(const std::string &dest, const std::string &source, int ssid,
                          const std::string &info) {
    std::vector<uint8_t> frame;
    ax25Address(frame, dest, 0, false);
    ax25Address(frame, source, ssid, false);
    ax25Address(frame, "WIDE1", 1, true);
    frame.push_back(0x03);
    frame.push_back(0xF0);
    frame.insert(frame.end(), info.begin(), info.end());
    return frame;
}

const AprsStation *find(const std::vector<AprsStation> &stations, const std::string &name) {
    for (const AprsStation &s : stations) if (s.name == name) return &s;
    return nullptr;
}

// --- tests ---------------------------------------------------------------------------

void testAisMessages() {
    std::printf("\nAIS messages\n");
    AisDecoder decoder;
    // Type 1 position report, a published reference sentence.
    const auto position = aisFromNmea("177KQJ5000G?tO`K>RA1wUbN0TKH", 21);
    check(decoder.decodeFrame(position.data(), position.size(), 1000), "type 1 accepted");
    auto vessels = decoder.snapshot(1000);
    check(vessels.size() == 1 && vessels[0].mmsi == 477553000, "MMSI 477553000");
    if (!vessels.empty()) {
        const Vessel &v = vessels[0];
        std::printf("      lat %.5f lon %.5f sog %.1f cog %.1f hdg %d status %d\n", v.lat, v.lon,
                    v.sogKt, v.cogDeg, v.headingDeg, v.navStatus);
        check(v.hasPos && near(v.lat, 47.58283, 1e-4) && near(v.lon, -122.34583, 1e-4),
              "position 47.58283, -122.34583");
        check(v.navStatus == 5 && v.hasSog && v.sogKt == 0, "moored, 0 kt");
        check(v.hasCog && near(v.cogDeg, 51.0, 0.05) && v.hasHeading && v.headingDeg == 181,
              "course 51, heading 181");
    }

    // Type 5 static and voyage data, built field by field after ITU-R M.1371.
    AisWriter statics(53);
    statics.u(0, 6, 5).u(8, 30, 431000123).u(40, 30, 9123456)
        .text(70, 7, "JD1234").text(112, 20, "SAKURA MARU").u(232, 8, 70)
        .u(240, 9, 120).u(249, 9, 30).u(258, 6, 10).u(264, 6, 12)
        .u(294, 8, 85).text(302, 20, "TOKYO");
    check(decoder.decodeFrame(statics.frame().data(), 53, 1000), "type 5 accepted");
    bool found = false;
    for (const Vessel &v : decoder.snapshot(1000)) {
        if (v.mmsi != 431000123) continue;
        found = true;
        std::printf("      name '%s' callsign '%s' destination '%s' type %d imo %u %dx%d m "
                    "draught %.1f\n",
                    v.name, v.callsign, v.destination, v.shipType, v.imo, v.lengthM, v.beamM,
                    v.draughtM);
        check(std::strcmp(v.name, "SAKURA MARU") == 0, "name SAKURA MARU");
        check(std::strcmp(v.callsign, "JD1234") == 0, "callsign JD1234");
        check(std::strcmp(v.destination, "TOKYO") == 0, "destination TOKYO");
        check(v.shipType == 70 && v.imo == 9123456, "cargo ship, IMO 9123456");
        check(v.lengthM == 150 && v.beamM == 22 && near(v.draughtM, 8.5, 1e-9),
              "150 x 22 m, draught 8.5 m");
    }
    check(found, "type 5 vessel listed");

    // Type 24 class B static data arrives in two parts.
    AisWriter partA(20), partB(21);
    partA.u(0, 6, 24).u(8, 30, 431000456).u(38, 2, 0).text(40, 20, "UMIKAZE");
    partB.u(0, 6, 24).u(8, 30, 431000456).u(38, 2, 1).u(40, 8, 37).text(90, 7, "JK5678")
        .u(132, 9, 8).u(141, 9, 4).u(150, 6, 2).u(156, 6, 2);
    check(decoder.decodeFrame(partA.frame().data(), 20, 1000) &&
              decoder.decodeFrame(partB.frame().data(), 21, 1000),
          "type 24 parts A and B accepted");
    // Type 18 class B position: 35.5 N, 139.9 E, 6.4 kt, course 270.
    AisWriter classB(21);
    classB.u(0, 6, 18).u(8, 30, 431000456).u(46, 10, 64)
        .u(57, 28, static_cast<uint32_t>(139.9 * 600000)).u(85, 27, static_cast<uint32_t>(35.5 * 600000))
        .u(112, 12, 2700).u(124, 9, 511);
    check(decoder.decodeFrame(classB.frame().data(), 21, 1000), "type 18 accepted");
    for (const Vessel &v : decoder.snapshot(1000)) {
        if (v.mmsi != 431000456) continue;
        std::printf("      class %c name '%s' callsign '%s' type %d %dx%d m %.4f %.4f %.1f kt\n",
                    v.kind, v.name, v.callsign, v.shipType, v.lengthM, v.beamM, v.lat, v.lon,
                    v.sogKt);
        check(v.kind == 'B' && std::strcmp(v.name, "UMIKAZE") == 0 &&
                  std::strcmp(v.callsign, "JK5678") == 0 && v.shipType == 37,
              "class B: name, callsign, pleasure craft");
        check(v.hasPos && near(v.lat, 35.5, 1e-5) && near(v.lon, 139.9, 1e-5) &&
                  near(v.sogKt, 6.4, 1e-9) && near(v.cogDeg, 270, 1e-9) && !v.hasHeading,
              "class B: position, speed, course, no heading");
    }
    check(decoder.snapshot(1000).size() == 3, "three vessels in the table");

    // A frame of the wrong length for its type is refused.
    check(!decoder.decodeFrame(position.data(), 20, 1000), "truncated type 1 refused");
}

void testAisRadio() {
    std::printf("\nAIS radio\n");
    const auto frame = aisFromNmea("177KQJ5000G?tO`K>RA1wUbN0TKH", 21);
    for (double channelHz : {-25000.0, 25000.0}) {
        for (double noise : {2.0, 12.0}) {
            AisDecoder decoder;
            std::vector<double> track = silence(20000, channelHz);
            append(track, aisSignal(frame, channelHz + 300));   // 300 Hz off frequency
            append(track, silence(20000, channelHz));
            // Silence is modelled as a carrier far outside both channels plus noise.
            for (size_t i = 0; i < 20000; i++) track[i] = track[track.size() - 1 - i] = 120000;
            feed(decoder, toIq(track, AisDecoder::kSampleRate, 40, noise, 7));
            const auto vessels = decoder.snapshot(1000);
            char what[96];
            std::snprintf(what, sizeof(what), "channel %+.0f kHz, noise %.0f: decoded once",
                          channelHz / 1000, noise);
            check(vessels.size() == 1 && vessels[0].mmsi == 477553000 && vessels[0].msgs == 1 &&
                      decoder.frameCount() == 1,
                  what);
        }
    }

    // Noise alone must not produce vessels.
    AisDecoder decoder;
    feed(decoder, toIq(silence(288000 * 5, 120000), AisDecoder::kSampleRate, 0, 30, 3));
    check(decoder.snapshot(1000).empty(), "five seconds of noise: nothing decoded");
}

void testAprsPackets() {
    std::printf("\nAPRS packets\n");
    AprsDecoder decoder;
    const auto decode = [&decoder](const std::string &dest, const std::string &source, int ssid,
                                   const std::string &info) {
        const auto frame = ax25(dest, source, ssid, info);
        return decoder.decodeFrame(frame.data(), frame.size(), 1000);
    };

    check(decode("APRS", "JA1XYZ", 9, "!3541.00N/13946.00E>123/045 hello /A=001234"),
          "uncompressed position accepted");
    check(decode("APRS", "N0CALL", 0, "=/5L!!<*e7>7P[compressed"), "compressed position accepted");
    check(decode("SUTQP0", "JA1ABC", 7, std::string("`CJ\x1c\x1e\x1eO>/mic-e")), "Mic-E accepted");
    check(decode("APRS", "JA1XYZ", 0, ";LEADER   *092345z4903.50N/07201.75W>object"),
          "object accepted");
    check(decode("APRS", "JA1ST", 0, ">on the air"), "status accepted");
    check(decode("APRS", "JA1TS", 0, "@092345z4903.50S/07201.75W-timestamped"),
          "timestamped position accepted");

    const auto stations = decoder.snapshot(1000);
    if (const AprsStation *s = find(stations, "JA1XYZ-9")) {
        std::printf("      %s %.4f %.4f sym %c%c crs %d spd %.0f alt %d path '%s' '%s'\n",
                    s->name.c_str(), s->lat, s->lon, s->symbolTable, s->symbolCode, s->courseDeg,
                    s->speedKt, s->altFt, s->path.c_str(), s->comment.c_str());
        check(s->hasPos && near(s->lat, 35.68333, 1e-4) && near(s->lon, 139.76667, 1e-4),
              "uncompressed: 35.6833, 139.7667");
        check(s->symbolTable == '/' && s->symbolCode == '>', "uncompressed: symbol />");
        check(s->hasCourse && s->courseDeg == 123 && s->hasSpeed && s->speedKt == 45,
              "uncompressed: course 123, 45 kt");
        check(s->hasAlt && s->altFt == 1234 && s->comment == "hello", "altitude 1234 ft, comment");
        check(s->path == "WIDE1-1", "path WIDE1-1");
    } else {
        check(false, "station JA1XYZ-9 listed");
    }
    if (const AprsStation *s = find(stations, "N0CALL")) {
        std::printf("      %s %.4f %.4f crs %d spd %.1f\n", s->name.c_str(), s->lat, s->lon,
                    s->courseDeg, s->speedKt);
        check(s->hasPos && near(s->lat, 49.5, 1e-4) && near(s->lon, -72.75, 1e-4),
              "compressed: 49.5, -72.75 (APRS specification example)");
        check(s->courseDeg == 88 && near(s->speedKt, 36.2, 0.1), "compressed: course 88, 36.2 kt");
    } else {
        check(false, "station N0CALL listed");
    }
    if (const AprsStation *s = find(stations, "JA1ABC-7")) {
        std::printf("      %s %.4f %.4f crs %d spd %.0f '%s'\n", s->name.c_str(), s->lat, s->lon,
                    s->courseDeg, s->speedKt, s->comment.c_str());
        check(s->hasPos && near(s->lat, 35.68333, 1e-4) && near(s->lon, 139.76667, 1e-4),
              "Mic-E: 35.6833, 139.7667");
        check(s->courseDeg == 251 && s->speedKt == 20 && s->symbolCode == '>',
              "Mic-E: course 251, 20 kt");
    } else {
        check(false, "station JA1ABC-7 listed");
    }
    if (const AprsStation *s = find(stations, "LEADER")) {
        check(s->hasPos && near(s->lat, 49.05833, 1e-4) && near(s->lon, -72.02917, 1e-4),
              "object LEADER: 49.0583, -72.0292");
    } else {
        check(false, "object LEADER listed");
    }
    const AprsStation *status = find(stations, "JA1ST");
    check(status && !status->hasPos && status->comment == "on the air", "status text kept");
    const AprsStation *stamped = find(stations, "JA1TS");
    check(stamped && stamped->hasPos && near(stamped->lat, -49.05833, 1e-4),
          "timestamped: southern latitude");

    // Not AX.25 UI frames.
    auto bad = ax25("APRS", "JA1XYZ", 9, "!3541.00N/13946.00E>");
    bad[3] |= 1;
    check(!decoder.decodeFrame(bad.data(), bad.size(), 1000), "broken address refused");
}

void testAprsRadio() {
    std::printf("\nAPRS radio\n");
    const auto frame = ax25("APRS", "JA1XYZ", 9, "!3541.00N/13946.00E>123/045 test packet");
    struct Case { double spaceBoost, baudError, noise; const char *name; };
    const Case cases[] = {
        {1.0, 0.0, 2.0, "flat audio"},
        {2.0, 0.0, 2.0, "pre-emphasised audio"},
        {1.0, 0.01, 2.0, "bit clock 1% fast"},
        {1.0, -0.01, 2.0, "bit clock 1% slow"},
        {2.0, 0.005, 10.0, "pre-emphasised, off clock, noisy"},
    };
    for (const Case &c : cases) {
        AprsDecoder decoder;
        const double channelHz = AprsDecoder::kTuneOffsetHz + 400;   // 400 Hz off frequency
        std::vector<double> track = silence(30000, -120000);
        append(track, aprsSignal(frame, channelHz, c.spaceBoost, c.baudError));
        append(track, silence(30000, -120000));
        feed(decoder, toIq(track, AprsDecoder::kSampleRate, 40, c.noise, 11));
        const auto stations = decoder.snapshot(1000);
        char what[96];
        std::snprintf(what, sizeof(what), "%s: decoded once", c.name);
        check(stations.size() == 1 && stations[0].name == "JA1XYZ-9" && stations[0].msgs == 1 &&
                  near(stations[0].lat, 35.68333, 1e-4),
              what);
    }

    AprsDecoder decoder;
    feed(decoder, toIq(silence(288000 * 5, -120000), AprsDecoder::kSampleRate, 0, 30, 5));
    check(decoder.snapshot(1000).empty() && decoder.frameCount() == 0,
          "five seconds of noise: nothing decoded");
}

void testAprs9600Radio() {
    std::printf("\nAPRS radio, 9600 baud\n");
    const auto frame = ax25("APRS", "JA1XYZ", 9, "!3541.00N/13946.00E>123/045 test packet");
    for (double noise : {2.0, 10.0}) {
        AprsDecoder decoder;
        decoder.setBaud(9600);
        const double channelHz = AprsDecoder::kTuneOffsetHz + 400;   // 400 Hz off frequency
        std::vector<double> track = silence(30000, -120000);
        append(track, aprsFskSignal(frame, channelHz));
        append(track, silence(30000, -120000));
        feed(decoder, toIq(track, AprsDecoder::kSampleRate, 40, noise, 13));
        const auto stations = decoder.snapshot(1000);
        char what[96];
        std::snprintf(what, sizeof(what), "noise %.0f: decoded once", noise);
        check(stations.size() == 1 && stations[0].name == "JA1XYZ-9" && stations[0].msgs == 1 &&
                  near(stations[0].lat, 35.68333, 1e-4),
              what);
    }

    // Each modem only hears its own kind of signal.
    AprsDecoder wrongModem;
    std::vector<double> track = silence(30000, -120000);
    append(track, aprsFskSignal(frame, AprsDecoder::kTuneOffsetHz));
    append(track, silence(30000, -120000));
    feed(wrongModem, toIq(track, AprsDecoder::kSampleRate, 40, 2, 13));
    check(wrongModem.snapshot(1000).empty(), "1200 baud modem ignores a 9600 baud signal");

    AprsDecoder decoder;
    decoder.setBaud(9600);
    feed(decoder, toIq(silence(288000 * 5, -120000), AprsDecoder::kSampleRate, 0, 30, 5));
    check(decoder.snapshot(1000).empty() && decoder.frameCount() == 0,
          "five seconds of noise: nothing decoded");
}

}  // namespace

int main() {
    testAisMessages();
    testAisRadio();
    testAprsPackets();
    testAprsRadio();
    testAprs9600Radio();
    std::printf("\n%s\n", g_failures == 0 ? "ALL PASSED" : "FAILURES");
    return g_failures == 0 ? 0 : 1;
}
