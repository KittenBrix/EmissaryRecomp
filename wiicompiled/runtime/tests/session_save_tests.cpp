// What a LAN room's member takes from the host's save (src/netplay/session_save.h), against a hostile host.
#include "netplay/session_save.h"

#include <cstdio>
#include <cstdlib>

using namespace NetplaySave;

static void Require(bool condition, const char* message) {
    if (!condition) {
        std::fprintf(stderr, "FAILED: %s\n", message);
        std::exit(1);
    }
}

static void Put(std::vector<uint8_t>& out, uint8_t type, uint32_t n) {
    out.push_back(type);
    out.insert(out.end(), reinterpret_cast<const uint8_t*>(&n), reinterpret_cast<const uint8_t*>(&n) + 4);
}

int main() {
    for (const char* file : kNandFiles) Require(IsSaveFile(file), "a save file is taken");
    for (const char* path : {"", "../../../evil.exe", "title/00010000/52534245/data/../../../../../evil.exe",
                             "C:/Windows/evil.dll", "C:\\Windows\\evil.dll", "/etc/evil", "\\\\server\\share\\evil",
                             "title/00010000/52534245/data/autosv0.bin/../evil", "title/00010000/52534245/data/AUTOSV0.BIN",
                             "title\\00010000\\52534245\\data\\autosv0.bin", ".host", "title/00010000/52534245/data/evil.bin"})
        Require(!IsSaveFile(path), "any other path is refused");
    Require(!IsSaveFile(std::string("title/00010000/52534245/data/autosv0.bin\0x", 42)), "a hidden tail is refused");

    constexpr size_t kChunk = 1024, kSize = 2500, kChunks = 3;
    Require(PieceFits(0, 1024, kChunk, kChunks, kSize) && PieceFits(2048, 452, kChunk, kChunks, kSize), "pieces of the save fit");
    Require(!PieceFits(2048, 453, kChunk, kChunks, kSize), "a piece past the end is refused");
    Require(!PieceFits(0xFFFFFC00u, 1024, kChunk, kChunks, kSize), "an offset that wraps in 32 bits is refused");
    Require(!PieceFits(100, 10, kChunk, kChunks, kSize), "a piece off the grid is refused");
    Require(!PieceFits(0, 0, kChunk, 0, 0), "an empty save has no pieces");
    Require(!PieceFits(2048, 0, kChunk, 2, 2048), "an empty piece after the last one is refused");

    std::vector<uint8_t> packed, raw;
    Put(packed, 0, 20);
    Put(packed, 1, 3);
    packed.insert(packed.end(), {7, 8, 9});
    Require(UnpackZeros(packed, raw, 23) && raw.size() == 23 && raw[19] == 0 && raw[20] == 7 && raw[22] == 9, "a save unpacks");
    Require(!UnpackZeros(packed, raw, 22), "more than announced is refused");
    std::vector<uint8_t> bomb;
    for (int i = 0; i < 100000; ++i) Put(bomb, 0, 64u * 1024 * 1024);  // 500 KB asking for 6 TB
    Require(!UnpackZeros(bomb, raw, kMaxSaveBytes) && raw.size() <= kMaxSaveBytes, "a small save that unpacks huge is refused");
    std::vector<uint8_t> cut;
    Put(cut, 1, 0xFFFFFFFFu);
    Require(!UnpackZeros(cut, raw, kMaxSaveBytes), "a length past the end is refused");
    cut.pop_back();
    Require(!UnpackZeros(cut, raw, kMaxSaveBytes), "a cut header is refused");
    cut.clear();
    Put(cut, 2, 0);
    Require(!UnpackZeros(cut, raw, kMaxSaveBytes), "an unknown run is refused");

    Require(OneLine("Tom\nslot=0\r\n") == "Tom slot=0  ", "a name stays on its line");
    Require(OneLine("Jos\xC3\xA9") == "Jos\xC3\xA9", "a name keeps its letters");
    std::puts("session_save_tests: ok");
    return 0;
}
