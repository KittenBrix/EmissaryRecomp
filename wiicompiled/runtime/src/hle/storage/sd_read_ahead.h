// Which card bytes to read ahead of the game (sd_card.cpp). A song on the card is read a piece at a time all match
// long, on the thread every guest thread shares, so a piece the drive is slow with stops the game for as long. Only
// reads that follow each other at a pace count: a file loaded in one go is over before reading ahead could help.
#pragma once

#include <algorithm>
#include <array>
#include <cstdint>

namespace SdReadAhead {

struct Range {
    uint64_t offset = 0, length = 0;
};

class Streams {
public:
    static constexpr uint64_t kAhead = 8ull << 20;      // a Brawl song is up to some 8 MB, minutes of music
    static constexpr uint64_t kTopUp = kAhead / 2;      // more is read once less than this is left
    static constexpr uint64_t kMinStream = 32ull << 10; // read in a row before it counts (not the card's file tables)
    static constexpr uint64_t kBack = 4096, kSkip = 64ull << 10;  // a next piece starts about where the last ended
    static constexpr int64_t kPaceMs = 100;             // the game was away this long between two pieces

    // A read the game made, and when it began and ended: what to read ahead now (length 0: nothing).
    Range OnRead(uint64_t offset, uint64_t length, uint64_t cardSize, int64_t startMs, int64_t endMs) {
        const uint64_t end = offset + length;
        Stream* stream = nullptr;
        for (Stream& s : streams_) {
            if (s.bytes && offset + kBack >= s.next && offset <= s.next + kSkip && end > s.next) stream = &s;
        }
        if (!stream) {
            stream = &*std::min_element(streams_.begin(), streams_.end(),
                                        [](const Stream& a, const Stream& b) { return a.use < b.use; });
            *stream = Stream{};
        } else if (startMs - stream->endMs >= kPaceMs && stream->bytes >= kMinStream) {
            stream->paced = true;
        }
        stream->next = end;
        stream->bytes += length;
        stream->endMs = endMs;
        stream->use = ++clock_;
        const uint64_t from = std::max(stream->ahead, end);
        if (!stream->paced || from >= end + kTopUp || from >= cardSize) return {};
        stream->ahead = std::min(end + kAhead, cardSize);
        return {from, stream->ahead - from};
    }

private:
    struct Stream {
        uint64_t next = 0, bytes = 0, ahead = 0, use = 0;
        int64_t endMs = 0;
        bool paced = false;
    };
    std::array<Stream, 8> streams_{};
    uint64_t clock_ = 0;
};

} // namespace SdReadAhead
