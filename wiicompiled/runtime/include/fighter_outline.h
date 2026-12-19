#pragma once

#include <cstdint>
#include <algorithm>
#include <array>
#include <bit>
#include <cmath>
#include <memory>
#include <vector>

namespace FighterOutline {
struct WorldNormalPalette {
    uint32_t resource = 0;
    uint32_t viewPositions = 0;
    std::vector<std::array<float, 9>> matrices;
    std::vector<uint8_t> valid;
};
// ScnObj -> soModelModuleScnObjCallback -> soModelModuleImpl -> soModuleAccesser -> StageObject.
// A shadow can share the callback; only the owning module's main scene model is eligible.
template <class Read32> bool IsMainFighterModel(uint32_t sceneModel, Read32 read) {
    uint32_t callback = 0, module = 0, mainModel = 0, accessor = 0, actor = 0, taskFlags = 0;
    return sceneModel != 0 && read(sceneModel + 0xD4, callback) && callback != 0 && read(callback + 4, module) &&
           module != 0 && callback == module + 0x34 && read(module + 0x0C, mainModel) && mainModel == sceneModel &&
           read(module + 0xC8, accessor) && accessor != 0 && read(accessor + 8, actor) && actor != 0 &&
           read(actor + 0x2C, taskFlags) && ((taskFlags >> 7) & 0xFF) == 0x0A; // gfTask::Category_Fighter
}

template <class Read32> bool UsesMetalMaterial(uint32_t sceneModel, Read32 read) {
    uint32_t callback = 0, module = 0, flags = 0;
    return IsMainFighterModel(sceneModel, read) && read(sceneModel + 0xD4, callback) && read(callback + 4, module) &&
           read(module + 0xC4, flags) && (flags & 0x00800000u) != 0; // soModelModuleImpl::m_isEnvMap, byte +0xC5 bit 7
}

// RSBE01 resident sora_melee BSS +0x2E68 is g_ftManager. Its native getTeam
// reads byte +0x6E bit 7; TryRead32 presents that byte in big-endian order.
template <class Read32> bool IsTeamBattle(Read32 read) {
    uint32_t manager = 0, flags = 0;
    return read(0x80B87C28u, manager) && manager != 0 && read(manager + 0x6C, flags) && (flags & 0x00008000u) != 0;
}

// Game & Watch's original edge metadata selects opaque vertex color and no depth bias.
// Brawl's Fighter::getFtKind reads +0x110; this is the native kind, not the CSS ID.
template <class Read32> bool UsesFlatOutlineMaterial(uint32_t sceneModel, Read32 read) {
    uint32_t callback = 0, module = 0, accessor = 0, actor = 0, kind = 0;
    return IsMainFighterModel(sceneModel, read) && read(sceneModel + 0xD4, callback) && read(callback + 4, module) &&
           read(module + 0xC8, accessor) && read(accessor + 8, actor) && read(actor + 0x110, kind) && kind == 0x12;
}

// The view-space world-Z axis and the depth scale already present in the position matrices.
template <class Read32> std::array<float, 4> DepthScale(uint32_t sceneModel, Read32 read) {
    constexpr std::array<float, 4> unchanged{0.f, 0.f, 1.f, 1.f};
    uint32_t callback = 0, module = 0, bits = 0;
    if (!IsMainFighterModel(sceneModel, read) || !read(sceneModel + 0xD4, callback) || !read(callback + 4, module) ||
        !read(module + 0x50, bits))
        return unchanged;
    const float scale = std::bit_cast<float>(bits);
    if (!std::isfinite(scale) || scale == 0.f || scale == 1.f)
        return unchanged;
    float view[3][3]{}, world[3][3]{}, modelView[3][3]{};
    for (unsigned i = 0; i < 3; ++i)
        for (unsigned j = 0; j < 3; ++j) {
            const uint32_t offset = i * 16 + j * 4;
            if (!read(module + 0x54 + offset, bits))
                return unchanged;
            view[i][j] = std::bit_cast<float>(bits);
            if (!read(sceneModel + 0x3C + offset, bits))
                return unchanged;
            world[i][j] = std::bit_cast<float>(bits);
            if (!read(sceneModel + 0x6C + offset, bits))
                return unchanged;
            modelView[i][j] = std::bit_cast<float>(bits);
        }
    // The global depth-scale switch can disable the callback's scale. Verify the actual matrix product.
    for (unsigned i = 0; i < 3; ++i)
        for (unsigned j = 0; j < 3; ++j) {
            const float expected =
                view[i][0] * world[0][j] + view[i][1] * world[1][j] + view[i][2] * scale * world[2][j];
            if (!std::isfinite(expected) || !std::isfinite(modelView[i][j]) ||
                std::abs(expected - modelView[i][j]) > 1e-4f * std::max(1.f, std::abs(expected)))
                return unchanged;
        }
    const float lengthSq = view[0][2] * view[0][2] + view[1][2] * view[1][2] + view[2][2] * view[2][2];
    if (!std::isfinite(lengthSq) || std::abs(lengthSq - 1.f) > 1e-3f)
        return unchanged;
    const float length = std::sqrt(lengthSq);
    return {view[0][2] / length, view[1][2] / length, view[2][2] / length, scale};
}

// Singular view matrices cannot recover the normal's pre-flatten length.
// Snapshot the unflattened camera-space matrices, validating each final view entry.
template <class Read32>
std::shared_ptr<const WorldNormalPalette> SingularWorldNormals(uint32_t sceneModel, Read32 read) {
    uint32_t callback = 0, module = 0, bits = 0;
    if (!IsMainFighterModel(sceneModel, read) || !read(sceneModel + 0xD4, callback) || !read(callback + 4, module) ||
        !read(module + 0x50, bits))
        return {};
    const float scale = std::bit_cast<float>(bits);
    if (!std::isfinite(scale) || std::abs(scale) > 1e-6f)
        return {};
    uint32_t resource = 0, world = 0, attributes = 0, viewBase = 0, counts = 0;
    if (!read(sceneModel + 0xE8, resource) || !read(resource, bits) || bits != 0x4D444C30u ||
        !read(sceneModel + 0xEC, world) || !read(sceneModel + 0xF0, attributes) || !read(sceneModel + 0xF4, viewBase) ||
        !read(sceneModel + 0x100, counts))
        return {};
    const uint32_t views = counts >> 24, current = (counts >> 16) & 255, count = counts & 65535;
    if (!world || !attributes || !viewBase || !views || views > 16 || current >= views || !count || count > 8192)
        return {};
    const uint32_t viewStride = (count * 48 + 31) & ~31u;
    if (uint64_t(viewBase) + views * viewStride > UINT32_MAX || uint64_t(world) + count * 48 > UINT32_MAX ||
        uint64_t(attributes) + count * 4 > UINT32_MAX)
        return {};
    const uint32_t viewPositions = viewBase + current * viewStride;
    const auto floating = [&](uint32_t address, float& value) {
        uint32_t raw = 0;
        if (!read(address, raw))
            return false;
        value = std::bit_cast<float>(raw);
        return std::isfinite(value);
    };
    float camera[3][3]{};
    for (unsigned i = 0; i < 3; ++i)
        for (unsigned j = 0; j < 3; ++j)
            if (!floating(module + 0x54 + i * 16 + j * 4, camera[i][j]))
                return {};
    // World and view normal lengths agree only for a rigid camera transform.
    for (unsigned i = 0; i < 3; ++i)
        for (unsigned j = 0; j < 3; ++j) {
            float dot = 0.f;
            for (unsigned k = 0; k < 3; ++k)
                dot += camera[k][i] * camera[k][j];
            if (std::abs(dot - (i == j ? 1.f : 0.f)) > 1e-3f)
                return {};
        }
    auto palette = std::make_shared<WorldNormalPalette>();
    palette->resource = resource;
    palette->viewPositions = viewPositions;
    palette->matrices.resize(count);
    palette->valid.resize(count);
    bool anyValid = false;
    for (uint32_t n = 0; n < count; ++n) {
        uint32_t attribute = 0;
        if (!read(attributes + n * 4, attribute) || (attribute & 255) != 0)
            continue; // billboard
        auto& matrix = palette->matrices[n];
        float actual[3][3]{};
        bool valid = true;
        for (unsigned i = 0; i < 3; ++i)
            for (unsigned j = 0; j < 3; ++j) {
                valid &= floating(world + n * 48 + i * 16 + j * 4, matrix[i * 3 + j]);
                valid &= floating(viewPositions + n * 48 + i * 16 + j * 4, actual[i][j]);
            }
        if (!valid)
            continue;
        for (unsigned i = 0; i < 3; ++i)
            for (unsigned j = 0; j < 3; ++j) {
                const float expected =
                    camera[i][0] * matrix[j] + camera[i][1] * matrix[3 + j] + camera[i][2] * scale * matrix[6 + j];
                valid &= std::isfinite(expected) &&
                         std::abs(expected - actual[i][j]) <= 1e-4f * std::max(1.f, std::abs(expected));
            }
        if (valid) {
            const auto source = matrix;
            for (unsigned i = 0; i < 3; ++i)
                for (unsigned j = 0; j < 3; ++j)
                    matrix[i * 3 + j] =
                        camera[i][0] * source[j] + camera[i][1] * source[3 + j] + camera[i][2] * source[6 + j];
        }
        palette->valid[n] = valid;
        anyValid |= valid;
    }
    return anyValid ? palette : nullptr;
}
} // namespace FighterOutline
