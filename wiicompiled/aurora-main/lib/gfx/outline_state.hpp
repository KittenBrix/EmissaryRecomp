#pragma once

#include "outline.hpp"
#include "edge_profile.hpp"

namespace aurora::gfx::outline {
void set_3ds_style(float width) noexcept;
void set_3ds_profile(uint32_t profile) noexcept;
uint32_t profile_index() noexcept;
bool three_ds_on() noexcept;
}

namespace aurora::gx {
using OutlineNormalMatrices = std::array<std::array<float, 9>, MaxPnMtx>;
using OutlineNormalBuffers = std::array<uint8_t*, MaxStagedSamples>;
void record_outline_normal_interpolation(const OutlineNormalMatrices& matrices, uint16_t validMask,
                                         bool absoluteSlots, const OutlineNormalBuffers& buffers) noexcept;
}

namespace aurora::gx::fifo {
// A complete primitive list supplies topology across strips and matrix-palette changes, including fallback decoding.
class OutlineShapeScope {
  bool active_ = false;

public:
  OutlineShapeScope(const uint8_t* data, uint32_t size, bool bigEndian);
  ~OutlineShapeScope();
  OutlineShapeScope(const OutlineShapeScope&) = delete;
  OutlineShapeScope& operator=(const OutlineShapeScope&) = delete;
};

} // namespace aurora::gx::fifo
