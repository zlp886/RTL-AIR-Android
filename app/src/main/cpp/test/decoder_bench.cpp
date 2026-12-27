// Sensitivity benchmark for the demodulator (host only, not part of the APK).
// Synthesises ADS-B frames the way a real 2 MS/s receiver sees them: arbitrary sub-sample
// timing, random carrier phase, additive noise and 8-bit quantisation, then reports the
// share of frames decoded at several signal levels.
//   c++ -std=c++17 -O2 -I.. decoder_bench.cpp ../adsb_decoder.cpp -o /tmp/decoder_bench && /tmp/decoder_bench
#include "adsb_decoder.h"

#include <cmath>
#include <complex>
#include <cstdio>
#include <random>
#include <vector>

namespace {

constexpr int kOversample = 10;       // sub-samples per 2 MS/s sample
constexpr double kNoiseSigma = 2.5;   // per I and Q, in ADC steps

std::mt19937 rng(12345);

void makeFrame(uint32_t icao, uint8_t *frame) {
    frame[0] = 0x8D;
    frame[1] = icao >> 16;
    frame[2] = icao >> 8;
    frame[3] = icao;
    // Type code 0 ("no position") with random payload: accepted, nothing to mis-decode.
    frame[4] = rng() & 0x07;
    for (int i = 5; i < 11; i++) frame[i] = rng() & 0xFF;
    uint32_t parity = AdsbDecoder::crc24(frame, 11);
    frame[11] = parity >> 16;
    frame[12] = parity >> 8;
    frame[13] = parity;
}

// Appends one frame with `delay` sub-samples of timing offset, surrounded by silence.
void modulate(const uint8_t *frame, double amplitude, int delay, std::vector<uint8_t> &iq) {
    std::vector<uint8_t> chips;  // half-microsecond chips
    static const uint8_t preamble[16] = {1, 0, 1, 0, 0, 0, 0, 1, 0, 1, 0, 0, 0, 0, 0, 0};
    chips.insert(chips.end(), preamble, preamble + 16);
    for (int bit = 0; bit < 112; bit++) {
        bool one = frame[bit / 8] & (0x80 >> (bit % 8));
        chips.push_back(one);
        chips.push_back(!one);
    }
    const int lead = 40, tail = 40;  // samples of noise around the frame
    int samples = lead + static_cast<int>(chips.size()) + tail;

    std::normal_distribution<double> noise(0.0, kNoiseSigma);
    std::uniform_real_distribution<double> phaseDist(0.0, 2 * M_PI);
    std::complex<double> carrier = std::polar(amplitude, phaseDist(rng));

    for (int k = 0; k < samples; k++) {
        int on = 0;
        for (int s = 0; s < kOversample; s++) {
            int sub = (k - lead) * kOversample + s - delay;
            if (sub < 0) continue;
            size_t chip = sub / kOversample;
            if (chip < chips.size() && chips[chip]) on++;
        }
        std::complex<double> v = carrier * (static_cast<double>(on) / kOversample);
        double i = 127.5 + v.real() + noise(rng);
        double q = 127.5 + v.imag() + noise(rng);
        iq.push_back(static_cast<uint8_t>(std::lround(std::fmin(255, std::fmax(0, i)))));
        iq.push_back(static_cast<uint8_t>(std::lround(std::fmin(255, std::fmax(0, q)))));
    }
}

}  // namespace

int main() {
    const int kAircraft = 20, kFramesEach = 150;
    std::printf("noise sigma %.1f; %d frames per level\n", kNoiseSigma, kAircraft * kFramesEach);
    std::printf("%10s %8s %10s\n", "amplitude", "SNR dB", "decoded");
    for (double amplitude : {6.0, 8.0, 10.0, 12.0, 16.0, 24.0, 40.0, 100.0}) {
        std::vector<uint8_t> iq;
        for (int n = 0; n < kFramesEach; n++) {
            for (int a = 0; a < kAircraft; a++) {
                uint8_t frame[14];
                makeFrame(0x840000 + a, frame);
                modulate(frame, amplitude, static_cast<int>(rng() % kOversample), iq);
            }
        }
        AdsbDecoder decoder;
        for (size_t off = 0; off < iq.size(); off += 262144) {
            size_t n = iq.size() - off < 262144 ? iq.size() - off : 262144;
            decoder.processIQ(iq.data() + off, n, 1000);
        }
        double snr = 10 * std::log10(amplitude * amplitude / (2 * kNoiseSigma * kNoiseSigma));
        std::printf("%10.0f %8.1f %9.1f%%\n", amplitude, snr,
                    100.0 * decoder.frameCount() / (kAircraft * kFramesEach));
    }

    // Noise only: nothing may be decoded.
    std::vector<uint8_t> noiseOnly;
    std::normal_distribution<double> noise(127.5, kNoiseSigma);
    for (int i = 0; i < 40000000; i++) {
        noiseOnly.push_back(static_cast<uint8_t>(std::lround(noise(rng))));
    }
    AdsbDecoder decoder;
    decoder.processIQ(noiseOnly.data(), noiseOnly.size(), 1000);
    std::printf("10 s of pure noise: %llu false frames\n",
                static_cast<unsigned long long>(decoder.frameCount()));
    return 0;
}
