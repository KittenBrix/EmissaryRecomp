// Frame interpolation's matching and staging on its own: frame_interpolation.cpp with stand-ins for the few
// renderer symbols it reads, so it builds without the GPU runtime (gx_fifo_tests no longer builds since the renderer
// moved to SDL_GPU).

#include "gfx/common.hpp"
#include "gx/frame_interpolation.hpp"
#include "gx/gx.hpp"
#include "internal.hpp"

#include <gtest/gtest.h>

#include <array>
#include <atomic>
#include <cstring>
#include <deque>
#include <vector>

namespace aurora {
AuroraConfig g_config{};
std::atomic<uint64_t> g_displayPeriodNanos{0};
std::atomic<bool> g_presentWaitsForRefresh{false};
std::atomic<int> g_displayVariableRefresh{-1};
void log_internal(AuroraLogLevel, const char*, const char*, unsigned int) noexcept {}
} // namespace aurora

namespace aurora::gx {
GXState g_gxState{};
} // namespace aurora::gx

namespace {
// The uniform copies the interpolator maps, by Range offset (a deque keeps each copy where it is).
std::deque<std::vector<uint8_t>> s_uniformCopies;
} // namespace

namespace aurora::gfx {
std::pair<ByteBuffer, Range> map_uniform(size_t length) {
  auto& bytes = s_uniformCopies.emplace_back(length, 0);
  return {ByteBuffer{bytes.data(), bytes.size()},
          Range{static_cast<uint32_t>(s_uniformCopies.size() - 1), static_cast<uint32_t>(length)}};
}
} // namespace aurora::gfx

namespace {
using namespace aurora;

constexpr size_t kPositionOffset = sizeof(Mat4x4<float>);
constexpr size_t kNormalOffset = kPositionOffset + gx::MaxPnMtx * sizeof(Mat3x4<float>);
constexpr size_t kUniformSize = kNormalOffset + gx::MaxPnMtx * sizeof(Mat3x4<float>);
using Uniform = std::array<uint8_t, kUniformSize>;

Mat3x4<float> translation(float x) { return {{1.f, 0.f, 0.f, x}, {0.f, 1.f, 0.f, 0.f}, {0.f, 0.f, 1.f, 0.f}}; }

// One palette draw whose slot i holds a translation by xs[i] (the slots in `mask`).
std::array<gfx::Range, gx::MaxStagedSamples> record_palette(const gx::FrameInterpolationDrawIdentity& identity,
                                                            uint16_t mask, const std::array<float, 10>& xs,
                                                            Uniform& source) {
  for (size_t slot = 0; slot < gx::MaxPnMtx; ++slot) {
    if ((mask & (1u << slot)) == 0) continue;
    gx::g_gxState.pnMtx[slot].pos = translation(xs[slot]);
    gx::g_gxState.pnMtx[slot].nrm = translation(0.f);
    std::memcpy(source.data() + kPositionOffset + slot * sizeof(Mat3x4<float>), &gx::g_gxState.pnMtx[slot].pos,
                sizeof(Mat3x4<float>));
    std::memcpy(source.data() + kNormalOffset + slot * sizeof(Mat3x4<float>), &gx::g_gxState.pnMtx[slot].nrm,
                sizeof(Mat3x4<float>));
  }
  return gx::record_interpolation_draw(identity, Mat4x4<float>{}, mask, {
      .sourceUniformData = source.data(), .uniformSize = source.size(), .projectionOffset = 0,
      .positionOffset = kPositionOffset, .normalOffset = kNormalOffset, .currentMatrix = 0,
      .indexedMatrices = true});
}

float slot_x(const std::vector<uint8_t>& uniform, size_t slot) {
  Mat3x4<float> m{};
  std::memcpy(static_cast<void*>(&m), uniform.data() + kPositionOffset + slot * sizeof(Mat3x4<float>), sizeof(m));
  return m.m0.w();
}

class FrameInterpolation : public ::testing::Test {
protected:
  void SetUp() override {
    gx::g_gxState.logicalViewport = {0.f, 0.f, 640.f, 480.f, 0.f, 1.f};
    gx::set_frame_interpolation_mode(AURORA_FRAME_INTERPOLATION_INTERPOLATE);
    gx::set_frame_interpolation_fps(0);
    gx::begin_frame_interpolation();
    gx::set_frame_interpolation_fps(120);
    s_uniformCopies.clear();
  }
  void TearDown() override {
    gx::set_frame_interpolation_fps(0);
    gx::begin_frame_interpolation();
  }
};

// Each slot of a draw seen in both frames is drawn half way in the inserted frame at 120.
TEST_F(FrameInterpolation, PaletteSlotsMoveHalfWay) {
  const gx::FrameInterpolationDrawIdentity identity{0x101, 0x5678, 0x9abc, 0xdef0};
  Uniform previous{}, current{};
  gx::begin_frame_interpolation();
  record_palette(identity, 0b11, {0.f, 10.f}, previous);
  gx::finalize_frame_interpolation();
  gx::begin_frame_interpolation();
  const auto ranges = record_palette(identity, 0b11, {4.f, 20.f}, current);
  gx::finalize_frame_interpolation();
  ASSERT_NE(ranges[0].size, 0u);
  const auto& inserted = s_uniformCopies.at(ranges[0].offset);
  EXPECT_FLOAT_EQ(slot_x(inserted, 0), 2.f);
  EXPECT_FLOAT_EQ(slot_x(inserted, 1), 15.f);
}

// Bug report #618: two slots of one palette whose matrices differed last frame and are equal now. The matrix's
// content names no single previous pose, so each slot takes its own partner's at the same slot. The whole draw used to
// stay at the frame's own pose in the inserted frames (and with it every draw coupled to it) while the rest of the
// model moved half way: Lucas's face came apart in every inserted frame.
TEST_F(FrameInterpolation, SlotsThatShareAMatrixNowTakeTheirOwnPreviousPose) {
  const gx::FrameInterpolationDrawIdentity identity{0x618, 0x5678, 0x9abc, 0xdef0};
  Uniform previous{}, current{};
  gx::begin_frame_interpolation();
  record_palette(identity, 0b11, {0.f, 10.f}, previous);
  gx::finalize_frame_interpolation();
  gx::begin_frame_interpolation();
  const auto ranges = record_palette(identity, 0b11, {4.f, 4.f}, current);
  gx::finalize_frame_interpolation();
  ASSERT_NE(ranges[0].size, 0u);
  const auto& inserted = s_uniformCopies.at(ranges[0].offset);
  EXPECT_FLOAT_EQ(slot_x(inserted, 0), 2.f);
  EXPECT_FLOAT_EQ(slot_x(inserted, 1), 7.f);
}

// The same matrix in two draws coupled through it: the draw that shares it from another bone still moves with its own
// pose, and the draw it is coupled to is not held back by it either.
TEST_F(FrameInterpolation, CoupledDrawsThroughASharedMatrixBothMove) {
  const gx::FrameInterpolationDrawIdentity a{0x6181, 0x5678, 0x9abc, 0xdef0};
  const gx::FrameInterpolationDrawIdentity b{0x6182, 0x5679, 0x9abd, 0xdef1};
  Uniform pa{}, pb{}, ca{}, cb{};
  gx::begin_frame_interpolation();
  record_palette(a, 0b11, {0.f, 100.f}, pa);
  record_palette(b, 0b11, {8.f, 50.f}, pb);
  gx::finalize_frame_interpolation();
  gx::begin_frame_interpolation();
  const auto ra = record_palette(a, 0b11, {4.f, 110.f}, ca);
  const auto rb = record_palette(b, 0b11, {4.f, 60.f}, cb);
  gx::finalize_frame_interpolation();
  ASSERT_NE(ra[0].size, 0u);
  ASSERT_NE(rb[0].size, 0u);
  EXPECT_FLOAT_EQ(slot_x(s_uniformCopies.at(ra[0].offset), 0), 2.f);
  EXPECT_FLOAT_EQ(slot_x(s_uniformCopies.at(ra[0].offset), 1), 105.f);
  EXPECT_FLOAT_EQ(slot_x(s_uniformCopies.at(rb[0].offset), 0), 6.f);
  EXPECT_FLOAT_EQ(slot_x(s_uniformCopies.at(rb[0].offset), 1), 55.f);
}
} // namespace
