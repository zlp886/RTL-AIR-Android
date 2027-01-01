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
#include "am_receiver.h"
#include "aprs_decoder.h"
#include "sstv_decoder.h"
#include "sstv_receiver.h"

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
            if (bit / 8 < bytes && ((value >> i) & 1)) frame[bit / 8] |= 1u << (7 - bit % 8);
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
            if ((value >> (len - 1 - i)) & 1) frame_[bit / 8] |= 1u << (7 - bit % 8);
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

void testAisByteOrder() {
    std::printf("\nAIS byte order\n");
    AisDecoder decoder;
    // !AIVDM payload 177KQJ5000G?tO`K>RA1wUbN0TKH packed most significant bit first, written out
    // as plain bytes so that this test does not depend on the helpers above.
    const uint8_t position[21] = {
        0x04, 0x71, 0xDB, 0x85, 0xA1, 0x40, 0x00, 0x05, 0xCF, 0xF1, 0xFA,
        0x1B, 0x3A, 0x24, 0x41, 0xFE, 0x5A, 0x9E, 0x02, 0x46, 0xD8};
    check(decoder.decodeFrame(position, sizeof(position), 1000), "literal type 1 accepted");
    // Base station 004310304, 2026-12-30 06:35:10 UTC, 35.5 N 139.8 E.
    // With the bits of each byte reversed this shows up as class A ship 540543488.
    const uint8_t station[21] = {
        0x10, 0x01, 0x07, 0x14, 0x80, 0x7E, 0xAC, 0xF1, 0xA3, 0x28, 0x9F,
        0xFD, 0x08, 0x05, 0x14, 0x0C, 0x80, 0x00, 0x00, 0x00, 0x00};
    check(decoder.decodeFrame(station, sizeof(station), 1000), "literal type 4 accepted");
    const auto vessels = decoder.snapshot(1000);
    check(vessels.size() == 2, "two entries");
    bool ship = false, base = false;
    for (const Vessel &v : vessels) {
        if (v.mmsi == 477553000 && v.kind == 'A') ship = true;
        if (v.mmsi == 4310304 && v.kind == 'S' && near(v.lat, 35.5, 1e-5) &&
            near(v.lon, 139.8, 1e-5)) base = true;
    }
    check(ship, "class A ship 477553000");
    check(base, "base station 004310304 at 35.5, 139.8");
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

// --- airband -------------------------------------------------------------------------

// AM transmission: a carrier at carrierHz from the tuned centre, modulated by a tone.
// amplitude 0 leaves only noise.
std::vector<uint8_t> amIq(double seconds, double carrierHz, double amplitude, double depth,
                          double toneHz, double noise, unsigned seed) {
    std::mt19937 rng(seed);
    std::normal_distribution<double> gauss(0.0, noise);
    const double rate = AmReceiver::kSampleRate;
    const auto quantise = [](double v) {
        return static_cast<uint8_t>(std::fmin(255.0, std::fmax(0.0, std::round(127.5 + v))));
    };
    std::vector<uint8_t> iq;
    const auto samples = static_cast<size_t>(seconds * rate);
    for (size_t n = 0; n < samples; n++) {
        const double t = n / rate;
        const double a = amplitude * (1 + depth * std::sin(2 * kPi * toneHz * t));
        iq.push_back(quantise(a * std::cos(2 * kPi * carrierHz * t) + gauss(rng)));
        iq.push_back(quantise(a * std::sin(2 * kPi * carrierHz * t) + gauss(rng)));
    }
    return iq;
}

// Feeds the receiver and collects the audio it produces.
std::vector<int16_t> receiveAm(AmReceiver &receiver, const std::vector<uint8_t> &iq) {
    std::vector<int16_t> audio;
    int16_t chunk[4096];
    size_t pos = 0;
    size_t block = 16384;
    while (pos < iq.size()) {
        const size_t n = std::min(block, iq.size() - pos);
        receiver.processIQ(iq.data() + pos, n);
        pos += n;
        block = block == 16384 ? 6144 : 16384;
        while (size_t got = receiver.readAudio(chunk, 4096, 0)) {
            audio.insert(audio.end(), chunk, chunk + got);
        }
    }
    return audio;
}

// RMS of the audio after the first skip samples, as a fraction of full scale.
double rms(const std::vector<int16_t> &audio, size_t skip) {
    double sum = 0;
    for (size_t n = skip; n < audio.size(); n++) sum += double(audio[n]) * audio[n];
    return audio.size() > skip ? std::sqrt(sum / (audio.size() - skip)) / 32768.0 : 0;
}

// RMS of the part of the audio that is a tone at toneHz.
double toneRms(const std::vector<int16_t> &audio, size_t skip, double toneHz) {
    double re = 0, im = 0;
    for (size_t n = skip; n < audio.size(); n++) {
        const double phase = 2 * kPi * toneHz * n / AmReceiver::kAudioRate;
        re += audio[n] * std::cos(phase);
        im += audio[n] * std::sin(phase);
    }
    if (audio.size() <= skip) return 0;
    return std::sqrt(2.0) * std::hypot(re, im) / (audio.size() - skip) / 32768.0;
}

void testAirband() {
    std::printf("\nAirband AM\n");
    const size_t settle = AmReceiver::kAudioRate / 2;   // skip the first half second
    // 300 Hz off frequency, as a cheap dongle would be.
    const double carrierHz = AmReceiver::kTuneOffsetHz + 300;

    for (double noise : {2.0, 12.0}) {
        AmReceiver receiver;
        const auto audio = receiveAm(receiver, amIq(2.0, carrierHz, 40, 0.5, 1000, noise, 21));
        const double total = rms(audio, settle), tone = toneRms(audio, settle, 1000);
        std::printf("  noise %.0f: audio rms %.3f, 1 kHz tone %.3f, level %.1f dB\n", noise, total,
                    tone, receiver.levelDb());
        char what[96];
        std::snprintf(what, sizeof(what), "noise %.0f: produces 2 s of audio at 16 kHz", noise);
        check(near(double(audio.size()), 2.0 * AmReceiver::kAudioRate, 200), what);
        std::snprintf(what, sizeof(what), "noise %.0f: squelch open on a carrier", noise);
        check(receiver.signalPresent(), what);
        std::snprintf(what, sizeof(what), "noise %.0f: tone recovered at the expected volume", noise);
        // Depth 0.5 times the audio gain 0.6 gives a peak of 0.3, i.e. 0.21 RMS.
        check(near(tone, 0.21, 0.03), what);
        std::snprintf(what, sizeof(what), "noise %.0f: audio is mostly the tone", noise);
        check(tone > 0.85 * total, what);
    }

    // A weak station: the carrier is below the noise of the whole 288 kHz, but well above
    // the noise inside its own channel.
    {
        AmReceiver receiver;
        const auto audio = receiveAm(receiver, amIq(2.0, carrierHz, 6, 0.5, 1000, 12, 22));
        std::printf("  weak: audio rms %.3f, 1 kHz tone %.3f\n", rms(audio, settle),
                    toneRms(audio, settle, 1000));
        check(receiver.signalPresent(), "weak carrier opens the squelch");
        check(near(toneRms(audio, settle, 1000), 0.21, 0.05), "weak carrier: tone recovered");
    }

    // Nobody transmitting.
    for (double noise : {2.0, 12.0, 40.0}) {
        AmReceiver receiver;
        const auto audio = receiveAm(receiver, amIq(3.0, 0, 0, 0, 0, noise, 23));
        char what[96];
        std::snprintf(what, sizeof(what), "noise %.0f only: squelch closed and silent", noise);
        check(!receiver.signalPresent() && rms(audio, 0) == 0, what);
    }

    // A station on the neighbouring channel, 25 kHz away, must not open the squelch.
    {
        AmReceiver receiver;
        const auto audio = receiveAm(receiver, amIq(2.0, carrierHz + 25000, 40, 0.5, 1000, 4, 24));
        check(!receiver.signalPresent() && rms(audio, 0) == 0, "neighbouring channel ignored");
    }

    // Squelch switched off: noise is heard.
    {
        AmReceiver receiver;
        receiver.setSquelch(false);
        const auto audio = receiveAm(receiver, amIq(1.0, 0, 0, 0, 0, 12, 25));
        check(!receiver.signalPresent() && rms(audio, settle) > 0.02,
              "squelch off: noise is audible");
    }

    // The squelch closes again after the transmission ends.
    {
        AmReceiver receiver;
        receiveAm(receiver, amIq(1.0, carrierHz, 40, 0.5, 1000, 4, 26));
        check(receiver.signalPresent(), "open during the transmission");
        const auto after = receiveAm(receiver, amIq(2.0, 0, 0, 0, 0, 4, 27));
        check(!receiver.signalPresent(), "closed after the transmission");
        check(rms(after, AmReceiver::kAudioRate) == 0, "silent one second after the transmission");
    }

    // Without a reader the queue keeps only the most recent second.
    {
        AmReceiver receiver;
        const auto iq = amIq(3.0, carrierHz, 40, 0.5, 1000, 4, 28);
        receiver.processIQ(iq.data(), iq.size());
        std::vector<int16_t> out(AmReceiver::kAudioRate * 4);
        const size_t got = receiver.readAudio(out.data(), out.size(), 0);
        check(got == size_t(AmReceiver::kAudioRate), "unread audio is capped at one second");
        check(receiver.readAudio(out.data(), out.size(), 20) == 0, "empty queue times out");
    }
}

// Feeds a receiver that takes no timestamp, in uneven blocks.
template <class Receiver>
void feed2(Receiver &receiver, const std::vector<uint8_t> &iq) {
    size_t pos = 0;
    size_t block = 16384;
    while (pos < iq.size()) {
        const size_t n = std::min(block, iq.size() - pos);
        receiver.processIQ(iq.data() + pos, n);
        pos += n;
        block = block == 16384 ? 6144 : 16384;
    }
}

// --- slow-scan television ------------------------------------------------------------

struct Rgb {
    int r, g, b;
};

// Test card: colour bars above smooth gradients.
Rgb testPixel(int x, int y) {
    if (y < 80) {
        const int bar = x * 8 / SstvDecoder::kWidth;
        return {bar & 4 ? 235 : 20, bar & 2 ? 235 : 20, bar & 1 ? 235 : 20};
    }
    const int across = x * 255 / (SstvDecoder::kWidth - 1);
    return {across, (y - 80) * 255 / 159, 255 - across};
}

double lumaOf(Rgb p) { return 16 + (65.738 * p.r + 129.057 * p.g + 25.064 * p.b) / 256; }
double redDifferenceOf(Rgb p) {
    return 128 + (112.439 * p.r - 94.154 * p.g - 18.285 * p.b) / 256;
}
double blueDifferenceOf(Rgb p) {
    return 128 + (-37.945 * p.r - 74.494 * p.g + 112.439 * p.b) / 256;
}

// Builds a tone as a list of frequencies, one per sample.
class ToneWriter {
public:
    explicit ToneWriter(double rate) : rate_(rate) {}

    void add(double hz, double ms) {
        end_ += ms / 1000.0;
        while (static_cast<double>(tones.size()) / rate_ < end_) tones.push_back(hz);
    }

    std::vector<double> tones;

private:
    double rate_;
    double end_ = 0;
};

// The tone of a Robot 36 transmission of the test card from firstLine on, at the given
// sample rate. Lines before the first are left out, and so is the header unless the
// transmission starts at line 0. clockScale stretches all timings, as a transmitter with
// an inaccurate clock would.
std::vector<double> robot36Tones(double rate, int firstLine = 0, double clockScale = 1.0) {
    ToneWriter writer(rate);
    const double scale = clockScale;
    writer.add(1900, 300 * scale);
    if (firstLine == 0) {
        // Header: leader, break, leader, then the mode number 8 as start bit, seven data
        // bits, parity and stop bit of 30 ms each.
        writer.add(1200, 10 * scale);
        writer.add(1900, 300 * scale);
        writer.add(1200, 30 * scale);
        for (int bit : {0, 0, 0, 1, 0, 0, 0, 1}) writer.add(bit ? 1100 : 1300, 30 * scale);
        writer.add(1200, 30 * scale);
    }
    const auto level = [](double value) { return 1500 + value / 255 * 800; };
    for (int y = firstLine; y < SstvDecoder::kHeight; y++) {
        writer.add(1200, 9 * scale);
        writer.add(1500, 3 * scale);
        for (int x = 0; x < SstvDecoder::kWidth; x++) {
            writer.add(level(lumaOf(testPixel(x, y))), 88.0 / SstvDecoder::kWidth * scale);
        }
        const bool even = y % 2 == 0;
        writer.add(even ? 1500 : 2300, 4.5 * scale);
        writer.add(1900, 1.5 * scale);
        for (int x = 0; x < SstvDecoder::kWidth; x += 2) {
            const Rgb a = testPixel(x, y), b = testPixel(x + 1, y);
            const double value = even ? (redDifferenceOf(a) + redDifferenceOf(b)) / 2
                                      : (blueDifferenceOf(a) + blueDifferenceOf(b)) / 2;
            writer.add(level(value), 44.0 / (SstvDecoder::kWidth / 2) * scale);
        }
    }
    writer.add(1900, 500 * scale);
    return writer.tones;
}

std::vector<int16_t> toneAudio(const std::vector<double> &tones, double rate) {
    std::vector<int16_t> audio;
    audio.reserve(tones.size());
    double phase = 0;
    for (double hz : tones) {
        phase += 2 * kPi * hz / rate;
        audio.push_back(static_cast<int16_t>(std::lround(16000 * std::sin(phase))));
    }
    return audio;
}

// FM transmission of the tone as the dongle would receive it during a pass: the carrier
// starts offsetHz from the tuned centre and drifts by driftHzPerSecond. Noise alone comes
// before and after it.
std::vector<uint8_t> fmIq(const std::vector<double> &tones, double offsetHz,
                          double driftHzPerSecond, double amplitude, double noise,
                          unsigned seed) {
    const double rate = SstvReceiver::kSampleRate;
    std::mt19937 rng(seed);
    std::normal_distribution<double> gauss(0.0, noise);
    const auto quantise = [](double v) {
        return static_cast<uint8_t>(std::fmin(255.0, std::fmax(0.0, std::round(127.5 + v))));
    };
    const size_t lead = static_cast<size_t>(rate);   // one second
    std::vector<uint8_t> iq;
    iq.reserve((tones.size() + 2 * lead) * 2);
    double audioPhase = 0, phase = 0;
    for (size_t n = 0; n < tones.size() + 2 * lead; n++) {
        double a = 0;
        if (n >= lead && n < lead + tones.size()) {
            const double t = static_cast<double>(n - lead) / rate;
            audioPhase += 2 * kPi * tones[n - lead] / rate;
            const double carrierHz = offsetHz + driftHzPerSecond * t + 3000 * std::sin(audioPhase);
            phase += 2 * kPi * carrierHz / rate;
            a = amplitude;
        }
        iq.push_back(quantise(a * std::cos(phase) + gauss(rng)));
        iq.push_back(quantise(a * std::sin(phase) + gauss(rng)));
    }
    return iq;
}

// Mean difference per colour channel between a decoded picture and the test card, whose
// line firstLine is expected in row 0, over the given number of rows.
double pictureError(const std::vector<uint32_t> &argb, int firstLine, int rows) {
    double sum = 0;
    for (int row = 0; row < rows; row++) {
        for (int x = 0; x < SstvDecoder::kWidth; x++) {
            const uint32_t pixel = argb[static_cast<size_t>(row) * SstvDecoder::kWidth + x];
            const Rgb want = testPixel(x, row + firstLine);
            sum += std::abs(static_cast<int>(pixel >> 16 & 0xFF) - want.r) +
                   std::abs(static_cast<int>(pixel >> 8 & 0xFF) - want.g) +
                   std::abs(static_cast<int>(pixel & 0xFF) - want.b);
        }
    }
    return sum / (3.0 * rows * SstvDecoder::kWidth);
}

void feedAudio(SstvDecoder &decoder, const std::vector<int16_t> &audio) {
    for (size_t pos = 0; pos < audio.size(); pos += 1000) {
        decoder.process(audio.data() + pos, std::min<size_t>(1000, audio.size() - pos));
    }
}

void testSstvDecoder() {
    std::printf("\nSSTV decoder (Robot 36)\n");
    const double rate = SstvDecoder::kSampleRate;
    std::vector<uint32_t> picture(SstvDecoder::kWidth * SstvDecoder::kHeight);

    {
        SstvDecoder decoder;
        const auto audio = toneAudio(robot36Tones(rate), rate);
        // Part-way through, the picture so far is available.
        feedAudio(decoder, std::vector<int16_t>(audio.begin(), audio.begin() + audio.size() / 2));
        const int lines = decoder.copyCurrent(picture.data());
        std::printf("  half-way: %d lines, error %.1f\n", lines,
                    lines > 1 ? pictureError(picture, 0, lines - 1) : -1.0);
        check(lines > 100 && lines < 130, "half the lines after half the transmission");
        check(lines > 1 && pictureError(picture, 0, lines - 1) < 8, "lines so far are right");
        check(decoder.completedCount() == 0, "not finished yet");
        feedAudio(decoder, std::vector<int16_t>(audio.begin() + audio.size() / 2, audio.end()));
        check(decoder.copyCompleted(picture.data()) == 1, "one picture finished");
        std::printf("  whole picture: error %.1f\n", pictureError(picture, 0, 240));
        check(pictureError(picture, 0, 240) < 8, "picture matches the test card");
        check(decoder.copyCurrent(picture.data()) == 0, "nothing in progress afterwards");
    }

    // Two pictures in a row.
    {
        SstvDecoder decoder;
        const auto audio = toneAudio(robot36Tones(rate), rate);
        feedAudio(decoder, audio);
        feedAudio(decoder, audio);
        check(decoder.copyCompleted(picture.data()) == 2, "two pictures in a row");
        check(pictureError(picture, 0, 240) < 8, "second picture is right");
    }

    // Tuning in when the picture is already under way: no header, starts at line 101.
    {
        SstvDecoder decoder;
        feedAudio(decoder, toneAudio(robot36Tones(rate, 101), rate));
        check(decoder.currentLines() >= 139, "joined a picture under way");
        // Without a known last line, the picture runs on for its full 240 lines.
        feedAudio(decoder, std::vector<int16_t>(static_cast<size_t>(rate) * 40, 0));
        check(decoder.copyCompleted(picture.data()) == 1, "joined picture finished after the signal");
        std::printf("  joined at line 101: error %.1f\n", pictureError(picture, 101, 136));
        check(pictureError(picture, 101, 136) < 8, "joined picture has the right colours");
    }

    // The signal fades for seven seconds in the middle: still one picture, and the lines
    // after the fade are where they belong.
    {
        SstvDecoder decoder;
        auto audio = toneAudio(robot36Tones(rate), rate);
        std::fill(audio.begin() + static_cast<long>(rate) * 10,
                  audio.begin() + static_cast<long>(rate) * 17, static_cast<int16_t>(0));
        feedAudio(decoder, audio);
        const bool finished = decoder.copyCompleted(picture.data()) == 1;
        const std::vector<uint32_t> tail(picture.begin() + 125 * SstvDecoder::kWidth,
                                         picture.end());
        std::printf("  fade: error %.1f before, %.1f after\n", pictureError(picture, 0, 50),
                    pictureError(tail, 125, 115));
        check(finished, "a fade does not end the picture");
        check(pictureError(picture, 0, 50) < 8 && pictureError(tail, 125, 115) < 8,
              "lines before and after the fade are in place");
    }

    // A recording that holds only five seconds from the middle of a picture.
    {
        const auto audio = toneAudio(robot36Tones(rate, 101), rate);
        const auto pictures = SstvDecoder::decodeRecording(
            audio.data(), static_cast<size_t>(rate) * 5, 8);
        check(pictures.size() == 1, "recording: a five second fragment gives a picture");
        if (pictures.size() == 1) {
            std::printf("  recording fragment: error %.1f\n", pictureError(pictures[0], 101, 30));
            check(pictureError(pictures[0], 101, 30) < 8, "recording: fragment is right");
        }
        const std::vector<int16_t> nothing(static_cast<size_t>(rate) * 5, 0);
        check(SstvDecoder::decodeRecording(nothing.data(), nothing.size(), 8).empty(),
              "recording: silence gives no picture");
    }

    // A transmitter whose clock is 0.2 % off must not slant the picture.
    for (double scale : {0.998, 1.002}) {
        SstvDecoder decoder;
        feedAudio(decoder, toneAudio(robot36Tones(rate, 0, scale), rate));
        char what[96];
        std::snprintf(what, sizeof(what), "clock x%.3f: picture still right", scale);
        const bool finished = decoder.copyCompleted(picture.data()) == 1;
        std::printf("  clock x%.3f: error %.1f\n", scale, pictureError(picture, 0, 240));
        check(finished && pictureError(picture, 0, 240) < 10, what);
    }

    // Speech-like audio and silence contain no picture.
    {
        SstvDecoder decoder;
        std::mt19937 rng(31);
        std::normal_distribution<double> gauss(0.0, 6000.0);
        std::vector<int16_t> noise(static_cast<size_t>(rate) * 20);
        for (int16_t &sample : noise) {
            sample = static_cast<int16_t>(std::fmax(-32000.0, std::fmin(32000.0, gauss(rng))));
        }
        feedAudio(decoder, noise);
        feedAudio(decoder, std::vector<int16_t>(static_cast<size_t>(rate) * 40, 0));
        check(decoder.completedCount() == 0, "noise and silence: no picture");
    }
}

void testSstvRadio() {
    std::printf("\nSSTV radio\n");
    const auto tones = robot36Tones(SstvReceiver::kSampleRate);
    std::vector<uint32_t> picture(SstvDecoder::kWidth * SstvDecoder::kHeight);

    // A pass on 437 MHz: the signal arrives well above the channel and drifts down
    // through it, here by 300 Hz per second.
    for (double noise : {2.0, 10.0}) {
        SstvReceiver receiver;
        const double offsetHz = SstvReceiver::kTuneOffsetHz + 6000;
        const auto iq = fmIq(tones, offsetHz, -300, 40, noise, 41);
        size_t audioSamples = 0, loud = 0;
        int16_t chunk[4096];
        size_t pos = 0, block = 16384;
        float midOffset = 0;
        while (pos < iq.size()) {
            const size_t n = std::min(block, iq.size() - pos);
            receiver.processIQ(iq.data() + pos, n);
            pos += n;
            block = block == 16384 ? 6144 : 16384;
            if (pos > iq.size() / 2 && midOffset == 0) midOffset = receiver.offsetHz();
            while (size_t got = receiver.readAudio(chunk, 4096, 0)) {
                audioSamples += got;
                for (size_t k = 0; k < got; k++) loud += std::abs(chunk[k]) > 3000;
            }
        }
        // Half-way through, 19.7 s into the transmission, the carrier is at 6000 - 5900 Hz.
        const double seconds = static_cast<double>(tones.size()) / SstvReceiver::kSampleRate;
        const double expectedMid = 6000 - 300 * seconds / 2;
        const int count = receiver.decoder().copyCompleted(picture.data());
        std::printf("  noise %.0f: offset half-way %.0f Hz (expected %.0f), error %.1f\n", noise,
                    midOffset, expectedMid, count ? pictureError(picture, 0, 240) : -1.0);
        char what[96];
        std::snprintf(what, sizeof(what), "noise %.0f: follows the drifting signal", noise);
        check(near(midOffset, expectedMid, 400), what);
        std::snprintf(what, sizeof(what), "noise %.0f: one picture received", noise);
        check(count == 1, what);
        std::snprintf(what, sizeof(what), "noise %.0f: picture matches the test card", noise);
        check(count == 1 && pictureError(picture, 0, 240) < 12, what);
        std::snprintf(what, sizeof(what), "noise %.0f: audio delivered at 16 kHz", noise);
        check(near(static_cast<double>(audioSamples), (seconds + 2) * 16000, 400) &&
                  loud > audioSamples / 4,
              what);
        std::snprintf(what, sizeof(what), "noise %.0f: closed after the signal", noise);
        check(!receiver.signalPresent(), what);
    }

    // A weak signal coming in 10 kHz high, as at the start of a pass.
    {
        SstvReceiver receiver;
        const auto iq = fmIq(tones, SstvReceiver::kTuneOffsetHz + 10000, -100, 12, 10, 42);
        feed2(receiver, iq);
        const int count = receiver.decoder().copyCompleted(picture.data());
        std::printf("  weak, 10 kHz high: error %.1f\n", count ? pictureError(picture, 0, 240) : -1.0);
        check(count == 1 && pictureError(picture, 0, 240) < 25, "weak signal 10 kHz high");
    }

    // Nothing but noise.
    {
        SstvReceiver receiver;
        size_t loud = 0;
        int16_t chunk[4096];
        const auto iq = fmIq(std::vector<double>(SstvReceiver::kSampleRate * 8, 1900.0), 0, 0, 0, 20, 43);
        for (size_t pos = 0; pos < iq.size(); pos += 16384) {
            receiver.processIQ(iq.data() + pos, std::min<size_t>(16384, iq.size() - pos));
            while (size_t got = receiver.readAudio(chunk, 4096, 0)) {
                for (size_t k = 0; k < got; k++) loud += chunk[k] != 0;
            }
        }
        check(!receiver.signalPresent() && loud == 0, "noise only: closed and silent");
        check(receiver.decoder().completedCount() == 0, "noise only: no picture");
    }
}

}  // namespace

int main() {
    testSstvDecoder();
    testSstvRadio();
    testAirband();
    testAisMessages();
    testAisByteOrder();
    testAisRadio();
    testAprsPackets();
    testAprsRadio();
    testAprs9600Radio();
    std::printf("\n%s\n", g_failures == 0 ? "ALL PASSED" : "FAILURES");
    return g_failures == 0 ? 0 : 1;
}
