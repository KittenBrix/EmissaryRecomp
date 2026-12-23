---
name: shading-texture-packs
description: Anime/Minimal shading moved from GPU texture generation to offline texture packs; user-approved look decisions and where things live
metadata:
  type: project
---

Since 2026-12-22, the Anime and Minimal Shading modes load pre-made texture packs. They no longer generate textures on the GPU: the user said the shader PR would be rejected over loading and desync concerns. Work is on EmissaryRecomp branch `shading-texture-packs`, uncommitted as of 2026-12-22. It has:
- `tools/texture_pack.py`: the offline generator;
- the pack loader in `minimal_texture.cpp` and `TexturePack`, reading `UserData/shading_packs/{anime,minimal}`;
- article shading, via a "shaded" bit for gfTask categories 0x0A fighter and 0x0C articles;
- Minimal lit by the stage's light colour without the N·L term.

Look decisions the user approved:
- Regions are merged by hue, not RGB or brightness. Each region gets its average colour; the user tried lit-side (too pale) and "rich" (too dark).
- Region lines must be a shader step, never baked into textures.
- Metal reflection maps (env/refl names) get 4 hue-shifted tones in Anime: gold shades to brown, highlights go pale. Minimal leaves reflection maps out. Shine masks and glow sprites keep their originals in both styles.
- Only fighters and their articles are shaded; stages and effects are not.
- The user judged the result "really good" in game on 2026-12-22.

**Why:** PR kalomaze/EmissaryRecomp#49 (branch `shading-setting`) was merged by sarahkittyy on 2026-12-23, but her follow-up `1c68a04` hides Anime and Minimal (`OfferedShading` keeps only 0/1/3/4) because GPU texture generation froze the game ~5 s (~30 s on Vulkan, weak PCs). The texture packs are meant as a new PR to bring Anime/Minimal back without that freeze. The branch must first be rebased onto upstream/master, which also gained launcher texture packs (`344e1ee`) that may overlap the pack loader.
**How to apply:**
- Packs are derived game assets: never commit or publish them, and distribution is the user's call.
- Packs come from Project+ 3.2.1 `pf/` plus the disc's `fighter/`.
- Related: [[emissaryrecomp_ios_port]] and [[emissaryrecomp_ios_build_notes]].

Added 2026-12-22 (later, Anime region lines and edges):
- Region lines are a post-process (`gfx::region_lines`: region pre-pass plus edge-detect composite), not stencil seam shells. The user said "Much better" on device.
- Pack textures can have a `<name>_edge.png` sidecar. It holds each texel's distance to a region border; the loader puts it in alpha and sets `TextureRef::edgeField`, and the shader (`EdgeFieldSample`) redraws borders as smooth lines. The tool snaps borders to mesh UV edges, parsed from MDL0 in `texture_pack.py`.
- The user asked for these rules:
  - stripes run to the island edges;
  - blend and shade strips are dissolved;
  - rivets and buttons are kept;
  - face skin matches across costumes;
  - the unify limit stays at 24.
- `review.json` in a pack folder ranks the textures that deserve a second look.
