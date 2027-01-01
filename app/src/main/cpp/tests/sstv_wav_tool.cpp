// Host tool: decodes a recording made by the app (16 kHz mono 16-bit WAV) and writes each
// picture found in it as a BMP file next to the recording. Also prints how loud each
// second of the recording is, which shows where the signal was.
//
//   c++ -std=c++17 -O2 -I.. sstv_wav_tool.cpp ../sstv_decoder.cpp -o sstv_wav_tool
//   ./sstv_wav_tool recording.wav
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

#include "sstv_decoder.h"

namespace {

void writeBmp(const std::string &path, const std::vector<uint32_t> &argb) {
    const int w = SstvDecoder::kWidth, h = SstvDecoder::kHeight;
    const uint32_t dataSize = static_cast<uint32_t>(w * h * 3);
    uint8_t header[54] = {'B', 'M'};
    const auto put = [&](int at, uint32_t v) { std::memcpy(header + at, &v, 4); };
    put(2, 54 + dataSize);
    put(10, 54);
    put(14, 40);
    put(18, static_cast<uint32_t>(w));
    put(22, static_cast<uint32_t>(h));
    header[26] = 1;
    header[28] = 24;
    put(34, dataSize);
    std::ofstream out(path, std::ios::binary);
    out.write(reinterpret_cast<const char *>(header), sizeof(header));
    for (int y = h - 1; y >= 0; y--) {
        for (int x = 0; x < w; x++) {
            const uint32_t p = argb[static_cast<size_t>(y) * w + x];
            const char bgr[3] = {static_cast<char>(p), static_cast<char>(p >> 8),
                                 static_cast<char>(p >> 16)};
            out.write(bgr, 3);
        }
    }
}

}  // namespace

int main(int argc, char **argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: %s recording.wav\n", argv[0]);
        return 2;
    }
    const std::string path = argv[1];
    std::ifstream in(path, std::ios::binary);
    const std::vector<char> bytes((std::istreambuf_iterator<char>(in)),
                                  std::istreambuf_iterator<char>());
    if (bytes.size() <= 44) {
        std::fprintf(stderr, "cannot read %s\n", path.c_str());
        return 1;
    }
    std::vector<int16_t> audio((bytes.size() - 44) / 2);
    std::memcpy(audio.data(), bytes.data() + 44, audio.size() * 2);

    std::printf("%s: %.1f s\n", path.c_str(),
                static_cast<double>(audio.size()) / SstvDecoder::kSampleRate);
    for (size_t second = 0; second * SstvDecoder::kSampleRate < audio.size(); second++) {
        const size_t from = second * SstvDecoder::kSampleRate;
        const size_t to = std::min(audio.size(), from + SstvDecoder::kSampleRate);
        double sum = 0;
        size_t silent = 0;
        for (size_t k = from; k < to; k++) {
            sum += static_cast<double>(audio[k]) * audio[k];
            if (audio[k] == 0) silent++;
        }
        std::printf("  %3zu s  rms %6.0f  muted %3.0f%%\n", second,
                    std::sqrt(sum / static_cast<double>(to - from)),
                    100.0 * static_cast<double>(silent) / static_cast<double>(to - from));
    }

    const auto pictures = SstvDecoder::decodeRecording(audio.data(), audio.size(), 16);
    std::printf("pictures: %zu\n", pictures.size());
    for (size_t k = 0; k < pictures.size(); k++) {
        int lines = 0;
        for (int y = 0; y < SstvDecoder::kHeight; y++) {
            for (int x = 0; x < SstvDecoder::kWidth; x++) {
                if (pictures[k][static_cast<size_t>(y) * SstvDecoder::kWidth + x] != 0xFF000000u) {
                    lines = y + 1;
                    break;
                }
            }
        }
        const std::string name = path + "." + std::to_string(k + 1) + ".bmp";
        writeBmp(name, pictures[k]);
        std::printf("  %s (%d lines)\n", name.c_str(), lines);
    }
    return 0;
}
