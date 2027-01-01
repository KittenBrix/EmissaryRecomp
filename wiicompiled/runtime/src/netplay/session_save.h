#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <string>
#include <string_view>
#include <vector>

// The host's save as a LAN room hands it to its members (netplay_lobby.cpp). A member gets all of this from another
// player's machine, so nothing in it is trusted: which files, how large, and where a piece goes are all checked here.
namespace NetplaySave {

// The save-related NAND files every device must start from: Brawl's save (both copies of each part) and the Wii's
// settings. Without collect.vff (the Vault's album, replays and stages) the game takes the save as broken and offers
// to make a new one, which then went back over the host's own save.
inline constexpr const char* kNandFiles[] = {
    "title/00010000/52534245/data/autosv0.bin",
    "title/00010000/52534245/data/autosv1.bin",
    "title/00010000/52534245/data/advsv0.bin",
    "title/00010000/52534245/data/advsv1.bin",
    "title/00010000/52534245/data/collect.vff",
    "title/00010000/52534245/data/net0.bin",
    "title/00010000/52534245/data/net1.bin",
    "title/00010000/52534245/data/banner.bin",
    "title/00000001/00000002/data/setting.txt",
};

// The files of a save unpacked, all together.
inline constexpr size_t kMaxSaveBytes = 64u * 1024 * 1024;

// A member writes only these files, by exactly these names: any other path from a host could leave the session's NAND.
inline bool IsSaveFile(std::string_view path) {
    return std::any_of(std::begin(kNandFiles), std::end(kNandFiles), [&](const char* file) { return path == file; });
}

// Whether a piece of `size` bytes at `offset` is one of the `chunks` pieces of a blob of `blobSize` bytes and stays
// inside it. (`offset + size` can wrap around in 32 bits.)
inline bool PieceFits(size_t offset, size_t size, size_t chunk, size_t chunks, size_t blobSize) {
    return offset % chunk == 0 && offset / chunk < chunks && offset <= blobSize && size <= blobSize - offset;
}

// Undoes PackZeros. False for anything that is not its output or unpacks to more than `limit` bytes: a few bytes can
// ask for any number of zeros.
inline bool UnpackZeros(const std::vector<uint8_t>& packed, std::vector<uint8_t>& raw, size_t limit) {
    raw.clear();
    for (size_t pos = 0; pos < packed.size();) {
        if (packed.size() - pos < 5) return false;
        const uint8_t type = packed[pos];
        uint32_t n = 0;
        std::memcpy(&n, packed.data() + pos + 1, 4);
        pos += 5;
        if (n > limit - raw.size()) return false;
        if (type == 0) {
            raw.insert(raw.end(), n, 0);
        } else if (type == 1 && n <= packed.size() - pos) {
            raw.insert(raw.end(), packed.begin() + pos, packed.begin() + pos + n);
            pos += n;
        } else {
            return false;
        }
    }
    return true;
}

// A name from another player as one line of session.txt: a line break in it would add settings of its own.
inline std::string OneLine(std::string text) {
    for (char& c : text) {
        if (static_cast<unsigned char>(c) < 0x20) c = ' ';
    }
    return text;
}

} // namespace NetplaySave
