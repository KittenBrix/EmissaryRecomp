#pragma once

#include "common.hpp"

// Shading > Minimal: flat vector art. A draw lit by a light is drawn unlit with a simplified copy of each texture it
// samples, made once on the GPU the first time the texture is drawn so: its thin near-black lines (outlines painted
// into the texture, eyes, seams) closed over by the colour around them, its painted gradients merged into solid areas
// (a repeated bilateral filter), then every texel snapped to the texture's own few colours (k-means on the GPU, close
// entries merged), so each area is one solid colour. A texture costs that once; a frame costs nothing more.
namespace aurora::gfx::minimal_texture {

struct BakeRequest {
  TextureHandle src;
  TextureHandle scratchA;
  TextureHandle scratchB;
  TextureHandle dst;
  TextureHandle paletteA; // PaletteSize x 1: the texture's own colours (k-means, ping-ponged)
  TextureHandle paletteB;
  uint8_t lineRadius;
  uint8_t flatRadius;
  bool byHue; // Minimal's palette (colours compared by hue, so painted shadows merge); Anime's compares RGB
};

void initialize();
void shutdown();
// Starts building a palette's pass pipelines on a worker (byHue: Minimal's, else Anime's), so the first texture drawn
// in that mode need not wait. texture_for starts it too; until it is done, draws keep their own textures.
void prewarm(bool byHue);
// The texture an Anime or Minimal draw binds in place of `src`: its simplified copy (baked before this frame's next
// render pass if it is new), or src's own texture when it is not a game image (a TLUT, an EFB copy) or too small to
// simplify. byHue: Minimal's copy, whose painted shadows merge into the colour they darken.
gpu::Texture texture_for(const TextureHandle& src, bool byHue);
void run(gpu::Encoder& enc, const BakeRequest& req);

} // namespace aurora::gfx::minimal_texture
