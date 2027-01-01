// AM voice receiver for the aeronautical bands: selects one channel, detects its envelope
// and delivers 16 kHz audio, muted while nobody is transmitting.
// Pure C++ with no Android dependencies so it can be tested on the host.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>

#include "audio_output.h"
#include "fm_channel.h"

class AmReceiver {
public:
    static constexpr uint32_t kSampleRate = FmChannel::kInputRate;
    // The dongle is tuned this far below the channel. An AM carrier sitting exactly on the
    // tuned frequency would be indistinguishable from the receiver's own offset there.
    static constexpr int kTuneOffsetHz = 25000;
    static constexpr int kAudioRate = AudioOutput::kRate;

    AmReceiver();

    // With the squelch on, audio is silent unless a carrier is present.
    void setSquelch(bool enabled) { squelchEnabled_ = enabled; }

    // Feed interleaved unsigned 8-bit I/Q samples captured at kSampleRate, with the dongle
    // tuned kTuneOffsetHz below the channel. Demodulated audio is queued for readAudio().
    void processIQ(const uint8_t *iq, size_t len);

    // Takes up to maxSamples of signed 16-bit mono audio at kAudioRate, waiting up to
    // timeoutMs for some to arrive. Returns the number of samples copied. When nothing
    // reads, the queue keeps the most recent second.
    size_t readAudio(int16_t *out, size_t maxSamples, int timeoutMs) {
        return audio_.read(out, maxSamples, timeoutMs);
    }

    // Power in the channel relative to full scale, in dB.
    float levelDb() const { return levelDb_; }

    // Whether a carrier is being received, i.e. the squelch is (or would be) open.
    bool signalPresent() const { return open_; }

    void reset();

private:
    static constexpr int kChannelRate = FmChannel::kOutputRate;
    // A carrier still resembles itself this many samples later; noise does not.
    static constexpr int kLag = 8;

    void onSample(float i, float q);

    FmChannel channel_;

    // Carrier detection: correlation of the channel with itself kLag samples earlier.
    float lagI_[kLag] = {0}, lagQ_[kLag] = {0};
    int lagPos_ = 0;
    float corrI_ = 0, corrQ_ = 0, power_ = 0;
    int hang_ = 0;                       // samples the squelch stays open after the carrier
    std::atomic<bool> squelchEnabled_{true};
    std::atomic<bool> open_{false};
    std::atomic<float> levelDb_{-100.0f};

    float carrier_ = 0;                  // mean envelope, which is the carrier amplitude
    AudioOutput audio_;
};
