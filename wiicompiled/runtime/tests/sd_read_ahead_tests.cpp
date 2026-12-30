// Which card bytes are read ahead of the game (src/hle/storage/sd_read_ahead.h).
#include "hle/storage/sd_read_ahead.h"

#include <cassert>
#include <cstdio>

using SdReadAhead::Range;
using SdReadAhead::Streams;

constexpr uint64_t kCard = 2000ull << 20, kSong = 700ull << 20, kPiece = 64ull << 10;

int main() {
    // A song: pieces a second apart. Read ahead from the second on, and every later piece was asked for before it.
    {
        Streams streams;
        assert(streams.OnRead(kSong, kPiece, kCard, 0, 1).length == 0);
        uint64_t covered = 0;
        int asked = 0;
        for (uint64_t i = 1; i < 400; ++i) {
            const uint64_t offset = kSong + i * kPiece;
            if (i > 1) assert(covered >= offset + kPiece);
            const Range range = streams.OnRead(offset, kPiece, kCard, i * 1000, i * 1000 + 1);
            if (!range.length) continue;
            ++asked;
            assert(range.offset == (covered ? covered : offset + kPiece));  // nothing twice, nothing left out
            covered = range.offset + range.length;
            // The game reads other files and the card's file tables meanwhile.
            for (uint64_t other = 0; other < 4; ++other) {
                assert(streams.OnRead((other + 1) << 20, 512, kCard, i * 1000 + 2, i * 1000 + 2).length == 0);
            }
        }
        assert(asked >= 4 && asked <= 8);
    }
    // A file loaded in one go is not read ahead, also when each read itself is slow.
    {
        Streams streams;
        for (uint64_t i = 0; i < 100; ++i) {
            assert(streams.OnRead(kSong + i * kPiece, kPiece, kCard, i * 300, i * 300 + 299).length == 0);
        }
    }
    // Reads all over the card are no stream, and nothing past the card's end is asked for.
    {
        Streams streams;
        for (uint64_t i = 0; i < 100; ++i) {
            assert(streams.OnRead((i * 37 % 100) << 20, kPiece, kCard, i * 1000, i * 1000).length == 0);
        }
        const uint64_t last = kCard - 3 * kPiece;
        streams.OnRead(last, kPiece, kCard, 200000, 200000);
        const Range range = streams.OnRead(last + kPiece, kPiece, kCard, 201000, 201000);
        assert(range.offset == last + 2 * kPiece && range.length == kPiece);
        assert(streams.OnRead(last + 2 * kPiece, kPiece, kCard, 202000, 202000).length == 0);
    }
    std::puts("ok");
}
