// The player's skins on a Brawl build's SD card (Brawl Online's docs/design/skins-library.md §3, §7.1): a file its
// launcher makes with the bytes that differ from the card's image (the FAT, the folders, the costumes), so the card
// itself is never changed. The same files as Dolphin's SDCardOverlayStorage reads (IOS/SDIO/SDCardStorage.h there).
//
// BRAWL_SD_CARD_LIST names the launcher's list of the cards a run may play (a search of several games switches between
// builds in place, each with its own card), a line per card that has an overlay:
//   <card>\t<its size>\t<its time, seconds since 1970>\t<overlay>\t<writes>
// all UTF-8. `writes` may be empty.
//
// BRAWL_SD_KEEP_WRITES=1, for a card the game saves on (Training Mode's): with an overlay, what the game writes goes in
// the `writes` file (Journal), and the launcher puts it on the card when the game has closed. Without an overlay the
// game writes on the card itself.
#pragma once

#include <cstddef>
#include <cstdint>
#include <fstream>
#include <map>
#include <memory>
#include <string>
#include <vector>

namespace SdOverlay {

class Overlay {
public:
    // An overlay file for a card of `cardSize` bytes; null (and `error`) when it is not one.
    static std::shared_ptr<const Overlay> Load(const std::string& path, uint64_t cardSize, std::string* error);

    // The card's size: larger than its image's when the overlay makes room on a full card (version 3). What is past
    // the image's end, and in no range, is zeros.
    uint64_t CardSize() const { return cardSize_; }

    // Lays the overlay's bytes over [offset, offset + length) of the card, already read into `out`.
    void Apply(uint64_t offset, void* out, size_t length) const;

    size_t RangeCount() const { return ranges_.size(); }
    // FNV-1a of the overlay file, as Dolphin's.
    uint64_t Hash() const { return hash_; }

private:
    static constexpr uint32_t kLiteral = 0xFFFFFFFFu;
    static constexpr uint32_t kZeros = 0xFFFFFFFEu;
    struct Range {
        uint64_t length = 0;
        uint32_t file = kLiteral;  // index into files_, or kLiteral: `bytes`, or kZeros
        uint64_t fileOffset = 0;
        std::vector<unsigned char> bytes;
    };
    std::map<uint64_t, Range> ranges_;  // by offset; never overlapping
    std::vector<std::string> files_;    // read when the game reads their range: a missing one reads as zeros
    uint64_t hash_ = 0;
    uint64_t cardSize_ = 0;
};

// The overlay the list at `list` has for `card` (its path in the list), when the image at `image` (the same file; the
// launcher links the first card into UserData) is still the card the list was made for: an overlay holds the card's
// file tables. Null without one. The list's `writes` file is made when it is not there: it tells the launcher that a
// game has read this card through this overlay, so neither changes until the game has closed (ppo-skins card_list.rs).
// `writes`, when asked for, is that file's path ("" for none).
std::shared_ptr<const Overlay> ForCard(const std::string& list, const std::string& card, const std::string& image,
                                       std::string* writes = nullptr);

// The game's writes in a list's `writes` file, in order, as Dolphin's SDCardOverlayStorage::KeepWritesIn writes them:
// "BOSDWRT1", then for each its offset (u64), length (u32) and bytes, little endian.
class Journal {
public:
    // A new file at `path`. (The launcher has taken what an earlier run left there before it starts this one.)
    bool Open(const std::string& path);
    bool IsOpen() const { return file_.is_open(); }
    // On disk when it returns. False when it could not be kept; no later one is then (a file with a gap would give
    // the launcher a card of two times).
    bool Append(uint64_t offset, const void* bytes, size_t length);
    void Close() { file_.close(); }

private:
    std::ofstream file_;
};

}  // namespace SdOverlay
