#include "gfx/outline_state.hpp"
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
std::deque<std::vector<uint8_t>> s_storageCopies;
} // namespace

namespace aurora::gfx {
std::pair<ByteBuffer, Range> map_uniform(size_t length) {
  auto& bytes = s_uniformCopies.emplace_back(length, 0);
  return {ByteBuffer{bytes.data(), bytes.size()},
          Range{static_cast<uint32_t>(s_uniformCopies.size() - 1), static_cast<uint32_t>(length)}};
}
std::pair<ByteBuffer, Range> map_storage(size_t length) {
  auto& bytes = s_storageCopies.emplace_back(length, 0);
  return {ByteBuffer{bytes.data(), bytes.size()},
          Range{static_cast<uint32_t>(s_storageCopies.size() - 1), static_cast<uint32_t>(length)}};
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
    s_storageCopies.clear();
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

namespace {
std::array<gfx::Range, gx::MaxStagedSamples> record_normals(
    const gx::OutlineNormalMatrices& matrices, uint16_t mask, bool absolute) {
  std::array<gfx::Range, gx::MaxStagedSamples> ranges{};
  gx::OutlineNormalBuffers buffers{};
  for (size_t sample = 0; sample < gx::MaxStagedSamples; ++sample) {
    auto [buffer, range] = gfx::map_storage(sizeof(matrices));
    buffers[sample] = buffer.data();
    ranges[sample] = range;
  }
  gx::record_outline_normal_interpolation(matrices, mask, absolute, buffers);
  return ranges;
}
gx::OutlineNormalMatrices source_normals(float first, float second = 1.f) {
  gx::OutlineNormalMatrices matrices{};
  for (auto& m : matrices)
    m = {1, 0, 0, 0, 1, 0, 0, 0, 1};
  matrices[0][8] = first;
  matrices[1][8] = second;
  return matrices;
}
float source_z(gfx::Range range, size_t slot = 0) {
  gx::OutlineNormalMatrices matrices;
  std::memcpy(matrices.data(), s_storageCopies.at(range.offset).data(), sizeof(matrices));
  return matrices[slot][8];
}
} // namespace

TEST_F(FrameInterpolation, SourceNormalsFollowTheMatchedPalettePose) {
  const gx::FrameInterpolationDrawIdentity identity{0x8181, 0x8282, 0x8383, 0x8484};
  Uniform previous{}, current{};
  gx::begin_frame_interpolation();
  record_palette(identity, 3, {0.f, 10.f}, previous);
  auto source = source_normals(1.f, 2.f);
  record_normals(source, 3, true);
  source[0][8] = 100.f;
  gx::finalize_frame_interpolation();
  gx::begin_frame_interpolation();
  const auto uniforms = record_palette(identity, 3, {4.f, 20.f}, current);
  const auto normals = record_normals(source_normals(3.f, 6.f), 3, true);
  gx::finalize_frame_interpolation();
  ASSERT_NE(normals[0].size, 0u);
  EXPECT_FLOAT_EQ(source_z(normals[0]), 2.f);
  EXPECT_FLOAT_EQ(source_z(normals[0], 1), 4.f);
  EXPECT_FLOAT_EQ(slot_x(s_uniformCopies.at(uniforms[0].offset), 0), 2.f);
}

TEST_F(FrameInterpolation, MissingPreviousSourceNormalsHoldThePaletteAndItsNormals) {
  const gx::FrameInterpolationDrawIdentity identity{0x9191, 0x9292, 0x9393, 0x9494};
  Uniform previous{}, current{};
  gx::begin_frame_interpolation();
  record_palette(identity, 1, {0.f}, previous);
  gx::finalize_frame_interpolation();
  gx::begin_frame_interpolation();
  const auto uniforms = record_palette(identity, 1, {4.f}, current);
  const auto normals = record_normals(source_normals(3.f), 1, true);
  gx::finalize_frame_interpolation();
  ASSERT_NE(normals[0].size, 0u);
  EXPECT_FLOAT_EQ(source_z(normals[0]), 3.f);
  EXPECT_FLOAT_EQ(slot_x(s_uniformCopies.at(uniforms[0].offset), 0), 4.f);
}

TEST_F(FrameInterpolation, SourceNormalsBorrowTheSameSiblingSlotAsThePosition) {
  const gx::FrameInterpolationDrawIdentity a{0xa181, 0xa282, 0xa383, 0xa484};
  const gx::FrameInterpolationDrawIdentity b{0xb181, 0xb282, 0xb383, 0xb484};
  Uniform previous{}, currentA{}, currentB{};
  gx::begin_frame_interpolation();
  record_palette(a, 1, {0.f}, previous);
  record_normals(source_normals(2.f), 1, true);
  gx::finalize_frame_interpolation();
  gx::begin_frame_interpolation();
  record_palette(a, 1, {4.f}, currentA);
  record_normals(source_normals(4.f), 1, true);
  const auto uniforms = record_palette(b, 2, {0.f, 4.f}, currentB);
  const auto normals = record_normals(source_normals(1.f, 4.f), 2, true);
  gx::finalize_frame_interpolation();
  ASSERT_NE(normals[0].size, 0u);
  EXPECT_FLOAT_EQ(source_z(normals[0], 1), 3.f);
  EXPECT_FLOAT_EQ(slot_x(s_uniformCopies.at(uniforms[0].offset), 1), 2.f);
}

TEST_F(FrameInterpolation, SourceNormalsUseTheCompactedSingleMatrixSlot) {
  const gx::FrameInterpolationDrawIdentity identity{0xc181, 0xc282, 0xc383, 0};
  Uniform previous{}, current{};
  const auto record = [&](float x, Uniform& source, float scale) {
    gx::g_gxState.currentPnMtx = 5;
    gx::g_gxState.pnMtx[5].pos = translation(x);
    gx::g_gxState.pnMtx[5].nrm = translation(0.f);
    std::memcpy(source.data() + kPositionOffset, &gx::g_gxState.pnMtx[5].pos, sizeof(Mat3x4<float>));
    const auto uniforms = gx::record_interpolation_draw(identity, Mat4x4<float>{}, 32,
                                                        {.sourceUniformData = source.data(),
                                                         .uniformSize = source.size(),
                                                         .projectionOffset = 0,
                                                         .positionOffset = kPositionOffset,
                                                         .normalOffset = kNormalOffset,
                                                         .currentMatrix = 0,
                                                         .indexedMatrices = false});
    auto matrices = source_normals(100.f);
    matrices[5][8] = scale;
    return std::pair{uniforms, record_normals(matrices, 32, false)};
  };
  gx::begin_frame_interpolation();
  record(0.f, previous, 2.f);
  gx::finalize_frame_interpolation();
  gx::begin_frame_interpolation();
  const auto [uniforms, normals] = record(4.f, current, 4.f);
  gx::finalize_frame_interpolation();
  ASSERT_NE(normals[0].size, 0u);
  EXPECT_FLOAT_EQ(source_z(normals[0]), 3.f);
  EXPECT_FLOAT_EQ(slot_x(s_uniformCopies.at(uniforms[0].offset), 0), 2.f);
}

TEST_F(FrameInterpolation, PredictSourceNormalsFollowTheExtrapolatedPose) {
  gx::set_frame_interpolation_mode(AURORA_FRAME_INTERPOLATION_PREDICT);
  const gx::FrameInterpolationDrawIdentity identity{0xd181, 0xd282, 0xd383, 0xd484};
  Uniform previous{}, current{};
  gx::begin_frame_interpolation();
  record_palette(identity, 1, {0.f}, previous);
  record_normals(source_normals(1.f), 1, true);
  gx::finalize_frame_interpolation();
  gx::begin_frame_interpolation();
  const auto uniforms = record_palette(identity, 1, {4.f}, current);
  const auto normals = record_normals(source_normals(3.f), 1, true);
  gx::finalize_frame_interpolation();
  ASSERT_NE(normals[0].size, 0u);
  EXPECT_FLOAT_EQ(source_z(normals[0]), 4.f);
  EXPECT_FLOAT_EQ(slot_x(s_uniformCopies.at(uniforms[0].offset), 0), 6.f);
  ASSERT_NE(normals[1].size, 0u);
  EXPECT_FLOAT_EQ(source_z(normals[1]), 3.f);
}

TEST_F(FrameInterpolation, UnsafeReplayDropsPendingSourceNormalWrites) {
  const gx::FrameInterpolationDrawIdentity identity{0xe181, 0xe282, 0xe383, 0xe484};
  Uniform previous{}, current{};
  gx::begin_frame_interpolation();
  record_palette(identity, 1, {0.f}, previous);
  record_normals(source_normals(1.f), 1, true);
  gx::finalize_frame_interpolation();
  gx::begin_frame_interpolation();
  record_palette(identity, 1, {4.f}, current);
  const auto normals = record_normals(source_normals(3.f), 1, true);
  ASSERT_NE(normals[0].size, 0u);
  gx::mark_frame_interpolation_replay_unsafe();
  const auto sentinel = source_normals(99.f);
  std::memcpy(s_storageCopies.at(normals[0].offset).data(), sentinel.data(), sizeof(sentinel));
  gx::finalize_frame_interpolation();
  EXPECT_FALSE(gx::frame_interpolation_replay_safe());
  EXPECT_FLOAT_EQ(source_z(normals[0]), 99.f);
}
