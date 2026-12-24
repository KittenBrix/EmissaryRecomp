// The launcher's skins over the card's image (src/hle/storage/sd_overlay.h).
#include "hle/storage/sd_overlay.h"

#include <cassert>
#include <chrono>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <sys/stat.h>

namespace fs = std::filesystem;

static void Le(std::string& out, uint64_t value, int bytes) {
    for (int i = 0; i < bytes; ++i) out.push_back(static_cast<char>(value >> (8 * i)));
}

static void Write(const fs::path& path, const std::string& bytes) {
    std::ofstream(path, std::ios::binary).write(bytes.data(), static_cast<std::streamsize>(bytes.size()));
}

static std::string Text(const fs::path& path) {
    const auto text = path.u8string();
    return {text.begin(), text.end()};
}

static std::string Read(const SdOverlay::Overlay& overlay, const std::string& card, size_t offset, size_t length) {
    std::string out = card.substr(offset, length);
    overlay.Apply(offset, out.data(), length);
    return out;
}

int main() {
    const fs::path dir = fs::temp_directory_path() /
        (u8"sd-overlay-tests-\u00c4-" + fs::path(std::to_string(std::chrono::steady_clock::now().time_since_epoch().count())).u8string());
    fs::create_directories(dir);
    const std::string card(4096, '.');
    Write(dir / "sd.raw", card);
    Write(dir / "skin.pac", "0123456789");

    // "ABCD" at 100, 8 bytes of the skin's file from its 4th at 600 (it ends after 6: zeros).
    std::string v2 = "BOSDOVL2";
    const std::string skin = Text(dir / "skin.pac");
    Le(v2, 2, 4); Le(v2, 1, 4);
    Le(v2, skin.size(), 2); v2 += skin;
    Le(v2, 100, 8); Le(v2, 4, 4); Le(v2, 0xFFFFFFFF, 4); v2 += "ABCD";
    Le(v2, 600, 8); Le(v2, 8, 4); Le(v2, 0, 4); Le(v2, 4, 8);
    Write(dir / "a.overlay", v2);
    std::string error;
    const auto overlay = SdOverlay::Overlay::Load(Text(dir / "a.overlay"), card.size(), &error);
    assert(overlay && overlay->RangeCount() == 2);
    assert(Read(*overlay, card, 98, 8) == "..ABCD..");
    assert(Read(*overlay, card, 102, 1) == "C");
    assert(Read(*overlay, card, 0, 100) == card.substr(0, 100));
    assert(Read(*overlay, card, 598, 12) == std::string("..456789\0\0..", 12));
    const std::string all = Read(*overlay, card, 0, card.size());
    assert(all.substr(100, 4) == "ABCD" && all.substr(600, 6) == "456789" && all[4095] == '.');

    // Not an overlay of this card: cut short, past its end.
    Write(dir / "cut.overlay", v2.substr(0, v2.size() - 1));
    assert(!SdOverlay::Overlay::Load(Text(dir / "cut.overlay"), card.size(), &error) && !error.empty());
    assert(!SdOverlay::Overlay::Load(Text(dir / "a.overlay"), 500, &error));
    std::string v1 = "BOSDOVL1";
    Le(v1, 1, 4); Le(v1, 0, 4); Le(v1, 0, 8); Le(v1, 2, 4); Le(v1, 0, 4); v1 += "hi";
    Write(dir / "b.overlay", v1);
    const auto first = SdOverlay::Overlay::Load(Text(dir / "b.overlay"), card.size(), &error);
    assert(first && Read(*first, card, 0, 4) == "hi.." && first->Hash() != overlay->Hash());

    // Version 3, a card larger than its image: 512 zeros on it, and "XY" in the room past its end.
    const auto larger = [](uint64_t size) {
        std::string v3 = "BOSDOVL3";
        Le(v3, 2, 4); Le(v3, 0, 4); Le(v3, size, 8);
        Le(v3, 1024, 8); Le(v3, 512, 4); Le(v3, 0xFFFFFFFE, 4);
        Le(v3, 6000, 8); Le(v3, 2, 4); Le(v3, 0xFFFFFFFF, 4);
        return v3 + "XY";
    };
    Write(dir / "c.overlay", larger(8192));
    const auto grown = SdOverlay::Overlay::Load(Text(dir / "c.overlay"), card.size(), &error);
    assert(grown && grown->CardSize() == 8192 && overlay->CardSize() == card.size());
    const std::string room = card + std::string(4096, '\0');
    assert(Read(*grown, room, 1023, 514) == "." + std::string(512, '\0') + ".");
    assert(Read(*grown, room, 5999, 4) == std::string("\0XY\0", 4));
    Write(dir / "c.overlay", larger(3584));
    assert(!SdOverlay::Overlay::Load(Text(dir / "c.overlay"), card.size(), &error));
    Write(dir / "c.overlay", larger(5632));
    assert(!SdOverlay::Overlay::Load(Text(dir / "c.overlay"), card.size(), &error));

    // The launcher's list: by the card's path, only for the card it was made for; `writes` appears.
#ifdef _WIN32
    struct _stat64 st;
    _wstat64((dir / "sd.raw").c_str(), &st);
#else
    struct stat st;
    stat((dir / "sd.raw").c_str(), &st);
#endif
    const std::string image = Text(dir / "sd.raw"), list = Text(dir / "play.cards.txt");
    const auto line = [&](long long size, long long time) {
        return "X:/other/sd.raw\t1\t1\tnone\t\nX:/games/P+/sd.raw\t" + std::to_string(size) + "\t" + std::to_string(time) +
               "\t" + Text(dir / "a.overlay") + "\t" + Text(dir / "pplus.writes") + "\n";
    };
    Write(dir / "play.cards.txt", line(4096, st.st_mtime + 2));
    assert(!SdOverlay::ForCard(list, "X:/games/P+/sd.raw", image) && !fs::exists(dir / "pplus.writes"));
    Write(dir / "play.cards.txt", line(4096, st.st_mtime));
    assert(!SdOverlay::ForCard(list, "X:/games/Cobalt/sd.raw", image));
    assert(!SdOverlay::ForCard("", "X:/games/P+/sd.raw", image));
    const auto found = SdOverlay::ForCard(list, "X:/games/P+/sd.raw", image);
    assert(found && found->Hash() == overlay->Hash());
    assert(fs::file_size(dir / "pplus.writes") == 8);
#ifdef _WIN32
    assert(SdOverlay::ForCard(list, "x:\\Games\\P+\\sd.raw", image));
#endif
    // The game's writes, as the launcher (ppo-skins card_writes.rs) reads them. A new run's file starts empty.
    std::string writes;
    assert(SdOverlay::ForCard(list, "X:/games/P+/sd.raw", image, &writes) && writes == Text(dir / "pplus.writes"));
    for (int run = 0; run < 2; ++run) {
        SdOverlay::Journal journal;
        assert(!journal.Append(0, "x", 1) && !journal.Open("") && journal.Open(writes) && journal.IsOpen());
        assert(journal.Append(0x1234567890, "abc", 3) && journal.Append(512, "z", 1));
        std::string want = "BOSDWRT1";
        Le(want, 0x1234567890, 8); Le(want, 3, 4); want += "abc";
        Le(want, 512, 8); Le(want, 1, 4); want += "z";
        std::ifstream in(dir / "pplus.writes", std::ios::binary);
        assert(std::string(std::istreambuf_iterator<char>(in), {}) == want);
    }
    assert(!SdOverlay::ForCard(list, "X:/games/Cobalt/sd.raw", image, &writes) && writes.empty());

    fs::remove_all(dir);
    std::puts("sd_overlay tests passed");
}
