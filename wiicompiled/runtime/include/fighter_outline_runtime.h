#pragma once

#include "fighter_outline.h"

namespace FighterOutline {
struct ModelState {
    bool character = false;
    bool metal = false;
    bool flatMaterial = false;
    bool teamBattle = false;
    uint8_t pass = 0;
    float distance = 0.0f;
    std::array<float, 4> depthScale{0.f, 0.f, 1.f, 1.f};
    std::shared_ptr<const WorldNormalPalette> worldNormals;

    void Emit() const;
};

extern thread_local ModelState current;
} // namespace FighterOutline

namespace g3dn {
bool IsDrawSuppressed();
}
