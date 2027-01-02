#include "spirv_cache.hpp"

#include "../fs_helper.hpp"
#include "../internal.hpp"

#include <glslang/Include/glslang_c_interface.h>

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <mutex>
#include <string>
#include <system_error>
#include <unordered_map>
#include <xxhash.h>
#include <zlib.h>

namespace aurora::gpu::shader::spirv_cache {
static Module Log("aurora::gpu::shader");

namespace {
constexpr const char* CacheFileName = "shader_cache_spirv.bin";
constexpr char CacheMagic[8] = {'A', 'U', 'R', 'S', 'P', 'I', 'R', 'V'};
// The key is the GLSL (which says everything about the shader), its stage, glslang's version and this: bump it when
// compile_spirv's options change.
constexpr uint32_t CacheVersion = 1;
constexpr size_t CacheLimitBytes = size_t{512} << 20; // a file grown past this starts again
constexpr uint32_t MaxShaderBytes = 16u << 20;
constexpr uint32_t SpirvMagic = 0x07230203;
// prewarm_finished rewrites the file when at least this much of it, and at least half, went unused.
constexpr size_t TrimMinimumBytes = size_t{8} << 20;

struct FileHeader {
  char magic[8];
  uint32_t version;
  uint32_t reserved;
};
struct RecordHeader {
  uint64_t low;
  uint64_t high;
  uint32_t packed; // bytes after this header: the SPIR-V through zlib (a third of its size; a player's file had 178 MB)
  uint32_t size;   // bytes of SPIR-V
  uint32_t check;  // low 32 bits of their XXH3
  uint32_t reserved;
};
struct Entry {
  size_t offset = 0; // of the packed bytes in the file, and in `image`
  uint32_t packed = 0;
  uint32_t size = 0;
  uint32_t check = 0;
  bool used = false;
};
struct KeyHash {
  size_t operator()(const Key& key) const noexcept { return static_cast<size_t>(key.low ^ (key.high * 31)); }
};

struct Cache {
  std::mutex mutex;
  bool opened = false;
  std::string path;
  std::FILE* file = nullptr;
  size_t end = 0; // of the last whole record: where the next one goes
  // The file as it is on disk, until the boot prewarm has gone through it: one sequential read, whatever the disk.
  std::vector<uint8_t> image;
  bool imageKept = false;
  std::unordered_map<Key, Entry, KeyHash> entries;
};
Cache g_cache;
std::atomic<uint64_t> g_found{0};
std::atomic<uint64_t> g_made{0};

uint32_t check_of(const void* data, size_t size) noexcept { return static_cast<uint32_t>(XXH3_64bits(data, size)); }

void close_file() {
  if (g_cache.file != nullptr) {
    std::fclose(g_cache.file);
    g_cache.file = nullptr;
  }
}

void drop_image() {
  g_cache.imageKept = false;
  std::vector<uint8_t>().swap(g_cache.image);
}

// Every whole record of the file into the index. False when the file can't be continued.
bool read_file() {
  std::FILE* in = fs_fopen(g_cache.path, "rb");
  if (in == nullptr) {
    return false;
  }
  std::error_code error;
  const auto size = std::filesystem::file_size(fs_path_from_string(g_cache.path), error);
  if (error || size < sizeof(FileHeader) || size > CacheLimitBytes) {
    std::fclose(in);
    return false;
  }
  g_cache.image.resize(static_cast<size_t>(size));
  g_cache.image.resize(std::fread(g_cache.image.data(), 1, g_cache.image.size(), in));
  std::fclose(in);
  const auto& image = g_cache.image;
  FileHeader header{};
  if (image.size() < sizeof(header)) {
    return false;
  }
  std::memcpy(&header, image.data(), sizeof(header));
  if (std::memcmp(header.magic, CacheMagic, sizeof(CacheMagic)) != 0 || header.version != CacheVersion) {
    return false;
  }
  size_t at = sizeof(header);
  while (image.size() - at >= sizeof(RecordHeader)) {
    RecordHeader record{};
    std::memcpy(&record, image.data() + at, sizeof(record));
    const size_t data = at + sizeof(record);
    // Cut off by a crash, or not a record: what comes after is written over.
    if (record.size == 0 || record.size % sizeof(uint32_t) != 0 || record.size > MaxShaderBytes || record.packed == 0 ||
        record.packed > image.size() - data) {
      break;
    }
    g_cache.entries.insert_or_assign(Key{record.low, record.high},
                                     Entry{.offset = data,
                                           .packed = record.packed,
                                           .size = record.size,
                                           .check = record.check});
    at = data + record.packed;
  }
  g_cache.image.resize(at);
  g_cache.end = at;
  return true;
}

// Under g_cache.mutex.
void open_cache() {
  g_cache.opened = true;
  // AURORA_SPIRV_CACHE=off: glslang at every start, as before (A/B).
  const char* setting = std::getenv("AURORA_SPIRV_CACHE");
  if (g_config.pipelineCachePath == nullptr || (setting != nullptr && std::string_view{setting} == "off")) {
    return;
  }
  g_cache.path = fs_path_to_string(fs_path_from_string(g_config.pipelineCachePath) / CacheFileName);
  if (read_file()) {
    g_cache.file = fs_fopen(g_cache.path, "r+b");
  }
  if (g_cache.file == nullptr) {
    g_cache.entries.clear();
    g_cache.image.clear();
    FileHeader header{.version = CacheVersion};
    std::memcpy(header.magic, CacheMagic, sizeof(CacheMagic));
    g_cache.file = fs_fopen(g_cache.path, "w+b");
    if (g_cache.file == nullptr || std::fwrite(&header, sizeof(header), 1, g_cache.file) != 1 ||
        std::fflush(g_cache.file) != 0) {
      Log.warn("Can't write the shader cache {}: shaders are compiled at every start", g_cache.path);
      close_file();
      return;
    }
    const auto* bytes = reinterpret_cast<const uint8_t*>(&header);
    g_cache.image.assign(bytes, bytes + sizeof(header));
    g_cache.end = sizeof(header);
  }
  g_cache.imageKept = true;
  Log.info("Shader cache: {} shaders, {:.1f} MiB in {}", g_cache.entries.size(), g_cache.end / 1048576.0, g_cache.path);
}

// Under g_cache.mutex.
bool read_packed(const Entry& entry, std::vector<uint8_t>& packed) {
  packed.resize(entry.packed);
  if (g_cache.imageKept) {
    std::memcpy(packed.data(), g_cache.image.data() + entry.offset, entry.packed);
    return true;
  }
  return g_cache.file != nullptr && std::fseek(g_cache.file, static_cast<long>(entry.offset), SEEK_SET) == 0 &&
         std::fread(packed.data(), 1, entry.packed, g_cache.file) == entry.packed;
}

bool unpack(const Entry& entry, const std::vector<uint8_t>& packed, std::vector<uint32_t>& words) {
  words.resize(entry.size / sizeof(uint32_t));
  uLongf size = entry.size;
  return uncompress(reinterpret_cast<Bytef*>(words.data()), &size, packed.data(), entry.packed) == Z_OK &&
         size == entry.size && words.front() == SpirvMagic && check_of(words.data(), entry.size) == entry.check;
}

// Writes the used records alone to a new file and puts it in the old one's place. The old file stays on any failure.
void trim() {
  std::vector<uint8_t> image(g_cache.image.begin(), g_cache.image.begin() + sizeof(FileHeader));
  std::unordered_map<Key, Entry, KeyHash> entries;
  for (const auto& [key, entry] : g_cache.entries) {
    if (!entry.used) {
      continue;
    }
    const RecordHeader record{key.low, key.high, entry.packed, entry.size, entry.check, 0};
    const auto* bytes = reinterpret_cast<const uint8_t*>(&record);
    image.insert(image.end(), bytes, bytes + sizeof(record));
    Entry moved = entry;
    moved.offset = image.size();
    image.insert(image.end(), g_cache.image.begin() + static_cast<ptrdiff_t>(entry.offset),
                 g_cache.image.begin() + static_cast<ptrdiff_t>(entry.offset + entry.packed));
    entries.emplace(key, moved);
  }
  const std::string temp = g_cache.path + ".tmp";
  std::FILE* out = fs_fopen(temp, "wb");
  bool ok = out != nullptr && std::fwrite(image.data(), image.size(), 1, out) == 1;
  ok = (out == nullptr || std::fclose(out) == 0) && ok;
  std::error_code error;
  if (ok) {
    close_file(); // Windows doesn't replace an open file
    std::filesystem::rename(fs_path_from_string(temp), fs_path_from_string(g_cache.path), error);
    g_cache.file = fs_fopen(g_cache.path, "r+b");
  }
  if (!ok || error) {
    std::error_code ignored;
    std::filesystem::remove(fs_path_from_string(temp), ignored);
    Log.warn("Shader cache: could not write {} again without its unused shaders", g_cache.path);
    return;
  }
  Log.info("Shader cache: {} unused shaders dropped, {:.1f} -> {:.1f} MiB", g_cache.entries.size() - entries.size(),
           g_cache.end / 1048576.0, image.size() / 1048576.0);
  g_cache.entries = std::move(entries);
  g_cache.end = image.size();
}
} // namespace

Key key(int stage, std::string_view source) noexcept {
  static const uint64_t compiler = [] {
    glslang_version_t version{};
    glslang_get_version(&version);
    const uint32_t parts[] = {CacheVersion, static_cast<uint32_t>(version.major), static_cast<uint32_t>(version.minor),
                              static_cast<uint32_t>(version.patch)};
    return XXH3_64bits(parts, sizeof(parts));
  }();
  const XXH128_hash_t hash =
      XXH3_128bits_withSeed(source.data(), source.size(), compiler + static_cast<uint64_t>(stage));
  return {hash.low64, hash.high64};
}

bool find(const Key& key, std::vector<uint32_t>& words) {
  Entry entry;
  std::vector<uint8_t> packed;
  bool whole = false;
  {
    std::lock_guard lock{g_cache.mutex};
    if (!g_cache.opened) {
      open_cache();
    }
    const auto it = g_cache.entries.find(key);
    if (it == g_cache.entries.end()) {
      return false;
    }
    it->second.used = true;
    entry = it->second;
    whole = read_packed(entry, packed);
  }
  if (!whole || !unpack(entry, packed, words)) {
    std::lock_guard lock{g_cache.mutex};
    g_cache.entries.erase(key); // damaged: compiled again, and kept again
    words.clear();
    return false;
  }
  g_found.fetch_add(1, std::memory_order_relaxed);
  return true;
}

void remember(const Key& key, const std::vector<uint32_t>& words) {
  g_made.fetch_add(1, std::memory_order_relaxed);
  const size_t size = words.size() * sizeof(uint32_t);
  if (size == 0 || size > MaxShaderBytes) {
    return;
  }
  std::vector<uint8_t> packed(compressBound(static_cast<uLong>(size)));
  uLongf packedSize = static_cast<uLongf>(packed.size());
  if (compress2(packed.data(), &packedSize, reinterpret_cast<const Bytef*>(words.data()), static_cast<uLong>(size),
                Z_BEST_SPEED) != Z_OK) {
    return;
  }
  packed.resize(packedSize);
  std::lock_guard lock{g_cache.mutex};
  if (!g_cache.opened) {
    open_cache();
  }
  if (g_cache.file == nullptr || g_cache.entries.contains(key) ||
      g_cache.end + sizeof(RecordHeader) + packed.size() > CacheLimitBytes) {
    return;
  }
  const RecordHeader record{key.low, key.high, static_cast<uint32_t>(packed.size()), static_cast<uint32_t>(size),
                            check_of(words.data(), size), 0};
  if (std::fseek(g_cache.file, static_cast<long>(g_cache.end), SEEK_SET) != 0 ||
      std::fwrite(&record, sizeof(record), 1, g_cache.file) != 1 ||
      std::fwrite(packed.data(), 1, packed.size(), g_cache.file) != packed.size() || std::fflush(g_cache.file) != 0) {
    Log.warn("Writing the shader cache failed: no more shaders are kept");
    close_file();
    return;
  }
  if (g_cache.imageKept) {
    const auto* header = reinterpret_cast<const uint8_t*>(&record);
    g_cache.image.insert(g_cache.image.end(), header, header + sizeof(record));
    g_cache.image.insert(g_cache.image.end(), packed.begin(), packed.end());
  }
  g_cache.entries.emplace(key, Entry{.offset = g_cache.end + sizeof(record),
                                     .packed = record.packed,
                                     .size = record.size,
                                     .check = record.check,
                                     .used = true});
  g_cache.end += sizeof(record) + packed.size();
}

void prewarm_finished(bool everyShaderAsked) {
  std::lock_guard lock{g_cache.mutex};
  if (!g_cache.imageKept) {
    return;
  }
  size_t used = 0;
  for (const auto& [key, entry] : g_cache.entries) {
    used += entry.used ? sizeof(RecordHeader) + entry.packed : 0;
  }
  const size_t unused = g_cache.end - sizeof(FileHeader) - used;
  if (everyShaderAsked && g_cache.file != nullptr && unused >= TrimMinimumBytes && unused >= used) {
    trim();
  }
  drop_image();
}

Stats stats() noexcept {
  return {.found = g_found.load(std::memory_order_relaxed), .made = g_made.load(std::memory_order_relaxed)};
}
} // namespace aurora::gpu::shader::spirv_cache
