#include <aurora/outline.h>
#include <aurora/aurora.h>
#include <aurora/gfx.h>
#include <dolphin/gx.h>
#include <dolphin/gx/GXAurora.h>
#include "gfx/common.hpp"
#include "gfx/efb_ram_copy.hpp"
#include "gfx/outline_state.hpp"
#include "gfx/pipeline_cache.hpp"
#include "gx/fifo.hpp"
#include "gx/gx.hpp"
#include "gx/pipeline.hpp"
#include "gx/command_processor.hpp"

#include <array>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <stdexcept>

extern "C" void GXCallDisplayListCompiled(const void*, uint32_t, uint64_t);

namespace {
using namespace aurora;
void require(bool ok, const char* message) {
    if (!ok)
        throw std::runtime_error(message);
}
using Pixels = std::array<uint8_t, 64 * 64 * 4>;
using Normals = std::array<std::array<float, 3>, 4>;
Normals lastNormals;
struct DepthFixture {
    float scale = 1.f;
    float angle = 0.f;
    bool reportScale = true;
    float sourceWorldZ = 1.f;
    unsigned sourceBinding = 0;
    unsigned paletteSlot = 0;
    bool indexedPalette = false;
};
struct ModelFixture {
    bool fighter = true;
    unsigned pass = 1;
    bool blended = false;
    bool flatMaterial = false;
    bool foregroundBlocker = false;
    bool teamBattle = false;
    // An orthographic projection covering the perspective one's picture of the quad (Brawl's off-screen bubble).
    bool orthographic = false;
};
enum class MaterialFixture {
    Flat,
    Diffuse,
    WhiteDiffuse,
    Layered,
    MaskedReflection,
    EnvironmentRegister,
    ConstantColor,
    SpecularAlphaRegister,
    SwappedSpecularAlphaRegister,
    StaticAlphaMask,
    DeadEnvironmentSelect,
    DeadEnvironmentZero,
    DeadEnvironmentEqual,
    ReflectionAddedToLayeredDiffuse,
    ReflectionAddedWithDiffuseGain,
    Count
};
bool has_uv(MaterialFixture material) {
    return material != MaterialFixture::Flat && material != MaterialFixture::ConstantColor;
}

std::array<uint8_t, 3> rgb(const Pixels& pixels, unsigned x, unsigned y) {
    const auto tile = ((y / 4) * 16 + x / 4) * 64;
    const auto offset = ((y % 4) * 4 + x % 4) * 2;
    return {pixels[tile + offset + 1], pixels[tile + offset + 32], pixels[tile + offset + 33]};
}
void color_near(const Pixels& pixels, const std::array<int, 3>& expected, const char* message, unsigned x = 42) {
    const auto actual = rgb(pixels, x, 32);
    for (unsigned i = 0; i < 3; ++i)
        if (std::abs(int(actual[i]) - expected[i]) > 1) {
            std::fprintf(stderr, "edge RGB: %u,%u,%u, expected %d,%d,%d\n", actual[0], actual[1], actual[2],
                         expected[0], expected[1], expected[2]);
            throw std::runtime_error(message);
        }
}

void independently_bound_surfaces() {
    alignas(32) static const float identity[3][4]{{1, 0, 0, 0}, {0, 1, 0, 0}, {0, 0, 1, 0}};
    GXSetArray(GX_POS_MTX_ARRAY, identity, sizeof(identity), sizeof(identity), true);
    gx::fifo::drain();
    // Both slots previously referred to one indexed matrix. Direct writes
    // replace those bindings before this independently bound pair is drawn.
    const uint8_t indexedLoads[]{0x20, 0, 0, 0xb0, 0, 0x20, 0, 0, 0xb0, 12};
    gx::fifo::process(indexedLoads, sizeof(indexedLoads), true);
    GXLoadPosMtxImm(identity, GX_PNMTX0);
    GXLoadPosMtxImm(identity, GX_PNMTX1);
    GXLoadNrmMtxImm(identity, GX_PNMTX0);
    GXLoadNrmMtxImm(identity, GX_PNMTX1);
    GXSetVtxDesc(GX_VA_PNMTXIDX, GX_DIRECT);
    GXSetOutlineModel(TRUE, 1, 20.f, FALSE, FALSE, FALSE);
    alignas(32) static std::array<uint8_t, 4096> list;
    constexpr float points[6][3]{{0, 0, -2}, {0, 1, -2}, {1, 0, -2}, {0, 0, -2}, {1, 0, -2}, {0, 0, -1}};
    GXBeginDisplayList(list.data(), list.size());
    GXBegin(GX_TRIANGLES, GX_VTXFMT0, 6);
    for (unsigned i = 0; i < 6; ++i) {
        GXMatrixIndex1u8(GX_VA_PNMTXIDX, i < 3 ? GX_PNMTX0 : GX_PNMTX1);
        GXPosition3f32(points[i][0], points[i][1], points[i][2]);
        GXNormal3f32(1, 0, 0);
        GXColor4u8(255, 0, 0, 255);
    }
    GXEnd();
    const auto size = GXEndDisplayList();
    GXCallDisplayListCompiled(list.data(), size, xxh3_hash_s(list.data(), size));
    GXSetOutlineModel(FALSE, 0, 0.f, FALSE, FALSE, FALSE);
    gx::fifo::drain();
    const auto* draw = gfx::get_last_draw_command<gx::DrawData>();
    require(draw && draw->outline.normals.size >= 6 * 3 * sizeof(float), "bound surfaces lost their normal stream");
    std::array<std::array<float, 3>, 6> normals;
    std::memcpy(normals.data(), gfx::staged_bytes(3, draw->outline.normals), sizeof(normals));
    require(normals[0] == std::array<float, 3>{0, 0, 1} && normals[3] == std::array<float, 3>{0, 1, 0},
            "direct matrix writes retained stale indexed bindings and welded separate surfaces");
}

void quad(float z, bool red, float shift = 0.f, unsigned listMode = 0, float warp = 0.f,
          MaterialFixture material = MaterialFixture::Flat, bool metal = false, DepthFixture depth = {},
          ModelFixture model = {}) {
    if (listMode == 7) {
        independently_bound_surfaces();
        return;
    }
    GXSetOutlineModel(model.fighter, model.pass, 20.0f, metal, model.flatMaterial, model.teamBattle);
    GXSetOutlineDepthScale(std::sin(depth.angle), 0.f, std::cos(depth.angle), depth.reportScale ? depth.scale : 1.f);
    alignas(32) static std::array<uint8_t, 4096> list;
    constexpr float points[4][2]{{-.5f, -.5f}, {-.5f, .5f}, {.5f, .5f}, {.5f, -.5f}};
    static std::array<std::array<float, 3>, 4> positions;
    // 8: the closed fixture's two sides as two draw commands of one list, which process() merges into one draw.
    const bool split = listMode == 8;
    const bool indexed = listMode == 5 || listMode == 6;
    const unsigned sides = listMode < 3 || split ? 2 : 1;
    if (indexed) {
        for (unsigned i = 0; i < 4; ++i)
            positions[i] = {points[i][0] + shift, points[i][1], z + (i == 0 ? warp : 0.f)};
        GXSetVtxDesc(GX_VA_POS, GX_INDEX8);
        GXSetArray(GX_VA_POS, positions.data(), sizeof(positions), sizeof(positions[0]), true);
        GXInvalidateVtxCache();
    }
    if (listMode)
        GXBeginDisplayList(list.data(), list.size());
    if (!split)
        GXBegin(GX_QUADS, GX_VTXFMT0, sides * 4);
    for (unsigned side = 0; side < sides; ++side) {
        if (split)
            GXBegin(GX_QUADS, GX_VTXFMT0, 4);
        for (unsigned i = 0; i < 4; ++i) {
            const auto& p = points[side ? 3 - i : i];
            if (depth.indexedPalette)
                GXMatrixIndex1u8(GX_VA_PNMTXIDX, depth.paletteSlot * 3);
            if (indexed)
                GXPosition1x8(i);
            else if (depth.scale == 0.f)
                GXPosition3f32(p[0], p[1], 0.f);
            else if (depth.scale != 1.f || depth.angle != 0.f)
                GXPosition3f32(std::cos(depth.angle) * p[0] - std::sin(depth.angle) * z, p[1],
                               (std::sin(depth.angle) * p[0] + std::cos(depth.angle) * z) / depth.scale);
            else
                GXPosition3f32(p[0] + shift, p[1], z);
            if (depth.scale != 1.f || depth.angle != 0.f)
                GXNormal3f32(p[0] * .7f, p[1] * .7f, .87f);
            else
                GXNormal3f32(p[0] * 1.41421356f, p[1] * 1.41421356f, 0.f);
            if (has_uv(material)) {
                GXColor4u8(64, 64, 64, 255);
                GXTexCoord2f32(.125f, .125f);
                if (material == MaterialFixture::Layered)
                    GXTexCoord2f32(.75f, .25f);
            } else
                GXColor4u8(red ? 255 : 0, 0, red ? 0 : 255, 255);
        }
        if (split)
            GXEnd();
    }
    if (!split)
        GXEnd();
    if (listMode) {
        const auto size = GXEndDisplayList();
        if (listMode == 1 || listMode == 4 || listMode == 6)
            GXCallDisplayListCompiled(list.data(), size, xxh3_hash_s(list.data(), size));
        else
            GXCallDisplayList(list.data(), size);
    }
    GXSetOutlineModel(FALSE, 0, 0.f, FALSE, FALSE, FALSE);
    GXSetOutlineDepthScale(0.f, 0.f, 1.f, 1.f);
    gx::fifo::drain();
    if (listMode) {
        const auto* draw = gfx::get_last_draw_command<gx::DrawData>();
        require(draw && draw->outline.normals.size > 0, "shape list did not produce an edge normal stream");
        require(!split || (draw->vtxCount == 8 && draw->outline.normals.size >= 8 * 3 * sizeof(float)),
                "a list's consecutive outlined draws did not merge with the normals of both");
        if (indexed)
            std::memcpy(lastNormals.data(), gfx::staged_bytes(3, draw->outline.normals), sizeof(lastNormals));
    }
}

Pixels render(unsigned splits, bool laterForeground = false, unsigned listMode = 0, float warp = 0.f,
              bool flash = false, MaterialFixture material = MaterialFixture::Flat, bool metal = false,
              DepthFixture depth = {}, bool bodyDepthWrite = true, bool bodyDepthTest = true,
              int interpolatedFrame = -1, ModelFixture model = {}, bool disableAfterSeal = false) {
    gx::g_gxState.clearColor = {.5f, .7f, .5f, 1.f};
    if (gpu::take_target_change())
        gfx::prewarm_for_sample_count(gpu::g_graphicsConfig.msaaSamples);
    require(gfx::begin_frame(), "frame begin failed");
    GXSetViewport(0, 0, 64, 64, 0, 1);
    GXSetScissor(0, 0, 64, 64);
    GXSetCullMode(GX_CULL_NONE);
    GXSetZMode(bodyDepthTest, GX_LEQUAL, bodyDepthWrite);
    GXSetBlendMode(model.blended ? GX_BM_BLEND : GX_BM_NONE, model.blended ? GX_BL_SRCALPHA : GX_BL_ONE,
                   model.blended ? GX_BL_INVSRCALPHA : GX_BL_ZERO, GX_LO_COPY);
    GXSetColorUpdate(TRUE);
    GXSetAlphaUpdate(TRUE);
    GXSetNumTexGens(0);
    GXSetNumChans(1);
    GXSetNumTevStages(flash ? 2 : 1);
    for (unsigned i = 0; i < 4; ++i)
        GXSetTevSwapMode(static_cast<GXTevStageID>(i), GX_TEV_SWAP0, GX_TEV_SWAP0);
    if (flash) {
        GXSetTevOrder(GX_TEVSTAGE1, GX_TEXCOORD_NULL, GX_TEXMAP_NULL, GX_COLOR_NULL);
        GXSetTevColorIn(GX_TEVSTAGE1, GX_CC_CPREV, GX_CC_C2, GX_CC_KONST, GX_CC_ZERO);
        GXSetTevColorOp(GX_TEVSTAGE1, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
        GXSetTevKColorSel(GX_TEVSTAGE1, GX_TEV_KCSEL_K0);
        GXSetTevAlphaIn(GX_TEVSTAGE1, GX_CA_ZERO, GX_CA_ZERO, GX_CA_ZERO, GX_CA_APREV);
        GXSetTevAlphaOp(GX_TEVSTAGE1, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
        GXSetTevKColor(GX_KCOLOR0, GXColor{128, 128, 128, 128});
        GXSetTevColor(GX_TEVREG2, GXColor{0, 0, 255, 255});
    }
    GXSetTevOrder(GX_TEVSTAGE0, GX_TEXCOORD_NULL, GX_TEXMAP_NULL, GX_COLOR0A0);
    GXSetTevOp(GX_TEVSTAGE0, GX_PASSCLR);
    GXSetChanCtrl(GX_COLOR0A0, FALSE, GX_SRC_REG, GX_SRC_VTX, GX_LIGHT_NULL, GX_DF_NONE, GX_AF_NONE);
    GXSetAlphaCompare(GX_ALWAYS, 0, GX_AOP_AND, GX_ALWAYS, 0);
    GXSetFog(GX_FOG_NONE, 0, 1, 1, 10, GXColor{0, 0, 0, 0});
    const float projection[]{0, 1, 0, 1, 0, -1.f / 9.f, -10.f / 9.f};
    const float orthographic[]{1, .5f, 0, .5f, 0, -1.f / 9.f, -10.f / 9.f};
    GXSetProjectionv(model.orthographic ? orthographic : projection);
    float identity[3][4]{{std::cos(depth.angle), 0, std::sin(depth.angle) * depth.scale, 0},
                         {0, 1, 0, 0},
                         {-std::sin(depth.angle), 0, std::cos(depth.angle) * depth.scale, 0}};
    if (depth.scale == 0.f)
        identity[2][3] = -2.f;
    GXLoadPosMtxImm(identity, depth.paletteSlot * 3);
    GXLoadNrmMtxImm(identity, depth.paletteSlot * 3);
    GXSetOutlineWorldNormals(nullptr, nullptr, 0, nullptr);
    if (depth.scale == 0.f) {
        alignas(32) static std::array<uint8_t, 48> positionMatrix;
        for (unsigned i = 0; i < 12; ++i) {
            const uint32_t bits = std::bit_cast<uint32_t>(identity[i / 4][i % 4]);
            for (unsigned b = 0; b < 4; ++b)
                positionMatrix[i * 4 + b] = bits >> (24 - b * 8);
        }
        GXSetArray(GX_POS_MTX_ARRAY, positionMatrix.data(), positionMatrix.size(), positionMatrix.size(), false);
        if (depth.reportScale) {
            float world[]{1, 0, 0, 0, 1, 0, 0, 0, depth.sourceWorldZ};
            const uint8_t valid[]{1};
            GXSetOutlineWorldNormals(world, valid, 1, positionMatrix.data());
            world[8] = 100.f; // FIFO must own the snapshot before the caller reuses its memory.
        }
        gx::fifo::drain();
        const uint8_t load[]{0x20, 0, 0, 0xb0, static_cast<uint8_t>(depth.paletteSlot * 12)};
        gx::fifo::process(load, sizeof(load), true);
        if (depth.sourceBinding != 0) {
            GXSetOutlineWorldNormals(nullptr, nullptr, 0, nullptr);
            gx::fifo::drain();
            if (depth.sourceBinding == 2)
                GXLoadPosMtxImm(identity, depth.paletteSlot * 3);
            if (depth.sourceBinding == 3)
                gx::fifo::process(load, sizeof(load), true);
        }
    }

    GXSetCurrentMtx(depth.paletteSlot * 3);
    GXClearVtxDesc();
    GXSetVtxDesc(GX_VA_POS, GX_DIRECT);
    if (depth.indexedPalette)
        GXSetVtxDesc(GX_VA_PNMTXIDX, GX_DIRECT);
    GXSetVtxDesc(GX_VA_NRM, GX_DIRECT);
    GXSetVtxDesc(GX_VA_CLR0, GX_DIRECT);
    GXSetVtxAttrFmt(GX_VTXFMT0, GX_VA_POS, GX_POS_XYZ, GX_F32, 0);
    GXSetVtxAttrFmt(GX_VTXFMT0, GX_VA_NRM, GX_NRM_XYZ, GX_F32, 0);
    GXSetVtxAttrFmt(GX_VTXFMT0, GX_VA_CLR0, GX_CLR_RGBA, GX_RGBA8, 0);
    if (has_uv(material)) {
        alignas(
            32) static std::array<std::array<std::array<uint8_t, 64>, 3>, static_cast<size_t>(MaterialFixture::Count)>
            textureSets;
        auto& texels = textureSets[static_cast<size_t>(material)];
        auto fill = [&](unsigned t, GXColor c) {
            for (unsigned i = 0; i < 16; ++i) {
                texels[t][i * 2] = c.a;
                texels[t][i * 2 + 1] = c.r;
                texels[t][32 + i * 2] = c.g;
                texels[t][33 + i * 2] = c.b;
            }
        };
        fill(0, material == MaterialFixture::Diffuse        ? GXColor{255, 128, 64, 255}
                : material == MaterialFixture::WhiteDiffuse ? GXColor{255, 255, 255, 255}
                                                            : GXColor{0, 0, 255, 255});
        fill(1, GXColor{0, 0, 255, 255});
        fill(2, GXColor{0, 255, 0, 255});
        if (material == MaterialFixture::Layered) {
            for (unsigned i = 0; i < 16; ++i) {
                const bool left = i % 4 == 0;
                texels[1][i * 2] = 128;
                texels[1][i * 2 + 1] = left ? 255 : 0;
                texels[1][32 + i * 2] = left ? 0 : 255;
                texels[1][33 + i * 2] = 0;
            }
        } else if (material == MaterialFixture::MaskedReflection)
            fill(0, GXColor{128, 128, 128, 255});
        for (unsigned i = 0; i < 3; ++i) {
            GXTexObj texture;
            GXInitTexObj(&texture, texels[i].data(), 4, 4, GX_TF_RGBA8, GX_CLAMP, GX_CLAMP, FALSE);
            GXInitTexObjLOD(&texture, GX_NEAR, GX_NEAR, 0, 0, 0, FALSE, FALSE, GX_ANISO_1);
            GXLoadTexObj(&texture, static_cast<GXTexMapID>(GX_TEXMAP0 + i));
        }
        GXSetNumTexGens((material == MaterialFixture::Diffuse || material == MaterialFixture::WhiteDiffuse) ? 1 : 2);
        GXSetTexCoordGen2(GX_TEXCOORD0, GX_TG_MTX2x4, GX_TG_TEX0, GX_IDENTITY, FALSE, GX_PTIDENTITY);
        GXSetVtxDesc(GX_VA_TEX0, GX_DIRECT);
        GXSetVtxAttrFmt(GX_VTXFMT0, GX_VA_TEX0, GX_TEX_ST, GX_F32, 0);
        GXSetTevOrder(GX_TEVSTAGE0, GX_TEXCOORD0, GX_TEXMAP0, GX_COLOR0A0);
        GXSetTevOp(GX_TEVSTAGE0, GX_MODULATE);
        GXSetTevColorOp(GX_TEVSTAGE0, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_4, TRUE, GX_TEVPREV);
        if (material == MaterialFixture::Layered) {
            GXSetVtxDesc(GX_VA_TEX1, GX_DIRECT);
            GXSetVtxAttrFmt(GX_VTXFMT0, GX_VA_TEX1, GX_TEX_ST, GX_F32, 0);
            GXSetTexCoordGen2(GX_TEXCOORD1, GX_TG_MTX2x4, GX_TG_TEX1, GX_IDENTITY, FALSE, GX_PTIDENTITY);
            GXSetNumTevStages(3);
            GXSetTevOp(GX_TEVSTAGE0, GX_REPLACE);
            GXSetTevOrder(GX_TEVSTAGE1, GX_TEXCOORD1, GX_TEXMAP1, GX_COLOR_NULL);
            GXSetTevColorIn(GX_TEVSTAGE1, GX_CC_CPREV, GX_CC_TEXC, GX_CC_TEXA, GX_CC_ZERO);
            GXSetTevColorOp(GX_TEVSTAGE1, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
            GXSetTevAlphaIn(GX_TEVSTAGE1, GX_CA_ZERO, GX_CA_ZERO, GX_CA_ZERO, GX_CA_APREV);
            GXSetTevAlphaOp(GX_TEVSTAGE1, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
            GXSetTevOrder(GX_TEVSTAGE2, GX_TEXCOORD_NULL, GX_TEXMAP_NULL, GX_COLOR0A0);
            GXSetTevColorIn(GX_TEVSTAGE2, GX_CC_ZERO, GX_CC_CPREV, GX_CC_RASC, GX_CC_ZERO);
            GXSetTevColorOp(GX_TEVSTAGE2, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_4, TRUE, GX_TEVPREV);
            GXSetTevAlphaIn(GX_TEVSTAGE2, GX_CA_ZERO, GX_CA_ZERO, GX_CA_ZERO, GX_CA_APREV);
            GXSetTevAlphaOp(GX_TEVSTAGE2, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
        } else if (material == MaterialFixture::DeadEnvironmentSelect ||
                   material == MaterialFixture::DeadEnvironmentZero ||
                   material == MaterialFixture::DeadEnvironmentEqual) {
            GXSetTexCoordGen2(GX_TEXCOORD1, GX_TG_MTX2x4, GX_TG_NRM, GX_IDENTITY, TRUE, GX_PTIDENTITY);
            GXSetNumTevStages(2);
            GXSetTevColorOp(GX_TEVSTAGE0, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
            GXSetTevOrder(GX_TEVSTAGE1, GX_TEXCOORD1, GX_TEXMAP2, GX_COLOR_NULL);
            if (material == MaterialFixture::DeadEnvironmentSelect)
                GXSetTevColorIn(GX_TEVSTAGE1, GX_CC_TEXC, GX_CC_CPREV, GX_CC_ONE, GX_CC_ZERO);
            else if (material == MaterialFixture::DeadEnvironmentZero)
                GXSetTevColorIn(GX_TEVSTAGE1, GX_CC_CPREV, GX_CC_TEXC, GX_CC_ZERO, GX_CC_ZERO);
            else
                GXSetTevColorIn(GX_TEVSTAGE1, GX_CC_CPREV, GX_CC_CPREV, GX_CC_TEXC, GX_CC_ZERO);
            GXSetTevColorOp(GX_TEVSTAGE1, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_4, TRUE, GX_TEVPREV);
            GXSetTevAlphaIn(GX_TEVSTAGE1, GX_CA_ZERO, GX_CA_ZERO, GX_CA_ZERO, GX_CA_APREV);
            GXSetTevAlphaOp(GX_TEVSTAGE1, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
        } else if (material == MaterialFixture::SpecularAlphaRegister ||
                   material == MaterialFixture::SwappedSpecularAlphaRegister ||
                   material == MaterialFixture::StaticAlphaMask) {
            const bool staticMask = material == MaterialFixture::StaticAlphaMask;
            const bool swapped = material == MaterialFixture::SwappedSpecularAlphaRegister;
            GXSetNumChans(2);
            GXSetChanMatColor(GX_COLOR1A1, GXColor{255, 255, 255, 128});
            GXSetChanCtrl(GX_COLOR1, staticMask || swapped, GX_SRC_REG, GX_SRC_REG, GX_LIGHT_NULL, GX_DF_NONE,
                          GX_AF_SPEC);
            GXSetChanCtrl(GX_ALPHA1, !staticMask && !swapped, GX_SRC_REG, GX_SRC_REG, GX_LIGHT_NULL, GX_DF_NONE,
                          GX_AF_SPEC);
            GXSetNumTevStages(4);
            GXSetTevOrder(GX_TEVSTAGE0, GX_TEXCOORD_NULL, GX_TEXMAP_NULL, GX_COLOR1A1);
            GXSetTevColorIn(GX_TEVSTAGE0, GX_CC_ZERO, GX_CC_ZERO, GX_CC_ZERO, GX_CC_ZERO);
            GXSetTevColorOp(GX_TEVSTAGE0, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVREG0);
            GXSetTevAlphaIn(GX_TEVSTAGE0, GX_CA_ZERO, GX_CA_ZERO, GX_CA_ZERO, GX_CA_RASA);
            GXSetTevAlphaOp(GX_TEVSTAGE0, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVREG0);
            if (swapped) {
                GXSetTevSwapModeTable(GX_TEV_SWAP1, GX_CH_RED, GX_CH_GREEN, GX_CH_BLUE, GX_CH_RED);
                GXSetTevSwapMode(GX_TEVSTAGE0, GX_TEV_SWAP1, GX_TEV_SWAP0);
            }
            GXSetTevOrder(GX_TEVSTAGE1, GX_TEXCOORD0, GX_TEXMAP1, GX_COLOR_NULL);
            GXSetTevOp(GX_TEVSTAGE1, GX_REPLACE);
            GXSetTevOrder(GX_TEVSTAGE2, GX_TEXCOORD0, GX_TEXMAP2, GX_COLOR1A1);
            GXSetTevColorIn(GX_TEVSTAGE2, GX_CC_CPREV, GX_CC_TEXC, staticMask ? GX_CC_RASA : GX_CC_A0, GX_CC_ZERO);
            GXSetTevColorOp(GX_TEVSTAGE2, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
            GXSetTevAlphaIn(GX_TEVSTAGE2, GX_CA_ZERO, GX_CA_ZERO, GX_CA_ZERO, GX_CA_APREV);
            GXSetTevAlphaOp(GX_TEVSTAGE2, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
            GXSetTevOrder(GX_TEVSTAGE3, GX_TEXCOORD_NULL, GX_TEXMAP_NULL, GX_COLOR0A0);
            GXSetTevColorIn(GX_TEVSTAGE3, GX_CC_ZERO, GX_CC_CPREV, GX_CC_RASC, GX_CC_ZERO);
            GXSetTevColorOp(GX_TEVSTAGE3, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_4, TRUE, GX_TEVPREV);
            GXSetTevAlphaIn(GX_TEVSTAGE3, GX_CA_ZERO, GX_CA_ZERO, GX_CA_ZERO, GX_CA_APREV);
            GXSetTevAlphaOp(GX_TEVSTAGE3, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
        } else if (material == MaterialFixture::ReflectionAddedToLayeredDiffuse ||
                   material == MaterialFixture::ReflectionAddedWithDiffuseGain) {
            const bool gain = material == MaterialFixture::ReflectionAddedWithDiffuseGain;
            GXSetTexCoordGen2(GX_TEXCOORD1, GX_TG_MTX2x4, GX_TG_NRM, GX_IDENTITY, TRUE, GX_PTIDENTITY);
            GXSetNumTevStages(3);
            GXSetTevOrder(GX_TEVSTAGE0, GX_TEXCOORD1, GX_TEXMAP0, GX_COLOR_NULL);
            GXSetTevOp(GX_TEVSTAGE0, GX_REPLACE);
            GXSetTevColorOp(GX_TEVSTAGE0, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVREG0);
            GXSetTevAlphaOp(GX_TEVSTAGE0, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVREG0);
            GXSetTevOrder(GX_TEVSTAGE1, GX_TEXCOORD0, GX_TEXMAP1, GX_COLOR0A0);
            GXSetTevOp(GX_TEVSTAGE1, gain ? GX_MODULATE : GX_REPLACE);
            if (gain)
                GXSetTevColorIn(GX_TEVSTAGE1, GX_CC_ZERO, GX_CC_TEXC, GX_CC_RASC, GX_CC_ZERO);
            GXSetTevColorOp(GX_TEVSTAGE1, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
            GXSetTevOrder(GX_TEVSTAGE2, GX_TEXCOORD0, GX_TEXMAP2, GX_COLOR_NULL);
            GXSetTevColorIn(GX_TEVSTAGE2, GX_CC_CPREV, gain ? GX_CC_ZERO : GX_CC_TEXC, gain ? GX_CC_ZERO : GX_CC_HALF,
                            GX_CC_C0);
            GXSetTevColorOp(GX_TEVSTAGE2, GX_TEV_ADD, GX_TB_ZERO, gain ? GX_CS_SCALE_4 : GX_CS_SCALE_1, TRUE,
                            GX_TEVPREV);
            GXSetTevAlphaIn(GX_TEVSTAGE2, GX_CA_ZERO, GX_CA_ZERO, GX_CA_ZERO, GX_CA_APREV);
            GXSetTevAlphaOp(GX_TEVSTAGE2, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
        } else if (material == MaterialFixture::MaskedReflection || material == MaterialFixture::EnvironmentRegister) {
            const bool registerEnv = material == MaterialFixture::EnvironmentRegister;
            GXSetTexCoordGen2(GX_TEXCOORD1, GX_TG_MTX2x4, GX_TG_NRM, GX_IDENTITY, TRUE, GX_PTIDENTITY);
            GXSetNumTevStages(4);
            GXSetTevOrder(GX_TEVSTAGE0, registerEnv ? GX_TEXCOORD1 : GX_TEXCOORD0,
                          registerEnv ? GX_TEXMAP2 : GX_TEXMAP0, GX_COLOR_NULL);
            GXSetTevOp(GX_TEVSTAGE0, GX_REPLACE);
            GXSetTevColorOp(GX_TEVSTAGE0, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVREG0);
            GXSetTevAlphaOp(GX_TEVSTAGE0, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVREG0);
            GXSetTevOrder(GX_TEVSTAGE1, GX_TEXCOORD0, GX_TEXMAP1, GX_COLOR_NULL);
            GXSetTevOp(GX_TEVSTAGE1, GX_REPLACE);
            GXSetTevOrder(GX_TEVSTAGE2, registerEnv ? GX_TEXCOORD_NULL : GX_TEXCOORD1,
                          registerEnv ? GX_TEXMAP_NULL : GX_TEXMAP2, GX_COLOR_NULL);
            GXSetTevColorIn(GX_TEVSTAGE2, GX_CC_CPREV, registerEnv ? GX_CC_C0 : GX_CC_TEXC,
                            registerEnv ? GX_CC_HALF : GX_CC_C0, GX_CC_ZERO);
            GXSetTevColorOp(GX_TEVSTAGE2, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
            GXSetTevAlphaIn(GX_TEVSTAGE2, GX_CA_ZERO, GX_CA_ZERO, GX_CA_ZERO, GX_CA_APREV);
            GXSetTevAlphaOp(GX_TEVSTAGE2, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
            GXSetTevOrder(GX_TEVSTAGE3, GX_TEXCOORD_NULL, GX_TEXMAP_NULL, GX_COLOR0A0);
            GXSetTevColorIn(GX_TEVSTAGE3, GX_CC_ZERO, GX_CC_CPREV, GX_CC_RASC, GX_CC_ZERO);
            GXSetTevColorOp(GX_TEVSTAGE3, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_4, TRUE, GX_TEVPREV);
            GXSetTevAlphaIn(GX_TEVSTAGE3, GX_CA_ZERO, GX_CA_ZERO, GX_CA_ZERO, GX_CA_APREV);
            GXSetTevAlphaOp(GX_TEVSTAGE3, GX_TEV_ADD, GX_TB_ZERO, GX_CS_SCALE_1, TRUE, GX_TEVPREV);
        }
    } else if (material == MaterialFixture::ConstantColor) {
        GXSetTevColor(GX_TEVREG0, GXColor{64, 128, 255, 255});
        GXSetTevColorIn(GX_TEVSTAGE0, GX_CC_ZERO, GX_CC_ZERO, GX_CC_ZERO, GX_CC_C0);
        GXSetTevAlphaIn(GX_TEVSTAGE0, GX_CA_ZERO, GX_CA_ZERO, GX_CA_ZERO, GX_CA_A0);
    }
    quad(laterForeground ? -2.001f : -2.f, !laterForeground, 0.f, listMode, warp, material, metal, depth, model);
    for (unsigned i = 0; i < splits; ++i)
        gfx::split_staging_batch();
    // Exercise both a hidden body and a later foreground body crossing an earlier shell.
    if (bodyDepthWrite)
        quad(laterForeground ? -2.f : -2.001f, laterForeground, laterForeground ? .05f : 0.f, listMode, warp, material,
             metal, depth, model);
    if (model.foregroundBlocker)
        quad(-1.999f, false, .2f, 0, 0.f, MaterialFixture::Flat, false, {}, {false, 1, false, false});
    auto texture = gfx::new_render_texture(64, 64, GX_TF_RGBA8, "Outline stencil regression");
    gfx::resolve_pass(texture, {0, 0, 64, 64}, false, false, false, {0.f, 0.f, 0.f, 1.f}, 0.f, GX_TF_RGBA8, nullptr,
                      false, nullptr, false, 1.f, false, false, true);
    Pixels pixels{};
    gfx::efb_ram::schedule(pixels.data(), 64, 64, GX_TF_RGBA8, texture);
    require(gfx::efb_ram::prepare_downloads(), "readback preparation failed");
    gpu::Encoder encoder;
    gfx::end_frame(encoder);
    if (interpolatedFrame >= 0)
        require(gx::has_interpolated_frame(), "source-normal fixture did not produce an inserted frame");
    if (disableAfterSeal) {
        gfx::SealedFrame sealed;
        gfx::seal_frame(sealed);
        aurora_set_outline_style(0.f, 0.f);
        require(gpu::take_target_change(), "switching off did not replace the depth target");
        gfx::render(sealed, encoder, interpolatedFrame);
    } else {
        gfx::render(encoder, interpolatedFrame);
    }
    gfx::efb_ram::encode_downloads(encoder);
    encoder.submit();
    require(gfx::efb_ram::complete_downloads(), "readback failed");
    gfx::after_submit();
    return pixels;
}
} // namespace

int main(int argc, char** argv) {
    if (argc != 2 && argc != 3)
        return 2;
    const unsigned samples = argc == 3 ? std::strtoul(argv[2], nullptr, 10) : 1;
    if (samples != 1 && samples != 2 && samples != 4 && samples != 8)
        return 2;
    std::filesystem::create_directories(argv[1]);
    // The fixture drains and inspects GX state on this thread. gx_worker reads the C runtime's environment
    // (std::getenv), which SDL_setenv_unsafe does not change on Windows.
#ifdef _WIN32
    _putenv_s("AURORA_GX_THREAD", "0");
#else
    setenv("AURORA_GX_THREAD", "0", 1);
#endif
    AuroraConfig config{};
    config.appName = "Outline render regression";
    config.userPath = config.cachePath = argv[1];
    config.desiredBackend = BACKEND_VULKAN;
    config.windowWidth = config.windowHeight = 64;
    config.msaa = samples;
    aurora_initialize(argc, argv, &config);
    try {
        require(gfx::get_sample_count() == samples, "requested MSAA count was not activated");
        alignas(32) static std::array<uint8_t, 32768> fifo;
        GXInit(fifo.data(), fifo.size());
        gx::g_gxState.viewportPolicy = AURORA_VIEWPORT_NATIVE;
        aurora_set_skip_unready_pipelines(false);
        require(gpu::g_depthBuffer.texture->format == SDL_GPU_TEXTUREFORMAT_D32_FLOAT,
                "startup with outlines off allocated stencil");
        aurora_set_outline_3ds_style(1.f);
        const auto control = render(false);
        require(gpu::g_depthBuffer.texture->format != SDL_GPU_TEXTUREFORMAT_D32_FLOAT,
                "3DS outlines did not acquire stencil");
        require(render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {}, true, true, -1, {}, true) == control,
                "disabling outlines changed a previously sealed frame");
        require(gpu::g_depthBuffer.texture->format == SDL_GPU_TEXTUREFORMAT_D32_FLOAT,
                "off did not restore depth-only rendering");
        const auto tile = ((32 / 4) * 16 + 32 / 4) * 64;
        require(control[tile + 1] == 255, "control lost the foreground body");
        aurora_set_outline_3ds_style(1.f);
        require(render(0) == control, "re-enabling outlines changed the frame");
        const auto depth = gpu::g_depthBuffer.texture;
        gfx::outline::set_3ds_style(1.34f);
        const auto thickest = render(0);
        require(gpu::g_depthBuffer.texture == depth, "width-only change recreated the depth buffer");
        require(thickest != control, "Thickest did not widen the normal outline");
        require(thickest[tile + 1] == control[tile + 1], "Thickest changed the foreground body");
        require(thickest == render(4), "staging continuation changed Thickest pixels");
        gfx::outline::set_3ds_style(1.f);
        require(control == render(true), "staging continuation changed masked outline pixels");
        require(render(false, true) == render(true, true), "split shell occluded a later opaque surface");
        require(control == render(4), "empty continuations lost the retained shell or mask");
        for (unsigned mode : {1u, 2u, 8u}) {
            require(control == render(0, false, mode), "shape normal stream changed the closed fixture");
            require(control == render(4, false, mode), "staging continuation lost shape normal stream");
        }
        const auto open = render(0, false, 3);
        require(open != control, "open mesh kept body normals instead of reconstructed boundary normals");
        require(open == render(0, false, 4), "compiled and fallback shape reconstruction differ");
        const auto indexed = render(0, false, 5);
        const auto morphed = render(0, false, 5, .75f);
        const auto morphedNormals = lastNormals;
        require(indexed != morphed, "indexed position mutation did not reach the renderer");
        gx::fifo::clear_compiled_draw_lists();
        require(morphed == render(0, false, 5, .75f), "geometry cache reused normals after indexed positions changed");
        require(morphedNormals == lastNormals, "geometry cache reused normals after indexed positions changed");
        require(morphed == render(0, false, 6, .75f), "compiled indexed reconstruction differs from fallback");
        render(0, false, 7);
        gfx::outline::set_3ds_profile(0);
        color_near(render(0), {128, 0, 0}, "standard edge color did not multiply the framebuffer");
        const auto renderModel = [&](ModelFixture model, unsigned splits = 0) {
            return render(splits, false, 0, 0.f, false, MaterialFixture::Flat, false, {}, true, true, -1, model);
        };
        gfx::outline::set_3ds_style(1.25f);
        const auto teamReference = renderModel({});
        const auto teamMetalReference = render(0, false, 0, 0.f, false, MaterialFixture::Flat, true);
        const ModelFixture team{true, 1, false, false, false, true};
        for (const float width : {1.f, .66f}) {
            gfx::outline::set_3ds_style(width);
            require(renderModel(team) == teamReference, "team battle did not select the original 1.25 width");
            require(renderModel(team, 4) == teamReference, "staging continuation lost the team width override");
            require(renderModel({}) != teamReference, "team width leaked into a solo fighter");
            require(render(0, false, 0, 0.f, false, MaterialFixture::Flat, true, {}, true, true, -1, team) ==
                        teamMetalReference,
                    "metal minimum width replaced the team battle width");
        }
        gfx::outline::set_3ds_style(0.f);
        color_near(renderModel(team), {128, 179, 128}, "team battle re-enabled disabled outlines");
        require(gpu::g_depthBuffer.texture->format == SDL_GPU_TEXTUREFORMAT_D32_FLOAT,
                "disabling outlines retained stencil");
        gfx::outline::set_style(.0035f, .3f);
        require(renderModel(team) == renderModel({}), "team battle changed classic outline width");
        gfx::outline::set_3ds_style(1.f);
        const auto flatMaterial = renderModel({true, 1, false, true});
        color_near(flatMaterial, {255, 0, 0}, "flat fighter material inherited the stage multiply color");
        require(flatMaterial == renderModel({true, 1, false, true}, 4),
                "staging continuation lost the flat edge material");
        for (unsigned profile : {1u, 2u}) {
            gfx::outline::set_3ds_profile(profile);
            color_near(renderModel({true, 1, false, true}), {255, 0, 0},
                       "flat material did not override the stage edge mode and color");
        }
        gfx::outline::set_3ds_profile(0);
        const auto metalFlat =
            render(0, false, 0, 0.f, false, MaterialFixture::Flat, true, {}, true, true, -1, {true, 1, false, true});
        require(metalFlat == render(0, false, 0, 0.f, false, MaterialFixture::Flat, true),
                "metal status did not override the flat edge material");
        gfx::outline::set_style(.0035f, .3f);
        const auto classicFlat = render(0, false, 0, 0.f, false, MaterialFixture::Flat, false,
                                        {1.f, 0.f, true, 1.f, 0, 0, true}, true, true, -1, {true, 1, false, true});
        require(classicFlat ==
                    render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {1.f, 0.f, true, 1.f, 0, 0, true}),
                "flat material changed the classic outline mode");
        gfx::outline::set_3ds_style(1.f);
        const auto flatOccluded = renderModel({true, 1, false, true, true});
        color_near(flatOccluded, {0, 0, 255}, "flat edge retained depth bias and crossed its foreground occluder");
        require(flatOccluded == renderModel({true, 1, false, true, true}, 4),
                "retained flat edge crossed its foreground occluder");
        const auto opaqueBlend = renderModel({true, 1, true});
        require(opaqueBlend == render(0), "opaque fighter pass lost its shell when blending was enabled");
        for (const ModelFixture model : {ModelFixture{false, 1, false}, ModelFixture{true, 2, false}}) {
            const auto bodyOnly = renderModel(model);
            color_near(bodyOnly, {128, 179, 128}, "non-fighter or XLU draw received an outline shell");
            require(bodyOnly == renderModel(model, 4), "staging continuation outlined an excluded model pass");
            require(bodyOnly != opaqueBlend, "model-pass fixture did not distinguish an admitted shell");
        }
        {
            // The shell's push is a share of the picture's height. Under perspective the distance in it is divided
            // out again; an orthographic projection divides by nothing, and with the distance kept (20 here) the
            // shell was twice the perspective one (bug report #924: an off-screen fighter's bubble filled with it).
            const ModelFixture ortho{true, 1, false, false, false, false, true};
            const auto perspectiveShell = renderModel({}), orthoShell = renderModel(ortho);
            gfx::outline::set_3ds_style(0.f);
            const auto perspectiveBody = renderModel({}), orthoBody = renderModel(ortho);
            gfx::outline::set_3ds_style(1.f);
            const auto changed = [](const Pixels& a, const Pixels& b) {
                size_t n = 0;
                for (size_t i = 0; i < a.size(); i += 4)
                    n += std::memcmp(&a[i], &b[i], 3) != 0;
                return n;
            };
            const size_t perspectiveEdge = changed(perspectiveShell, perspectiveBody),
                         orthoEdge = changed(orthoShell, orthoBody);
            std::fprintf(stderr, "edge pixels: perspective %zu, orthographic %zu\n", perspectiveEdge, orthoEdge);
            require(perspectiveEdge > 0, "perspective fixture lost its shell");
            require(orthoEdge * 2 < perspectiveEdge, "orthographic shell kept the model distance in its width");
        }
        const auto noBodyDepthWrite = render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {}, false);
        color_near(noBodyDepthWrite, {128, 0, 0}, "opaque material without body depth writes lost its edge pass");
        require(noBodyDepthWrite == render(4, false, 0, 0.f, false, MaterialFixture::Flat, false, {}, false),
                "staging continuation lost the independent edge depth state");
        const auto noBodyDepthTest = render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {}, false, false);
        color_near(noBodyDepthTest, {128, 0, 0}, "opaque material without body depth testing lost its edge pass");
        require(noBodyDepthTest == render(4, false, 0, 0.f, false, MaterialFixture::Flat, false, {}, false, false),
                "staging continuation lost the independent edge depth test");
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::Diffuse), {128, 90, 32},
                   "edge color lost the diffuse x4 gain for baked vertex AO");
        const auto whiteEdge = render(0, false, 0, 0.f, false, MaterialFixture::WhiteDiffuse);
        color_near(whiteEdge, {96, 134, 96}, "white reconstructed material lost its visible multiply edge");
        require(whiteEdge == render(4, false, 0, 0.f, false, MaterialFixture::WhiteDiffuse),
                "staging continuation changed white-material edge visibility");
        color_near(whiteEdge, {255, 255, 255}, "edge contrast changed the white body", 32);
        color_near(render(0, false, 0, 0.f, true, MaterialFixture::WhiteDiffuse), {48, 67, 112},
                   "hit tint was applied before reconstructed-edge contrast");
        gfx::outline::set_3ds_profile(2);
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::WhiteDiffuse), {51, 72, 51},
                   "white-material contrast changed an already-dark stage multiplier");
        gfx::outline::set_3ds_profile(3);
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::WhiteDiffuse), {102, 102, 102},
                   "white-material contrast changed opaque edge colors");
        gfx::outline::set_3ds_profile(0);
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::Layered), {0, 90, 64},
                   "layered diffuse color lost alpha composition or its second UV set");
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::MaskedReflection), {0, 0, 128},
                   "mask-first material baked the mask or reflection instead of the diffuse color");
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::EnvironmentRegister), {0, 0, 128},
                   "environment color leaked through a TEV register into the bake");
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::SpecularAlphaRegister), {0, 0, 128},
                   "specular alpha leaked through a TEV register into the bake");
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::SwappedSpecularAlphaRegister), {0, 0, 128},
                   "swapped specular RGB leaked through alpha into the bake");
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::StaticAlphaMask), {0, 90, 64},
                   "specular RGB discarded an independent unlit alpha mask");
        for (auto material : {MaterialFixture::DeadEnvironmentSelect, MaterialFixture::DeadEnvironmentZero,
                              MaterialFixture::DeadEnvironmentEqual}) {
            const auto staticDiffuse = render(0, false, 0, 0.f, false, material);
            color_near(staticDiffuse, {0, 0, 128}, "dead reflection operand discarded the diffuse gain");
            require(staticDiffuse == render(4, false, 0, 0.f, false, material),
                    "staging continuation changed static diffuse color");
        }
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::ConstantColor), {32, 90, 128},
                   "untextured material color was replaced by white");
        for (auto material :
             {MaterialFixture::ReflectionAddedToLayeredDiffuse, MaterialFixture::ReflectionAddedWithDiffuseGain}) {
            const auto diffuse = render(0, false, 0, 0.f, false, material);
            color_near(diffuse,
                       material == MaterialFixture::ReflectionAddedToLayeredDiffuse ? std::array<int, 3>{0, 90, 64}
                                                                                    : std::array<int, 3>{0, 0, 128},
                       "reflection removal discarded a diffuse layer or its gain");
            require(diffuse == render(4, false, 0, 0.f, false, material),
                    "staging continuation changed additive-reflection diffuse color");
        }
        color_near(render(0, false, 0, 0.f, true), {64, 0, 64},
                   "hit tint was not mixed before destination multiplication");
        const auto metal = render(0, false, 0, 0.f, false, MaterialFixture::Flat, true);
        color_near(metal, {31, 38, 31}, "metal edge did not use recovered RGBA and alpha blending");
        const auto edgeTile = ((32 / 4) * 16 + 42 / 4) * 64;
        const auto edgeOffset = ((32 % 4) * 4 + 42 % 4) * 2;
        require(metal[edgeTile + edgeOffset] == 220, "metal edge alpha did not replace destination alpha");
        color_near(render(0, false, 0, 0.f, true, MaterialFixture::Flat, true), {16, 19, 135},
                   "hit tint was not mixed into metal RGBA before alpha blending");
        require(metal == render(4, false, 0, 0.f, false, MaterialFixture::Flat, true),
                "staging continuation lost the metal edge state");
        gfx::outline::set_3ds_style(.66f);
        const auto thinMetal = render(0, false, 0, 0.f, false, MaterialFixture::Flat, true);
        require(thinMetal == metal, "metal outline lost the original one-times minimum width");
        require(thinMetal == render(4, false, 0, 0.f, false, MaterialFixture::Flat, true),
                "staging continuation lost the metal minimum width");
        require(render(0) != control, "metal minimum width leaked into the next normal fighter");
        for (const float width : {1.34f, 1.5f}) {
            gfx::outline::set_3ds_style(width);
            require(render(0, false, 0, 0.f, false, MaterialFixture::Flat, true) != metal,
                    "metal minimum width replaced a larger user width");
        }
        gfx::outline::set_3ds_style(0.f);
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::Flat, true), {128, 179, 128},
                   "metal minimum width re-enabled disabled outlines");
        gfx::outline::set_3ds_style(1.f);
        color_near(render(0), {128, 0, 0}, "metal override leaked into the next normal fighter draw");
        for (float angle : {0.f, .6435011088f}) {
            const auto flattened = render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {.25f, angle, true});
            color_near(flattened, {128, 179, 128}, "depth-scaled normal was normalized after flattening");
            const auto inner = rgb(flattened, 41, 32);
            require(inner[0] >= 127 && inner[1] <= 1 && inner[2] <= 1,
                    "depth compensation removed the expected inner edge pixel");
            color_near(render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {.25f, angle, false}), {128, 0, 0},
                       "uncompensated fixture failed to expose the depth-scale error");
            require(flattened == render(4, false, 0, 0.f, false, MaterialFixture::Flat, false, {.25f, angle, true}),
                    "staging continuation lost the outline depth scale");
        }
        const auto zeroDepth = render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {0.f, 0.f, true, 1.f});
        color_near(zeroDepth, {128, 179, 128}, "zero depth normalized a flattened normal");
        const auto zeroEdge = rgb(zeroDepth, 41, 32);
        require(zeroEdge[1] < 178, "zero depth lost the original-order edge coverage");
        const auto compactedWorld =
            render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {0.f, 0.f, true, 2.f, 0, 5});
        require(compactedWorld != zeroDepth, "compacted position palette selected the wrong source normal slot");
        const auto zeroScaledWorld =
            render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {0.f, 0.f, true, 2.f});
        color_near(zeroScaledWorld, {128, 179, 128}, "singular source-world scale expanded the edge", 41);
        require(zeroDepth != zeroScaledWorld, "different unflattened normals shared one singular normalization");
        require(compactedWorld == zeroScaledWorld, "source-normal compaction changed the edge displacement");
        require(compactedWorld ==
                    render(4, false, 0, 0.f, false, MaterialFixture::Flat, false, {0.f, 0.f, true, 2.f, 0, 5}),
                "staging continuation lost the compacted source normal");
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {0.f, 0.f, false, 1.f, 0, 5}),
                   {128, 0, 0}, "compacted source normal retained another slot's validity");
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {0.f, 0.f, false}), {128, 0, 0},
                   "missing source data did not expose the singular normalization error");
        require(zeroDepth == render(4, false, 0, 0.f, false, MaterialFixture::Flat, false, {0.f, 0.f, true}),
                "staging continuation lost the unflattened world palette");
        require(zeroDepth == render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {0.f, 0.f, true, 1.f, 1}),
                "rebinding the source array changed an already loaded normal palette");
        for (unsigned replacement : {2u, 3u}) {
            color_near(
                render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {0.f, 0.f, true, 1.f, replacement}),
                {128, 0, 0}, "replacement position matrix retained stale source normals");
        }
        gx::set_frame_interpolation_mode(AURORA_FRAME_INTERPOLATION_INTERPOLATE);
        gx::set_frame_interpolation_fps(120);
        render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {0.f, 0.f, true, .5f, 0, 0, true}, false);
        const auto insertedNormals = render(0, false, 0, 0.f, false, MaterialFixture::Flat, false,
                                            {0.f, 0.f, true, 1.5f, 0, 0, true}, false, true, 0);
        gx::set_frame_interpolation_fps(0);
        const auto expectedNormals =
            render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {0.f, 0.f, true, 1.f, 0, 0, true}, false);
        require(insertedNormals == expectedNormals, "inserted outline used the latest pose's source normals");
        require(insertedNormals != render(0, false, 0, 0.f, false, MaterialFixture::Flat, false,
                                          {0.f, 0.f, true, 1.5f, 0, 0, true}, false),
                "inserted source-normal fixture did not distinguish the latest pose");
        const auto mirroredDepth = render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {-.25f, 0.f, true});
        // Reflecting depth moves the extruded surface away from the camera:
        // original-order perspective projection places its right edge near x41.4.
        const auto mirroredInner = rgb(mirroredDepth, 40, 32);
        // A multisampled pixel straddling x41.4 can legitimately contain edge
        // coverage; use the next wholly exterior pixel for its outside guard.
        const auto mirroredOuter = rgb(mirroredDepth, samples == 1 ? 41 : 42, 32);
        require(mirroredInner[0] >= 127 && mirroredInner[1] <= 1 && mirroredInner[2] <= 1,
                "signed depth compensation removed the expected inner edge pixel");
        require(mirroredOuter[0] >= 127 && mirroredOuter[1] >= 178 && mirroredOuter[2] >= 127,
                "signed depth compensation exceeded the original-order edge width");
        require(mirroredDepth == render(4, false, 0, 0.f, false, MaterialFixture::Flat, false, {-.25f, 0.f, true}),
                "staging continuation lost the signed depth scale");
        const auto rotatedMirror =
            render(0, false, 0, 0.f, false, MaterialFixture::Flat, false, {-.25f, .6435011088f, true});
        // The same calculation with camera yaw atan(.75) puts the left edge at x21.93.
        const auto rotatedInner = rgb(rotatedMirror, 22, 32);
        const auto rotatedOuter = rgb(rotatedMirror, samples == 1 ? 21 : 20, 32);
        require(rotatedInner[0] >= 127 && rotatedInner[1] <= 1 && rotatedInner[2] <= 1,
                "rotated signed depth lost the expected inner edge pixel");
        require(rotatedOuter[0] >= 127 && rotatedOuter[1] >= 178 && rotatedOuter[2] >= 127,
                "rotated signed depth exceeded the original-order edge width");
        require(control == render(0), "depth-scale state leaked into an unflattened fighter");
        gfx::outline::set_3ds_profile(2);
        color_near(render(0), {51, 0, 0}, "Battlefield edge offset was not applied before framebuffer multiplication");
        gfx::outline::set_3ds_profile(3);
        const auto opaque = render(0);
        color_near(opaque, {102, 0, 0}, "opaque global mode lost the stage offset or multiplied the framebuffer");
        require(opaque[edgeTile + edgeOffset] == 0, "opaque mode did not zero framebuffer alpha");
        const auto opaqueFlash = render(0, false, 0, 0.f, true);
        color_near(opaqueFlash, {51, 0, 128}, "opaque mode applied the stage offset after hit tint");
        require(opaqueFlash[edgeTile + edgeOffset] == 0, "opaque hit tint restored framebuffer alpha");
        gfx::outline::set_3ds_profile(11);
        color_near(render(0), {127, 0, 0}, "Flat Zone global mode bypassed its stage offset");
        gfx::outline::set_3ds_profile(14);
        color_near(render(0), {76, 89, 51}, "Dream Land offset mode used vertex color or destination multiplication");
        color_near(render(0, false, 0, 0.f, false, MaterialFixture::Flat, true), {31, 38, 31},
                   "stage edge profile overrode the metal material");
        // Expected bytes from the recovered stage constants and PICA blend commands,
        // over this fixture's RGB(128,179,128) background and red edge vertices.
        struct ProfileColor {
            std::array<int, 3> normal, flash;
            uint8_t alpha;
        };
        constexpr ProfileColor profileColors[]{
            {{128, 0, 0}, {64, 0, 64}, 255}, {{43, 43, 43}, {21, 21, 149}, 255}, {{51, 0, 0}, {26, 0, 64}, 255},
            {{102, 0, 0}, {51, 0, 128}, 0},  {{115, 0, 0}, {57, 0, 64}, 255},    {{70, 0, 0}, {35, 0, 64}, 255},
            {{89, 0, 0}, {44, 0, 64}, 255},  {{128, 0, 0}, {64, 0, 64}, 255},    {{43, 43, 43}, {21, 21, 149}, 255},
            {{128, 0, 0}, {64, 0, 64}, 255}, {{76, 76, 76}, {38, 38, 166}, 255}, {{127, 0, 0}, {63, 0, 128}, 0},
            {{128, 0, 0}, {64, 0, 64}, 255}, {{115, 0, 0}, {57, 0, 64}, 255},    {{76, 89, 51}, {38, 44, 153}, 255},
            {{64, 0, 0}, {32, 0, 64}, 255},  {{51, 0, 0}, {26, 0, 64}, 255},
        };
        static_assert(std::size(profileColors) == gfx::outline::EdgeProfiles.size());
        const auto profileAlphaOffset = ((32 / 4) * 16 + 40 / 4) * 64 + ((32 % 4) * 4 + 40 % 4) * 2;
        // Keep even Final Smash's narrow shell fully covering the color probe.
        // Coverage-resolved boundary pixels need not equal the unblended color.
        if (samples > 1)
            gfx::outline::set_3ds_style(2.f);
        for (unsigned profile = 0; profile < std::size(profileColors); ++profile) {
            gfx::outline::set_3ds_profile(profile);
            const auto normal = render(0);
            const auto flash = render(0, false, 0, 0.f, true);
            color_near(normal, profileColors[profile].normal, "stage profile RGB differs from the recovered commands",
                       40);
            color_near(flash, profileColors[profile].flash,
                       "stage profile hit tint differs from the recovered commands", 40);
            require(normal[profileAlphaOffset] == profileColors[profile].alpha &&
                        flash[profileAlphaOffset] == profileColors[profile].alpha,
                    "stage profile alpha differs from the recovered commands");
        }
        gfx::outline::set_3ds_profile(0);
        gfx::outline::set_3ds_style(1.f);
        std::puts("Outline mask and opaque/shell order survive a staging continuation pixel-for-pixel");
    } catch (const std::exception& e) {
        std::fprintf(stderr, "%s\n", e.what());
        aurora_shutdown();
        return 1;
    }
    aurora_shutdown();
    return 0;
}
