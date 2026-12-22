#pragma once

// Shading > Anime and Minimal draw lit models with simplified copies of their textures. The copies are made here, at
// loading boundaries, never while a match is played: the game's resource heaps are searched for the textures its
// models can draw (each BRRES file's TEX0 images, with their PLT0 palettes) and aurora simplifies them all before the
// game goes on. A texture drawn without a copy keeps its own and is counted in the log ("drawn with no preloaded
// simplified copy"); it is simplified at the next boundary.
namespace ShadingPreload {

// The game's main thread, once per frame (VISetNextFrameBuffer). Preloads when Anime or Minimal is chosen, when a
// scene has finished loading, and in a match's opening frames each time a batch of its files is in.
void FrameBoundary();

} // namespace ShadingPreload
