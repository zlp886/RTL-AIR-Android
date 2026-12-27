// Host-side check of the decoder against published ADS-B reference frames.
// Build and run on the development machine (not part of the APK):
//   c++ -std=c++17 -I.. decoder_host_test.cpp ../adsb_decoder.cpp -o /tmp/decoder_host_test && /tmp/decoder_host_test
#include "adsb_decoder.h"

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <random>

static int g_failures = 0;

#define CHECK(cond)                                                      \
    do {                                                                 \
        if (!(cond)) {                                                   \
            std::printf("FAIL line %d: %s\n", __LINE__, #cond);          \
            g_failures++;                                                \
        }                                                                \
    } while (0)

static void hex(const char *s, uint8_t *out) {
    for (int i = 0; i < 14; i++) {
        unsigned v;
        std::sscanf(s + 2 * i, "%2x", &v);
        out[i] = static_cast<uint8_t>(v);
    }
}

// Rewrites the ICAO address of a frame and fixes up its parity.
static void setIcao(uint8_t *frame, uint32_t icao) {
    frame[1] = icao >> 16;
    frame[2] = icao >> 8;
    frame[3] = icao;
    uint32_t parity = AdsbDecoder::crc24(frame, 11);
    frame[11] = parity >> 16;
    frame[12] = parity >> 8;
    frame[13] = parity;
}

// DF11 squitter of `icao`; `iid` is the interrogator code mixed into the checksum.
static void makeAllCall(uint8_t *frame, uint32_t icao, uint32_t iid = 0) {
    std::memset(frame, 0, 14);
    frame[0] = 11 << 3 | 5;
    frame[1] = icao >> 16;
    frame[2] = icao >> 8;
    frame[3] = icao;
    uint32_t parity = AdsbDecoder::crc24(frame, 4) ^ iid;
    frame[4] = parity >> 16;
    frame[5] = parity >> 8;
    frame[6] = parity;
}

// DF4/5/20/21 reply with the given 13-bit altitude or identity code; `mb` is the 7-byte
// Comm-B payload of the long formats. The address goes into the checksum.
static void makeAddressed(uint8_t *frame, int df, uint32_t icao, int code13,
                          const uint8_t *mb = nullptr) {
    std::memset(frame, 0, 14);
    int bytes = AdsbDecoder::frameBits(df) / 8;
    frame[0] = df << 3;
    frame[2] = code13 >> 8;
    frame[3] = code13;
    if (mb && bytes == 14) std::memcpy(frame + 4, mb, 7);
    uint32_t parity = AdsbDecoder::crc24(frame, bytes - 3) ^ icao;
    frame[bytes - 3] = parity >> 16;
    frame[bytes - 2] = parity >> 8;
    frame[bytes - 1] = parity;
}

// 13-bit altitude code with 25 ft resolution.
static int ac13(int altFt) {
    int n = (altFt + 1000) / 25;
    return ((n & 0x7E0) << 2) | ((n & 0x10) << 1) | 0x10 | (n & 0x0F);
}

static const Aircraft *find(const std::vector<Aircraft> &v, uint32_t icao) {
    for (auto &a : v) if (a.icao == icao) return &a;
    return nullptr;
}

// Modulate one frame as 2 MS/s unsigned 8-bit I/Q, appended to `iq`.
static void modulate(const uint8_t *frame, std::vector<uint8_t> &iq, std::mt19937 &rng, int amp) {
    std::normal_distribution<double> noise(0.0, 3.0);
    auto push = [&](bool high) {
        double i = 127.5 + (high ? amp : 0) + noise(rng);
        double q = 127.5 + noise(rng);
        iq.push_back(static_cast<uint8_t>(std::lround(std::fmin(255, std::fmax(0, i)))));
        iq.push_back(static_cast<uint8_t>(std::lround(std::fmin(255, std::fmax(0, q)))));
    };
    static const bool preamble[16] = {1, 0, 1, 0, 0, 0, 0, 1, 0, 1, 0, 0, 0, 0, 0, 0};
    for (bool b : preamble) push(b);
    int bits = AdsbDecoder::frameBits(frame[0] >> 3);
    for (int bit = 0; bit < bits; bit++) {
        bool one = frame[bit / 8] & (0x80 >> (bit % 8));
        push(one);
        push(!one);
    }
}

int main() {
    uint8_t f[14];

    {   // Identification, position pair and velocity from "The 1090MHz Riddle".
        AdsbDecoder d;
        hex("8D4840D6202CC371C32CE0576098", f);
        CHECK(AdsbDecoder::crc24(f, 14) == 0);
        CHECK(d.decodeFrame(f, 1000));
        hex("8D40621D58C386435CC412692AD6", f);  // odd
        CHECK(d.decodeFrame(f, 1000));
        hex("8D40621D58C382D690C8AC2863A7", f);  // even, most recent
        CHECK(d.decodeFrame(f, 2000));
        hex("8D485020994409940838175B284F", f);
        CHECK(d.decodeFrame(f, 2000));

        // 4840D6 and 485020 were heard once only: not reported until confirmed.
        CHECK(d.snapshot(2000).size() == 1);
        auto v = d.snapshot(2000, 60000, 1);
        CHECK(v.size() == 3);
        const Aircraft *a = find(v, 0x4840D6);
        CHECK(a && std::strcmp(a->callsign, "KLM1023") == 0);
        a = find(v, 0x40621D);
        CHECK(a && a->hasPos && std::fabs(a->lat - 52.2572) < 1e-3 && std::fabs(a->lon - 3.91937) < 1e-3);
        CHECK(a && a->hasAlt && a->altFt == 38000 && !a->onGround);
        a = find(v, 0x485020);
        CHECK(a && a->hasVel && !a->speedIsAirspeed && std::fabs(a->speedKt - 159.20) < 0.05);
        CHECK(a && std::fabs(a->headingDeg - 182.88) < 0.05 && a->hasVrate && a->vrateFpm == -832);

        CHECK(d.snapshot(2000 + 61000, 60000, 1).empty());  // timeout purge
    }

    {   // Error repair: only for aircraft already confirmed by two intact frames.
        AdsbDecoder d;
        hex("8D4840D6202CC371C32CE0576098", f);
        f[7] ^= 0x10;
        CHECK(!d.decodeFrame(f, 0));              // unknown aircraft: not trusted
        f[7] ^= 0x10;
        CHECK(d.decodeFrame(f, 0));
        f[7] ^= 0x10;
        CHECK(!d.decodeFrame(f, 0));              // heard once: still not trusted
        f[7] ^= 0x10;
        CHECK(d.decodeFrame(f, 0));
        f[7] ^= 0x10;
        CHECK(d.decodeFrame(f, 0));               // confirmed: one flipped bit repaired
        f[9] ^= 0x01;
        CHECK(d.decodeFrame(f, 0));               // two flipped bits repaired
        f[12] ^= 0x40;
        CHECK(!d.decodeFrame(f, 0));              // three: rejected
        hex("8D4840D6202CC371C32CE0576098", f);
        f[0] ^= 0x10;
        CHECK(!d.decodeFrame(f, 0));              // damage in the DF field is never repaired
        hex("5D4840D6202CC371C32CE0576098", f);
        CHECK(!d.decodeFrame(f, 0));              // not DF17/18
    }

    {   // Airspeed/heading velocity report, transponder code, single-frame position updates.
        AdsbDecoder d;
        hex("8DA05F219B06B6AF189400CBC33F", f);
        CHECK(d.decodeFrame(f, 0));
        hex("8DA2C1B6E112B600000000760759", f);
        CHECK(d.decodeFrame(f, 0));
        hex("8D40058B58C901375147EFD09357", f);   // even
        CHECK(d.decodeFrame(f, 0));
        hex("8D40058B58C904A87F402D3B8C59", f);   // odd
        CHECK(d.decodeFrame(f, 1000));

        auto v = d.snapshot(1000, 60000, 1);
        const Aircraft *a = find(v, 0xA05F21);
        CHECK(a && a->hasVel && a->speedIsAirspeed && std::fabs(a->speedKt - 375) < 0.5);
        CHECK(a && std::fabs(a->headingDeg - 243.98) < 0.05 && a->vrateFpm == -2304);
        a = find(v, 0xA2C1B6);
        CHECK(a && a->hasSquawk && a->squawk == 6513 && a->emergency == 0);
        a = find(v, 0x40058B);
        CHECK(a && a->hasPos && std::fabs(a->lat - 49.81755) < 1e-3 && std::fabs(a->lon - 6.08442) < 1e-3);

        // 20 s later the pair is stale: a single frame is decoded relative to the last fix.
        hex("8D40058B58C901375147EFD09357", f);
        CHECK(d.decodeFrame(f, 21000));
        a = find(v = d.snapshot(21000, 60000, 1), 0x40058B);
        CHECK(a && std::fabs(a->lat - 49.82410) < 1e-3 && std::fabs(a->lon - 6.06785) < 1e-3);

        // A position 300 km away one second later is impossible and must be ignored.
        hex("8D40621D58C386435CC412692AD6", f);
        setIcao(f, 0x40058B);
        CHECK(d.decodeFrame(f, 22000));
        hex("8D40621D58C382D690C8AC2863A7", f);
        setIcao(f, 0x40058B);
        CHECK(d.decodeFrame(f, 22500));
        a = find(v = d.snapshot(22500, 60000, 1), 0x40058B);
        CHECK(a && std::fabs(a->lat - 49.82410) < 1e-3);
    }

    {   // Surface position: needs the receiver location as reference.
        AdsbDecoder d;
        hex("8C4841753A9A153237AEF0F275BE", f);
        CHECK(d.decodeFrame(f, 0));
        auto v = d.snapshot(0, 60000, 1);
        const Aircraft *a = find(v, 0x484175);
        CHECK(a && a->onGround && !a->hasPos);   // no reference yet
        CHECK(a && a->hasVel && std::fabs(a->speedKt - 17) < 0.5 && std::fabs(a->headingDeg - 92.8) < 0.1);

        d.setReceiverPosition(51.990, 4.375);
        CHECK(d.decodeFrame(f, 1000));
        a = find(v = d.snapshot(1000, 60000, 1), 0x484175);
        CHECK(a && a->hasPos && std::fabs(a->lat - 52.3206) < 2e-3 && std::fabs(a->lon - 4.7347) < 2e-3);
        if (a) std::printf("surface: %.5f, %.5f, %.1f kt, %.1f deg\n", a->lat, a->lon, a->speedKt, a->headingDeg);

        // With a receiver in Japan the same airborne fix over the North Sea is out of range.
        AdsbDecoder far;
        far.setReceiverPosition(35.68, 139.76);
        hex("8D40621D58C386435CC412692AD6", f);
        CHECK(far.decodeFrame(f, 0));
        hex("8D40621D58C382D690C8AC2863A7", f);
        CHECK(far.decodeFrame(f, 1000));
        a = find(v = far.snapshot(1000), 0x40621D);
        CHECK(a && !a->hasPos);
    }

    {   // Mode S replies of an aircraft without ADS-B: DF11, DF4, DF5, DF20.
        AdsbDecoder d;
        const uint32_t icao = 0x86D5E0;
        makeAddressed(f, 4, icao, ac13(38000));
        CHECK(!d.decodeFrame(f, 0));             // address not known yet
        makeAllCall(f, icao, 5);
        CHECK(!d.decodeFrame(f, 0));             // radar reply from an unknown aircraft
        makeAllCall(f, icao);
        CHECK(AdsbDecoder::crc24(f, 7) == 0);
        CHECK(d.decodeFrame(f, 0));
        CHECK(d.snapshot(0).empty());            // heard once
        makeAddressed(f, 4, icao, ac13(38000));
        CHECK(!d.decodeFrame(f, 500));           // still unconfirmed
        makeAllCall(f, icao);
        CHECK(d.decodeFrame(f, 1000));
        makeAllCall(f, icao, 5);
        CHECK(d.decodeFrame(f, 1000));           // confirmed: radar reply accepted
        f[2] ^= 0x04;
        CHECK(!d.decodeFrame(f, 1000));          // damaged all-call reply

        auto v = d.snapshot(1000);
        const Aircraft *a = find(v, icao);
        CHECK(v.size() == 1 && a && !a->hasAlt && !a->hasSquawk && !a->hasPos);

        // Altitude and transponder code are shown once two replies agree.
        makeAddressed(f, 4, icao, ac13(38000));
        CHECK(d.decodeFrame(f, 2000));
        a = find(v = d.snapshot(2000), icao);
        CHECK(a && !a->hasAlt);
        makeAddressed(f, 4, icao, ac13(38025));
        CHECK(d.decodeFrame(f, 3000));
        a = find(v = d.snapshot(3000), icao);
        CHECK(a && a->hasAlt && a->altFt == 38025);

        makeAddressed(f, 4, icao, ac13(5000));   // an impossible drop within a second
        CHECK(d.decodeFrame(f, 4000));
        a = find(v = d.snapshot(4000), icao);
        CHECK(a && a->altFt == 38025);
        makeAddressed(f, 4, icao, ac13(37500));  // a plausible descent
        CHECK(d.decodeFrame(f, 5000));
        a = find(v = d.snapshot(5000), icao);
        CHECK(a && a->altFt == 37500);

        makeAddressed(f, 5, icao, 0x12B6);
        CHECK(d.decodeFrame(f, 5000));
        a = find(v = d.snapshot(5000), icao);
        CHECK(a && !a->hasSquawk);
        makeAddressed(f, 21, icao, 0x12B6);
        CHECK(d.decodeFrame(f, 6000));
        a = find(v = d.snapshot(6000), icao);
        CHECK(a && a->hasSquawk && a->squawk == 6513);

        // Comm-B reply carrying the callsign register.
        const uint8_t callsignMb[7] = {0x20, 0x2C, 0xC3, 0x71, 0xC3, 0x2C, 0xE0};
        makeAddressed(f, 20, icao, ac13(37500), callsignMb);
        CHECK(d.decodeFrame(f, 7000));
        a = find(v = d.snapshot(7000), icao);
        CHECK(a && std::strcmp(a->callsign, "KLM1023") == 0);
        const uint8_t otherMb[7] = {0x20, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF};
        makeAddressed(f, 20, icao, ac13(37500), otherMb);
        CHECK(d.decodeFrame(f, 8000));           // not a callsign: left alone
        a = find(v = d.snapshot(8000), icao);
        CHECK(a && std::strcmp(a->callsign, "KLM1023") == 0);

        // A reply addressed to nobody we know (what noise looks like) is dropped.
        makeAddressed(f, 4, 0x123456, ac13(10000));
        CHECK(!d.decodeFrame(f, 8000));
    }

    {   // Short and long frames mixed in the I/Q stream.
        std::mt19937 rng(7);
        std::normal_distribution<double> noise(0.0, 3.0);
        std::vector<uint8_t> iq;
        auto gap = [&](int samples) {
            for (int i = 0; i < samples * 2; i++) {
                iq.push_back(static_cast<uint8_t>(std::lround(127.5 + noise(rng))));
            }
        };
        const uint32_t icao = 0x86D5E0;
        const int kRepeats = 50;
        gap(500);
        for (int r = 0; r < kRepeats; r++) {
            int amp = 30 + (r % 5) * 20;
            makeAllCall(f, icao);
            modulate(f, iq, rng, amp);
            gap(60 + static_cast<int>(rng() % 300));  // closer than a long frame is wide
            makeAddressed(f, 4, icao, ac13(12000 + r * 25));
            modulate(f, iq, rng, amp);
            gap(100 + static_cast<int>(rng() % 700));
            makeAddressed(f, 21, icao, 0x12B6);
            modulate(f, iq, rng, amp);
            gap(100 + static_cast<int>(rng() % 700));
        }
        AdsbDecoder d;
        for (size_t off = 0; off < iq.size(); off += 1000) {
            d.processIQ(iq.data() + off, iq.size() - off < 1000 ? iq.size() - off : 1000, 1000);
        }
        // The first two replies arrive before the second squitter confirms the aircraft.
        std::printf("short frames: %llu / %d\n",
                    static_cast<unsigned long long>(d.frameCount()), kRepeats * 3 - 2);
        CHECK(d.frameCount() == static_cast<uint64_t>(kRepeats * 3 - 2));
        auto v = d.snapshot(1000);
        const Aircraft *a = find(v, icao);
        CHECK(v.size() == 1 && a && a->hasAlt && a->altFt == 12000 + (kRepeats - 1) * 25);
        CHECK(a && a->hasSquawk && a->squawk == 6513);
    }

    {   // Noise against a full aircraft table: replies without their own checksum match a
        // known address by chance now and then, but must never change what is displayed.
        std::mt19937 rng(11);
        AdsbDecoder d;
        const int kAircraft = 200;
        for (int i = 0; i < kAircraft; i++) {
            makeAllCall(f, 0x800000 + i * 7919);
            d.decodeFrame(f, 0);
            d.decodeFrame(f, 0);
        }
        uint64_t before = d.frameCount();
        std::normal_distribution<double> noise(0.0, 12.0);
        std::vector<uint8_t> n(4000000);
        const int kSeconds = 20;
        for (int s = 0; s < kSeconds; s++) {
            for (auto &b : n) {
                b = static_cast<uint8_t>(std::lround(std::fmin(255, std::fmax(0, 127.5 + noise(rng)))));
            }
            d.processIQ(n.data(), n.size(), 0);
        }
        auto v = d.snapshot(0);
        int changed = 0;
        for (auto &a : v) changed += a.hasAlt || a.hasSquawk || a.callsign[0] != 0;
        std::printf("noise, %d known aircraft, %d s: %llu chance matches, %d aircraft altered\n",
                    kAircraft, kSeconds,
                    static_cast<unsigned long long>(d.frameCount() - before), changed);
        CHECK(v.size() == static_cast<size_t>(kAircraft));
        CHECK(changed == 0);
    }

    {   // Full I/Q path, with frames split across arbitrary buffer boundaries.
        std::mt19937 rng(1);
        std::normal_distribution<double> noise(0.0, 3.0);
        std::vector<uint8_t> iq;
        auto gap = [&](int samples) {
            for (int i = 0; i < samples * 2; i++) {
                iq.push_back(static_cast<uint8_t>(std::lround(127.5 + noise(rng))));
            }
        };
        const char *frames[] = {"8D4840D6202CC371C32CE0576098", "8D40621D58C386435CC412692AD6",
                                "8D40621D58C382D690C8AC2863A7", "8D485020994409940838175B284F"};
        const int kRepeats = 50;
        gap(500);
        for (int r = 0; r < kRepeats; r++) {
            for (const char *s : frames) {
                hex(s, f);
                modulate(f, iq, rng, 30 + (r % 5) * 20);
                gap(100 + static_cast<int>(rng() % 700));
            }
        }

        for (size_t chunk : {iq.size(), size_t(262144), size_t(1000), size_t(302)}) {
            AdsbDecoder d;
            for (size_t off = 0; off < iq.size(); off += chunk) {
                size_t n = iq.size() - off < chunk ? iq.size() - off : chunk;
                d.processIQ(iq.data() + off, n, 1000);
            }
            std::printf("chunk %zu bytes: %llu / %d frames\n", chunk,
                        static_cast<unsigned long long>(d.frameCount()), kRepeats * 4);
            CHECK(d.frameCount() == static_cast<uint64_t>(kRepeats * 4));
            auto v = d.snapshot(1000);
            CHECK(v.size() == 3);
            const Aircraft *a = find(v, 0x40621D);
            CHECK(a && a->hasPos && std::fabs(a->lat - 52.2572) < 1e-3);
        }

        // Pure noise must not produce aircraft.
        AdsbDecoder d;
        std::vector<uint8_t> n(4000000);
        std::uniform_int_distribution<int> u(100, 155);
        for (auto &b : n) b = static_cast<uint8_t>(u(rng));
        d.processIQ(n.data(), n.size(), 0);
        std::printf("noise: %llu false frames\n", static_cast<unsigned long long>(d.frameCount()));
        CHECK(d.frameCount() == 0);
    }

    std::printf(g_failures ? "FAILED (%d)\n" : "ALL PASSED\n", g_failures);
    return g_failures ? 1 : 0;
}
