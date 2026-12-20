#include "shading_preload.h"

#include "memory.h"
#include "runtime_log.h"
#include "save_states.h"

#include <aurora/gfx.h>
#include <dolphin/gx.h>

#include <algorithm>
#include <chrono>
#include <cstring>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

namespace ShadingPreload {
namespace {

uint32_t Be32(const uint8_t* p) { return (uint32_t{p[0]} << 24) | (uint32_t{p[1]} << 16) | (uint32_t{p[2]} << 8) | p[3]; }
uint16_t Be16(const uint8_t* p) { return static_cast<uint16_t>((p[0] << 8) | p[1]); }
uint32_t Read(uint32_t address) { return Memory::Contains(address, 4) ? Memory::Read32(address) : 0; }

// File loads the game has queued or is reading: gfFileIOManager's two request queues and the sound archive loader's
// (as brawl_rollback.cpp's WaitForResourceLoads counts them).
uint32_t LoadsPending() {
    uint32_t count = 0;
    if (const uint32_t manager = Read(0x8059FFF4)) {
        for (const uint32_t offset : {8u, 12u}) {
            const uint32_t queue = Read(manager + offset);
            const uint32_t entries = queue ? Read(queue + 0x18) : 0;
            if (entries) count += Read(entries) & 0xFFFF;
        }
    }
    const uint32_t sound = Read(0x805A01D0);
    if (const uint32_t loader = sound ? Read(sound + 0xB98) : 0) {
        const uint32_t queued = Read(loader + 0xCC8), loading = Read(loader + 0xCCC);
        if (queued <= 0x95 && loading <= 0x95) count += queued + loading;
    }
    return count;
}


bool KnownFormat(uint32_t format) {
    switch (format) {
    case GX_TF_I4: case GX_TF_I8: case GX_TF_IA4: case GX_TF_IA8: case GX_TF_RGB565: case GX_TF_RGB5A3:
    case GX_TF_RGBA8: case GX_TF_CMPR: case GX_TF_C4: case GX_TF_C8: case GX_TF_C14X2:
        return true;
    default:
        return false;
    }
}

// A match's first frames: the fighters' entrance and the countdown, before anyone can move.
constexpr uint32_t kOpeningFrames = 240;

bool ColourIndexed(uint32_t format) { return format == GX_TF_C4 || format == GX_TF_C8 || format == GX_TF_C14X2; }

struct Region {
    uint32_t base;
    size_t size;
    std::string heap;
};

// The game's heaps that hold the files a lit model is drawn from: each stage's, fighter's (and its second file, its
// Final Smash's, Kirby's copy hats'), item's, assist trophy's and Poke Ball Pokemon's resources, and the common one.
// Not the HUD's (InfoResource, InfoExtraResource), the stock icons' (StockResource) or the menus' (MenuResource):
// their images are drawn unlit, so they are never simplified, and they are the larger part of the game's images.
bool LitResourceHeap(std::string_view name) {
    if (name.starts_with("Info") || name.starts_with("Menu") || name == "StockResource") return false;
    return name.find("Resoruce") != std::string_view::npos || name.find("Resource") != std::string_view::npos ||
           name == "FighterTechqniq";
}

// gfHeapManager's table of the game's heaps (as brawl_rollback.cpp's DiscoverRegions reads it): name, start, size.
std::vector<Region> ResourceHeaps() {
    std::vector<Region> heaps;
    for (unsigned i = 1; i < 0x48; ++i) {
        const uint32_t entry = 0x80494958u + 16 * i, name = Read(entry), start = Read(entry + 4), size = Read(entry + 8);
        if (!Memory::Contains(name, 40) || size == 0 || !Memory::Contains(start, size)) continue;
        const char* text = reinterpret_cast<const char*>(Memory::GetPointer(name, 40));
        std::string heap(text, strnlen(text, 40));
        if (LitResourceHeap(heap)) heaps.push_back(Region{start, size, std::move(heap)});
    }
    return heaps;
}

struct Scan {
    std::vector<AuroraGameImage> images;
    size_t tex0 = 0;          // TEX0 blocks found (any revision)
    size_t otherRevision = 0; // of those, not revision 1 (nw4r's in Brawl), so not read
    size_t noPalette = 0;     // colour-indexed images whose PLT0 was not found
    std::string perHeap;      // "heap=images ..."
};

// nw4r g3d's ResTexData and ResPlttData (revision 1): magic, size, revision, offset to the BRRES, offset to the data,
// offset to the name; then TEX0: flags, width, height (u16), format, mip levels; PLT0: format, entries (u16).
// Every block is 4-aligned in a BRRES, and a BRRES is loaded whole, so each TEX0 a model can bind is in RAM as one.
// (The BRRES header itself is not checked: a stage's is not always intact once the file is bound.)
void ScanRegion(const Region& region, Scan& scan) {
    const uint8_t* const host = Memory::GetPointer(region.base, region.size);
    if (host == nullptr) return;
    struct Palette {
        const uint8_t* data;
        uint32_t format;
        uint32_t entries;
    };
    // By (BRRES, name): a colour-indexed TEX0 is drawn with the PLT0 of its own name in its own file.
    std::unordered_map<std::string, Palette> palettes;
    struct Indexed {
        size_t image;
        std::string name;
    };
    std::vector<Indexed> indexed;
    const size_t firstImage = scan.images.size();

    const auto key = [&](size_t offset, const uint8_t* p) {
        const int64_t brres = static_cast<int64_t>(offset) + static_cast<int32_t>(Be32(p + 0xC));
        const int64_t nameOffset = static_cast<int64_t>(offset) + static_cast<int32_t>(Be32(p + 0x14));
        if (nameOffset <= 0 || nameOffset >= static_cast<int64_t>(region.size)) return std::to_string(brres) + ':';
        const char* name = reinterpret_cast<const char*>(host + nameOffset);
        return std::to_string(brres) + ':' + std::string(name, strnlen(name, std::min<size_t>(region.size - nameOffset, 256)));
    };
    for (size_t offset = 0; offset + 0x40 <= region.size; offset += 4) {
        const uint8_t* p = host + offset;
        const bool tex0 = std::memcmp(p, "TEX0", 4) == 0;
        if (!tex0 && std::memcmp(p, "PLT0", 4) != 0) continue;
        if (tex0) ++scan.tex0;
        if (Be32(p + 8) != 1) {
            if (tex0) ++scan.otherRevision;
            continue;
        }
        const uint32_t size = Be32(p + 4), toData = Be32(p + 0x10);
        if (size < 0x40 || size > region.size - offset || toData < 0x40 || toData >= size ||
            static_cast<int32_t>(Be32(p + 0xC)) >= 0)
            continue;
        if (!tex0) {
            const uint32_t format = Be32(p + 0x18), entries = Be16(p + 0x1C);
            if (format > GX_TL_RGB5A3 || entries == 0 || entries * 2u > size - toData) continue;
            palettes[key(offset, p)] = Palette{p + toData, format, entries};
            continue;
        }
        const uint32_t width = Be16(p + 0x1C), height = Be16(p + 0x1E), format = Be32(p + 0x20);
        if (width == 0 || height == 0 || width > 1024 || height > 1024 || !KnownFormat(format)) continue;
        const uint32_t bytes = GXGetTexBufferSize(static_cast<u16>(width), static_cast<u16>(height), format, GX_FALSE, 0);
        if (bytes == 0 || bytes > size - toData) continue;
        if (ColourIndexed(format)) indexed.push_back({scan.images.size(), key(offset, p)});
        scan.images.push_back(AuroraGameImage{p + toData, width, height, format, nullptr, 0, 0});
    }
    // Paired after the whole heap is read: a file's PLT0 blocks come after its TEX0 blocks.
    std::vector<bool> unpaired(scan.images.size(), false);
    for (const auto& image : indexed) {
        const auto it = palettes.find(image.name);
        if (it == palettes.end()) {
            unpaired[image.image] = true;
            continue;
        }
        auto& out = scan.images[image.image];
        out.tlut = it->second.data;
        out.tlutFormat = it->second.format;
        out.tlutEntries = it->second.entries;
    }
    size_t kept = firstImage;
    for (size_t i = firstImage; i < scan.images.size(); ++i) {
        if (unpaired[i]) {
            ++scan.noPalette;
            continue;
        }
        scan.images[kept++] = scan.images[i];
    }
    scan.images.resize(kept);
    if (kept != firstImage) scan.perHeap += region.heap + '=' + std::to_string(kept - firstImage) + ' ';
}

void Preload(const char* reason, const std::string& scene) {
    const auto started = std::chrono::steady_clock::now();
    Scan scan;
    for (const Region& heap : ResourceHeaps()) ScanRegion(heap, scan);
    const auto scanned = std::chrono::steady_clock::now();
    aurora_preload_simplified_textures(scan.images.data(), scan.images.size(), reason);
    const auto finished = std::chrono::steady_clock::now();
    const auto ms = [](auto from, auto to) { return std::chrono::duration<double, std::milli>(to - from).count(); };
    RT_LOGF(RT_TAG_GX,
            "[shading] preload (%s) in %s, game frame %u: %zu TEX0 found (%zu not revision 1, %zu without their PLT0), "
            "%zu images (%s); RAM searched in %.1f ms, simplified in %.1f ms, %.1f ms in all\n",
            reason, scene.c_str(), Read(0x901812A4), scan.tex0, scan.otherRevision, scan.noPalette, scan.images.size(),
            scan.perHeap.c_str(), ms(started, scanned), ms(scanned, finished), ms(started, finished));
}

} // namespace

void FrameBoundary() {
    static uint32_t lastMode = 0;
    static std::string lastScene;
    static bool scanWhenLoaded = false; // a scene changed, or a match is loading: preload once its files are in
    static bool matchStarted = false;   // scMelee's game frame counter has started over (it keeps the last match's until)
    const uint32_t mode = aurora_get_shading();
    const bool on = mode == 2 || mode == 5; // Anime, Minimal
    const char* reason = nullptr;
    if (on && mode != lastMode) reason = "shading chosen";
    lastMode = mode;
    std::string scene = SaveStates::SceneName();
    if (scene != lastScene) {
        lastScene = scene;
        scanWhenLoaded = true;
        matchStarted = false;
    }
    // The game frame counter holds the last match's count while the next one loads, and starts over at 1.
    const uint32_t gameFrame = scene == "scMelee" ? Read(0x901812A4) : 0;
    if (gameFrame == 1 || gameFrame == 2) matchStarted = true;
    // A match's files are still being read in its first frames, behind the stage's and fighters' entrance and the
    // countdown: Project+ reads the stage file at frame 2, the Poke Ball Pokemon and assist trophies a few frames
    // later. Those frames are the last loading boundary before the match is played.
    const bool opening = scene == "scMelee" && (!matchStarted || gameFrame < kOpeningFrames);
    const bool loading = LoadsPending() != 0;
    // Each batch of files the match loads before it is played is a boundary. Once it is played nothing is simplified
    // (a file loaded mid-match, such as Sheik's for Zelda's transformation, keeps its own textures until the next
    // boundary). In a menu scene, once per scene.
    if (opening && loading) scanWhenLoaded = true;
    if (!reason && scanWhenLoaded && !loading && (opening || scene != "scMelee")) reason = "scene loaded";
    // The opening is over with loads still pending: the last boundary there is.
    if (!reason && scanWhenLoaded && !opening && scene == "scMelee") reason = "match start";
    if (!reason) return;
    scanWhenLoaded = false;
    if (!on) return;
    Preload(reason, scene);
}

} // namespace ShadingPreload
