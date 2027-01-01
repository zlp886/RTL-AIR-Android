#include "am_receiver.h"

#include <algorithm>
#include <cmath>

namespace {

// Wide enough for voice and for a dongle that is a little off frequency, narrow enough to
// keep the neighbouring 25 kHz channel out.
constexpr int kChannelCutoffHz = 6000;
constexpr int kAudioCutoffHz = 3400;

// Smoothing of the carrier detector, about 20 ms.
constexpr float kDetectorRate = 1.0f / 1000;
// The detector reads close to 0 on noise and approaches 1 on a clean carrier.
constexpr float kOpenAbove = 0.45f;
constexpr float kCloseBelow = 0.30f;
// Keeps the squelch open across short fades, 0.4 s.
constexpr int kHangSamples = FmChannel::kOutputRate * 2 / 5;
// How fast the carrier amplitude is followed, about 100 ms: slow enough to leave speech
// alone, fast enough to level out stations of different strength.
constexpr float kCarrierRate = 1.0f / 4800;
// Fully modulated speech is rare; this leaves headroom without being quiet.
constexpr float kAudioGain = 0.6f;

}  // namespace

AmReceiver::AmReceiver() : channel_(kTuneOffsetHz, kChannelCutoffHz), audio_(kAudioCutoffHz) {}

void AmReceiver::reset() {
    channel_.reset();
    for (int k = 0; k < kLag; k++) lagI_[k] = lagQ_[k] = 0;
    lagPos_ = 0;
    corrI_ = corrQ_ = power_ = 0;
    hang_ = 0;
    open_ = false;
    levelDb_ = -100.0f;
    carrier_ = 0;
    audio_.reset();
}

void AmReceiver::processIQ(const uint8_t *iq, size_t len) {
    channel_.processComplex(iq, len, [this](float i, float q) { onSample(i, q); });
    levelDb_ = 10.0f * std::log10(power_ / (127.5f * 127.5f) + 1e-10f);
    audio_.publish();
}

void AmReceiver::onSample(float i, float q) {
    // Carrier detection. Multiplying the signal by its own past cancels the phase of a
    // carrier, so the products add up; for noise they point in random directions and
    // average out. Unlike a level threshold this needs no adjustment for gain or band
    // noise, and it does not mind modulation or a frequency error.
    const float pastI = lagI_[lagPos_], pastQ = lagQ_[lagPos_];
    lagI_[lagPos_] = i;
    lagQ_[lagPos_] = q;
    if (++lagPos_ == kLag) lagPos_ = 0;
    const float squared = i * i + q * q;
    corrI_ += (i * pastI + q * pastQ - corrI_) * kDetectorRate;
    corrQ_ += (q * pastI - i * pastQ - corrQ_) * kDetectorRate;
    power_ += (squared - power_) * kDetectorRate;
    const float coherence = std::sqrt(corrI_ * corrI_ + corrQ_ * corrQ_) / (power_ + 1e-9f);
    if (coherence > kOpenAbove) {
        open_ = true;
        hang_ = kHangSamples;
    } else if (coherence < kCloseBelow) {
        if (hang_ > 0) {
            hang_--;
        } else {
            open_ = false;
        }
    }

    // Envelope detection: the carrier amplitude is the mean of the envelope, and the audio
    // is how far the envelope moves around it, as a fraction of it.
    const float envelope = std::sqrt(squared);
    carrier_ += (envelope - carrier_) * kCarrierRate;
    float audio = 0;
    if (open_ || !squelchEnabled_) {
        audio = (envelope - carrier_) / (carrier_ + 1e-3f) * kAudioGain;
        audio = std::max(-1.0f, std::min(1.0f, audio));
    }
    audio_.push(audio);
}
