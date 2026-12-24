#include "outline_state.hpp"
#include "outline_pass.hpp"
#include "outline_shader.hpp"
#include "../gx/shader_expressions.hpp"
#include "../gx/shader_info.hpp"
#include "../gx/gx.hpp"
#include <aurora/outline.h>
#include "../dolphin/gx/__gx.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <mutex>

namespace aurora::gfx::outline {
namespace {
// A draw must never see a stencil outline style before its depth attachment is ready.
std::mutex g_styleMutex;
std::atomic<bool> g_stylePending{false};
OutlineStyle g_requestedStyle{};

void request_style(OutlineStyle style) noexcept {
  std::lock_guard lock(g_styleMutex);
  g_requestedStyle = style;
  g_stylePending.store(true, std::memory_order_release);
}

// Zero width disables either style.
std::atomic<float> g_width{0.0f}; // 0: off
std::atomic<uint32_t> g_hullEpoch{1};
std::atomic<float> g_painterly{1.0f};
std::atomic<bool> g_threeDS{false};
std::atomic<uint32_t> g_profile{0};

} // namespace

bool hulls_on() noexcept { return g_width.load(std::memory_order_relaxed) > 0.0f; }

bool three_ds_on() noexcept { return hulls_on() && g_threeDS.load(std::memory_order_relaxed); }

uint32_t hull_epoch() noexcept { return g_hullEpoch.load(std::memory_order_acquire); }

void set_style(float widthFraction, float painterly) noexcept {
  request_style({widthFraction > 0.0f ? std::clamp(widthFraction, 0.0005f, 0.05f) : 0.0f,
                 std::clamp(painterly, 0.0f, 1.0f), false});
}

void set_3ds_style(float width) noexcept {
  request_style({std::clamp(width, 0.0f, 2.0f), 0.f, true});
}

OutlineStyle current_style() noexcept {
  return {g_width.load(std::memory_order_relaxed), g_painterly.load(std::memory_order_relaxed), three_ds_on()};
}

bool style_change_pending() noexcept { return g_stylePending.load(std::memory_order_acquire); }

void apply_pending_style() noexcept {
  std::lock_guard lock(g_styleMutex);
  if (!g_stylePending.exchange(false, std::memory_order_acq_rel))
    return;
  const bool wasOn = hulls_on();
  const bool wasThreeDS = three_ds_on();
  g_threeDS.store(g_requestedStyle.threeDS, std::memory_order_relaxed);
  g_width.store(g_requestedStyle.width, std::memory_order_relaxed);
  g_painterly.store(g_requestedStyle.painterly, std::memory_order_relaxed);
  if (hulls_on() != wasOn || three_ds_on() != wasThreeDS)
    g_hullEpoch.fetch_add(1, std::memory_order_acq_rel);
}

uint32_t profile_index() noexcept { return g_profile.load(std::memory_order_relaxed); }

void set_3ds_profile(uint32_t profile) noexcept {
  profile = std::min<uint32_t>(profile, EdgeProfiles.size() - 1);
  if (g_profile.exchange(profile, std::memory_order_relaxed) != profile)
    g_hullEpoch.fetch_add(1, std::memory_order_acq_rel);
}

void render_hull(const gx::DrawData& data, const PassContext& ctx, gx::DrawEncodeState& state, bool requireReady,
                 const Range* uniformOverride) {
  // The draw's shell pipeline was picked when the draw was recorded on the GX thread, and the frame worker encodes it
  // later (an interpolated frame several times). The options menu can change the outlines in between: from THICKEST
  // its right arrow turns them OFF. Draw the shell by the kind it was recorded as: a 3DS shell drawn without its vertex
  // textures bound sends null descriptors, which NVIDIA's Vulkan driver crashes on (nvoglv64 read at 0xF0). And skip
  // a shell recorded for the other setting than the frame is encoded with (ctx.outlineStyle, sealed with the frame).
  const bool threeDS = data.outline.threeDS;
  if (threeDS != ctx.outlineStyle.threeDS)
    return;
  // Slot 1 in both shader stages: width/swell/depth/brightness, tint, shape, then zoom response.
  const float uniforms[16]{
      ctx.outlineStyle.width,
      ctx.outlineStyle.painterly,
      5.0f,
      0.3f,
      0.62f,
      0.36f,
      0.28f,
      0.3f, // warm tint and its share of the model's colour
      1.4f,
      0.15f,
      0.7f,
      0.5f, // saturation, noise scale, swell, zoom exponent
      60.0f,
      2.0f,
      0.0f,
      0.0f, // reference view height, ink power, padding
  };
  if (threeDS) {
    const auto& profile = EdgeProfiles[data.outline.profile];
    std::array<float, 20> edgeUniforms{ctx.outlineStyle.width,
                                       data.outline.distance,
                                       float(data.outline.normals.offset),
                                       float(data.outline.normals.size),
                                       profile.distance[0],
                                       profile.distance[1],
                                       profile.distance[2],
                                       profile.distance[3],
                                       0.f,
                                       0.f,
                                       0.f,
                                       0.f,
                                       float(profile.mode),
                                       0.f,
                                       0.f,
                                       0.f,
                                       data.outline.depthScale[0],
                                       data.outline.depthScale[1],
                                       data.outline.depthScale[2],
                                       data.outline.depthScale[3]};
    Range sourceNormals = data.outline.worldNormals;
    if (uniformOverride) {
      for (size_t sample = 0; sample < data.interpolatedUniformRanges.size(); ++sample) {
        if (uniformOverride == &data.interpolatedUniformRanges[sample] &&
            data.outline.interpolatedNormals[sample].size != 0) {
          sourceNormals = data.outline.interpolatedNormals[sample];
          break;
        }
      }
    }
    edgeUniforms[13] = float(sourceNormals.offset);
    edgeUniforms[14] = float(data.outline.worldValid);
    edgeUniforms[15] = data.outline.flatMaterial ? 0.f : 1.f;
    // Runtime color constants are truncated to RGBA8 before the PICA combiner sees them.
    for (unsigned i = 0; i < 4; ++i)
      edgeUniforms[8 + i] = std::trunc(profile.color[i] * 255.f) / 255.f;
    if (data.outline.flatMaterial) {
      edgeUniforms[12] = 2.f;
      for (unsigned i = 0; i < 4; ++i)
        edgeUniforms[8 + i] = 1.f;
    }
    // Native GetOutlineWidth(team=true) selects param+0x14 independently of Normal/Thin.
    if (data.outline.teamBattle)
      edgeUniforms[0] = 1.25f;
    if (data.outline.metal) {
      // Original FighterEntry metal edge-color state imposes a per-model floor of 1.
      // Off still bypasses this pass entirely; wider user settings remain wider.
      edgeUniforms[0] = std::max(edgeUniforms[0], 1.f);
      edgeUniforms[8] = edgeUniforms[9] = edgeUniforms[10] = 15.f / 255.f;
      edgeUniforms[11] = 220.f / 255.f;
      edgeUniforms[12] = 5.f;
    }
    SDL_PushGPUVertexUniformData(ctx.cmd, 1, edgeUniforms.data(), sizeof(edgeUniforms));
    SDL_PushGPUFragmentUniformData(ctx.cmd, 1, edgeUniforms.data(), sizeof(edgeUniforms));
  } else {
    SDL_PushGPUVertexUniformData(ctx.cmd, 1, uniforms, sizeof(uniforms));
    SDL_PushGPUFragmentUniformData(ctx.cmd, 1, uniforms, sizeof(uniforms));
  }
  gx::DrawData hull = data;
  hull.pipeline = data.hullPipeline;
  hull.hullPipeline = 0;
  if (threeDS) {
    if (!bind_pipeline(hull.pipeline, ctx, state.currentPipeline, requireReady))
      return;
    // The 3DS shell's vertex shader declares every texture slot. A draw that samples no texture (Game & Watch) has no
    // bind group, and Vulkan's vertex slots start each render pass empty: an unbound slot is a null descriptor, which
    // NVIDIA's driver crashes on (nvoglv64 read at 0xF0). The empty textures fill those slots, as for the fragment stage.
    const auto& textures = data.bindGroups.resolvedTextureBindGroup != nullptr
                               ? *data.bindGroups.resolvedTextureBindGroup
                               : *gx::g_emptyTextureBindings;
    SDL_BindGPUVertexSamplers(ctx.pass, 0, textures.raw.data(), textures.count);
  }
  gx::render(hull, ctx, state, requireReady, uniformOverride);
}
} // namespace aurora::gfx::outline

void GXSetOutlineModel(BOOL character, u8 pass, f32 distance, BOOL metal, BOOL flatMaterial, BOOL teamBattle) {
  GX_WRITE_AURORA(GX_LOAD_AURORA_OUTLINE_CHARACTER);
  GX_WRITE_U8((character != FALSE) | ((pass & 3u) << 1) | ((metal != FALSE) << 3) | ((flatMaterial != FALSE) << 4) |
              ((teamBattle != FALSE) << 5));
  GX_WRITE_F32(distance);
}

void GXSetOutlineDepthScale(f32 axisX, f32 axisY, f32 axisZ, f32 scale) {
  GX_WRITE_AURORA(GX_LOAD_AURORA_OUTLINE_DEPTH_SCALE);
  GX_WRITE_F32(axisX);
  GX_WRITE_F32(axisY);
  GX_WRITE_F32(axisZ);
  GX_WRITE_F32(scale);
}

void GXSetOutlineWorldNormals(const f32* matrices, const u8* valid, u32 count, const void* positionArray) {
  CHECK(count <= 8192 && (count == 0 || (matrices && valid)), "invalid outline world palette");
  GX_WRITE_AURORA(GX_LOAD_AURORA_OUTLINE_WORLD_NORMALS);
  GX_WRITE_U64(reinterpret_cast<uintptr_t>(positionArray));
  GX_WRITE_U32(count);
  for (u32 i = 0; i < count; ++i) {
    GX_WRITE_U8(valid[i]);
    for (u32 j = 0; j < 9; ++j)
      GX_WRITE_F32(matrices[i * 9 + j]);
  }
}

void aurora_set_outline_3ds_style(float width) {
  aurora::gfx::outline::set_3ds_style(width);
}
void aurora_set_outline_3ds_profile(uint32_t profile) {
  aurora::gfx::outline::set_3ds_profile(profile);
}
uint32_t aurora_get_outline_3ds_profile_count() {
  return aurora::gfx::outline::EdgeProfiles.size();
}
const char* aurora_get_outline_3ds_profile_name(uint32_t profile) {
  return aurora::gfx::outline::EdgeProfiles[std::min<uint32_t>(profile, aurora::gfx::outline::EdgeProfiles.size() - 1)]
      .name;
}

namespace aurora::gfx::outline {
using namespace aurora::gx;
using namespace std::string_view_literals;

static bool edge_flash_stage(const TevStage& stage) {
  const auto& p = stage.colorPass;
  return p.a == GX_CC_CPREV && p.b == GX_CC_C2 && p.c == GX_CC_KONST && p.d == GX_CC_ZERO &&
         stage.kcSel == GX_TEV_KCSEL_K0 && stage.colorOp.op == GX_TEV_ADD && stage.colorOp.bias == GX_TB_ZERO &&
         stage.colorOp.scale == GX_CS_SCALE_1 && stage.colorOp.outReg == GX_TEVPREV && stage.colorOp.clamp;
}

static bool edge_rim_stage(const TevStage& stage) {
  const auto& p = stage.colorPass;
  return p.a == GX_CC_ZERO && p.b == GX_CC_KONST && p.c == GX_CC_RASA && p.d == GX_CC_CPREV &&
         stage.kcSel == GX_TEV_KCSEL_K1 && stage.colorOp.op == GX_TEV_ADD && stage.colorOp.bias == GX_TB_ZERO &&
         stage.colorOp.scale == GX_CS_SCALE_1 && stage.colorOp.outReg == GX_TEVPREV;
}

// Reconstruct diffuse color at vertices using the material's integer TEV operations. View-dependent lighting,
// reflections and runtime color overlays are not baked into the stored edge color.
static std::string edge_diffuse_bake(const ShaderConfig& config, const ShaderInfo& info) {
  static constexpr std::array names{"prev"sv, "tevreg0"sv, "tevreg1"sv, "tevreg2"sv};
  std::string code = "\n    {";
  std::array<bool, 4> rgbUnknown{}, alphaUnknown{};
  auto rgbWritten = info.loadsTevRegRgb;
  const auto loads = info.loadsTevRegRgb | info.loadsTevRegAlpha;
  for (u32 i = 0; i < 4; ++i) {
    const auto value = loads.test(i) ? (i == 0 ? "ubuf.tevprev" : fmt::format("ubuf.tevreg{}", i - 1)) : "vec4(0.0)";
    code += fmt::format("\n      vec4 {} = {};", names[i], value);
  }
  for (u32 i = 0; i < info.sampledColorChannels.size(); ++i) {
    if (!info.sampledColorChannels.test(i))
      continue;
    const auto& c = config.colorChannels[i];
    const auto& a = config.colorChannels[i + GX_ALPHA0];
    const auto rgb = c.matSrc == GX_SRC_VTX ? vertex_color_attr(config, i) : fmt::format("ubuf.cc{}_mat", i);
    const auto alpha = a.matSrc == GX_SRC_VTX ? vertex_color_attr(config, i) : fmt::format("ubuf.cc{}a_mat", i);
    code += fmt::format("\n      vec4 rast{} = round_even(vec4({}.rgb, {}.a) * 255.0) / 255.0;", i, rgb, alpha);
  }
  const auto colorReg = [](GXTevColorArg arg) -> int { return arg <= GX_CC_A2 ? int(arg) / 2 : -1; };
  const auto alphaReg = [](GXTevAlphaArg arg) -> int { return arg <= GX_CA_A2 ? int(arg) : -1; };
  const auto unknownColor = [&](GXTevColorArg arg) {
    const int reg = colorReg(arg);
    return reg >= 0 && ((int(arg) & 1) ? alphaUnknown[reg] : rgbUnknown[reg]);
  };
  bool composed = false;
  for (u32 i = 0; i < config.tevStageCount; ++i) {
    const auto& stage = config.tevStages[i];
    const bool trailingFlash = i + 1 == config.tevStageCount && edge_flash_stage(stage);
    const bool trailingRim =
        edge_rim_stage(stage) &&
        (i + 1 == config.tevStageCount || (i + 2 == config.tevStageCount && edge_flash_stage(config.tevStages[i + 1])));
    if (trailingFlash || trailingRim)
      continue;
    const auto dep = tev_stage_texture_dependency(config, i);
    const bool usesTexture = dep.combinerUsesTexture;
    bool uvTexture = false;
    if (usesTexture && dep.canSampleTexture) {
      const auto& tcg = config.tcgs[dep.texCoordId];
      uvTexture = tcg.src >= GX_TG_TEX0 && tcg.src <= GX_TG_TEX7;
      if (uvTexture) {
        const auto uv =
            tcg.type == GX_TG_MTX3x4
                ? fmt::format("vout.tex{0}_uvw.xy / sel(1.0, vout.tex{0}_uvw.z, abs(vout.tex{0}_uvw.z) > 1e-6)",
                              dep.texCoordId)
                : fmt::format("vout.tex{}_uv", dep.texCoordId);
        code += fmt::format(
            "\n      vec4 sampled{0} = SAMPLE_LEVEL(tex{1}, ({2}) * ubuf.texcoord{3}_scale.xy / "
            "ubuf.tex{1}_size_bias.xy, 0.0);",
            i, dep.texMapId, uv, dep.texCoordId);
      }
    }
    const auto& p = stage.colorPass;
    const auto& a = stage.alphaPass;
    const auto rasterUnknown = [&](GXTevColorChan component) {
      if (stage.channelId == GX_COLOR_ZERO || stage.channelId == GX_COLOR_NULL)
        return false;
      if (is_alpha_bump_channel(stage.channelId))
        return true;
      const auto channel = color_channel(stage.channelId) + (component == GX_CH_ALPHA ? GX_ALPHA0 : 0);
      const auto& raster = config.colorChannels[channel];
      return raster.lightingEnabled && raster.attnFn == GX_AF_SPEC;
    };
    const auto& rasterSwap = config.tevSwapTable[stage.tevSwapRas];
    const auto badColor = [&](GXTevColorArg arg) {
      if (arg == GX_CC_TEXC || arg == GX_CC_TEXA)
        return dep.canSampleTexture && !uvTexture;
      if (arg == GX_CC_RASC)
        return rasterUnknown(rasterSwap.red) || rasterUnknown(rasterSwap.green) || rasterUnknown(rasterSwap.blue);
      if (arg == GX_CC_RASA)
        return rasterUnknown(rasterSwap.alpha);
      return unknownColor(arg);
    };
    const auto badAlpha = [&](GXTevAlphaArg arg) {
      if (arg == GX_CA_TEXA)
        return dep.canSampleTexture && !uvTexture;
      if (arg == GX_CA_RASA)
        return rasterUnknown(rasterSwap.alpha);
      const int reg = alphaReg(arg);
      return reg >= 0 && alphaUnknown[reg];
    };
    // Analyze the operands that can affect the result. A dead reflection/specular
    // operand must not discard an otherwise static diffuse operation (including its gain).
    auto colorArgs = std::array{p.a, p.b, p.c, p.d};
    if (stage.colorOp.op == GX_TEV_ADD || stage.colorOp.op == GX_TEV_SUB) {
      if (p.a == p.b)
        colorArgs[2] = GX_CC_ZERO;
      if (colorArgs[2] == GX_CC_ZERO)
        colorArgs[1] = GX_CC_ZERO;
      else if (colorArgs[2] == GX_CC_ONE)
        colorArgs[0] = GX_CC_ZERO;
    } else if (p.c == GX_CC_ZERO) {
      colorArgs[0] = colorArgs[1] = GX_CC_ZERO;
    }
    // An additive reflection in D does not invalidate the static A/B/C blend.
    // Retain that entire diffuse operation, including bias, gain and clamp,
    // rather than falling back to a single register from it.
    if (stage.colorOp.op == GX_TEV_ADD && (colorArgs[0] != GX_CC_ZERO || colorArgs[1] != GX_CC_ZERO) &&
        badColor(colorArgs[3]) && !badColor(colorArgs[0]) && !badColor(colorArgs[1]) && !badColor(colorArgs[2]))
      colorArgs[3] = GX_CC_ZERO;
    auto alphaArgs = std::array{a.a, a.b, a.c, a.d};
    auto alphaColorArgs = std::array{p.a, p.b};
    if (stage.alphaOp.op == GX_TEV_ADD || stage.alphaOp.op == GX_TEV_SUB) {
      if (a.a == a.b)
        alphaArgs[2] = GX_CA_ZERO;
      if (alphaArgs[2] == GX_CA_ZERO)
        alphaArgs[1] = GX_CA_ZERO;
    } else if (a.c == GX_CA_ZERO) {
      alphaArgs[0] = alphaArgs[1] = GX_CA_ZERO;
      alphaColorArgs[0] = alphaColorArgs[1] = GX_CC_ZERO;
    }
    const bool badRgb = std::any_of(colorArgs.begin(), colorArgs.end(), badColor);
    const bool badA =
        badAlpha(alphaArgs[2]) || badAlpha(alphaArgs[3]) ||
        (alpha_compare_uses_color_inputs(stage.alphaOp.op) ? badColor(alphaColorArgs[0]) || badColor(alphaColorArgs[1])
                                                           : badAlpha(alphaArgs[0]) || badAlpha(alphaArgs[1]));
    const u32 out = stage.colorOp.outReg;
    const u32 outA = stage.alphaOp.outReg;
    if (!badA && alpha_compare_uses_color_inputs(stage.alphaOp.op))
      code += fmt::format("\n      vec3 edge_a{0} = {1};\n      vec3 edge_b{0} = {2};", i,
                          color_arg_reg(alphaColorArgs[0], i, config, stage),
                          color_arg_reg(alphaColorArgs[1], i, config, stage));
    if (badRgb) {
      // A masked reflection leaves its diffuse operand intact, even when it came through a TEV register.
      std::string diffuse;
      for (const auto arg : {colorArgs[0], colorArgs[1], colorArgs[3]}) {
        const int reg = colorReg(arg);
        if ((int(arg) & 1) || reg < 0 || !rgbWritten.test(reg) || badColor(arg))
          continue;
        if (diffuse.empty() || u32(reg) == out)
          diffuse = color_arg_reg(arg, i, config, stage);
        if (u32(reg) == out)
          break;
      }
      if (diffuse.empty() && uvTexture &&
          (colorArgs[0] == GX_CC_TEXC || colorArgs[1] == GX_CC_TEXC || colorArgs[3] == GX_CC_TEXC))
        diffuse = color_arg_reg(GX_CC_TEXC, i, config, stage);
      rgbUnknown[out] = diffuse.empty();
      if (!diffuse.empty()) {
        code += fmt::format("\n      {}.rgb = {};", names[out], diffuse);
        rgbWritten.set(out);
        composed = true;
      }
    } else {
      const auto colorA = color_arg_reg(colorArgs[0], i, config, stage);
      const auto colorB = color_arg_reg(colorArgs[1], i, config, stage);
      code += fmt::format("\n      {}.rgb = {};", names[out],
                          tev_color_op(stage.colorOp.op, stage.colorOp.bias, stage.colorOp.scale, stage.colorOp.clamp,
                                       colorA, colorB, color_arg_reg(colorArgs[2], i, config, stage),
                                       color_arg_reg(colorArgs[3], i, config, stage)));
      rgbUnknown[out] = false;
      rgbWritten.set(out);
      composed = true;
    }
    if (badA) {
      alphaUnknown[outA] = true;
    } else {
      const auto colorA = alpha_compare_uses_color_inputs(stage.alphaOp.op) ? fmt::format("edge_a{}", i) : "vec3(0.0)";
      const auto colorB = alpha_compare_uses_color_inputs(stage.alphaOp.op) ? fmt::format("edge_b{}", i) : "vec3(0.0)";
      code += fmt::format("\n      {}.a = {};", names[outA],
                          tev_alpha_op(stage.alphaOp.op, stage.alphaOp.bias, stage.alphaOp.scale, stage.alphaOp.clamp,
                                       alpha_arg_reg(alphaArgs[0], i, config, stage),
                                       alpha_arg_reg(alphaArgs[1], i, config, stage),
                                       alpha_arg_reg(alphaArgs[2], i, config, stage),
                                       alpha_arg_reg(alphaArgs[3], i, config, stage), colorA, colorB));
      alphaUnknown[outA] = false;
    }
  }
  const u32 finalReg = config.tevStages[config.tevStageCount - 1].colorOp.outReg;
  if (!composed || rgbUnknown[finalReg] || !rgbWritten.test(finalReg))
    return {};
  code += fmt::format(
      "\n      vout.edge_color = vec4(clamp(tev_overflow_vec3f({}.rgb), vec3(0.0), vec3(1.0)), 1.0);\n    }}",
      names[finalReg]);
  return code;
}


std::string build_geometry(bool doubleSided) {
  std::string code;

    // Recovered distance profile, normalized to the 3DS's 240-line viewport. The push is in view units, sized so
    // that the perspective divide by the model's distance leaves a share of the picture's height. An orthographic
    // projection (GX's w row 0 0 0 1) divides by nothing: Brawl draws an off-screen fighter's bubble that way, from 50
    // units, and the distance in the push made the shell over half the bubble's height (bug report #924). There the
    // push leaves the distance out, for the same share of the picture.
    code +=
        "\n    bool edge_ortho = abs(ubuf.proj[3].z) < 1e-6;"
        "\n    float edge_dist = max(hull.params.y, 0.0);"
        "\n    float edge_t = clamp((edge_dist - hull.edge_range.x) / max(hull.edge_range.z - hull.edge_range.x, "
        "1e-6), 0.0, 1.0);"
        "\n    float edge_size = mix(hull.edge_range.y, hull.edge_range.w, edge_t);"
        "\n    float edge_push = hull.params.x * edge_size * (edge_ortho ? 1.0 : edge_dist) / "
        "(120.0 * max(abs(ubuf.proj[1].y), 1e-6));"
        "\n    vec3 edge_source = trunc(clamp(in_nrm, vec3(-1.0), vec3(1.0)) * 127.0) / 127.0;"
        "\n    if (hull.params.w > 0.0) edge_source = raw_fetch_f32_3(BUFSEL(abuf), uint(hull.params.z) + vidx * 12u, "
        "true);"
        "\n    vec3 edge_raw = vec4(edge_source, 0.0) * ubuf.postex_mtx[in_pnmtxidx];"
        "\n    float edge_z = dot(edge_raw, hull.depth_axis.xyz);"
        "\n    float edge_scale = hull.depth_axis.w < 0.0 ? min(hull.depth_axis.w, -1e-6) : max(hull.depth_axis.w, "
        "1e-6);"
        "\n    vec3 edge_unflattened = edge_raw + hull.depth_axis.xyz * (edge_z * (1.0 / edge_scale - 1.0));"
        "\n    if ((uint(hull.control.z) & (1u << in_pnmtxidx)) != 0u) {"
        "\n      uint world_base = uint(hull.control.y) + in_pnmtxidx * 36u;"
        "\n      edge_unflattened = vec3(dot(raw_fetch_f32_3(BUFSEL(abuf), world_base, true), edge_source),"
        "\n                              dot(raw_fetch_f32_3(BUFSEL(abuf), world_base + 12u, true), edge_source),"
        "\n                              dot(raw_fetch_f32_3(BUFSEL(abuf), world_base + 24u, true), edge_source));"
        "\n    }"
        "\n    vec3 edge_nrm = edge_raw * inversesqrt(dot(edge_unflattened, edge_unflattened) + 0.00390625);";
  if (doubleSided) {
    // A sheet seen from its front: push its shell back, away from the camera, as its other side would be.
    code += "\n    if (dot(edge_raw, mv_pos) < 0.0) edge_nrm = -edge_nrm;";
  }
  code +=
        "\n    out_pos = vec4(mv_pos + edge_nrm * edge_push, 1.0) * ubuf.proj;"
        "\n    out_pos.xy += out_pos.w * gx_pixel_center_correction;";
    const float depthSign = UseReversedZ ? 1.0f : -1.0f;
    code += fmt::format(
        "\n    float edge_bias = edge_dist <= 1.0 ? 0.125 : (edge_dist <= 70.0 ? 0.11 : (edge_dist <= 200.0 ? 0.05 : "
        "0.03));"
        "\n    float edge_near = abs(ubuf.proj[2].w) / max(abs(ubuf.proj[2].z + {}), 1e-6);"
        // Perspective: the shell's depth goes back by edge_bias / 12 of its distance once divided by w. Orthographic
        // has no divide: the same view-space distance through the projection's depth scale.
        "\n    if (edge_ortho) edge_near = edge_dist * abs(ubuf.proj[2].z);"
        "\n    out_pos.z += {} * edge_bias * edge_near / 12.0 * hull.control.w;",
        UseReversedZ ? "1.0" : "0.0", depthSign);
  return code;
}

ShaderCode build_material(const ShaderConfig& config, const ShaderInfo& info) {
  ShaderCode code;

    // Compute vertex edge colors independently of body TEV, fog and alpha testing.
    const auto bake = edge_diffuse_bake(config, info);
    if (!bake.empty()) {
      code.vertex += bake;
    } else {
      const bool vertexRaster = info.sampledColorChannels.test(0) && config.colorChannels[0].matSrc == GX_SRC_VTX &&
                                config.attrs[GX_VA_CLR0].attrType != GX_NONE;
      code.vertex +=
          fmt::format("\n    vout.edge_color = {};", vertexRaster ? vtx_attr(config, GX_VA_CLR0) : "vec4(1.0)");
      float diffuseGain = 1.f;
      for (u32 i = 0; i < config.tevStageCount; ++i) {
        const auto& stage = config.tevStages[i];
        const auto& pass = stage.colorPass;
        const auto diffuse = [](auto arg) { return arg == GX_CC_TEXC || arg == GX_CC_CPREV; };
        const bool multiplyRaster =
            pass.a == GX_CC_ZERO && pass.d == GX_CC_ZERO &&
            ((diffuse(pass.b) && pass.c == GX_CC_RASC) || (pass.b == GX_CC_RASC && diffuse(pass.c)));
        if (vertexRaster && multiplyRaster && stage.channelId == GX_COLOR0A0 && stage.colorOp.op == GX_TEV_ADD &&
            stage.colorOp.bias == GX_TB_ZERO) {
          switch (stage.colorOp.scale) {
          case GX_CS_SCALE_2:
            diffuseGain = 2.f;
            break;
          case GX_CS_SCALE_4:
            diffuseGain = 4.f;
            break;
          case GX_CS_DIVIDE_2:
            diffuseGain = .5f;
            break;
          default:
            break;
          }
          break;
        }
      }
      for (u32 i = 0; i < config.tevStageCount; ++i) {
        const auto dep = tev_stage_texture_dependency(config, i);
        const auto& pass = config.tevStages[i].colorPass;
        const bool colorTexture =
            pass.a == GX_CC_TEXC || pass.b == GX_CC_TEXC || pass.c == GX_CC_TEXC || pass.d == GX_CC_TEXC;
        if (!dep.canSampleTexture || !colorTexture || !info.sampledTextures.test(dep.texMapId))
          continue;
        const auto& tcg = config.tcgs[dep.texCoordId];
        if (tcg.src < GX_TG_TEX0 || tcg.src > GX_TG_TEX7)
          continue;
        const auto uv =
            tcg.type == GX_TG_MTX3x4
                ? fmt::format("vout.tex{0}_uvw.xy / sel(1.0, vout.tex{0}_uvw.z, abs(vout.tex{0}_uvw.z) > 1e-6)",
                              dep.texCoordId)
                : fmt::format("vout.tex{}_uv", dep.texCoordId);
        code.vertex += fmt::format(
            "\n    vec2 edge_uv = ({}) * ubuf.texcoord{}_scale.xy / ubuf.tex{}_size_bias.xy;"
            "\n    vout.edge_color *= SAMPLE_LEVEL(tex{}, edge_uv, 0.0);",
            uv, dep.texCoordId, dep.texMapId, dep.texMapId);
        break;
      }
      // Fighter vertex AO is compensated by the diffuse TEV scale (usually x4), before the color bake.
      code.vertex += fmt::format(
          "\n    vout.edge_color = round_even(clamp(vout.edge_color * {:.1f}, vec4(0.0), vec4(1.0)) * 255.0) / 255.0;",
          diffuseGain);
      code.vertex += "\n    vout.edge_color.a = 1.0;";
    }
    // Global modes 2/4 retain the stage multiplier. Only the original per-material
    // mode override replaces that multiplier with white; mode alone does not.
    code.fragment =
        "\n    uint edge_mode = uint(hull.control.x);"
        "\n    if (edge_mode == 3u || edge_mode == 5u) out_color = hull.edge_offset;"
        "\n    else out_color = vin.edge_color * hull.edge_offset;";
    code.fragment +=
        "\n    if (edge_mode == 0u || edge_mode == 4u) {"
        "\n      float edge_neutral = min(out_color.r, min(out_color.g, out_color.b));"
        "\n      out_color.rgb *= min(1.0, 0.75 / max(edge_neutral, 1e-6));"
        "\n    }";
    // Brawl's trailing ColorFlash stage supplies the equivalent of the 3DS hit-tint combiner.
    const auto& flash = config.tevStages[config.tevStageCount - 1];
    if (edge_flash_stage(flash) && info.loadsTevRegRgb.test(3) && info.sampledKColors.test(0)) {
      code.fragment +=
          "\n    float edge_tint = clamp(ubuf.kcolor0.r, 0.0, 1.0);"
          "\n    out_color = vec4(mix(out_color.rgb, ubuf.tevreg2.rgb, edge_tint), mix(out_color.a, 1.0, edge_tint));";
    }
    // Opaque edge mode replaces framebuffer alpha with zero, including during a hit flash.
    code.fragment += "\n    if (edge_mode == 2u) out_color.a = 0.0;";
  return code;
}
} // namespace aurora::gfx::outline

namespace aurora::gfx::outline {
PassEncoder::PassEncoder(const PassContext& context, gx::DrawEncodeState& state,
                         std::shared_ptr<Continuation> saved, bool ready, bool keep, StagingSizes sizes)
: ctx(context), encodeState(state), continuation(std::move(saved)), requireReady(ready), retain(keep),
  stagingSizes(sizes), storageBuffers{g_vertexBuffer->handle, g_storageBuffer->handle},
  viewport{0.f, 0.f, float(ctx.targetWidth), float(ctx.targetHeight), 0.f, 1.f},
  scissor{0, 0, int(ctx.targetWidth), int(ctx.targetHeight)} {
  SDL_SetGPUStencilReference(ctx.pass, 100);
}

void PassEncoder::BeforeDraw(const gx::DrawData* draw, const Range* uniforms) {
  if (!draw || !draw->outline.opaque)
    Flush();
  if (draw && draw->hullPipeline != 0 && pipeline_would_bind(draw->pipeline, requireReady))
    hulls.push_back({draw, uniforms, viewport, scissor});
}

void PassEncoder::Flush() {
  const bool retained = continuation && !continuation->batches.empty();
  if (retained) {
    for (auto& batch : continuation->batches) {
      const std::array buffers{batch.vertices->handle, batch.storage->handle};
      SDL_BindGPUVertexStorageBuffers(ctx.pass, 0, buffers.data(), buffers.size());
      const SDL_GPUBufferBinding indices{batch.indices->handle, 0};
      SDL_BindGPUIndexBuffer(ctx.pass, &indices, SDL_GPU_INDEXELEMENTSIZE_16BIT);
      encodeState = {};
      encodeState.indexBufferBound = true;
      for (auto& saved : batch.draws) {
        SDL_SetGPUViewport(ctx.pass, &saved.viewport);
        SDL_SetGPUScissor(ctx.pass, &saved.scissor);
        auto savedCtx = ctx;
        savedCtx.uniforms = saved.uniforms.data();
        saved.draw.bindGroups.resolvedTextureBindGroup = &saved.textures;
        outline::render_hull(saved.draw, savedCtx, encodeState, true, nullptr);
      }
    }
    continuation->batches.clear();
    SDL_BindGPUVertexStorageBuffers(ctx.pass, 0, storageBuffers.data(), storageBuffers.size());
    const SDL_GPUBufferBinding indices{g_indexBuffer->handle, 0};
    SDL_BindGPUIndexBuffer(ctx.pass, &indices, SDL_GPU_INDEXELEMENTSIZE_16BIT);
    encodeState = {};
    encodeState.indexBufferBound = true;
  }
  for (const auto& hull : hulls) {
    SDL_SetGPUViewport(ctx.pass, &hull.viewport);
    SDL_SetGPUScissor(ctx.pass, &hull.scissor);
    outline::render_hull(*hull.draw, ctx, encodeState, requireReady, hull.uniforms);
  }
  if (!hulls.empty() || retained) {
    SDL_SetGPUViewport(ctx.pass, &viewport);
    SDL_SetGPUScissor(ctx.pass, &scissor);
    hulls.clear();
  }
}

void PassEncoder::Finish() {
  const auto& emptyTextures = *gx::g_emptyTextureBindings;
  if (retain) {
    if (!hulls.empty()) {
      auto& batch = continuation->batches.emplace_back();
      batch.sizes = stagingSizes;
      batch.vertices =
          gpu::create_buffer(SDL_GPU_BUFFERUSAGE_GRAPHICS_STORAGE_READ,
                             static_cast<uint32_t>(std::max<uint64_t>(batch.sizes[0], 4)), "Outline vertices");
      batch.indices = gpu::create_buffer(
          SDL_GPU_BUFFERUSAGE_INDEX, static_cast<uint32_t>(std::max<uint64_t>(batch.sizes[2], 4)), "Outline indices");
      batch.storage =
          gpu::create_buffer(SDL_GPU_BUFFERUSAGE_GRAPHICS_STORAGE_READ,
                             static_cast<uint32_t>(std::max<uint64_t>(batch.sizes[3], 4)), "Outline attributes");
      for (const auto& hull : hulls) {
        auto& saved = batch.draws.emplace_back();
        saved.draw = *hull.draw;
        const auto range = hull.uniforms ? *hull.uniforms : hull.draw->uniformRange;
        const auto* data = static_cast<const uint8_t*>(ctx.uniform(range));
        saved.uniforms.assign(data, data + range.size);
        saved.draw.uniformRange = {0, range.size};
        saved.textures = hull.draw->bindGroups.resolvedTextureBindGroup
                             ? *hull.draw->bindGroups.resolvedTextureBindGroup
                             : emptyTextures;
        saved.viewport = hull.viewport;
        saved.scissor = hull.scissor;
      }
    }
  } else {
    Flush();
  }
}

void Continuation::CopyBuffers(gpu::Encoder& cmd) {
  for (auto& batch : batches) {
    if (batch.copied)
      continue;
    const std::array sources{g_vertexBuffer, g_indexBuffer, g_storageBuffer};
    const std::array destinations{batch.vertices, batch.indices, batch.storage};
    const std::array sizes{batch.sizes[0], batch.sizes[2], batch.sizes[3]};
    auto* copyPass = cmd.copy_pass();
    for (size_t j = 0; j < sources.size(); ++j)
      if (sizes[j]) {
        const SDL_GPUBufferLocation src{sources[j]->handle, 0}, dst{destinations[j]->handle, 0};
        SDL_CopyGPUBufferToBuffer(copyPass, &src, &dst, static_cast<uint32_t>(sizes[j]), false);
      }
    batch.copied = true;
  }
}
} // namespace aurora::gfx::outline
