// HDLC framing as used by AIS and AX.25 (APRS): NRZI line coding, 0x7E flags, bit stuffing
// and a CRC-16/X.25 frame check sequence.
// Pure C++ with no Android dependencies so it can be tested on the host.
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

class HdlcDeframer {
public:
    // Feed one demodulated signal level, sampled once per bit. Returns true when this level
    // completed a frame with a valid checksum; frame() then holds it until the next one.
    bool pushLevel(bool level) {
        // NRZI: a change of level is a 0, no change is a 1.
        const bool bit = level == prevLevel_;
        prevLevel_ = level;
        return pushBit(bit);
    }

    bool pushBit(bool bit) {
        stream_ = (stream_ << 1) | (bit ? 1u : 0u);

        if ((stream_ & 0xFF) == 0x7E) {   // flag: ends the current frame and starts the next
            bool complete = false;
            // The first seven flag bits were shifted in as data, so a byte-aligned frame
            // leaves exactly seven bits pending.
            if (inFrame_ && (bitBuf_ & 1) && buf_.size() >= 4 &&
                crc16(buf_.data(), buf_.size()) == kGoodCrc) {
                frame_.assign(buf_.begin(), buf_.end() - 2);
                complete = true;
            }
            inFrame_ = true;
            buf_.clear();
            bitBuf_ = 0x80;
            return complete;
        }
        if ((stream_ & 0x7F) == 0x7F) {   // seven ones: abort
            inFrame_ = false;
            return false;
        }
        if (!inFrame_) return false;
        if ((stream_ & 0x3F) == 0x3E) return false;   // stuffed zero after five ones

        // Bytes are sent least significant bit first.
        if (bit) bitBuf_ |= 0x100;
        if (bitBuf_ & 1) {
            if (buf_.size() >= kMaxBytes) {
                inFrame_ = false;
                return false;
            }
            buf_.push_back(static_cast<uint8_t>(bitBuf_ >> 1));
            bitBuf_ = 0x80;
        } else {
            bitBuf_ >>= 1;
        }
        return false;
    }

    // The last complete frame, without its two checksum bytes.
    const std::vector<uint8_t> &frame() const { return frame_; }

    void reset() {
        stream_ = 0;
        inFrame_ = false;
        bitBuf_ = 0x80;
        buf_.clear();
        prevLevel_ = false;
    }

    // CRC-16/X.25 register (before the final inversion) over the given bytes.
    static uint16_t crc16(const uint8_t *data, size_t len) {
        uint16_t crc = 0xFFFF;
        for (size_t i = 0; i < len; i++) {
            crc ^= data[i];
            for (int b = 0; b < 8; b++) {
                crc = (crc & 1) ? static_cast<uint16_t>((crc >> 1) ^ 0x8408)
                                : static_cast<uint16_t>(crc >> 1);
            }
        }
        return crc;
    }

    // Register value after a frame including its checksum has been run through crc16().
    static constexpr uint16_t kGoodCrc = 0xF0B8;

private:
    static constexpr size_t kMaxBytes = 512;

    uint32_t stream_ = 0;       // most recent bits, newest in bit 0
    bool inFrame_ = false;
    uint32_t bitBuf_ = 0x80;    // byte under construction with a marker bit
    std::vector<uint8_t> buf_;
    std::vector<uint8_t> frame_;
    bool prevLevel_ = false;
};
