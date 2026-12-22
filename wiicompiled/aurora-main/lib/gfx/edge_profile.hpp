#pragma once
#include <array>
#include <cstdint>

namespace aurora::gfx::outline {
struct EdgeProfile {
  const char* name;
  uint32_t mode;
  std::array<float, 4> distance;
  float minClamp;
  std::array<float, 4> color;
};
// Stored float values from the 3DS stage profiles (all but the last, Minimal); independent of Brawl's stage slots.
inline constexpr std::array<EdgeProfile, 18> EdgeProfiles{{
    {"Standard", 0, {0.5f, 2.0f, 200.0f, 0.5f}, 0.4f, {1.0f, 1.0f, 1.0f, 1.0f}},
    {"Balloon Fight", 3, {350.0f, 2.0f, 750.0f, 0.5f}, 0.4f, {0.17f, 0.17f, 0.17f, 1.0f}},
    {"Battlefield", 0, {0.5f, 2.0f, 200.0f, 0.5f}, 0.4f, {0.4f, 0.4f, 0.4f, 1.0f}},
    {"Nintendogs", 2, {0.5f, 2.0f, 200.0f, 0.5f}, 0.4f, {0.4f, 0.4f, 0.4f, 1.0f}},
    {"DLC stages", 0, {0.5f, 2.0f, 200.0f, 0.5f}, 0.4f, {0.9f, 0.9f, 0.9f, 1.0f}},
    {"Yoshi's Island", 0, {0.5f, 2.0f, 200.0f, 0.5f}, 0.4f, {0.55f, 0.55f, 0.55f, 1.0f}},
    {"Gerudo Valley", 0, {0.5f, 2.0f, 200.0f, 0.5f}, 0.4f, {0.7f, 0.7f, 0.7f, 1.0f}},
    {"Golden Plains", 0, {350.0f, 2.0f, 750.0f, 0.5f}, 0.4f, {1.0f, 1.0f, 1.0f, 1.0f}},
    {"Pac-Maze Omega", 3, {0.5f, 2.0f, 200.0f, 0.5f}, 0.4f, {0.17f, 0.17f, 0.17f, 1.0f}},
    {"Paper Mario", 0, {60.0f, 2.0f, 400.0f, 0.5f}, 0.4f, {1.0f, 1.0f, 1.0f, 1.0f}},
    {"Dream Land (VC)", 3, {0.5f, 2.0f, 200.0f, 1.0f}, 0.4f, {0.3f, 0.3f, 0.3f, 1.0f}},
    {"Flat Zone 2", 2, {350.0f, 1.75f, 750.0f, 1.15f}, 1.25f, {0.5f, 0.5f, 0.5f, 1.0f}},
    {"Training", 0, {0.5f, 3.0f, 200.0f, 0.5f}, 0.4f, {1.0f, 1.0f, 1.0f, 1.0f}},
    {"Final Smash", 0, {0.5f, 0.5f, 200.0f, 0.5f}, 0.4f, {0.9f, 0.9f, 0.9f, 1.0f}},
    {"Dream Land", 3, {0.5f, 2.0f, 200.0f, 1.0f}, 0.4f, {0.3f, 0.35f, 0.2f, 1.0f}},
    {"Online Training", 0, {50.0f, 2.0f, 400.0f, 0.5f}, 0.4f, {0.5f, 0.5f, 0.5f, 1.0f}},
    {"Credits", 0, {100.0f, 1.0f, 520.0f, 0.8f}, 1.0f, {0.4f, 0.4f, 0.4f, 1.0f}},
    // Not a 3DS profile: for Shading > Minimal and Anime (or any), an opaque edge in a darker shade of the colour under
    // it (mode 2 draws the vertex's texture colour times this grey), with Pac-Maze Omega's distance response. Anime's
    // hue lines take the same tone (shader.cpp's AnimeHueLineTone).
    {"Minimal", 2, {0.5f, 2.0f, 200.0f, 0.5f}, 0.4f, {0.5f, 0.5f, 0.5f, 1.0f}},
}};
// Minimal is Pac-Maze Omega's distance response, with its own edge colour.
static_assert(EdgeProfiles[17].distance == EdgeProfiles[8].distance && EdgeProfiles[17].minClamp == EdgeProfiles[8].minClamp);
} // namespace aurora::gfx::outline
