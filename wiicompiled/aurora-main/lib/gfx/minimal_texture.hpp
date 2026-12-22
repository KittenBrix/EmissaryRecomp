#pragma once

#include "common.hpp"

// Shading > Minimal: flat vector art. A draw lit by a light is drawn unlit with a simplified copy of each texture it
// samples: its thin near-black lines (outlines painted into the texture, eyes, seams) closed over by the colour around
// them, its painted gradients merged into solid areas (a repeated bilateral filter), then every texel snapped to the
// texture's own few colours (k-means on the GPU, close entries merged), so each area is one solid colour.
// The copies are made only at a loading boundary (preload), never while a game is being played: a draw whose texture
// has no copy keeps its own texture, and the texture is simplified at the next boundary.
namespace aurora::gfx::minimal_texture {

void initialize();
void shutdown();
// Starts building a palette's pass pipelines on a worker (byHue: Minimal's, else Anime's), so a preload need not wait
// for them.
void prewarm(bool byHue);
// What a simplified copy is keyed by: the image's level 0 bytes as the game gave them, its format and size, and for a
// colour-indexed image its palette. A texture made from the same bytes, at any address and at any time, has the same
// key. 0 for no data.
uint64_t image_key(uint32_t format, uint32_t width, uint32_t height, const void* data, const void* tlut,
                   uint32_t tlutFormat, uint32_t tlutEntries) noexcept;
// The texture an Anime or Minimal draw binds in place of `src`: its simplified copy if a preload made one, else src's
// own texture (also for a TLUT, an EFB copy, or an image too small to simplify). It never simplifies anything: a game
// image without a copy is counted, logged once and simplified at the next preload. byHue: Minimal's copy, whose painted
// shadows merge into the colour they darken.
gpu::Texture texture_for(const TextureHandle& src, bool byHue);

struct PreloadImage {
  const void* data;  // level 0, as in the game's RAM
  uint32_t width;
  uint32_t height;
  uint32_t format;   // GXTexFmt
  const void* tlut;  // a colour-indexed format's palette, else null
  uint32_t tlutFormat;
  uint32_t tlutEntries;
};
// A loading boundary (the caller blocks until it is done): simplifies, for the current shading mode, every image given
// that has no copy yet and every texture drawn without one since the last preload, waiting for the GPU to finish them.
// Copies of images neither given nor drawn since are dropped. Does nothing unless the mode is Anime or Minimal. Any
// thread; the images' bytes must stay put until it returns.
void preload(const PreloadImage* images, size_t count, const char* reason);

} // namespace aurora::gfx::minimal_texture
