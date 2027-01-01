#include "sstv_receiver.h"

#include <algorithm>
#include <cmath>

namespace {

constexpr double kPi = 3.14159265358979323846;

// On 437 MHz the space station's signal moves from 10 kHz above the channel to 10 kHz
// below it during a pass. The first filter lets all of that through.
constexpr int kWideCutoffHz = 18000;
// Once the signal has been moved to the centre, this fits a 5 kHz deviation FM signal.
constexpr int kNarrowCutoffHz = 7500;
// SSTV tones reach 2.3 kHz and their modulation spreads a little beyond.
constexpr int kAudioCutoffHz = 4500;

// Smoothing of the detector, about 20 ms.
constexpr float kDetectorRate = 1.0f / 1000;
// The detector compares each sample with the one before: an FM signal changes little in
// that time and reads around 0.9, noise filling the wide filter reads around 0.3.
constexpr float kOpenAbove = 0.60f;
constexpr float kCloseBelow = 0.45f;
// Keeps the receiver open across short fades, 0.3 s.
constexpr int kHangSamples = FmChannel::kOutputRate * 3 / 10;
// How fast the second mixer follows the signal, about 50 ms: Doppler moves the signal by
// at most a few hundred Hz per second, so this keeps up easily without chasing the
// modulation.
constexpr double kTrackRate = 1.0 / 2400;
// Signals further out than this are not what is being looked for.
constexpr double kMaxOffsetHz = 15000;
// Frequency deviation that gives full-scale audio. Amateur FM deviates up to 5 kHz.
constexpr float kFullScaleHz = 7500;

}  // namespace

SstvReceiver::SstvReceiver() : channel_(kTuneOffsetHz, kWideCutoffHz), audio_(kAudioCutoffHz) {
    // Hamming-windowed sinc low-pass at the channel rate.
    const double fc = static_cast<double>(kNarrowCutoffHz) / kChannelRate;
    double sum = 0;
    for (int k = 0; k < kNarrowTaps; k++) {
        const double m = k - (kNarrowTaps - 1) / 2.0;
        const double sinc = m == 0 ? 2 * fc : std::sin(2 * kPi * fc * m) / (kPi * m);
        const double window = 0.54 - 0.46 * std::cos(2 * kPi * k / (kNarrowTaps - 1));
        narrowTaps_[k] = static_cast<float>(sinc * window);
        sum += narrowTaps_[k];
    }
    for (float &tap : narrowTaps_) tap = static_cast<float>(tap / sum);
}

void SstvReceiver::reset() {
    channel_.reset();
    previousI_ = previousQ_ = 0;
    corrI_ = corrQ_ = power_ = 0;
    hang_ = 0;
    locked_ = false;
    open_ = false;
    levelDb_ = -100.0f;
    offsetHz_ = 0.0f;
    trackHz_ = 0;
    trackPhase_ = 0;
    for (int k = 0; k < kNarrowTaps; k++) narrowI_[k] = narrowQ_[k] = 0;
    narrowPos_ = 0;
    demodI_ = demodQ_ = 0;
    audioDc_ = 0;
    audio_.reset();
    decoder_.reset();
}

void SstvReceiver::processIQ(const uint8_t *iq, size_t len) {
    channel_.processComplex(iq, len, [this](float i, float q) { onSample(i, q); });
    levelDb_ = 10.0f * std::log10(power_ / (127.5f * 127.5f) + 1e-10f);
    offsetHz_ = static_cast<float>(trackHz_);

    const std::vector<int16_t> &samples = audio_.pending();
    decoder_.process(samples.data(), samples.size());
    audio_.publish();
}

void SstvReceiver::onSample(float i, float q) {
    // Multiply each sample by the conjugate of the one before and average. The length of
    // the result, relative to the power, tells a signal from noise; its angle is how far
    // the phase turns per sample, i.e. where the signal sits in the filter.
    corrI_ += (i * previousI_ + q * previousQ_ - corrI_) * kDetectorRate;
    corrQ_ += (q * previousI_ - i * previousQ_ - corrQ_) * kDetectorRate;
    power_ += (i * i + q * q - power_) * kDetectorRate;
    previousI_ = i;
    previousQ_ = q;
    const float coherence = std::sqrt(corrI_ * corrI_ + corrQ_ * corrQ_) / (power_ + 1e-9f);
    const double estimateHz = std::atan2(corrQ_, corrI_) * kChannelRate / (2 * kPi);
    const bool plausible = std::fabs(estimateHz) <= kMaxOffsetHz;

    if (coherence > kOpenAbove && plausible) {
        // Jump to a signal that has just appeared, then follow it smoothly.
        if (!locked_) {
            trackHz_ = estimateHz;
            locked_ = true;
        } else {
            trackHz_ += (estimateHz - trackHz_) * kTrackRate;
        }
        open_ = true;
        hang_ = kHangSamples;
    } else if (coherence < kCloseBelow || !plausible) {
        if (hang_ > 0) {
            hang_--;
        } else {
            open_ = false;
            locked_ = false;
        }
    }

    // Move the signal to 0 Hz and cut away the noise on either side of it.
    const auto c = static_cast<float>(std::cos(trackPhase_));
    const auto s = static_cast<float>(std::sin(trackPhase_));
    trackPhase_ += 2 * kPi * trackHz_ / kChannelRate;
    if (trackPhase_ > kPi) trackPhase_ -= 2 * kPi;
    if (trackPhase_ < -kPi) trackPhase_ += 2 * kPi;
    narrowI_[narrowPos_] = i * c + q * s;
    narrowQ_[narrowPos_] = q * c - i * s;
    if (++narrowPos_ == kNarrowTaps) narrowPos_ = 0;
    float fi = 0, fq = 0;
    for (int k = 0; k < kNarrowTaps; k++) {
        int index = narrowPos_ + k;
        if (index >= kNarrowTaps) index -= kNarrowTaps;
        fi += narrowI_[index] * narrowTaps_[k];
        fq += narrowQ_[index] * narrowTaps_[k];
    }

    // FM demodulation: the audio is how fast the phase turns.
    const float turn = std::atan2(fq * demodI_ - fi * demodQ_, fi * demodI_ + fq * demodQ_);
    demodI_ = fi;
    demodQ_ = fq;
    float audio = turn * static_cast<float>(kChannelRate / (2 * kPi)) / kFullScaleHz;
    // What is left of the frequency offset shows up as a constant; remove it.
    audioDc_ += (audio - audioDc_) * (1.0f / 2400);
    audio -= audioDc_;
    audio_.push(open_ ? audio : 0.0f);
}
