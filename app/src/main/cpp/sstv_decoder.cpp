#include "sstv_decoder.h"

#include <algorithm>
#include <cmath>

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kSamplesPerMs = SstvDecoder::kSampleRate / 1000.0;

// SSTV sends everything as the frequency of one audio tone.
// (the sync tone is 1200 Hz)
constexpr float kBlackHz = 1500;
constexpr float kWhiteHz = 2300;
// Middle of the band; the tone is measured relative to it.
constexpr float kCentreHz = 1900;
// Below this the tone counts as sync: halfway between sync and black.
constexpr float kSyncBelowHz = 1350;

// Robot 36 line, in milliseconds counted from the end of the sync pulse:
//   porch 3, brightness 88, separator 4.5, porch 1.5, colour 44, then the next 9 ms sync.
// Lines alternate between the two colour differences; the separator says which one a
// line carries (1500 Hz: R-Y, 2300 Hz: B-Y).
constexpr double kLineMs = 150;
constexpr double kLumaStartMs = 3;
constexpr double kLumaMs = 88;
constexpr double kSeparatorStartMs = 91;
constexpr double kSeparatorMs = 4.5;
constexpr double kChromaStartMs = 97;
constexpr double kChromaMs = 44;

constexpr int kLowPassTaps = 31;
constexpr float kLowPassCutoffHz = 1200;

// A weak signal makes the measured frequency jump about. Readings outside this range
// cannot be part of a picture and are pulled back to its edge.
constexpr float kLowestHz = 1000;
constexpr float kHighestHz = 2500;

// The sync detector looks at the frequency averaged over 4 ms, long enough to see the
// sync tone through the noise of a weak signal.
constexpr int kSmooth = 64;
// A sync pulse lasts 9 ms. With a clean signal the average stays below the threshold for
// 6 to 9 ms of it; with a weak one only now and then, so anything from 2 ms is taken as
// a hint. Hints only start a picture when three of them sit exactly one line apart.
constexpr int kMinSyncSamples = static_cast<int>(2 * kSamplesPerMs);
// Once a picture is running, each sync pulse is looked for where it is expected: the
// place where the frequency averaged over the length of a pulse is lowest. It counts as
// found when that average is nearer to the sync tone than to black.
constexpr double kSyncMs = 9;
constexpr float kSyncFoundBelowHz = 1400;
// Before a picture comes a header that stays below the sync threshold for 0.3 s, ending
// where the first line's sync ends. A stretch this long can only be that header.
constexpr int kHeaderSamples = static_cast<int>(25 * kSamplesPerMs);
// How far from its expected place a sync pulse may be found, 2 ms.
constexpr double kSyncTolerance = 2 * kSamplesPerMs;
// Fewer synchronised lines than this is noise that happened to look like a start.
constexpr int kMinSyncedLines = 12;
// In a recording, a fragment this short is still worth showing.
constexpr int kRecordingMinSyncedLines = 4;

// Samples kept while waiting for a picture: joining one in progress looks back two lines.
constexpr size_t kIdleHistory = 12000;

uint8_t clampByte(double v) {
    return static_cast<uint8_t>(std::max(0.0, std::min(255.0, std::round(v))));
}

}  // namespace

SstvDecoder::SstvDecoder()
    : lowPass_(kLowPassTaps),
      historyI_(kLowPassTaps),
      historyQ_(kLowPassTaps),
      smoothWindow_(kSmooth),
      minSyncedLines_(kMinSyncedLines),
      luma_(kWidth * kHeight),
      chroma_(kWidth / 2 * kHeight),
      chromaKind_(kHeight),
      current_(kWidth * kHeight),
      completed_(kWidth * kHeight) {
    // Hamming-windowed sinc low-pass that keeps the tone after it is mixed down.
    const double fc = kLowPassCutoffHz / kSampleRate;
    double sum = 0;
    for (int k = 0; k < kLowPassTaps; k++) {
        const double m = k - (kLowPassTaps - 1) / 2.0;
        const double sinc = m == 0 ? 2 * fc : std::sin(2 * kPi * fc * m) / (kPi * m);
        const double window = 0.54 - 0.46 * std::cos(2 * kPi * k / (kLowPassTaps - 1));
        lowPass_[k] = static_cast<float>(sinc * window);
        sum += lowPass_[k];
    }
    for (float &tap : lowPass_) tap = static_cast<float>(tap / sum);
    reset();
}

void SstvDecoder::reset() {
    mixPhase_ = 0;
    std::fill(historyI_.begin(), historyI_.end(), 0.0f);
    std::fill(historyQ_.begin(), historyQ_.end(), 0.0f);
    historyPos_ = 0;
    previousI_ = previousQ_ = 0;
    frequency_.clear();
    base_ = 0;
    std::fill(smoothWindow_.begin(), smoothWindow_.end(), kCentreHz);
    smoothPos_ = 0;
    smoothSum_ = kCentreHz * kSmooth;
    previousSmooth_ = kCentreHz;
    runLength_ = 0;
    syncs_.clear();
    receiving_ = false;
    std::lock_guard<std::mutex> lock(mutex_);
    currentLines_ = 0;
    completedCount_ = 0;
}

void SstvDecoder::process(const int16_t *audio, size_t count) {
    const double step = 2 * kPi * kCentreHz / kSampleRate;
    for (size_t n = 0; n < count; n++) {
        // Mix the tone down so that the band centre sits at 0 Hz, filter away the mirror
        // image, and measure how fast the phase of what is left turns.
        const float x = audio[n] / 32768.0f;
        historyI_[historyPos_] = x * static_cast<float>(std::cos(mixPhase_));
        historyQ_[historyPos_] = -x * static_cast<float>(std::sin(mixPhase_));
        mixPhase_ += step;
        if (mixPhase_ > 2 * kPi) mixPhase_ -= 2 * kPi;
        if (++historyPos_ == kLowPassTaps) historyPos_ = 0;
        float fi = 0, fq = 0;
        for (int k = 0; k < kLowPassTaps; k++) {
            int index = historyPos_ + k;
            if (index >= kLowPassTaps) index -= kLowPassTaps;
            fi += historyI_[index] * lowPass_[k];
            fq += historyQ_[index] * lowPass_[k];
        }
        float hz = kCentreHz;
        if (fi * fi + fq * fq > 1e-9f) {
            const float turn = std::atan2(fq * previousI_ - fi * previousQ_,
                                          fi * previousI_ + fq * previousQ_);
            hz += turn * static_cast<float>(kSampleRate / (2 * kPi));
            hz = std::max(kLowestHz, std::min(kHighestHz, hz));
        }
        previousI_ = fi;
        previousQ_ = fq;
        pushFrequency(hz);
    }
    advance();
}

void SstvDecoder::pushFrequency(float hz) {
    const long long index = base_ + static_cast<long long>(frequency_.size());
    frequency_.push_back(hz);

    smoothSum_ += hz - smoothWindow_[smoothPos_];
    smoothWindow_[smoothPos_] = hz;
    if (++smoothPos_ == kSmooth) smoothPos_ = 0;
    const float smooth = smoothSum_ / kSmooth;

    if (smooth < kSyncBelowHz) {
        runLength_++;
    } else if (runLength_ > 0) {
        // The sync tone ended. The average crosses the threshold when half of its window
        // has left the tone, so the tone itself ended half a window earlier.
        const float fraction = (kSyncBelowHz - previousSmooth_) / (smooth - previousSmooth_);
        const double end = static_cast<double>(index) - 1 + fraction - (kSmooth - 1) / 2.0;
        if (runLength_ >= kMinSyncSamples) syncs_.push_back({end, runLength_});
        runLength_ = 0;
    }
    previousSmooth_ = smooth;
}

const SstvDecoder::SyncEvent *SstvDecoder::findSync(double around, double tolerance,
                                                    int minLength, int maxLength) const {
    const SyncEvent *best = nullptr;
    for (const SyncEvent &sync : syncs_) {
        if (sync.length < minLength || sync.length > maxLength) continue;
        const double distance = std::fabs(sync.end - around);
        if (distance <= tolerance && (!best || distance < std::fabs(best->end - around))) {
            best = &sync;
        }
    }
    return best;
}

void SstvDecoder::advance() {
    const double period = kLineMs * kSamplesPerMs;
    for (;;) {
        const double newest = static_cast<double>(base_) + static_cast<double>(frequency_.size());

        if (!receiving_) {
            if (syncs_.empty()) break;
            const SyncEvent first = syncs_.front();
            if (first.length >= kHeaderSamples) {
                // The header of a new picture: its first line starts here.
                syncs_.pop_front();
                startPicture(first.end);
                continue;
            }
            // A picture already under way is joined once three sync pulses in a row sit
            // one line apart.
            if (newest < first.end + 2 * period + kSyncTolerance + kSmooth) break;
            const bool second = findSync(first.end + period, kSyncTolerance * 0.75,
                                         kMinSyncSamples, kHeaderSamples - 1) != nullptr;
            const bool third = findSync(first.end + 2 * period, kSyncTolerance * 0.75,
                                        kMinSyncSamples, kHeaderSamples - 1) != nullptr;
            syncs_.pop_front();
            if (second && third) startPicture(first.end);
            continue;
        }

        const double next = lineStart_ + linePeriod_;
        if (newest < next + kSyncTolerance + kSmooth) break;

        // A header in the middle of a line means the next picture has begun, which
        // happens when this one was joined part-way or the signal faded at its end.
        const SyncEvent *header = nullptr;
        for (const SyncEvent &sync : syncs_) {
            if (sync.length >= kHeaderSamples && sync.end > lineStart_ + kMinSyncSamples &&
                sync.end <= next + kSyncTolerance) {
                header = &sync;
                break;
            }
        }
        if (header) {
            const double start = header->end;
            finishPicture();
            while (!syncs_.empty() && syncs_.front().end <= start) syncs_.pop_front();
            startPicture(start);
            continue;
        }

        decodeLine();

        // Each line is timed from its own sync pulse where there is one, so a
        // transmitter whose clock runs a little fast or slow does not slant the picture.
        // Through noise and fades the lines keep their rhythm.
        double syncEnd = next;
        float syncHz = kCentreHz;
        for (double end = next - kSyncTolerance; end <= next + kSyncTolerance; end += 1) {
            const float hz = frequencyAt(end - kSyncMs * kSamplesPerMs, end);
            if (hz < syncHz) {
                syncHz = hz;
                syncEnd = end;
            }
        }
        if (syncHz < kSyncFoundBelowHz) {
            const double error = syncEnd - next;
            lineStart_ = next + 0.5 * error;
            linePeriod_ = std::max(period * 0.997,
                                   std::min(period * 1.003, linePeriod_ + 0.02 * error));
            missedSyncs_ = 0;
            syncedLines_++;
            lastSyncedLine_ = line_ + 1;
        } else {
            lineStart_ = next;
            missedSyncs_++;
        }
        line_++;
        while (!syncs_.empty() && syncs_.front().end < lineStart_ - kSyncTolerance) {
            syncs_.pop_front();
        }
        // The picture runs to its last line even when the signal fades on the way: the
        // station may come back, and the lines after the fade then land in their place.
        if (line_ >= kHeight) finishPicture();
    }

    // Forget audio that can no longer be needed.
    const double newest = static_cast<double>(base_) + static_cast<double>(frequency_.size());
    const double keepFrom = receiving_ ? lineStart_ - kLineMs * kSamplesPerMs
                                       : newest - static_cast<double>(kIdleHistory);
    const long long drop = static_cast<long long>(keepFrom) - base_;
    if (drop > static_cast<long long>(4 * kIdleHistory)) {
        frequency_.erase(frequency_.begin(), frequency_.begin() + drop);
        base_ += drop;
    }
}

void SstvDecoder::startPicture(double firstLineStart) {
    receiving_ = true;
    lineStart_ = firstLineStart;
    linePeriod_ = kLineMs * kSamplesPerMs;
    line_ = 0;
    missedSyncs_ = 0;
    syncedLines_ = 1;
    lastSyncedLine_ = 0;
    previousChroma_ = 1;
    std::fill(chromaKind_.begin(), chromaKind_.end(), static_cast<int8_t>(-1));
    std::lock_guard<std::mutex> lock(mutex_);
    std::fill(current_.begin(), current_.end(), 0xFF000000u);
    currentLines_ = 0;
}

// Mean frequency of the samples numbered from `from` up to `to`.
float SstvDecoder::frequencyAt(double from, double to) const {
    const long long size = static_cast<long long>(frequency_.size());
    long long first = static_cast<long long>(std::ceil(from)) - base_;
    long long last = static_cast<long long>(std::ceil(to)) - base_;   // exclusive
    if (last <= first) last = first + 1;
    first = std::max(0LL, first);
    last = std::min(size, last);
    if (first >= last) return kBlackHz;
    float sum = 0;
    for (long long k = first; k < last; k++) sum += frequency_[static_cast<size_t>(k)];
    return sum / static_cast<float>(last - first);
}

void SstvDecoder::decodeLine() {
    if (line_ >= kHeight) return;
    const auto level = [](float hz) {
        return clampByte((hz - kBlackHz) / (kWhiteHz - kBlackHz) * 255.0);
    };

    uint8_t *luma = &luma_[static_cast<size_t>(line_) * kWidth];
    for (int x = 0; x < kWidth; x++) {
        const double from = lineStart_ + (kLumaStartMs + kLumaMs * x / kWidth) * kSamplesPerMs;
        const double to = lineStart_ + (kLumaStartMs + kLumaMs * (x + 1) / kWidth) * kSamplesPerMs;
        luma[x] = level(frequencyAt(from, to));
    }

    const int half = kWidth / 2;
    uint8_t *chroma = &chroma_[static_cast<size_t>(line_) * half];
    for (int x = 0; x < half; x++) {
        const double from = lineStart_ + (kChromaStartMs + kChromaMs * x / half) * kSamplesPerMs;
        const double to = lineStart_ + (kChromaStartMs + kChromaMs * (x + 1) / half) * kSamplesPerMs;
        chroma[x] = level(frequencyAt(from, to));
    }

    // The separator says which colour difference this line carries. When it is too noisy
    // to tell, the lines are assumed to keep alternating.
    const float separator = frequencyAt(
        lineStart_ + (kSeparatorStartMs + 1) * kSamplesPerMs,
        lineStart_ + (kSeparatorStartMs + kSeparatorMs - 1) * kSamplesPerMs);
    int kind = 1 - previousChroma_;
    if (separator < kCentreHz - 150) kind = 0;
    if (separator > kCentreHz + 150) kind = 1;
    chromaKind_[line_] = static_cast<int8_t>(kind);
    previousChroma_ = kind;

    // This line completes the colour of the one before it as well.
    std::lock_guard<std::mutex> lock(mutex_);
    if (line_ > 0) colourLine(line_ - 1);
    colourLine(line_);
    currentLines_ = line_ + 1;
}

// Combines a line's brightness with the two colour differences, each taken from this line
// or the nearest neighbour that carries it. Call with mutex_ held.
void SstvDecoder::colourLine(int line) {
    const int half = kWidth / 2;
    const auto rowWith = [&](int kind) -> const uint8_t * {
        for (int candidate : {line, line - 1, line + 1}) {
            if (candidate >= 0 && candidate < kHeight && chromaKind_[candidate] == kind) {
                return &chroma_[static_cast<size_t>(candidate) * half];
            }
        }
        return nullptr;
    };
    const uint8_t *redRow = rowWith(0);
    const uint8_t *blueRow = rowWith(1);
    const uint8_t *luma = &luma_[static_cast<size_t>(line) * kWidth];
    uint32_t *out = &current_[static_cast<size_t>(line) * kWidth];
    for (int x = 0; x < kWidth; x++) {
        const double y = 298.082 * (luma[x] - 16);
        const double cr = redRow ? redRow[x / 2] - 128.0 : 0.0;
        const double cb = blueRow ? blueRow[x / 2] - 128.0 : 0.0;
        const uint32_t r = clampByte((y + 408.583 * cr) / 256);
        const uint32_t g = clampByte((y - 100.291 * cb - 208.120 * cr) / 256);
        const uint32_t b = clampByte((y + 516.411 * cb) / 256);
        out[x] = 0xFF000000u | (r << 16) | (g << 8) | b;
    }
}

void SstvDecoder::finishPicture() {
    receiving_ = false;
    std::lock_guard<std::mutex> lock(mutex_);
    currentLines_ = 0;
    if (syncedLines_ < minSyncedLines_) return;
    // What came after the last synchronised line was decoded from noise.
    const int lines = std::min(line_, lastSyncedLine_ + 1);
    std::fill(current_.begin() + static_cast<long>(lines) * kWidth, current_.end(), 0xFF000000u);
    completed_ = current_;
    completedCount_++;
}

std::vector<std::vector<uint32_t>> SstvDecoder::decodeRecording(const int16_t *audio,
                                                                size_t count,
                                                                size_t maxPictures) {
    std::vector<std::vector<uint32_t>> pictures;
    SstvDecoder decoder;
    decoder.setMinSyncedLines(kRecordingMinSyncedLines);
    const auto collect = [&] {
        if (static_cast<size_t>(decoder.completedCount()) > pictures.size() &&
            pictures.size() < maxPictures) {
            pictures.emplace_back(static_cast<size_t>(kWidth) * kHeight);
            decoder.copyCompleted(pictures.back().data());
        }
    };
    // In pieces much shorter than a picture, so that none is finished unnoticed.
    constexpr size_t kPiece = kSampleRate / 10;
    for (size_t done = 0; done < count; done += kPiece) {
        decoder.process(audio + done, std::min(kPiece, count - done));
        collect();
    }
    // Silence after the end lets a picture that was cut off run out and be finished.
    const std::vector<int16_t> silence(kPiece, 0);
    const int pieces = static_cast<int>((kHeight + 2) * kLineMs / 100);
    for (int piece = 0; piece < pieces; piece++) {
        decoder.process(silence.data(), silence.size());
        collect();
    }
    return pictures;
}

int SstvDecoder::copyCurrent(uint32_t *argb) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (currentLines_ == 0) return 0;
    std::copy(current_.begin(), current_.end(), argb);
    return currentLines_;
}

int SstvDecoder::copyCompleted(uint32_t *argb) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (completedCount_ > 0) std::copy(completed_.begin(), completed_.end(), argb);
    return completedCount_;
}

int SstvDecoder::completedCount() {
    std::lock_guard<std::mutex> lock(mutex_);
    return completedCount_;
}

int SstvDecoder::currentLines() {
    std::lock_guard<std::mutex> lock(mutex_);
    return currentLines_;
}
