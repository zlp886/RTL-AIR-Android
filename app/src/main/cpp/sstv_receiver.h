// Receiver for slow-scan television from the International Space Station: follows the FM
// signal as the Doppler effect moves it, demodulates it to 16 kHz audio and decodes the
// pictures in it.
// Pure C++ with no Android dependencies so it can be tested on the host.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <vector>

#include "audio_output.h"
#include "fm_channel.h"
#include "sstv_decoder.h"

class SstvReceiver {
public:
    static constexpr uint32_t kSampleRate = FmChannel::kInputRate;
    // The dongle is tuned this far below the channel, away from its own offset at 0 Hz.
    static constexpr int kTuneOffsetHz = 25000;
    static constexpr int kAudioRate = AudioOutput::kRate;

    SstvReceiver();

    // Feed interleaved unsigned 8-bit I/Q samples captured at kSampleRate, with the dongle
    // tuned kTuneOffsetHz below the channel.
    void processIQ(const uint8_t *iq, size_t len);

    // Takes up to maxSamples of signed 16-bit mono audio at kAudioRate, waiting up to
    // timeoutMs for some to arrive. Silent while no signal is received.
    size_t readAudio(int16_t *out, size_t maxSamples, int timeoutMs) {
        return audio_.read(out, maxSamples, timeoutMs);
    }

    // Power around the channel relative to full scale, in dB.
    float levelDb() const { return levelDb_; }

    // Whether a signal is being received.
    bool signalPresent() const { return open_; }

    // How far the signal is from the channel frequency, in Hz: the Doppler shift plus
    // the error of the dongle's oscillator. Only meaningful while a signal is present.
    float offsetHz() const { return offsetHz_; }

    SstvDecoder &decoder() { return decoder_; }

    void reset();

private:
    static constexpr int kChannelRate = FmChannel::kOutputRate;
    static constexpr int kNarrowTaps = 49;

    void onSample(float i, float q);

    FmChannel channel_;   // wide enough to contain the signal wherever Doppler puts it

    // Signal detection and frequency estimate: how a sample relates to the one before.
    float previousI_ = 0, previousQ_ = 0;
    float corrI_ = 0, corrQ_ = 0, power_ = 0;
    int hang_ = 0;
    bool locked_ = false;
    std::atomic<bool> open_{false};
    std::atomic<float> levelDb_{-100.0f};
    std::atomic<float> offsetHz_{0.0f};

    // Second mixer that follows the signal, and the filter that then fits it closely.
    double trackHz_ = 0;
    double trackPhase_ = 0;
    float narrowTaps_[kNarrowTaps];
    float narrowI_[kNarrowTaps] = {0}, narrowQ_[kNarrowTaps] = {0};
    int narrowPos_ = 0;
    float demodI_ = 0, demodQ_ = 0;
    float audioDc_ = 0;

    AudioOutput audio_;
    SstvDecoder decoder_;
};
