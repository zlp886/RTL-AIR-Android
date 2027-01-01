// Extracts one narrow-band FM channel from the dongle's I/Q stream: shifts the channel to
// 0 Hz, low-pass filters and decimates it, and demodulates the frequency.
// Pure C++ with no Android dependencies so it can be tested on the host.
#pragma once

#include <cmath>
#include <cstddef>
#include <cstdint>
#include <vector>

class FmChannel {
public:
    static constexpr int kInputRate = 288000;   // a rate the RTL2832U supports
    static constexpr int kDecimation = 6;
    static constexpr int kOutputRate = kInputRate / kDecimation;

    // offsetHz is where the channel sits relative to the tuned centre frequency and must be
    // a multiple of 1 kHz; cutoffHz is the half-width of the channel filter.
    FmChannel(int offsetHz, int cutoffHz) {
        const int period = kInputRate / 1000;
        const double pi = std::acos(-1.0);
        oscCos_.resize(period);
        oscSin_.resize(period);
        for (int i = 0; i < period; i++) {
            oscCos_[i] = static_cast<float>(std::cos(2 * pi * i / period));
            oscSin_[i] = static_cast<float>(std::sin(2 * pi * i / period));
        }
        oscStep_ = ((offsetHz / 1000) % period + period) % period;

        // Hamming-windowed sinc low-pass.
        taps_.resize(kTaps);
        const double fc = static_cast<double>(cutoffHz) / kInputRate;
        double sum = 0;
        for (int i = 0; i < kTaps; i++) {
            const double m = i - (kTaps - 1) / 2.0;
            const double sinc = m == 0 ? 2 * fc : std::sin(2 * pi * fc * m) / (pi * m);
            const double window = 0.54 - 0.46 * std::cos(2 * pi * i / (kTaps - 1));
            taps_[i] = static_cast<float>(sinc * window);
            sum += taps_[i];
        }
        for (float &tap : taps_) tap = static_cast<float>(tap / sum);
    }

    void reset() {
        carried_ = 0;
        oscPos_ = 0;
        prevI_ = prevQ_ = 0;
    }

    // Feed interleaved unsigned 8-bit I/Q samples at kInputRate. The sink is called with the
    // instantaneous frequency, in radians per output sample, at kOutputRate.
    template <class Sink>
    void process(const uint8_t *iq, size_t len, Sink &&sink) {
        processComplex(iq, len, [&](float fi, float fq) {
            // Phase difference between consecutive samples.
            const float d = std::atan2(fq * prevI_ - fi * prevQ_, fi * prevI_ + fq * prevQ_);
            prevI_ = fi;
            prevQ_ = fq;
            sink(d);
        });
    }

    // Like process(), but hands over the filtered channel itself: the sink is called with
    // the in-phase and quadrature parts of each sample at kOutputRate, for demodulators
    // other than FM.
    template <class Sink>
    void processComplex(const uint8_t *iq, size_t len, Sink &&sink) {
        const size_t n = len / 2;
        const size_t total = carried_ + n;
        if (bufI_.size() < total) {
            bufI_.resize(total);
            bufQ_.resize(total);
        }
        const int period = static_cast<int>(oscCos_.size());
        for (size_t i = 0; i < n; i++) {
            const float si = iq[2 * i] - 127.5f;
            const float sq = iq[2 * i + 1] - 127.5f;
            const float c = oscCos_[oscPos_];
            const float s = oscSin_[oscPos_];
            // Multiply by exp(-j * phase) to move the channel down to 0 Hz.
            bufI_[carried_ + i] = si * c + sq * s;
            bufQ_[carried_ + i] = sq * c - si * s;
            oscPos_ += oscStep_;
            if (oscPos_ >= period) oscPos_ -= period;
        }

        size_t pos = 0;
        for (; pos + kTaps <= total; pos += kDecimation) {
            float fi = 0, fq = 0;
            const float *pi = &bufI_[pos];
            const float *pq = &bufQ_[pos];
            for (int k = 0; k < kTaps; k++) {
                fi += pi[k] * taps_[k];
                fq += pq[k] * taps_[k];
            }
            sink(fi, fq);
        }

        // Keep the samples the next filter window still needs.
        carried_ = total - pos;
        for (size_t i = 0; i < carried_; i++) {
            bufI_[i] = bufI_[pos + i];
            bufQ_[i] = bufQ_[pos + i];
        }
    }

private:
    static constexpr int kTaps = 97;

    std::vector<float> taps_;
    std::vector<float> oscCos_, oscSin_;   // one 1 kHz period of the mixer
    int oscStep_ = 0;
    int oscPos_ = 0;
    std::vector<float> bufI_, bufQ_;       // mixed samples: carried-over tail + new samples
    size_t carried_ = 0;
    float prevI_ = 0, prevQ_ = 0;
};
