// Slow-scan television decoder for the Robot 36 mode used by the International Space
// Station: turns 16 kHz audio into 320 x 240 colour pictures.
// Pure C++ with no Android dependencies so it can be tested on the host.
#pragma once

#include <cstddef>
#include <cstdint>
#include <deque>
#include <mutex>
#include <vector>

class SstvDecoder {
public:
    static constexpr int kSampleRate = 16000;
    static constexpr int kWidth = 320;
    static constexpr int kHeight = 240;

    SstvDecoder();

    // Feed mono audio at kSampleRate. Called from one thread.
    void process(const int16_t *audio, size_t count);

    // The functions below may be called from another thread.

    // Copies the picture being received (kWidth * kHeight pixels, 0xAARRGGBB, lines not yet
    // received black) and returns the number of lines received so far; 0 and no copy
    // when no picture is being received.
    int copyCurrent(uint32_t *argb);

    // Copies the last finished picture and returns how many pictures have been finished,
    // which is 0, with no copy, before the first one.
    int copyCompleted(uint32_t *argb);

    // How many pictures have been finished.
    int completedCount();

    // How many lines of the picture being received have arrived; 0 when there is none.
    int currentLines();

    void reset();

    // How many lines must have been found by their sync pulse for a picture to count.
    // Live reception keeps the default, which rejects noise; a recording that the user
    // chose to decode is known to hold a signal and can be less strict.
    void setMinSyncedLines(int lines) { minSyncedLines_ = lines; }

    // Decodes a whole recording at kSampleRate and returns the pictures in it, oldest
    // first and at most `maxPictures`, each kWidth * kHeight pixels. Fragments of a
    // picture are returned too, with the lines that were not received black.
    static std::vector<std::vector<uint32_t>> decodeRecording(const int16_t *audio, size_t count,
                                                              size_t maxPictures);

private:
    // A stretch of sync tone: where it ended, in samples since reset, and how long it was.
    struct SyncEvent {
        double end;
        int length;
    };

    void pushFrequency(float hz);
    void advance();
    const SyncEvent *findSync(double around, double tolerance, int minLength, int maxLength) const;
    void startPicture(double firstLineStart);
    void decodeLine();
    void colourLine(int line);
    void finishPicture();
    float frequencyAt(double from, double to) const;

    // Audio to instantaneous frequency.
    double mixPhase_ = 0;
    std::vector<float> lowPass_;
    std::vector<float> historyI_, historyQ_;
    int historyPos_ = 0;
    float previousI_ = 0, previousQ_ = 0;

    // Frequency of each sample; frequency_[0] is sample number base_.
    std::vector<float> frequency_;
    long long base_ = 0;

    // Sync tone detection on a smoothed copy of the frequency.
    std::vector<float> smoothWindow_;
    int smoothPos_ = 0;
    float smoothSum_ = 0;
    float previousSmooth_ = 0;
    int runLength_ = 0;
    std::deque<SyncEvent> syncs_;

    // The picture being received.
    bool receiving_ = false;
    double lineStart_ = 0;        // sample where the current line's sync ended
    double linePeriod_ = 0;
    int line_ = 0;
    int missedSyncs_ = 0;
    int minSyncedLines_;
    int syncedLines_ = 0;
    int lastSyncedLine_ = 0;
    int previousChroma_ = 1;
    std::vector<uint8_t> luma_;       // kWidth per line
    std::vector<uint8_t> chroma_;     // kWidth / 2 per line
    std::vector<int8_t> chromaKind_;  // per line: 0 = R-Y, 1 = B-Y, -1 = not received

    std::mutex mutex_;   // guards the fields below
    std::vector<uint32_t> current_;
    int currentLines_ = 0;
    std::vector<uint32_t> completed_;
    int completedCount_ = 0;
};
