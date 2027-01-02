#pragma once

#include <cstdint>
#include <string_view>
#include <vector>

// The SPIR-V glslang makes of each assembled GLSL source, kept in <pipeline cache folder>/shader_cache_spirv.bin.
// Vulkan's pipeline cache and Direct3D 12's DXBC cache both start from the SPIR-V, so without this file every start ran
// glslang again for each of the cached pipelines' shaders. Metal takes the MSL source itself and never opens it.
namespace aurora::gpu::shader::spirv_cache {
struct Key {
  uint64_t low = 0;
  uint64_t high = 0;
  bool operator==(const Key&) const = default;
};

Key key(int stage, std::string_view source) noexcept;
bool find(const Key& key, std::vector<uint32_t>& words);
void remember(const Key& key, const std::vector<uint32_t>& words);

// The boot prewarm has built every cached pipeline: the file's copy in memory goes (a later request reads its record
// from the file), and a file that is mostly shaders nothing asked for (made by an older version's shader generator) is
// written again without them. everyShaderAsked false: the prewarm left pipelines out whose shaders are still wanted
// (looks that are off), so nothing goes.
void prewarm_finished(bool everyShaderAsked = true);

struct Stats {
  uint64_t found = 0;
  uint64_t made = 0;
};
Stats stats() noexcept;
} // namespace aurora::gpu::shader::spirv_cache
