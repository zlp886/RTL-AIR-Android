// Audio leaving a voice-band receiver: reduces the 48 kHz channel rate to 16 kHz and queues
// the samples for whoever plays or records them.
// Pure C++ with no Android dependencies so it can be tested on the host.
#pragma once

#include <algorithm>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <vector>

class AudioOutput {
public:
    static constexpr int kInputRate = 48000;
    static constexpr int kRate = 16000;

    // cutoffHz is the highest audio frequency kept.
    explicit AudioOutput(int cutoffHz) : queue_(kQueueSize) {
        // Hamming-windowed sinc low-pass ahead of the decimation.
        const double pi = std::acos(-1.0);
        const double fc = static_cast<double>(cutoffHz) / kInputRate;
        double sum = 0;
        for (int k = 0; k < kTaps; k++) {
            const double m = k - (kTaps - 1) / 2.0;
            const double sinc = m == 0 ? 2 * fc : std::sin(2 * pi * fc * m) / (pi * m);
            const double window = 0.54 - 0.46 * std::cos(2 * pi * k / (kTaps - 1));
            taps_[k] = static_cast<float>(sinc * window);
            sum += taps_[k];
        }
        for (float &tap : taps_) tap = static_cast<float>(tap / sum);
    }

    // Adds one sample at kInputRate, full scale being -1 to 1.
    void push(float sample) {
        history_[pos_] = sample;
        if (++pos_ == kTaps) pos_ = 0;
        if (++decimation_ < kInputRate / kRate) return;
        decimation_ = 0;
        float filtered = 0;
        for (int k = 0; k < kTaps; k++) {
            int index = pos_ + k;
            if (index >= kTaps) index -= kTaps;
            filtered += history_[index] * taps_[k];
        }
        filtered = std::max(-1.0f, std::min(1.0f, filtered));
        pending_.push_back(static_cast<int16_t>(std::lround(filtered * 32767.0f)));
    }

    // The samples at kRate produced by push() since the last publish().
    const std::vector<int16_t> &pending() const { return pending_; }

    // Hands the pending samples to read(). When nothing reads, the queue keeps the most
    // recent second.
    void publish() {
        if (pending_.empty()) return;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            for (int16_t sample : pending_) {
                if (count_ == queue_.size()) {   // nobody is reading: drop the oldest sample
                    head_ = (head_ + 1) % queue_.size();
                    count_--;
                }
                queue_[(head_ + count_) % queue_.size()] = sample;
                count_++;
            }
        }
        pending_.clear();
        available_.notify_one();
    }

    // Takes up to maxSamples, waiting up to timeoutMs for some to arrive. Returns the
    // number of samples copied.
    size_t read(int16_t *out, size_t maxSamples, int timeoutMs) {
        std::unique_lock<std::mutex> lock(mutex_);
        available_.wait_for(lock, std::chrono::milliseconds(timeoutMs),
                            [this] { return count_ > 0; });
        const size_t n = std::min(count_, maxSamples);
        for (size_t k = 0; k < n; k++) out[k] = queue_[(head_ + k) % queue_.size()];
        head_ = (head_ + n) % queue_.size();
        count_ -= n;
        return n;
    }

    void reset() {
        for (float &sample : history_) sample = 0;
        pos_ = 0;
        decimation_ = 0;
        pending_.clear();
        std::lock_guard<std::mutex> lock(mutex_);
        head_ = count_ = 0;
    }

private:
    static constexpr int kTaps = 33;
    static constexpr size_t kQueueSize = kRate;

    float taps_[kTaps];
    float history_[kTaps] = {0};
    int pos_ = 0;
    int decimation_ = 0;
    std::vector<int16_t> pending_;

    std::mutex mutex_;
    std::condition_variable available_;
    std::vector<int16_t> queue_;   // ring buffer
    size_t head_ = 0, count_ = 0;
};
