#include "common.hpp"

#include "../internal.hpp"
#include "../gpu/gpu.hpp"
#include "aurora/aurora.h"
#include "texture.hpp"
#include "texture_convert.hpp"
#include "../gx/gx_fmt.hpp"

#include <algorithm>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <utility>

#include <fmt/format.h>
#include <aurora/profiling.hpp>

namespace aurora::gfx {

namespace {
Module Log("aurora::gfx");

constexpr u32 div_ceil(u32 value, u32 divisor) noexcept { return (value + divisor - 1) / divisor; }

uint32_t clamp_mip_count(uint32_t width, uint32_t height, uint32_t mips, const char* label) noexcept {
  const uint32_t maxMips = max_texture_mip_count(width, height);
  const uint32_t safeMips = std::clamp(mips, 1u, maxMips);
  if (safeMips != mips) {
    Log.warn("{}: clamping mip count {} to {} for {}x{} texture", label, mips, safeMips, width, height);
  }
  return safeMips;
}

Extent3D physical_size(Extent3D size, TextureFormatInfo info) {
  const uint32_t width = ((size.width + info.blockWidth - 1) / info.blockWidth) * info.blockWidth;
  const uint32_t height = ((size.height + info.blockHeight - 1) / info.blockHeight) * info.blockHeight;
  return {.width = width, .height = height, .depthOrArrayLayers = size.depthOrArrayLayers};
}
} // namespace

TextureFormatInfo format_info(SDL_GPUTextureFormat format) noexcept {
  switch (format) {
    DEFAULT_FATAL("unimplemented texture format {}", static_cast<int>(format));
  case SDL_GPU_TEXTUREFORMAT_R8_UNORM:
    return {1, 1, 1, false};
  case SDL_GPU_TEXTUREFORMAT_R8G8_UNORM:
  case SDL_GPU_TEXTUREFORMAT_R16_INT:
    return {1, 1, 2, false};
  case SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM:
  case SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM:
  case SDL_GPU_TEXTUREFORMAT_R32_FLOAT:
    return {1, 1, 4, false};
  case SDL_GPU_TEXTUREFORMAT_BC1_RGBA_UNORM:
    return {4, 4, 8, true};
  case SDL_GPU_TEXTUREFORMAT_BC3_RGBA_UNORM:
  case SDL_GPU_TEXTUREFORMAT_BC5_RG_UNORM:
  case SDL_GPU_TEXTUREFORMAT_BC7_RGBA_UNORM:
    return {4, 4, 16, true};
  }
}

uint64_t calc_texture_size(SDL_GPUTextureFormat format, u32 width, u32 height, u32 mips) noexcept {
  const auto info = format_info(format);
  uint64_t total = 0;
  for (uint32_t mip = 0; mip < mips; ++mip) {
    const uint32_t mipWidth = std::max(width >> mip, 1u);
    const uint32_t mipHeight = std::max(height >> mip, 1u);
    const uint64_t widthBlocks = div_ceil(mipWidth, info.blockWidth);
    const uint64_t heightBlocks = div_ceil(mipHeight, info.blockHeight);
    const uint64_t mipBytes = widthBlocks * heightBlocks * info.blockSize;
    total += mipBytes;
  }
  return total;
}

// Reads a static RGBA8 texture's top level back from the GPU and logs how many pixels have alpha (AURORA_READBACK_TEX).
void debug_readback(const TextureRef& ref, const char* tag, size_t uploaded) noexcept {
  const uint32_t pixelCount = ref.size.width * ref.size.height;
  if (!ref.texture || ref.format != SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM) return;
  if (auto download = gpu::create_transfer_buffer(false, pixelCount * 4)) {
    gpu::Encoder enc;
    gpu::download_from_texture(enc, *ref.texture, 0, 0, ref.size.width, ref.size.height, *download, 0, ref.size.width);
    SDL_GPUFence* fence = enc.submit_with_fence();
    if (fence != nullptr) {
      SDL_WaitForGPUFences(gpu::g_device, true, &fence, 1);
      SDL_ReleaseGPUFence(gpu::g_device, fence);
    }
    const auto* pixels = static_cast<const uint8_t*>(SDL_MapGPUTransferBuffer(gpu::g_device, download->handle, false));
    if (pixels != nullptr) {
      size_t alpha = 0, rgb = 0;
      for (uint32_t i = 0; i < pixelCount; ++i) {
        alpha += pixels[i * 4 + 3] != 0;
        rgb += (pixels[i * 4] | pixels[i * 4 + 1] | pixels[i * 4 + 2]) != 0;
      }
      Log.info("readback [{}] {} {}x{} mips {}: uploaded alpha>0 {}, gpu alpha>0 {} rgb>0 {} first {:02x}{:02x}{:02x}{:02x}",
               tag, static_cast<const void*>(ref.texture->handle), ref.size.width, ref.size.height, ref.mipCount,
               uploaded, alpha, rgb, pixels[0], pixels[1], pixels[2], pixels[3]);
      SDL_UnmapGPUTransferBuffer(gpu::g_device, download->handle);
    }
  }
}

TextureHandle new_static_texture_2d(uint32_t width, uint32_t height, uint32_t mips, u32 format, ArrayRef<uint8_t> data,
                                    bool tlut, const char* label) noexcept {
  ZoneScoped;

  mips = clamp_mip_count(width, height, mips, label);
  auto handle = new_dynamic_texture_2d(width, height, mips, format, label);
  auto& ref = *handle;
  static const bool digests = std::getenv("AURORA_DRAW_DUMP") != nullptr;
  if (digests && data.data() != nullptr && data.size() != 0 && data.size() != UINT32_MAX) UNLIKELY {
    ref.debugDigest = xxh3_hash_s(data.data(), data.size());
  }

  ConvertedTexture converted;
  if (ref.gxFormat != InvalidTextureFormat) {
    if (tlut) {
      CHECK(ref.size.height == 1, "new_static_texture_2d[{}]: expected tlut height 1, got {}", label, ref.size.height);
      CHECK(ref.mipCount == 1, "new_static_texture_2d[{}]: expected tlut mipCount 1, got {}", label, ref.mipCount);
      converted = convert_tlut(ref.gxFormat, ref.size.width, data);
    } else {
      converted = convert_texture(ref.gxFormat, ref.size.width, ref.size.height, ref.mipCount, data);
    }
    if (!converted.data.empty()) {
      data = converted.data;
      ref.hasArbitraryMips = converted.hasArbitraryMips;
    }
  }
  // AURORA_LOG_PALETTE_TEX=1 also logs every static texture: label, size, GX format, top level's pixels with alpha.
  static const bool logTex = std::getenv("AURORA_LOG_PALETTE_TEX") != nullptr;
  static int loggedTex = 0;
  if (logTex && loggedTex < 1500 && ref.format == SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM && data.data() != nullptr) UNLIKELY {
    ++loggedTex;
    const size_t pixels = static_cast<size_t>(width) * height;
    size_t alpha = 0;
    for (size_t i = 0; i < pixels && i * 4 + 3 < data.size(); ++i) alpha += data.data()[i * 4 + 3] != 0;
    Log.info("static tex [{}] {}x{} gx fmt {} mips {}: alpha>0 {}/{}", label, width, height, ref.gxFormat, mips, alpha,
             pixels);
  }

  if (!ref.texture) {
    return handle;
  }
  uint32_t offset = 0;
  for (uint32_t mip = 0; mip < mips; ++mip) {
    const Extent3D mipSize{
        .width = std::max(ref.size.width >> mip, 1u),
        .height = std::max(ref.size.height >> mip, 1u),
        .depthOrArrayLayers = ref.size.depthOrArrayLayers,
    };
    const auto info = format_info(ref.format);
    const auto physicalSize = physical_size(mipSize, info);
    const uint32_t widthBlocks = physicalSize.width / info.blockWidth;
    const uint32_t heightBlocks = physicalSize.height / info.blockHeight;
    const uint32_t bytesPerRow = widthBlocks * info.blockSize;
    const uint32_t dataSize = bytesPerRow * heightBlocks * mipSize.depthOrArrayLayers;
    if (offset > data.size() || dataSize > data.size() - offset) {
      Log.warn("new_static_texture_2d[{}]: stopping at mip {}: expected at least {} bytes, got {}", label, mip,
               static_cast<size_t>(offset) + dataSize, data.size());
      return handle;
    }
    if constexpr (UseTextureBuffer) {
      const auto range = push_texture_data(data.data() + offset, dataSize, bytesPerRow, heightBlocks);
      g_textureUploads.push_back(TextureUpload{
          .offset = range.offset,
          .pixelsPerRow = physicalSize.width,
          .rowsPerImage = physicalSize.height,
          .texture = ref.texture,
          .mip = mip,
          .layer = 0,
          .width = physicalSize.width,
          .height = physicalSize.height,
      });
    } else {
      gpu::write_texture(*ref.texture, 0, 0, physicalSize.width, physicalSize.height, mip, 0, data.data() + offset,
                         bytesPerRow, heightBlocks);
    }
    offset += dataSize;
  }
  if (data.size() != UINT32_MAX && offset < data.size()) {
    Log.warn("new_static_texture_2d[{}]: texture used {} bytes, but given {} bytes", label, offset, data.size());
  }
  // AURORA_READBACK_TEX=<label part>: reads the top level of the first static RGBA8 textures whose label holds it back
  // from the GPU right after the upload and logs how many pixels have alpha (diagnosis: the Galaxy S24 Ultra's character
  // select icons sample as empty though the data uploaded is right).
  static const char* readbackLabel = std::getenv("AURORA_READBACK_TEX");
  static int readbacks = 0;
  if (readbackLabel != nullptr && readbacks < 80 && label != nullptr && std::strstr(label, readbackLabel) != nullptr &&
      ref.format == SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM) UNLIKELY {
    ++readbacks;
    const uint32_t pixelCount = ref.size.width * ref.size.height;
    size_t uploaded = 0;
    for (size_t i = 0; i < pixelCount && i * 4 + 3 < data.size(); ++i) uploaded += data.data()[i * 4 + 3] != 0;
    debug_readback(ref, label, uploaded);
  }
  return handle;
}

TextureHandle new_dynamic_texture_2d(uint32_t width, uint32_t height, uint32_t mips, u32 gxFormat,
                                     const char* label) noexcept {
  ZoneScopedS(3);
  mips = clamp_mip_count(width, height, mips, label);
  const auto format = to_sdl_format(gxFormat);
  const Extent3D size{
      .width = width,
      .height = height,
      .depthOrArrayLayers = 1,
  };
  // AURORA_TEX_TARGET_USAGE=1: also a colour target, which changes how a driver lays the image out (diagnosis: the
  // Galaxy S24 Ultra's character select icons sample as empty though a copy of them reads back right).
  // AURORA_TEX_STORAGE_USAGE=1: also storage-readable (drivers then usually store it uncompressed).
  static const bool targetUsage = std::getenv("AURORA_TEX_TARGET_USAGE") != nullptr;
  static const bool storageUsage = std::getenv("AURORA_TEX_STORAGE_USAGE") != nullptr;
  const bool rgba8 = format == SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM;
  const SDL_GPUTextureUsageFlags usage = SDL_GPU_TEXTUREUSAGE_SAMPLER |
                                         (targetUsage && rgba8 ? SDL_GPU_TEXTUREUSAGE_COLOR_TARGET : 0) |
                                         (storageUsage && rgba8 ? SDL_GPU_TEXTUREUSAGE_COMPUTE_STORAGE_READ : 0);
  auto texture = gpu::create_texture_2d(width, height, format, usage, label, mips);
  return std::make_shared<TextureRef>(std::move(texture), size, format, mips, gxFormat);
}

TextureHandle new_render_texture(uint32_t width, uint32_t height, u32 gxFormat, const char* label) noexcept {
  ZoneScoped;

  const auto format = gpu::g_graphicsConfig.surfaceFormat;
  const Extent3D size{
      .width = width,
      .height = height,
      .depthOrArrayLayers = 1,
  };
  auto texture = gpu::create_texture_2d(width, height, format,
                                        SDL_GPU_TEXTUREUSAGE_SAMPLER | SDL_GPU_TEXTUREUSAGE_COLOR_TARGET, label);
  return std::make_shared<TextureRef>(std::move(texture), size, format, 1, gxFormat);
}

TextureHandle new_conv_texture(uint32_t width, uint32_t height, u32 gxFormat, const char* label) noexcept {
  ZoneScoped;

  const auto format = to_sdl_format(gxFormat);
  const Extent3D size{
      .width = width,
      .height = height,
      .depthOrArrayLayers = 1,
  };
  auto texture = gpu::create_texture_2d(width, height, format,
                                        SDL_GPU_TEXTUREUSAGE_SAMPLER | SDL_GPU_TEXTUREUSAGE_COLOR_TARGET, label);
  return std::make_shared<TextureRef>(std::move(texture), size, format, 1, gxFormat);
}

void write_texture(TextureRef& ref, ArrayRef<uint8_t> data) noexcept {
  ZoneScoped;

  ConvertedTexture converted;
  if (ref.gxFormat != InvalidTextureFormat) {
    converted = convert_texture(ref.gxFormat, ref.size.width, ref.size.height, ref.mipCount, data);
    ref.hasArbitraryMips = converted.hasArbitraryMips;
    if (!converted.data.empty()) {
      data = converted.data;
    }
  }

  if (!ref.texture) {
    return;
  }
  uint32_t offset = 0;
  for (uint32_t mip = 0; mip < ref.mipCount; ++mip) {
    const Extent3D mipSize{
        .width = std::max(ref.size.width >> mip, 1u),
        .height = std::max(ref.size.height >> mip, 1u),
        .depthOrArrayLayers = ref.size.depthOrArrayLayers,
    };
    const auto info = format_info(ref.format);
    const auto physicalSize = physical_size(mipSize, info);
    const uint32_t widthBlocks = physicalSize.width / info.blockWidth;
    const uint32_t heightBlocks = physicalSize.height / info.blockHeight;
    const uint32_t bytesPerRow = widthBlocks * info.blockSize;
    const uint32_t dataSize = bytesPerRow * heightBlocks * mipSize.depthOrArrayLayers;
    if (offset > data.size() || dataSize > data.size() - offset) {
      Log.warn("write_texture: stopping at mip {}: expected at least {} bytes, got {}", mip,
               static_cast<size_t>(offset) + dataSize, data.size());
      return;
    }
    if constexpr (UseTextureBuffer) {
      const auto range = push_texture_data(data.data() + offset, dataSize, bytesPerRow, heightBlocks);
      g_textureUploads.push_back(TextureUpload{
          .offset = range.offset,
          .pixelsPerRow = physicalSize.width,
          .rowsPerImage = physicalSize.height,
          .texture = ref.texture,
          .mip = mip,
          .layer = 0,
          .width = physicalSize.width,
          .height = physicalSize.height,
      });
    } else {
      gpu::write_texture(*ref.texture, 0, 0, physicalSize.width, physicalSize.height, mip, 0, data.data() + offset,
                         bytesPerRow, heightBlocks);
    }
    offset += dataSize;
  }
  if (data.size() != UINT32_MAX && offset < data.size()) {
    Log.warn("write_texture: texture used {} bytes, but given {} bytes", offset, data.size());
  }
}
} // namespace aurora::gfx
