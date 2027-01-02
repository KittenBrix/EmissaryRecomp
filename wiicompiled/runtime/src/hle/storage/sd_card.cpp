// sd_card.cpp - the virtual SD card image behind /dev/sdio/slot0 (sdio.cpp).
//
// UserData/SD (a folder) is the user-facing card: the image UserData/Cache/sd_card.raw is built from it with
// FatFs whenever the folder changed since the last build (a manifest of sizes and times decides), and files the
// game created or changed on the card are copied back into the folder at shutdown. Without that folder a
// Dolphin-style UserData/sd.raw image is used directly.
//
// The image holds only the card's structure (FAT, folders): each folder file gets a contiguous run of clusters
// that is left unwritten (a sparse file) and read from the folder file itself (sd_card.raw.extents lists them), so
// a mod's gigabytes are not stored twice. A run the game writes into is copied into the image first.

#include "sd_card.h"
#include "game_switch_state.h"
#include "sd_overlay.h"
#include "sd_read_ahead.h"

#include "det_clock.h"
#include "env_utf8.h"
#include "hle/gecko.h"
#include "runtime_config.h"
#include "runtime_log.h"

extern "C" {
#include "ff.h"      // before diskio.h, which uses its LBA_t
#include "diskio.h"
}

#include <sys/stat.h>
#ifdef _WIN32
#include <io.h>
#include <sys/utime.h>
#else
#include <utime.h>
#endif

#include <algorithm>
#include <array>
#include <atomic>
#include <condition_variable>
#include <cstdlib>
#include <cstring>
#include <stdexcept>
#include <chrono>
#include <cstdio>
#include <ctime>
#include <deque>
#include <filesystem>
#include <fstream>
#include <map>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <system_error>
#include <thread>
#include <vector>

namespace fs = std::filesystem;

namespace {

constexpr uint64_t kSector = 512;
constexpr uint64_t kMiB = 1024ull * 1024ull;
constexpr uint64_t kMaxStandardCard = 2048 * kMiB;  // bigger is an SDHC card (sdio.cpp)
constexpr uint64_t kMaxCard = 32767 * kMiB;
constexpr uint64_t kCluster = 32 * 1024;

std::mutex g_mutex;
FILE* g_image = nullptr;
uint64_t g_size = 0;       // the card's
uint64_t g_imageSize = 0;  // its image's: smaller when the skins' overlay makes the card larger
bool g_tried = false;
bool g_volatileWrites = false;
std::map<uint64_t, std::array<unsigned char, kSector>> g_writeOverlay;
fs::path g_imagePath;
// The player's skins on the card in the slot (sd_overlay.h), and what was read for the others a switch may go to.
std::shared_ptr<const SdOverlay::Overlay> g_overlay;
SdOverlay::Journal g_journal;  // the game's writes for the launcher (BRAWL_SD_KEEP_WRITES)
fs::path g_folder;  // empty: a plain image, nothing to sync back

SdCard::ProgressHandler g_progress = nullptr;
uint64_t g_progressDone = 0, g_progressTotal = 0;

void ReportProgress(uint64_t bytes) {
    g_progressDone += bytes;
    if (g_progress) g_progress(g_progressDone, g_progressTotal);
}

// The image FatFs works on while building or syncing.
FILE* g_fatfsDisk = nullptr;
uint64_t g_fatfsSectors = 0;

bool SeekTo(FILE* file, uint64_t offset) {
#ifdef _WIN32
    return _fseeki64(file, static_cast<long long>(offset), SEEK_SET) == 0;
#else
    return fseeko(file, static_cast<off_t>(offset), SEEK_SET) == 0;
#endif
}

FILE* OpenFile(const fs::path& path, const char* mode) {
#ifdef _WIN32
    std::wstring wideMode(mode, mode + std::char_traits<char>::length(mode));
    return _wfopen(path.c_str(), wideMode.c_str());
#else
    return std::fopen(path.c_str(), mode);
#endif
}

std::string Utf8(const fs::path& path) {
    const auto text = path.generic_u8string();
    return std::string(text.begin(), text.end());
}

fs::path FromUtf8(const std::string& text) {
    return fs::path(std::u8string(text.begin(), text.end()));
}

// Card bytes that are a folder file's contents, by card offset (the folder file's relative path and length).
struct Extent {
    uint64_t length = 0;
    std::string path;
};
std::map<uint64_t, Extent> g_extents;
std::map<std::string, FILE*> g_hostFiles;  // open folder files behind extents

fs::path ExtentsPath() { return fs::path(g_imagePath).concat(".extents"); }

bool ReadExtents() {
    g_extents.clear();
    std::ifstream in(ExtentsPath(), std::ios::binary);
    if (!in) return false;
    for (std::string line; std::getline(in, line);) {
        std::istringstream fields(line);
        uint64_t offset = 0;
        Extent extent;
        if (fields >> offset >> extent.length && std::getline(fields >> std::ws, extent.path)) g_extents[offset] = extent;
    }
    return true;
}

// Written aside and renamed over, like the manifest.
void WriteExtents() {
    const fs::path temp = fs::path(ExtentsPath()).concat(".new");
    {
        std::ofstream out(temp, std::ios::binary | std::ios::trunc);
        for (const auto& [offset, extent] : g_extents) out << offset << ' ' << extent.length << ' ' << extent.path << '\n';
        if (!out) return;
    }
    std::error_code ec;
    fs::rename(temp, ExtentsPath(), ec);
}

void CloseHostFiles() {
    for (auto& [path, file] : g_hostFiles) std::fclose(file);
    g_hostFiles.clear();
}

FILE* HostFile(const std::string& path) {
    if (auto it = g_hostFiles.find(path); it != g_hostFiles.end()) return it->second;
    if (g_hostFiles.size() >= 64) CloseHostFiles();
    FILE* file = OpenFile(g_folder / FromUtf8(path), "rb");
    if (file) g_hostFiles[path] = file;
    return file;
}

// The first extent that may overlap `offset` onwards.
std::map<uint64_t, Extent>::iterator FirstExtentFrom(uint64_t offset) {
    auto it = g_extents.upper_bound(offset);
    if (it != g_extents.begin()) {
        auto previous = std::prev(it);
        if (previous->first + previous->second.length > offset) return previous;
    }
    return it;
}

// Card reads: extents from their folder files, the rest from the image.
bool ReadCard(FILE* image, uint64_t offset, void* destination, uint64_t length) {
    auto* out = static_cast<uint8_t*>(destination);
    while (length > 0) {
        auto it = FirstExtentFrom(offset);
        uint64_t chunk = length;
        if (it != g_extents.end() && it->first <= offset) {
            chunk = std::min(chunk, it->first + it->second.length - offset);
            FILE* host = HostFile(it->second.path);
            if (!host || !SeekTo(host, offset - it->first) || std::fread(out, 1, chunk, host) != chunk) {
                RT_LOGF(RT_TAG_NAND, "[sd] reading '%s' for the card failed\n", it->second.path.c_str());
                return false;
            }
        } else {
            if (it != g_extents.end()) chunk = std::min(chunk, it->first - offset);
            if (!SeekTo(image, offset) || std::fread(out, 1, chunk, image) != chunk) return false;
        }
        out += chunk;
        offset += chunk;
        length -= chunk;
    }
    return true;
}

// Before the game (or FatFs) writes into extents: their folder files' bytes go into the image, which holds them
// from then on.
bool DetachExtents(FILE* image, uint64_t offset, uint64_t length) {
    bool changed = false;
    std::vector<char> buffer(kMiB);
    for (auto it = FirstExtentFrom(offset); it != g_extents.end() && it->first < offset + length;) {
        FILE* host = HostFile(it->second.path);
        for (uint64_t done = 0; done < it->second.length;) {
            const size_t chunk = static_cast<size_t>(std::min<uint64_t>(buffer.size(), it->second.length - done));
            if (!host || !SeekTo(host, done) || std::fread(buffer.data(), 1, chunk, host) != chunk ||
                !SeekTo(image, it->first + done) || std::fwrite(buffer.data(), 1, chunk, image) != chunk) {
                return false;
            }
            done += chunk;
        }
        it = g_extents.erase(it);
        changed = true;
    }
    if (changed) WriteExtents();
    return true;
}

bool WriteCard(FILE* image, uint64_t offset, const void* source, uint64_t length) {
    return DetachExtents(image, offset, length) && SeekTo(image, offset) &&
           std::fwrite(source, 1, length, image) == length;
}

void ForgetExtents(const std::string& path) {
    for (auto it = g_extents.begin(); it != g_extents.end();) it = it->second.path == path ? g_extents.erase(it) : std::next(it);
    if (auto open = g_hostFiles.find(path); open != g_hostFiles.end()) {
        std::fclose(open->second);
        g_hostFiles.erase(open);
    }
}

// The image's unwritten runs take no disk space (NTFS needs to be told; Linux file systems do it anyway).
void MakeSparse(FILE* file) {
#ifdef _WIN32
    constexpr DWORD kFsctlSetSparse = 0x000900C4;
    DWORD returned = 0;
    DeviceIoControl(reinterpret_cast<HANDLE>(_get_osfhandle(_fileno(file))), kFsctlSetSparse, nullptr, 0, nullptr, 0,
                    &returned, nullptr);
#else
    (void)file;
#endif
}

// A new file's contents on the card: a contiguous run read from the folder file, or (no contiguous room left)
// copied into the image.
bool FillFile(FIL& file, const std::string& path, uint64_t size) {
    if (size == 0) return true;
    if (f_expand(&file, static_cast<FSIZE_t>(size), 1) == FR_OK) {
        const FATFS* volume = file.obj.fs;
        const uint64_t sector = volume->database + static_cast<uint64_t>(file.obj.sclust - 2) * volume->csize;
        g_extents[sector * kSector] = {size, path};
        ReportProgress(size);
        return true;
    }
    FILE* source = OpenFile(g_folder / FromUtf8(path), "rb");
    if (!source) return false;
    bool ok = true;
    std::vector<char> buffer(4 * kMiB);
    for (size_t got; ok && (got = std::fread(buffer.data(), 1, buffer.size(), source)) > 0;) {
        UINT written = 0;
        ok = f_write(&file, buffer.data(), static_cast<UINT>(got), &written) == FR_OK && written == got;
        ReportProgress(got);
    }
    std::fclose(source);
    return ok;
}

// FAT timestamps are local time with 2-second resolution.
DWORD FatTime(std::time_t t) {
    std::tm local{};
#ifdef _WIN32
    localtime_s(&local, &t);
#else
    localtime_r(&t, &local);
#endif
    if (local.tm_year < 80) return (1u << 21) | (1u << 16);  // 1980-01-01
    return (static_cast<DWORD>(local.tm_year - 80) << 25) | (static_cast<DWORD>(local.tm_mon + 1) << 21) |
           (static_cast<DWORD>(local.tm_mday) << 16) | (static_cast<DWORD>(local.tm_hour) << 11) |
           (static_cast<DWORD>(local.tm_min) << 5) | (static_cast<DWORD>(local.tm_sec) / 2);
}

std::time_t FromFatTime(WORD date, WORD time) {
    std::tm local{};
    local.tm_year = ((date >> 9) & 0x7F) + 80;
    local.tm_mon = ((date >> 5) & 0xF) - 1;
    local.tm_mday = date & 0x1F;
    local.tm_hour = (time >> 11) & 0x1F;
    local.tm_min = (time >> 5) & 0x3F;
    local.tm_sec = (time & 0x1F) * 2;
    local.tm_isdst = -1;
    return std::mktime(&local);
}

// File times as whole seconds through the C runtime, the same on every scan (the manifest's 2-second FAT times must
// not drift): std::filesystem's file_time_type has no exact conversion to time_t on this toolchain.
std::time_t ModifiedTime(const fs::path& path) {
#ifdef _WIN32
    struct _stat64 st {};
    return _wstat64(path.c_str(), &st) == 0 ? st.st_mtime : 0;
#else
    struct stat st {};
    return ::stat(path.c_str(), &st) == 0 ? st.st_mtime : 0;
#endif
}

void SetModifiedTime(const fs::path& path, std::time_t t) {
#ifdef _WIN32
    struct __utimbuf64 times { t, t };
    _wutime64(path.c_str(), &times);
#else
    struct utimbuf times { t, t };
    ::utime(path.c_str(), &times);
#endif
}

// What the image was built from: relative path -> size and FAT time (directories have size UINT64_MAX).
struct Entry {
    uint64_t size = 0;
    DWORD fatTime = 0;
    bool operator==(const Entry&) const = default;
};
using Manifest = std::map<std::string, Entry>;
constexpr uint64_t kDirectory = ~0ull;

Manifest ScanFolder(const fs::path& folder) {
    Manifest manifest;
    std::error_code ec;
    for (auto it = fs::recursive_directory_iterator(folder, fs::directory_options::skip_permission_denied, ec);
         !ec && it != fs::recursive_directory_iterator(); it.increment(ec)) {
        const fs::path relative = it->path().lexically_relative(folder);
        std::error_code entryEc;
        if (it->is_directory(entryEc)) {
            manifest[Utf8(relative)] = {kDirectory, 0};
        } else if (it->is_regular_file(entryEc)) {
            const auto size = it->file_size(entryEc);
            if (!entryEc) manifest[Utf8(relative)] = {size, FatTime(ModifiedTime(it->path()))};
        }
    }
    return manifest;
}

// Renamed whenever the image layout changes, so an older cached image is rebuilt.
fs::path ManifestPath() { return fs::path(g_imagePath).concat(".fat32b.manifest"); }

Manifest ReadManifest() {
    Manifest manifest;
    std::ifstream in(ManifestPath(), std::ios::binary);
    for (std::string line; std::getline(in, line);) {
        std::istringstream fields(line);
        Entry entry;
        std::string path;
        if (fields >> entry.size >> entry.fatTime && std::getline(fields >> std::ws, path)) manifest[path] = entry;
    }
    return manifest;
}

// Written aside and renamed over: a process killed while writing it must not leave a half manifest (a full rebuild).
void WriteManifest(const Manifest& manifest) {
    const fs::path temp = fs::path(ManifestPath()).concat(".new");
    {
        std::ofstream out(temp, std::ios::binary | std::ios::trunc);
        for (const auto& [path, entry] : manifest) out << entry.size << ' ' << entry.fatTime << ' ' << path << '\n';
        if (!out) return;
    }
    std::error_code ec;
    fs::rename(temp, ManifestPath(), ec);
}

// FatFs paths are UTF-8, rooted at the volume.
std::string VolumePath(const std::string& relative) { return "/" + relative; }

bool BuildImage(const Manifest& manifest) {
    uint64_t content = 0;
    for (const auto& [path, entry] : manifest) {
        content += entry.size == kDirectory ? kCluster : (entry.size + kCluster - 1) / kCluster * kCluster;
    }
    // Dolphin's card from a folder (Common/FatFsUtil.cpp), the one Brawl mods are made on: the contents plus half
    // as much free space, at least 512 MiB and at most 8 GiB, as FAT32 without a partition table.
    uint64_t size = content + std::clamp(content / 2, 512 * kMiB, 8192 * kMiB);
    size = (size + kCluster - 1) / kCluster * kCluster;
    if (size > kMaxCard) {
        RT_LOGF(RT_TAG_NAND, "[sd] '%s' holds %llu MiB, more than an SD card can: not building a card\n",
                Utf8(g_folder).c_str(), static_cast<unsigned long long>(content / kMiB));
        return false;
    }
    if (size > kMaxStandardCard) {
        RT_LOGF(RT_TAG_NAND, "[sd] the card is %llu MiB, an SDHC card: Brawl reads it only with a mod's SDHC support "
                "(Project+ has it)\n", static_cast<unsigned long long>(size / kMiB));
    }

    std::error_code ec;
    fs::create_directories(g_imagePath.parent_path(), ec);
    const fs::path temp = fs::path(g_imagePath).concat(".building");
    FILE* disk = OpenFile(temp, "w+b");
    if (!disk) return false;
    MakeSparse(disk);
    g_extents.clear();
    CloseHostFiles();
    // Size the image without writing every byte.
    if (!SeekTo(disk, size - 1) || std::fputc(0, disk) == EOF) {
        std::fclose(disk);
        return false;
    }
    g_fatfsDisk = disk;
    g_fatfsSectors = size / kSector;

    RT_LOGF(RT_TAG_NAND, "[sd] building the SD card image (%llu MiB) from '%s'...\n",
            static_cast<unsigned long long>(size / kMiB), Utf8(g_folder).c_str());
    const auto start = std::chrono::steady_clock::now();
    bool ok = true;
    std::vector<BYTE> work(64 * 1024);
    MKFS_PARM options{};
    options.fmt = FM_FAT32 | FM_SFD;
    options.align = 1;
    FRESULT fr = f_mkfs("", &options, work.data(), static_cast<UINT>(work.size()));
    auto volume = std::make_unique<FATFS>();
    if (fr != FR_OK || f_mount(volume.get(), "", 1) != FR_OK) {
        RT_LOGF(RT_TAG_NAND, "[sd] formatting the image failed (FatFs %d)\n", static_cast<int>(fr));
        ok = false;
    }

    g_progressDone = 0;
    g_progressTotal = content;
    for (auto it = manifest.begin(); ok && it != manifest.end(); ++it) {
        const auto& [path, entry] = *it;
        const std::string target = VolumePath(path);
        if (entry.size == kDirectory) {
            fr = f_mkdir(target.c_str());
            if (fr != FR_OK && fr != FR_EXIST) {
                RT_LOGF(RT_TAG_NAND, "[sd] mkdir '%s' failed (FatFs %d)\n", target.c_str(), static_cast<int>(fr));
                ok = false;
            }
            continue;
        }
        FIL file;
        if (f_open(&file, target.c_str(), FA_WRITE | FA_CREATE_ALWAYS) != FR_OK || !FillFile(file, path, entry.size)) {
            RT_LOGF(RT_TAG_NAND, "[sd] putting '%s' on the card failed\n", path.c_str());
            ok = false;
            break;
        }
        ok = f_close(&file) == FR_OK && ok;
        FILINFO info{};
        info.fdate = static_cast<WORD>(entry.fatTime >> 16);
        info.ftime = static_cast<WORD>(entry.fatTime);
        f_utime(target.c_str(), &info);
    }
    f_mount(nullptr, "", 0);
    std::fclose(disk);
    g_fatfsDisk = nullptr;

    if (!ok) {
        fs::remove(temp, ec);
        return false;
    }
    fs::rename(temp, g_imagePath, ec);
    if (ec) {
        fs::remove(g_imagePath, ec);
        fs::rename(temp, g_imagePath, ec);
    }
    if (ec) return false;
    WriteExtents();
    WriteManifest(manifest);
    RT_LOGF(RT_TAG_NAND, "[sd] SD card image built in %.1f s (%zu entries)\n",
            std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count(), manifest.size());
    return true;
}

// Writes one folder file onto the card at its path, with the folder's FAT time.
bool PutFile(const std::string& path, const Entry& entry) {
    const std::string target = VolumePath(path);
    if (entry.size == kDirectory) {
        const FRESULT fr = f_mkdir(target.c_str());
        return fr == FR_OK || fr == FR_EXIST;
    }
    ForgetExtents(path);  // its old clusters are freed
    FIL file;
    if (f_open(&file, target.c_str(), FA_WRITE | FA_CREATE_ALWAYS) != FR_OK) return false;
    bool ok = FillFile(file, path, entry.size);
    ok = f_close(&file) == FR_OK && ok;
    FILINFO info{};
    info.fdate = static_cast<WORD>(entry.fatTime >> 16);
    info.ftime = static_cast<WORD>(entry.fatTime);
    f_utime(target.c_str(), &info);
    return ok;
}

// Brings the existing card from what it was built from (`built`) to the folder as it is now (`current`): files
// changed or added are written, files gone are removed, folders gone last. False when the card is better rebuilt
// (too much changed, or no room).
bool UpdateImage(const Manifest& built, const Manifest& current) {
    std::vector<std::pair<std::string, Entry>> put;
    std::vector<std::string> gone;
    uint64_t bytes = 0;
    for (const auto& [path, entry] : current) {
        const auto was = built.find(path);
        if (was != built.end() && was->second == entry) continue;
        put.emplace_back(path, entry);
        if (entry.size != kDirectory) bytes += entry.size;
    }
    for (const auto& [path, entry] : built) {
        if (!current.count(path)) gone.push_back(path);
    }
    if (put.size() + gone.size() > 256) return false;  // a new mod: a fresh card sized for it
    g_progressDone = 0;
    g_progressTotal = bytes;
    FILE* disk = OpenFile(g_imagePath, "r+b");
    if (!disk) return false;
    g_fatfsDisk = disk;
    std::error_code ec;
    g_fatfsSectors = fs::file_size(g_imagePath, ec) / kSector;
    auto volume = std::make_unique<FATFS>();
    bool ok = f_mount(volume.get(), "", 1) == FR_OK;
    DWORD freeClusters = 0;
    FATFS* mounted = nullptr;
    if (ok && f_getfree("", &freeClusters, &mounted) == FR_OK) {
        const uint64_t room = static_cast<uint64_t>(freeClusters) * mounted->csize * kSector;
        ok = bytes + 16 * kMiB < room;  // the game's own writes need room too
    }
    // Files first, deepest folders last, so a folder is empty when removed.
    std::sort(gone.begin(), gone.end(), [&](const std::string& a, const std::string& b) {
        const bool da = built.at(a).size == kDirectory, db = built.at(b).size == kDirectory;
        return da != db ? !da : a.size() > b.size();
    });
    for (auto it = gone.begin(); ok && it != gone.end(); ++it) {
        ForgetExtents(*it);
        ok = f_unlink(VolumePath(*it).c_str()) == FR_OK;
    }
    for (auto it = put.begin(); ok && it != put.end(); ++it) ok = PutFile(it->first, it->second);
    f_mount(nullptr, "", 0);
    std::fclose(disk);
    g_fatfsDisk = nullptr;
    if (!ok) {
        RT_LOGF(RT_TAG_NAND, "[sd] the card could not be updated in place: building it again\n");
        return false;
    }
    WriteExtents();
    WriteManifest(current);
    RT_LOGF(RT_TAG_NAND, "[sd] card updated: %zu file(s) written, %zu removed\n", put.size(), gone.size());
    return true;
}

// Copies what the game created or changed on the card back into the folder. Deletions are not mirrored.
void SyncBack(const fs::path& relative, const Manifest& built, int& copied) {
    const std::string dirPath = relative.empty() ? "/" : VolumePath(Utf8(relative));
    DIR dir;
    if (f_opendir(&dir, dirPath.c_str()) != FR_OK) return;
    std::vector<char> buffer(4 * kMiB);
    for (FILINFO info; f_readdir(&dir, &info) == FR_OK && info.fname[0];) {
        const fs::path childRelative = relative / FromUtf8(info.fname);
        const std::string key = Utf8(childRelative);
        const fs::path host = g_folder / childRelative;
        std::error_code ec;
        if (info.fattrib & AM_DIR) {
            fs::create_directories(host, ec);
            SyncBack(childRelative, built, copied);
            continue;
        }
        const DWORD fatTime = (static_cast<DWORD>(info.fdate) << 16) | info.ftime;
        const auto known = built.find(key);
        if (known != built.end() && known->second.size == info.fsize && known->second.fatTime == fatTime) continue;
        FIL file;
        FILE* out = nullptr;
        if (f_open(&file, VolumePath(key).c_str(), FA_READ) != FR_OK) continue;
        fs::create_directories(host.parent_path(), ec);
        if ((out = OpenFile(host, "wb")) != nullptr) {
            UINT got = 0;
            while (f_read(&file, buffer.data(), static_cast<UINT>(buffer.size()), &got) == FR_OK && got > 0) {
                std::fwrite(buffer.data(), 1, got, out);
            }
            std::fclose(out);
            SetModifiedTime(host, FromFatTime(info.fdate, info.ftime));
            ++copied;
        }
        f_close(&file);
    }
    f_closedir(&dir);
}

// BRAWL_SD_IMAGE: the card's image named by whoever starts the program, in place of UserData/sd.raw. The Android app
// plays a mod of Project+ on its own card (files/games/<id>/sd.raw) where the desktop launcher hard-links that card as
// UserData/sd.raw: Android's shared storage takes no links, and a copy is 700 MB to 2 GB. Empty when not set.
fs::path NamedImage() {
    const char* named = std::getenv("BRAWL_SD_IMAGE");
    if (!named || !*named) return {};
    return FromUtf8(named);
}

// The skins the launcher has for the card at `card` (its path in BRAWL_SD_CARD_LIST), whose image is `image`. Only with
// volatile writes: the game would write the overlay's file tables on the card otherwise.
std::shared_ptr<const SdOverlay::Overlay> OverlayFor(const std::string& card, const std::string& image) {
    return g_volatileWrites ? SdOverlay::ForCard(EnvUtf8::Get("BRAWL_SD_CARD_LIST"), card, image) : nullptr;
}

// The card as the game sees it before its own writes: the image, with the overlay's bytes.
bool ReadBase(uint64_t offset, void* destination, size_t length) {
    // (Past the image's end a card its overlay makes larger is zeros.)
    const uint64_t there = offset < g_imageSize ? std::min<uint64_t>(length, g_imageSize - offset) : 0;
    if (there && !ReadCard(g_image, offset, destination, there)) return false;
    std::memset(static_cast<unsigned char*>(destination) + there, 0, length - there);
    if (g_overlay) g_overlay->Apply(offset, destination, length);
    return true;
}

// The game's reads run on the thread every guest thread shares, and the song of a match is read from the card a piece
// at a time. On Brawl Online bug report #1116 (game folder on a second drive) matches stopped for 170-450 ms at a time
// while that drive was busy. A worker reads the next megabytes of such a song before the game asks (sd_read_ahead.h) and
// drops them: Windows and Linux keep what was read in memory, so the game's own read does not wait for the drive.
std::atomic<uint64_t> g_readNanos{0};
std::atomic<uint32_t> g_reads{0};
SdReadAhead::Streams g_streams;

struct ReadAheadJob {
    fs::path image;
    std::shared_ptr<const SdOverlay::Overlay> overlay;
    SdReadAhead::Range range;
};
struct ReadAheadQueue {
    std::mutex mutex;
    std::condition_variable wake;
    std::deque<ReadAheadJob> jobs;
    bool started = false;
};

void ReadAheadWorker(ReadAheadQueue& queue) {
    std::vector<unsigned char> piece(256 * 1024);
    uint32_t logged = 0;
    for (;;) {
        ReadAheadJob job;
        {
            std::unique_lock lock(queue.mutex);
            queue.wake.wait(lock, [&] { return !queue.jobs.empty(); });
            job = std::move(queue.jobs.front());
            queue.jobs.pop_front();
        }
        FILE* image = OpenFile(job.image, "rb");
        if (!image) continue;
        const auto start = std::chrono::steady_clock::now();
        const uint64_t end = job.range.offset + job.range.length;
        for (uint64_t offset = job.range.offset; offset < end;) {
            const size_t n = static_cast<size_t>(std::min<uint64_t>(piece.size(), end - offset));
            // (Past the image's end the read is short; a launcher's song there comes from its own file.)
            if (SeekTo(image, offset)) (void)!std::fread(piece.data(), 1, n, image);
            if (job.overlay) job.overlay->Apply(offset, piece.data(), n);
            offset += n;
        }
        std::fclose(image);
        if (logged < 64) {
            ++logged;
            const auto took = std::chrono::steady_clock::now() - start;
            RT_LOGF(RT_TAG_NAND, "[sd] read ahead: %llu KiB at 0x%llX in %lld ms\n",
                    static_cast<unsigned long long>(job.range.length >> 10),
                    static_cast<unsigned long long>(job.range.offset),
                    static_cast<long long>(std::chrono::duration_cast<std::chrono::milliseconds>(took).count()));
        }
    }
}

void ReadAhead(const SdReadAhead::Range& range) {
#if !defined(__ANDROID__)
    static ReadAheadQueue& queue = *new ReadAheadQueue;  // never freed: the worker outlives the statics at exit
    {
        std::lock_guard lock(queue.mutex);
        queue.jobs.push_back({g_imagePath, g_overlay, range});
        if (!queue.started) {
            queue.started = true;
            std::thread([] { ReadAheadWorker(queue); }).detach();
        }
    }
    queue.wake.notify_one();
#else
    (void)range;
#endif
}

// The card's image: UserData/sd.raw, which the launcher makes a hard link to the card, or the card itself at
// BRAWL_SD_IMAGE, on a drive without hard links (exFAT: Brawl Online bug report #1208).
fs::path ImagePath(const fs::path& userData) {
    const std::string own = EnvUtf8::Get("BRAWL_SD_IMAGE");
    return own.empty() ? userData / "sd.raw" : FromUtf8(own);
}

bool OpenLocked() {
    if (g_tried) return g_image != nullptr;
    g_tried = true;
    const char* volatileWrites = std::getenv("BRAWL_SD_VOLATILE_WRITES");
    g_volatileWrites = volatileWrites && std::strcmp(volatileWrites, "1") == 0;
    // Online (deterministic mode) a vanilla game has no card at all, so an empty SD folder on one player's PC and none
    // on another's can't make their games differ.
    if (RuntimeConfigFile::ModsVanilla() || (DetClock::Enabled() && Gecko::BuildIdentity() == "vanilla")) {
        RT_LOGF(RT_TAG_NAND, "[sd] vanilla (no mods) chosen: no SD card\n");
        return false;
    }
    const fs::path userData = RuntimeConfigFile::ApplicationDataDirectory();
    std::error_code ec;
    if (const fs::path named = NamedImage(); !named.empty()) {
        if (!fs::is_regular_file(named, ec)) {
            RT_LOGF(RT_TAG_NAND, "[sd] BRAWL_SD_IMAGE '%s' is not a file: no SD card\n", Utf8(named).c_str());
            return false;
        }
        g_imagePath = named;
    } else if (fs::is_directory(userData / "SD", ec)) {
        if (g_volatileWrites) throw std::runtime_error("Volatile SD writes require an existing sd.raw image, not an SD folder");
        g_folder = userData / "SD";
        g_imagePath = userData / "Cache" / "sd_card.raw";
        fs::remove(fs::path(g_imagePath).concat(".fat32.manifest"), ec);  // a full-copy card from before 0.5.1: rebuilt
        const Manifest current = ScanFolder(g_folder);
        const Manifest built = ReadManifest();
        const bool haveExtents = ReadExtents();
        if (!fs::exists(g_imagePath, ec) || built != current || !haveExtents) {
            const auto [now, then] = std::mismatch(current.begin(), current.end(), built.begin(), built.end());
            const std::string& changed = now != current.end() ? now->first : then != built.end() ? then->first : "";
            RT_LOGF(RT_TAG_NAND, "[sd] '%s' changed since the card was built%s%s\n", Utf8(g_folder).c_str(),
                    changed.empty() ? "" : ": ", changed.c_str());
            // A few files changed (the game's own writes copied back, a mod's update): change them on the card rather
            // than build the whole card again.
            if (!(fs::exists(g_imagePath, ec) && !built.empty() && haveExtents && UpdateImage(built, current)) &&
                !BuildImage(current)) {
                return false;
            }
        }
    } else if (const fs::path image = ImagePath(userData); fs::exists(image, ec)) {
        g_imagePath = image;
    } else {
        return false;
    }
    // (UserData/sd.raw is the launcher's link to the card: BRAWL_SD_CARD is the card's own path.)
    const std::string card = g_folder.empty() ? EnvUtf8::Get("BRAWL_SD_CARD") : std::string();
    if (!g_volatileWrites && !card.empty() && EnvUtf8::Get("BRAWL_SD_KEEP_WRITES") == "1") {
        std::string writes;
        auto overlay = SdOverlay::ForCard(EnvUtf8::Get("BRAWL_SD_CARD_LIST"), card, Utf8(g_imagePath), &writes);
        // Only with a place for the writes: the card gets them otherwise, and the game no skins.
        if (overlay && g_journal.Open(writes)) {
            g_overlay = overlay;
            g_volatileWrites = true;
            RT_LOGF(RT_TAG_NAND, "[sd] the game's writes are kept in '%s'\n", writes.c_str());
        }
    }
    g_image = OpenFile(g_imagePath, g_volatileWrites ? "rb" : "r+b");
    if (g_volatileWrites) RT_LOGF(RT_TAG_NAND, "[sd] per-client volatile writes; base image is read-only\n");
    if (!g_image) {
        RT_LOGF(RT_TAG_NAND, "[sd] cannot open '%s'\n", Utf8(g_imagePath).c_str());
        return false;
    }
    g_size = g_imageSize = fs::file_size(g_imagePath, ec) / kSector * kSector;
    if (!card.empty() && !g_journal.IsOpen()) g_overlay = OverlayFor(card, Utf8(g_imagePath));
    if (g_overlay) g_size = g_overlay->CardSize();
    RT_LOGF(RT_TAG_NAND, "[sd] SD card inserted: '%s' (%llu MiB)\n", Utf8(g_imagePath).c_str(),
            static_cast<unsigned long long>(g_size / kMiB));
    return true;
}

} // namespace

extern "C" DSTATUS disk_status(BYTE) { return g_fatfsDisk ? 0 : STA_NOINIT; }
extern "C" DSTATUS disk_initialize(BYTE) { return g_fatfsDisk ? 0 : STA_NOINIT; }

extern "C" DRESULT disk_read(BYTE, BYTE* buffer, LBA_t sector, UINT count) {
    return g_fatfsDisk && ReadCard(g_fatfsDisk, static_cast<uint64_t>(sector) * kSector, buffer, count * kSector)
               ? RES_OK : RES_ERROR;
}

extern "C" DRESULT disk_write(BYTE, const BYTE* buffer, LBA_t sector, UINT count) {
    return g_fatfsDisk && WriteCard(g_fatfsDisk, static_cast<uint64_t>(sector) * kSector, buffer, count * kSector)
               ? RES_OK : RES_ERROR;
}

extern "C" DRESULT disk_ioctl(BYTE, BYTE command, void* buffer) {
    switch (command) {
    case CTRL_SYNC: return g_fatfsDisk && std::fflush(g_fatfsDisk) == 0 ? RES_OK : RES_ERROR;
    case GET_SECTOR_COUNT: *static_cast<LBA_t*>(buffer) = static_cast<LBA_t>(g_fatfsSectors); return RES_OK;
    case GET_SECTOR_SIZE: *static_cast<WORD*>(buffer) = static_cast<WORD>(kSector); return RES_OK;
    case GET_BLOCK_SIZE: *static_cast<DWORD*>(buffer) = 1; return RES_OK;
    default: return RES_PARERR;
    }
}

extern "C" DWORD get_fattime() { return FatTime(std::time(nullptr)); }

namespace SdCard {

void SetProgressHandler(ProgressHandler handler) { g_progress = handler; }

bool Present() {
    std::lock_guard<std::mutex> lock(g_mutex);
    const bool open = OpenLocked();
    if (g_progressTotal != 0) {  // a build or update ran (or failed part way): take its progress off the screen
        if (g_progress) g_progress(g_progressTotal, g_progressTotal);
        g_progressTotal = 0;
    }
    return open;
}

uint64_t ReadNanosTotal() { return g_readNanos.load(std::memory_order_relaxed); }
uint32_t ReadCount() { return g_reads.load(std::memory_order_relaxed); }

uint64_t SizeBytes() {
    std::lock_guard<std::mutex> lock(g_mutex);
    return OpenLocked() ? g_size : 0;
}

bool Read(uint64_t offset, void* destination, size_t length) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!OpenLocked() || offset > g_size || length > g_size - offset) return false;
    const auto start = std::chrono::steady_clock::now();
    const bool ok = ReadBase(offset, destination, length);
    const auto end = std::chrono::steady_clock::now();
    g_readNanos += static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::nanoseconds>(end - start).count());
    ++g_reads;
    if (!ok) return false;
    if (g_folder.empty()) {
        const auto ms = [](std::chrono::steady_clock::time_point t) {
            return static_cast<int64_t>(
                std::chrono::duration_cast<std::chrono::milliseconds>(t.time_since_epoch()).count());
        };
        const SdReadAhead::Range next = g_streams.OnRead(offset, length, g_size, ms(start), ms(end));
        if (next.length) ReadAhead(next);
    }
    if (g_volatileWrites && length) {
        const uint64_t end = offset + length;
        for (auto it = g_writeOverlay.lower_bound(offset / kSector);
             it != g_writeOverlay.end() && it->first * kSector < end; ++it) {
            const uint64_t begin = std::max(offset, it->first * kSector);
            const uint64_t stop = std::min(end, (it->first + 1) * kSector);
            std::memcpy(static_cast<unsigned char*>(destination) + begin - offset,
                        it->second.data() + begin - it->first * kSector, stop - begin);
        }
    }
    return true;
}

bool Write(uint64_t offset, const void* source, size_t length) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!OpenLocked() || offset > g_size || length > g_size - offset) return false;
    if (!g_volatileWrites) return WriteCard(g_image, offset, source, length);
    if (g_journal.IsOpen() && length && !g_journal.Append(offset, source, length)) {
        RT_LOGF(RT_TAG_NAND, "[sd] the game's writes are no longer kept (the disk is full?)\n");
    }
    const auto* bytes = static_cast<const unsigned char*>(source);
    while (length) {
        const uint64_t sector = offset / kSector;
        auto it = g_writeOverlay.find(sector);
        if (it == g_writeOverlay.end()) {
            std::array<unsigned char, kSector> block;
            if (!ReadBase(sector * kSector, block.data(), block.size())) return false;
            it = g_writeOverlay.emplace(sector, block).first;
        }
        const size_t count = std::min(length, static_cast<size_t>(kSector - offset % kSector));
        std::memcpy(it->second.data() + offset % kSector, bytes, count);
        offset += count; bytes += count; length -= count;
    }
    return true;
}

bool SwitchImage(const std::string& path, const std::vector<std::pair<uint64_t, std::vector<uint8_t>>>& written,
                 std::string* error) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_tried) OpenLocked();  // the volatile-writes setting, as the boot reads it
    if (!g_folder.empty()) {
        *error = "the card in the slot is built from UserData/SD: only a plain image switches";
        return false;
    }
    const fs::path next(std::u8string(path.begin(), path.end()));
    FILE* image = OpenFile(next, g_volatileWrites ? "rb" : "r+b");
    if (!image) {
        *error = "cannot open the SD card image " + path;
        return false;
    }
    std::error_code ec;
    const uint64_t size = fs::file_size(next, ec) / kSector * kSector;
    if (g_image) std::fclose(g_image);
    g_journal.Close();  // (another card's: its overlay is the list's, and what is written there is dropped)
    g_image = image;
    g_imagePath = next;
    g_streams = {};
    g_size = g_imageSize = size;
    g_overlay = OverlayFor(path, path);
    if (g_overlay) g_size = g_overlay->CardSize();
    g_tried = true;
    g_writeOverlay.clear();
    for (const auto& [sector, bytes] : written) {
        if (bytes.size() != kSector) continue;
        std::array<unsigned char, kSector> block;
        std::memcpy(block.data(), bytes.data(), kSector);
        g_writeOverlay.emplace(sector, block);
    }
    RT_LOGF(RT_TAG_NAND, "[sd] SD card switched: '%s' (%llu MiB, %zu sector(s) written)\n", Utf8(g_imagePath).c_str(),
            static_cast<unsigned long long>(g_size / kMiB), written.size());
    return true;
}

std::vector<std::pair<uint64_t, std::vector<uint8_t>>> WrittenSectors() {
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::pair<uint64_t, std::vector<uint8_t>>> out;
    for (const auto& [sector, block] : g_writeOverlay) out.emplace_back(sector, std::vector<uint8_t>(block.begin(), block.end()));
    return out;
}

std::string OverlayStamp(const std::string& card) {
    std::lock_guard<std::mutex> lock(g_mutex);
    std::shared_ptr<const SdOverlay::Overlay> overlay;
    if (g_tried && g_image && Utf8(g_imagePath) == Utf8(FromUtf8(card))) {
        overlay = g_overlay;  // what the game in the slot reads, whatever the list says by now
    } else {
        // Asked every 200 ms while a snapshot is made: read again only when the list changed.
        static std::map<std::string, std::pair<fs::file_time_type, std::shared_ptr<const SdOverlay::Overlay>>> read;
        std::error_code ec;
        const auto time = fs::last_write_time(FromUtf8(EnvUtf8::Get("BRAWL_SD_CARD_LIST")), ec);
        if (ec) return {};
        const auto it = read.find(card);
        overlay = it != read.end() && it->second.first == time ? it->second.second : OverlayFor(card, card);
        read[card] = {time, overlay};
    }
    if (!overlay) return {};
    char text[32];
    std::snprintf(text, sizeof(text), "overlay %016llx", static_cast<unsigned long long>(overlay->Hash()));
    return text;
}

std::string PlainImagePath() {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_tried) return g_image && g_folder.empty() ? Utf8(g_imagePath) : std::string();
    std::error_code ec;
    if (const fs::path named = NamedImage(); !named.empty()) return fs::is_regular_file(named, ec) ? Utf8(named) : std::string();
    const fs::path userData = RuntimeConfigFile::ApplicationDataDirectory();
    const fs::path image = ImagePath(userData);
    if (fs::is_directory(userData / "SD", ec) || !fs::exists(image, ec)) return {};
    return Utf8(image);
}

static void ShutdownImpl() {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_image) return;
    std::fclose(g_image);
    g_image = nullptr;
    g_journal.Close();
    g_overlay.reset();
    g_writeOverlay.clear();
    if (g_folder.empty()) return;
    g_fatfsDisk = OpenFile(g_imagePath, "r+b");
    if (!g_fatfsDisk) return;
    g_fatfsSectors = g_size / kSector;
    auto volume = std::make_unique<FATFS>();
    int copied = 0;
    if (f_mount(volume.get(), "", 1) == FR_OK) {
        SyncBack({}, ReadManifest(), copied);
        f_mount(nullptr, "", 0);
    }
    std::fclose(g_fatfsDisk);
    g_fatfsDisk = nullptr;
    CloseHostFiles();
    // The folder now matches the card, so the next start reuses this image instead of rebuilding it.
    WriteManifest(ScanFolder(g_folder));
    if (copied) RT_LOGF(RT_TAG_NAND, "[sd] copied %d file(s) the game wrote back to '%s'\n", copied, Utf8(g_folder).c_str());
}

// What the game wrote is back in the folder; the card is closed and a later start (the iOS app's next session in this
// process) opens it again, as a first one does.
void Shutdown() {
    ShutdownImpl();
    std::lock_guard<std::mutex> lock(g_mutex);
    g_tried = false;
    g_size = 0;
    g_folder.clear();
    g_extents.clear();
}

} // namespace SdCard
