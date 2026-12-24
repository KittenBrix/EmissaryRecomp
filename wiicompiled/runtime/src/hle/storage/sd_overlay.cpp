// sd_overlay.cpp - see sd_overlay.h.
#include "sd_overlay.h"

#include "runtime_log.h"

#include <sys/stat.h>

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iterator>

namespace fs = std::filesystem;

namespace SdOverlay {
namespace {

fs::path FromUtf8(const std::string& text) { return fs::path(std::u8string(text.begin(), text.end())); }

bool ReadWhole(const std::string& path, uint64_t limit, std::vector<unsigned char>* out) {
    std::ifstream in(FromUtf8(path), std::ios::binary | std::ios::ate);
    if (!in) return false;
    const std::streamoff size = in.tellg();
    if (size < 0 || static_cast<uint64_t>(size) > limit) return false;
    out->resize(static_cast<size_t>(size));
    in.seekg(0);
    return size == 0 || static_cast<bool>(in.read(reinterpret_cast<char*>(out->data()), size));
}

// The same card however its path is written.
std::string CardKey(std::string path) {
#ifdef _WIN32
    for (char& c : path) {
        if (c == '\\') c = '/';
        else if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
#endif
    return path;
}

bool SizeAndTime(const std::string& path, uint64_t* size, int64_t* time) {
#ifdef _WIN32
    struct _stat64 st;
    if (_wstat64(FromUtf8(path).c_str(), &st) != 0) return false;
#else
    struct stat st;
    if (stat(path.c_str(), &st) != 0) return false;
#endif
    *size = static_cast<uint64_t>(st.st_size);
    *time = static_cast<int64_t>(st.st_mtime);
    return true;
}

}  // namespace

std::shared_ptr<const Overlay> Overlay::Load(const std::string& path, uint64_t cardSize, std::string* error) {
    // An overlay holds a few costume and portrait files: far less than this.
    constexpr uint64_t kMaxBytes = 256ull << 20;
    constexpr uint32_t kMaxRanges = 1u << 20, kMaxFiles = 4096;
    const auto fail = [&](const char* why) {
        if (error) *error = why;
        return std::shared_ptr<const Overlay>();
    };
    std::vector<unsigned char> data;
    if (!ReadWhole(path, kMaxBytes, &data)) return fail("the overlay file does not read");
    const uint64_t size = data.size();
    if (size < 16) return fail("the overlay file is not one");
    const auto u32 = [&](uint64_t at) {
        return static_cast<uint32_t>(data[at]) | static_cast<uint32_t>(data[at + 1]) << 8 |
               static_cast<uint32_t>(data[at + 2]) << 16 | static_cast<uint32_t>(data[at + 3]) << 24;
    };
    const auto u64 = [&](uint64_t at) { return static_cast<uint64_t>(u32(at)) | static_cast<uint64_t>(u32(at + 4)) << 32; };
    const bool v3 = std::memcmp(data.data(), "BOSDOVL3", 8) == 0;
    const bool v2 = v3 || std::memcmp(data.data(), "BOSDOVL2", 8) == 0;
    if (!v2 && std::memcmp(data.data(), "BOSDOVL1", 8) != 0) return fail("the overlay file is not one");
    auto overlay = std::make_shared<Overlay>();
    overlay->hash_ = 0xcbf29ce484222325ull;
    for (const unsigned char byte : data) overlay->hash_ = (overlay->hash_ ^ byte) * 0x100000001b3ull;
    const uint32_t count = u32(8), files = u32(12);
    if (count > kMaxRanges || (v2 ? files > kMaxFiles : files != 0)) return fail("the overlay file is damaged");
    uint64_t at = 16;
    if (v3) {
        // (At most the largest FAT32 volume of 512-byte sectors.)
        if (size < 24) return fail("the overlay file is cut short");
        const uint64_t larger = u64(16);
        if (larger < cardSize || larger > 0xFFFFFFFFull * 512 || larger % 512 != 0) return fail("the overlay file is damaged");
        cardSize = larger;
        at = 24;
    }
    overlay->cardSize_ = cardSize;
    for (uint32_t i = 0; i < files; ++i) {
        if (size - at < 2) return fail("the overlay file is cut short");
        const uint32_t length = static_cast<uint32_t>(data[at]) | static_cast<uint32_t>(data[at + 1]) << 8;
        at += 2;
        if (length == 0 || size - at < length) return fail("the overlay file is damaged");
        overlay->files_.emplace_back(reinterpret_cast<const char*>(data.data() + at), length);
        at += length;
    }
    uint64_t last = 0;  // the end of the range before
    for (uint32_t i = 0; i < count; ++i) {
        if (size - at < 16) return fail("the overlay file is cut short");
        const uint64_t offset = u64(at);
        const uint32_t length = u32(at + 8), file = u32(at + 12);
        at += 16;
        if (length == 0 || offset < last || offset > cardSize || cardSize - offset < length ||
            (v2 ? file != kLiteral && !(v3 && file == kZeros) && file >= overlay->files_.size() : file != 0)) {
            return fail("the overlay file is damaged");
        }
        Range range;
        range.length = length;
        if (!v2 || file == kLiteral) {
            if (size - at < length) return fail("the overlay file is cut short");
            range.bytes.assign(data.begin() + static_cast<std::ptrdiff_t>(at),
                               data.begin() + static_cast<std::ptrdiff_t>(at + length));
            at += length;
        } else if (file == kZeros) {
            range.file = kZeros;
        } else {
            if (size - at < 8) return fail("the overlay file is cut short");
            range.file = file;
            range.fileOffset = u64(at);
            at += 8;
            if (range.fileOffset > (1ull << 40)) return fail("the overlay file is damaged");
        }
        overlay->ranges_.emplace(offset, std::move(range));
        last = offset + length;
    }
    if (at != size) return fail("the overlay file is damaged");
    return overlay;
}

void Overlay::Apply(uint64_t offset, void* out, size_t length) const {
    const uint64_t end = offset + length;
    auto it = ranges_.upper_bound(offset);
    if (it != ranges_.begin()) --it;
    // One open of a file per call (the game reads a costume in a few large pieces). It is not kept open, so the
    // launcher can replace or remove it.
    std::ifstream file;
    uint32_t open = kLiteral;
    for (; it != ranges_.end() && it->first < end; ++it) {
        const Range& range = it->second;
        const uint64_t from = std::max(offset, it->first), to = std::min(end, it->first + range.length);
        if (from >= to) continue;
        auto* to_bytes = static_cast<unsigned char*>(out) + (from - offset);
        const size_t n = static_cast<size_t>(to - from);
        if (range.file == kLiteral) {
            std::memcpy(to_bytes, range.bytes.data() + (from - it->first), n);
            continue;
        }
        std::memset(to_bytes, 0, n);
        if (range.file == kZeros) continue;
        if (open != range.file) {
            file.close();
            file.clear();
            file.open(FromUtf8(files_[range.file]), std::ios::binary);
            open = range.file;
        }
        if (!file.is_open()) continue;
        file.clear();
        file.seekg(static_cast<std::streamoff>(range.fileOffset + (from - it->first)));
        // (Past the file's end: what was read, then the zeros.)
        file.read(reinterpret_cast<char*>(to_bytes), static_cast<std::streamsize>(n));
    }
}

std::shared_ptr<const Overlay> ForCard(const std::string& list, const std::string& card, const std::string& image,
                                       std::string* writes) {
    if (writes) writes->clear();
    if (list.empty() || card.empty()) return nullptr;
    std::ifstream in(FromUtf8(list), std::ios::binary);
    const std::string key = CardKey(card);
    for (std::string line; std::getline(in, line);) {
        std::vector<std::string> part(1);
        for (const char c : line) {
            if (c == '\t') part.emplace_back();
            else if (c != '\r') part.back().push_back(c);
        }
        if (part.size() < 4 || part[3].empty() || CardKey(part[0]) != key) continue;
        uint64_t size = 0;
        int64_t time = 0;
        std::string error;
        std::shared_ptr<const Overlay> overlay;
        if (!SizeAndTime(image, &size, &time) || size != std::strtoull(part[1].c_str(), nullptr, 10) ||
            time != std::strtoll(part[2].c_str(), nullptr, 10)) {
            error = "the card has changed since";
        } else {
            overlay = Overlay::Load(part[3], size, &error);
        }
        if (!overlay) {
            RT_LOGF(RT_TAG_NAND, "[sd] overlay '%s' not used for '%s': %s\n", part[3].c_str(), card.c_str(), error.c_str());
            return nullptr;
        }
        std::error_code ec;
        if (part.size() > 4 && !part[4].empty() && !fs::exists(FromUtf8(part[4]), ec)) {
            std::ofstream(FromUtf8(part[4]), std::ios::binary).write("BOSDWRT1", 8);
        }
        if (writes && part.size() > 4) *writes = part[4];
        RT_LOGF(RT_TAG_NAND, "[sd] '%s' with %zu range(s) from '%s'\n", card.c_str(), overlay->RangeCount(), part[3].c_str());
        return overlay;
    }
    return nullptr;
}

bool Journal::Open(const std::string& path) {
    file_.close();
    file_.clear();
    if (path.empty()) return false;
    file_.open(FromUtf8(path), std::ios::binary | std::ios::trunc);
    if (file_ && file_.write("BOSDWRT1", 8).flush()) return true;
    file_.close();
    return false;
}

bool Journal::Append(uint64_t offset, const void* bytes, size_t length) {
    if (!file_.is_open()) return false;
    char head[12];
    for (int i = 0; i < 8; ++i) head[i] = static_cast<char>(offset >> (8 * i));
    for (int i = 0; i < 4; ++i) head[8 + i] = static_cast<char>(length >> (8 * i));
    file_.write(head, sizeof(head));
    file_.write(static_cast<const char*>(bytes), static_cast<std::streamsize>(length));
    if (file_.flush()) return true;
    file_.close();
    return false;
}

}  // namespace SdOverlay
