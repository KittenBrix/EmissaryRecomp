// The compiled shaders kept between starts (aurora-main/lib/gpu/spirv_cache.cpp), alone: a run is a child process, as
// the cache is one per process.
#include "gpu/spirv_cache.hpp"
#include "logging.hpp"

#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

namespace fs = std::filesystem;
namespace cache = aurora::gpu::shader::spirv_cache;

namespace aurora {
AuroraConfig g_config{};
void log_internal(AuroraLogLevel, const char*, const char* message, unsigned int length) noexcept {
    std::printf("  %.*s\n", static_cast<int>(length), message);
}
} // namespace aurora

// Shader n: its size differs from its neighbours', and its words are noise (so the file's zlib can't shrink them).
static std::vector<uint32_t> Words(uint32_t n, size_t count = 1000) {
    std::vector<uint32_t> words(count + n % 7);
    uint32_t state = n * 2654435761u + 1;
    for (auto& word : words) {
        state ^= state << 13, state ^= state >> 17, state ^= state << 5;
        word = state;
    }
    words[0] = 0x07230203;
    return words;
}

static cache::Key KeyOf(uint32_t n) { return cache::key(0, "shader " + std::to_string(n)); }

static bool Has(uint32_t n, size_t count = 1000) {
    std::vector<uint32_t> words;
    if (!cache::find(KeyOf(n), words)) {
        assert(words.empty());
        return false;
    }
    assert(words == Words(n, count));
    return true;
}

static std::string Bytes(const fs::path& path) {
    std::ifstream in(path, std::ios::binary);
    return {std::istreambuf_iterator<char>(in), {}};
}

static void Write(const fs::path& path, const std::string& bytes) {
    std::ofstream(path, std::ios::binary).write(bytes.data(), static_cast<std::streamsize>(bytes.size()));
}

constexpr size_t Big = 100'000; // words: 25 of these are over the least a trim is for

static int Child(const std::string& step) {
    if (step == "make") {
        assert(!(cache::key(0, "a") == cache::key(4, "a")));  // a vertex and a fragment shader of one source
        for (uint32_t n = 0; n < 50; ++n) {
            assert(!Has(n));
            cache::remember(KeyOf(n), Words(n));
            assert(Has(n));
        }
        cache::prewarm_finished();
        assert(Has(3) && Has(49));  // now from the file
        cache::remember(KeyOf(50), Words(50));
        assert(Has(50) && Has(0));
        assert(cache::stats().made == 51);
    } else if (step == "again") {
        for (uint32_t n = 0; n < 51; ++n) assert(Has(n));
        assert(!Has(51));
        assert(cache::stats().found == 51 && cache::stats().made == 0);
    } else if (step == "cut") {  // the last record is half there
        for (uint32_t n = 0; n < 50; ++n) assert(Has(n));
        assert(!Has(50));
        cache::remember(KeyOf(50), Words(50));
    } else if (step == "damaged") {  // shader 0 has a changed byte
        assert(!Has(0));
        cache::remember(KeyOf(0), Words(0));
        for (uint32_t n = 0; n < 51; ++n) assert(Has(n));
    } else if (step == "big") {
        for (uint32_t n = 100; n < 125; ++n) cache::remember(KeyOf(n), Words(n, Big));
    } else if (step == "looksoff") {  // the same, but looks that are off were left out of the prewarm: all is kept
        for (uint32_t n = 0; n < 51; ++n) assert(Has(n));
        cache::prewarm_finished(false);
        assert(Has(7) && Has(100, Big));
    } else if (step == "trim") {  // only the small ones are asked for
        for (uint32_t n = 0; n < 51; ++n) assert(Has(n));
        cache::prewarm_finished();
        assert(!Has(100, Big));
        assert(Has(7));
        cache::remember(KeyOf(60), Words(60));
        assert(Has(60));
    } else if (step == "trimmed") {
        for (uint32_t n = 0; n < 51; ++n) assert(Has(n));
        assert(Has(60) && !Has(100, Big));
    } else if (step == "off") {
        cache::remember(KeyOf(0), Words(0));
        assert(!Has(0));
    } else {
        return 2;
    }
    return 0;
}

int main(int argc, char** argv) {
    if (argc == 3) {
        aurora::g_config.pipelineCachePath = argv[2];
        return Child(argv[1]);
    }
    const fs::path folder = fs::temp_directory_path() / "mkw_spirv_cache_tests";
    fs::remove_all(folder);
    fs::create_directories(folder);
    const fs::path file = folder / "shader_cache_spirv.bin";
    const auto run = [&](const char* step) {
        std::printf("%s\n", step);
        std::fflush(stdout);
        std::string command = "\"" + std::string(argv[0]) + "\" " + step + " \"" + folder.string() + "\"";
#ifdef _WIN32
        command = "\"" + command + "\"";
#endif
        const int code = std::system(command.c_str());
        if (code != 0) {
            std::printf("FAILED: %s (%d)\n", step, code);
            std::exit(1);
        }
    };
    run("make");
    const std::string whole = Bytes(file);
    run("again");
    assert(Bytes(file) == whole);
    Write(file, whole.substr(0, whole.size() - 100));
    run("cut");
    assert(Bytes(file) == whole);
    std::string damaged = whole;
    damaged[16 + 32 + 400] ^= 1;
    Write(file, damaged);
    run("damaged");
    run("again");
    Write(file, "not a cache");
    run("make");
    assert(Bytes(file) == whole);
    run("big");
    assert(Bytes(file).size() > whole.size() + 8'000'000);
    run("looksoff");
    assert(Bytes(file).size() > whole.size() + 8'000'000);
    run("trim");
    assert(Bytes(file).size() < whole.size() + 8'000);
    assert(!fs::exists(folder / "shader_cache_spirv.bin.tmp"));
    run("trimmed");
#ifdef _WIN32
    _putenv_s("AURORA_SPIRV_CACHE", "off");
#else
    setenv("AURORA_SPIRV_CACHE", "off", 1);
#endif
    run("off");
    fs::remove_all(folder);
    std::printf("spirv cache tests passed\n");
    return 0;
}
