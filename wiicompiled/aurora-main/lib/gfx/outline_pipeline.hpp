#pragma once

#include "../gx/pipeline.hpp"

namespace aurora::gfx::outline {
using gx::PipelineConfig;

inline bool opaque_draw(const PipelineConfig& config) noexcept {
  return config.shaderConfig.lineMode == 0 && config.blendMode == GX_BM_NONE && config.colorUpdate;
}

// Geometry eligibility is separate from fighter ownership, which is recorded on each draw.
inline std::optional<PipelineConfig> pipeline_config(const PipelineConfig& config, bool threeDS = false,
                                                      uint32_t edgeMode = 0, bool flatMaterial = false) {
  const auto& shader = config.shaderConfig;
  if (shader.lineMode != 0 || (!threeDS && shader.attrs[GX_VA_PNMTXIDX].attrType == GX_NONE) ||
      shader.attrs[GX_VA_NRM].attrType == GX_NONE || shader.zTexture != 0 || config.cullMode == GX_CULL_ALL ||
      (!threeDS && (config.blendMode != GX_BM_NONE || !config.depthUpdate || !config.depthCompare)) ||
      !config.colorUpdate) {
    return std::nullopt;
  }
  PipelineConfig hull = config;
  hull.shaderConfig.outlineHull = threeDS ? 2 : 1;
  // A shell is unlit, so Anime, Polygonal or Minimal shading would change nothing in it but its pipeline key, and an Invisible
  // character keeps its outline. Wireframe stays: its shell is drawn as lines like its body.
  if (hull.shaderConfig.shading != static_cast<uint8_t>(gx::ShadingMode::Wireframe))
    hull.shaderConfig.shading = static_cast<uint8_t>(gx::ShadingMode::Normal);
  if (threeDS) {
    // The original edge descriptor owns both depth testing and writes, independently of the body material.
    hull.depthCompare = true;
    hull.depthFunc = GX_LEQUAL;
    hull.depthUpdate = true;
    hull.blendMode = GX_BM_BLEND;
    hull.blendFacSrc = GX_BL_DSTCLR;
    hull.blendFacDst = GX_BL_ZERO;
    if (edgeMode == 1) {
      hull.blendFacSrc = GX_BL_ONE;
      hull.blendFacDst = GX_BL_ONE;
    } else if (edgeMode == 2) {
      hull.blendMode = GX_BM_NONE;
    } else if (edgeMode == 3 || edgeMode == 5) {
      hull.blendFacSrc = GX_BL_SRCALPHA;
      hull.blendFacDst = GX_BL_INVSRCALPHA;
    }
    hull.alphaUpdate = true;
    hull.dstAlpha = UINT32_MAX;
  }
  hull.cullMode = config.cullMode == GX_CULL_FRONT ? GX_CULL_BACK : GX_CULL_FRONT;
  // Mr. Game & Watch (flatMaterial) is all double-sided sheets: a double-sided shell speckles his pale border.
  if (threeDS && config.cullMode == GX_CULL_NONE && !flatMaterial) {
    hull.cullMode = GX_CULL_NONE;
    hull.shaderConfig.doubleSidedHull = 1;
  }
  return hull;
}

} // namespace aurora::gfx::outline
