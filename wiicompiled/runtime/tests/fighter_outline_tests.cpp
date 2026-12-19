#include "fighter_outline.h"

#include <iostream>
#include <unordered_map>

int main() {
    constexpr uint32_t model = 0x90001000, module = 0x90002000, accessor = 0x90003000, actor = 0x90004000;
    std::unordered_map<uint32_t, uint32_t> memory{
        {model + 0xD4, module + 0x34}, {module + 0x38, module}, {module + 0x0C, model},
        {module + 0xC8, accessor},     {accessor + 8, actor},   {actor + 0x2C, (0x0Au << 7) | 0x46020000u},
    };
    const auto read = [&](uint32_t address, uint32_t& value) {
        const auto it = memory.find(address);
        if (it == memory.end())
            return false;
        value = it->second;
        return true;
    };
    if (!FighterOutline::IsMainFighterModel(model, read)) {
        std::cerr << "fighter's main scene model was excluded\n";
        return 1;
    }
    for (const uint32_t category : {0x02, 0x06, 0x0B, 0x0C, 0x21}) {
        memory[actor + 0x2C] = (category << 7) | 0x46020000u;
        if (FighterOutline::IsMainFighterModel(model, read)) {
            std::cerr << "non-fighter owner was included\n";
            return 1;
        }
    }
    memory[actor + 0x2C] = 0x0Au << 7;
    const uint32_t shadow = model + 0x200;
    memory[shadow + 0xD4] = module + 0x34;
    if (FighterOutline::IsMainFighterModel(shadow, read)) {
        std::cerr << "fighter's shadow inherited its outline\n";
        return 1;
    }
    const auto complete = memory;
    for (const auto& [address, value] : complete) {
        memory = complete;
        memory.erase(address);
        if (address == shadow + 0xD4)
            continue;
        if (FighterOutline::IsMainFighterModel(model, read)) {
            std::cerr << "incomplete ownership chain was accepted\n";
            return 1;
        }
    }
    memory = complete;
    memory[model + 0xD4] = module + 0x30;
    memory[module + 0x34] = module;
    if (FighterOutline::IsMainFighterModel(model, read)) {
        std::cerr << "unrelated callback was treated as a model-owner callback\n";
        return 1;
    }
    memory = complete;
    for (const uint32_t flags : {0xFF000000u, 0xFF200000u, 0xFF400000u, 0xFF800000u}) {
        memory[module + 0xC4] = flags;
        if (FighterOutline::UsesMetalMaterial(model, read) != ((flags & 0x00800000u) != 0) ||
            FighterOutline::UsesMetalMaterial(shadow, read)) {
            std::cerr << "metal material flag leaked from a neighboring field or owner\n";
            return 1;
        }
    }
    memory.erase(module + 0xC4);
    if (FighterOutline::UsesMetalMaterial(model, read))
        return 1;
    memory = complete;
    memory[actor + 0x110] = 0x12;
    if (!FighterOutline::UsesFlatOutlineMaterial(model, read) || FighterOutline::UsesFlatOutlineMaterial(shadow, read))
        return 1;
    memory[actor + 0x110] = 20; // CSS IDs must not be used as native fighter kinds.
    if (FighterOutline::UsesFlatOutlineMaterial(model, read))
        return 1;
    memory.erase(actor + 0x110);
    constexpr uint32_t manager = 0x90009000;
    if (FighterOutline::IsTeamBattle(read))
        return 1;
    memory[0x80B87C28u] = 0;
    if (FighterOutline::IsTeamBattle(read))
        return 1;
    memory[0x80B87C28u] = manager;
    if (FighterOutline::IsTeamBattle(read))
        return 1;
    for (const uint32_t flags : {0u, 0x4000u, 0x8000u, 0xC000u, 0xFFFF7FFFu, 0xFFFFFFFFu}) {
        memory[manager + 0x6C] = flags;
        if (FighterOutline::IsTeamBattle(read) != ((flags & 0x8000u) != 0)) {
            std::cerr << "team battle read the wrong manager flag\n";
            return 1;
        }
    }
    memory.erase(0x80B87C28u);
    memory.erase(manager + 0x6C);
    const float view[3][3]{{.8f, 0.f, .6f}, {0.f, 1.f, 0.f}, {-.6f, 0.f, .8f}};
    const float world[3][3]{{0.f, -2.f, 0.f}, {.5f, 0.f, 0.f}, {0.f, 0.f, 1.3f}};
    const auto matrices = [&](float scale) {
        memory[module + 0x50] = std::bit_cast<uint32_t>(scale);
        for (unsigned i = 0; i < 3; ++i)
            for (unsigned j = 0; j < 3; ++j) {
                memory[module + 0x54 + i * 16 + j * 4] = std::bit_cast<uint32_t>(view[i][j]);
                memory[model + 0x3C + i * 16 + j * 4] = std::bit_cast<uint32_t>(world[i][j]);
                const float m = view[i][0] * world[0][j] + view[i][1] * world[1][j] + view[i][2] * scale * world[2][j];
                memory[model + 0x6C + i * 16 + j * 4] = std::bit_cast<uint32_t>(m);
            }
    };
    matrices(.25f);
    const auto depth = FighterOutline::DepthScale(model, read);
    for (unsigned i = 0; i < 4; ++i) {
        const float expected[]{.6f, 0.f, .8f, .25f};
        if (std::abs(depth[i] - expected[i]) > 1e-6f) {
            std::cerr << "active depth scale or world-Z axis was lost\n";
            return 1;
        }
    }
    matrices(-.25f);
    if (FighterOutline::DepthScale(model, read) != std::array<float, 4>{.6f, 0.f, .8f, -.25f}) {
        std::cerr << "negative depth scale lost its sign\n";
        return 1;
    }
    matrices(1.f);
    memory[module + 0x50] = std::bit_cast<uint32_t>(.25f);
    if (FighterOutline::DepthScale(model, read) != std::array<float, 4>{0.f, 0.f, 1.f, 1.f}) {
        std::cerr << "disabled global depth scale was treated as active\n";
        return 1;
    }
    constexpr uint32_t resource = 0x90005000, worldArray = 0x90006000, attributes = 0x90007000, viewBase = 0x90008000,
                       activeView = viewBase + 96;
    memory[model + 0xE8] = resource;
    memory[resource] = 0x4D444C30;
    memory[model + 0xEC] = worldArray;
    memory[model + 0xF0] = attributes;
    memory[model + 0xF4] = viewBase;
    memory[model + 0x100] = 0x02010002; // two views, current view1, two matrices
    const auto paletteMatrices = [&](float scale) {
        matrices(scale);
        for (unsigned n = 0; n < 2; ++n) {
            memory[attributes + n * 4] = 0;
            for (unsigned i = 0; i < 3; ++i)
                for (unsigned j = 0; j < 3; ++j) {
                    const float w = world[i][j] * (n + 1);
                    memory[worldArray + n * 48 + i * 16 + j * 4] = std::bit_cast<uint32_t>(w);
                    const float v =
                        (view[i][0] * world[0][j] + view[i][1] * world[1][j] + view[i][2] * scale * world[2][j]) *
                        (n + 1);
                    memory[activeView + n * 48 + i * 16 + j * 4] = std::bit_cast<uint32_t>(v);
                }
        }
    };
    paletteMatrices(0.f);
    const auto source = FighterOutline::SingularWorldNormals(model, read);
    if (!source || source->resource != resource || source->viewPositions != activeView ||
        source->matrices.size() != 2 || !source->valid[0] || !source->valid[1]) {
        std::cerr << "singular source palette lost its index or active-view correspondence\n";
        return 1;
    }
    memory[worldArray + 40] = std::bit_cast<uint32_t>(2.6f);
    const auto changed = FighterOutline::SingularWorldNormals(model, read);
    if (!changed || changed->matrices[0][8] != .8f * 2.6f || source->matrices[0][8] != .8f * 1.3f) {
        std::cerr << "source snapshot aliased a later world-matrix mutation\n";
        return 1;
    }
    memory[attributes + 4] = 1; // billboard entries need a different reconstruction
    const auto billboard = FighterOutline::SingularWorldNormals(model, read);
    if (!billboard || !billboard->valid[0] || billboard->valid[1])
        return 1;
    memory[attributes] = 1;
    if (FighterOutline::SingularWorldNormals(model, read))
        return 1;
    paletteMatrices(1.f);
    memory[module + 0x50] = std::bit_cast<uint32_t>(0.f);
    if (FighterOutline::SingularWorldNormals(model, read)) {
        std::cerr << "inactive zero-depth field was accepted despite unflattened view matrices\n";
        return 1;
    }
    paletteMatrices(1e-8f);
    if (!FighterOutline::SingularWorldNormals(model, read) || FighterOutline::SingularWorldNormals(shadow, read))
        return 1;
    memory[model + 0x100] = 0;
    if (FighterOutline::SingularWorldNormals(model, read))
        return 1;
    return 0;
}
