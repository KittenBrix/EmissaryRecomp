#pragma once

#include "outline_state.hpp"

namespace aurora::gfx::outline {
struct RetainedOutlineDraw {
  gx::DrawData draw;
  std::vector<uint8_t> uniforms;
  TextureBindings textures;
  SDL_GPUViewport viewport;
  SDL_Rect scissor;
};
struct RetainedOutlineBatch {
  gpu::Buffer vertices, indices, storage;
  StagingSizes sizes{};
  std::vector<RetainedOutlineDraw> draws;
  bool copied = false;
};
struct Continuation {
  std::vector<RetainedOutlineBatch> batches;
  void CopyBuffers(gpu::Encoder& cmd);
};

class PassEncoder {
  struct PendingHull {
    const gx::DrawData* draw;
    const Range* uniforms;
    SDL_GPUViewport viewport;
    SDL_Rect scissor;
  };
  const PassContext& ctx;
  gx::DrawEncodeState& encodeState;
  std::shared_ptr<Continuation> continuation;
  bool requireReady, retain;
  StagingSizes stagingSizes;
  std::vector<PendingHull> hulls;
  std::array<SDL_GPUBuffer*, 2> storageBuffers;
  void Flush();

public:
  SDL_GPUViewport viewport;
  SDL_Rect scissor;
  PassEncoder(const PassContext& ctx, gx::DrawEncodeState& state, std::shared_ptr<Continuation> continuation,
              bool requireReady, bool retain, StagingSizes stagingSizes);
  void BeforeDraw(const gx::DrawData* draw, const Range* uniforms);
  void Finish();
};
} // namespace aurora::gfx::outline
