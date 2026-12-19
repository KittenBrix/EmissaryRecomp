#pragma once

#include <array>
#include <vector>
#include <cstdint>

namespace aurora::gfx::outline {
struct DecoderState {
  bool character = false;
  bool metal = false;
  bool flatMaterial = false;
  bool teamBattle = false;
  std::array<float, 4> depthScale{0.f, 0.f, 1.f, 1.f};
  std::vector<std::array<float, 9>> worldNormals;
  std::vector<uint8_t> worldValid;
  uint8_t pass = 0;
  float distance = 0.0f;
};
} // namespace aurora::gfx::outline
