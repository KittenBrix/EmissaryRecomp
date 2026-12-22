#include <aurora/outline.h>
#include "gfx/outline_pipeline.hpp"
#include "gx/command_processor.hpp"
#include "gfx/outline_state.hpp"
#include <dolphin/gx/GXCommandList.h>
#include <dolphin/gx/GXAurora.h>

#include <iostream>

using namespace aurora::gx;

int main() {
    PipelineConfig model{};
    model.shaderConfig.attrs[GX_VA_PNMTXIDX].attrType = GX_DIRECT;
    model.shaderConfig.attrs[GX_VA_NRM].attrType = GX_INDEX16;
    model.cullMode = GX_CULL_BACK;
    model.depthCompare = model.depthUpdate = model.colorUpdate = true;
    const auto check = [](bool ok, const char* message) {
        if (!ok) std::cerr << message << '\n';
        return ok;
    };
    for (const auto cull : {GX_CULL_NONE, GX_CULL_FRONT, GX_CULL_BACK}) {
        model.cullMode = cull;
        const auto hull = aurora::gfx::outline::pipeline_config(model, true);
        if (!check(hull.has_value() && hull->shaderConfig.outlineHull == 2 && hull->depthFunc == GX_LEQUAL &&
                       hull->blendFacSrc == GX_BL_DSTCLR && hull->blendFacDst == GX_BL_ZERO &&
                       hull->cullMode == (cull == GX_CULL_NONE    ? GX_CULL_NONE
                                          : cull == GX_CULL_FRONT ? GX_CULL_BACK
                                                                  : GX_CULL_FRONT) &&
                       hull->shaderConfig.doubleSidedHull == (cull == GX_CULL_NONE),
                   "opaque skinned model did not get the opposite-cull shell (a double-sided one, an unculled one)"))
            return 1;
        if (!check(!model.shaderConfig.outlineHull && model.cullMode == cull,
                   "shell selection modified the game's original draw")) return 1;
        const auto flat = aurora::gfx::outline::pipeline_config(model, true, 2, true);
        if (!check(flat.has_value() && !flat->shaderConfig.doubleSidedHull &&
                       flat->cullMode == (cull == GX_CULL_FRONT ? GX_CULL_BACK : GX_CULL_FRONT),
                   "a flat-material model (Mr. Game & Watch) got a double-sided shell"))
            return 1;
    }
    for (int reason = 1; reason < 6; ++reason) {
        auto excluded = model;
        switch (reason) {
        case 1: excluded.shaderConfig.attrs[GX_VA_NRM].attrType = GX_NONE; break;
        case 2: excluded.shaderConfig.lineMode = 1; break;
        case 3: excluded.shaderConfig.zTexture = 1; break;
        case 4: excluded.cullMode = GX_CULL_ALL; break;
        case 5:
            excluded.colorUpdate = false;
            break; // draw-pass membership is recorded separately
        }
        if (!check(!aurora::gfx::outline::pipeline_config(excluded, true), "excluded draw got an outline shell"))
            return 1;
    }
    auto noBodyDepthWrite = model;
    noBodyDepthWrite.depthUpdate = false;
    const auto independentDepth = aurora::gfx::outline::pipeline_config(noBodyDepthWrite, true);
    if (!check(independentDepth.has_value() && independentDepth->depthUpdate && !noBodyDepthWrite.depthUpdate,
               "3DS edge pass inherited or changed the body's disabled depth writes"))
        return 1;
    if (!check(!aurora::gfx::outline::pipeline_config(noBodyDepthWrite), "classic outline depth eligibility changed"))
        return 1;
    auto noBodyDepthTest = model;
    noBodyDepthTest.depthCompare = noBodyDepthTest.depthUpdate = false;
    const auto independentTest = aurora::gfx::outline::pipeline_config(noBodyDepthTest, true);
    if (!check(independentTest.has_value() && independentTest->depthCompare && independentTest->depthUpdate &&
                   !noBodyDepthTest.depthCompare && !noBodyDepthTest.depthUpdate,
               "3DS edge pass inherited or changed the body's disabled depth test"))
        return 1;
    if (!check(!aurora::gfx::outline::pipeline_config(noBodyDepthTest), "classic outline depth-test eligibility changed"))
        return 1;
    auto rigid = model;
    rigid.shaderConfig.attrs[GX_VA_PNMTXIDX].attrType = GX_NONE;
    if (!check(aurora::gfx::outline::pipeline_config(rigid, true).has_value(), "rigid fighter mesh lost its shell"))
        return 1;
    rigid.shaderConfig.attrs[GX_VA_NRM].attrType = GX_NONE;
    rigid.depthUpdate = false;
    if (!check(aurora::gfx::outline::opaque_draw(rigid), "opaque face draw was excluded from the body mask"))
        return 1;
    rigid.blendMode = GX_BM_BLEND;
    if (!check(!aurora::gfx::outline::opaque_draw(rigid), "translucent draw entered the opaque batch"))
        return 1;
    aurora::gfx::outline::set_style(0.0035f, 0.3f);
    aurora::gfx::outline::apply_pending_style();
    const auto classicEpoch = aurora::gfx::outline::hull_epoch();
    aurora::gfx::outline::set_3ds_style(0.66f);
    aurora::gfx::outline::apply_pending_style();
    const auto edgeEpoch = aurora::gfx::outline::hull_epoch();
    if (!check(edgeEpoch != classicEpoch, "changing outline style did not refresh cached pipelines"))
        return 1;
    aurora::gfx::outline::set_3ds_style(1.0f);
    aurora::gfx::outline::apply_pending_style();
    if (!check(aurora::gfx::outline::hull_epoch() == edgeEpoch, "changing width rebuilt outline pipelines"))
        return 1;
    aurora::gfx::outline::set_style(0.007f, 0.6f);
    aurora::gfx::outline::apply_pending_style();
    if (!check(aurora::gfx::outline::hull_epoch() != edgeEpoch, "classic style retained the stencil pipelines"))
        return 1;
    aurora::gfx::outline::set_style(0.0f, 0.0f);
    aurora::gfx::outline::apply_pending_style();
    const auto tag = [](bool fighter, uint8_t pass = 0, bool metal = false, bool flat = false, bool team = false) {
        const uint8_t bytes[]{GX_LOAD_AURORA,
                              0,
                              GX_LOAD_AURORA_OUTLINE_CHARACTER,
                              uint8_t(uint8_t(fighter) | (pass << 1) | (uint8_t(metal) << 3) | (uint8_t(flat) << 4) |
                                      (uint8_t(team) << 5)),
                              0x42,
                              0xC8,
                              0,
                              0};
        return aurora::gx::fifo::process(bytes, sizeof(bytes), true) == sizeof(bytes);
    };
    auto& state = g_gxState;
    state.outline.character = false;
    state.outline.distance = 0.0f;
    state.stateDirty = false;
    if (!check(tag(true) && state.outline.character && state.outline.distance == 100.0f && state.stateDirty,
               "fighter boundary did not break draw merging"))
        return 1;
    if (!check(tag(true, 1) && state.outline.pass == 1, "opaque pass was not carried through FIFO"))
        return 1;
    state.stateDirty = false;
    if (!check(tag(true, 2) && state.outline.pass == 2 && state.stateDirty, "translucent boundary allowed draw merging"))
        return 1;
    tag(true);
    state.stateDirty = false;
    if (!check(tag(true) && !state.stateDirty, "unchanged owner unnecessarily broke draw merging"))
        return 1;
    if (!check(tag(true, 1, false, true) && state.outline.flatMaterial && state.stateDirty,
               "flat edge material did not survive FIFO decoding"))
        return 1;
    state.stateDirty = false;
    if (!check(tag(true, 1, false, true) && !state.stateDirty, "unchanged flat edge material broke draw merging"))
        return 1;
    if (!check(tag(false, 0, false, true) && !state.outline.flatMaterial, "non-fighter retained the flat edge material"))
        return 1;
    tag(true, 1);
    state.stateDirty = false;
    if (!check(tag(true, 1, false, false, true) && state.outline.teamBattle && state.stateDirty,
               "team state did not survive FIFO decoding or break draw merging"))
        return 1;
    state.stateDirty = false;
    if (!check(tag(true, 1, false, false, true) && !state.stateDirty, "unchanged team state broke draw merging"))
        return 1;
    if (!check(tag(true, 1) && !state.outline.teamBattle && state.stateDirty,
               "leaving a team match did not clear the width override"))
        return 1;
    tag(true, 1, false, false, true);
    if (!check(tag(false, 0, false, false, true) && !state.outline.teamBattle,
               "non-fighter retained the team width override"))
        return 1;
    if (!check(tag(true, 0, true) && state.outline.metal && state.stateDirty,
               "metal transition did not break draw merging"))
        return 1;
    if (!check(tag(false) && !state.outline.character && state.stateDirty,
               "stage boundary retained fighter ownership or allowed merging"))
        return 1;
    if (!check(!state.outline.metal, "stage boundary retained a metal edge override"))
        return 1;
    std::array<uint8_t, 19> depthBytes{GX_LOAD_AURORA, 0, GX_LOAD_AURORA_OUTLINE_DEPTH_SCALE};
    const std::array<float, 4> depth{.6f, 0.f, .8f, .25f};
    for (unsigned i = 0; i < depth.size(); ++i) {
        const auto bits = std::bit_cast<uint32_t>(depth[i]);
        for (unsigned j = 0; j < 4; ++j)
            depthBytes[3 + i * 4 + j] = uint8_t(bits >> (24 - j * 8));
    }
    state.stateDirty = false;
    if (!check(aurora::gx::fifo::process(depthBytes.data(), depthBytes.size(), true) == depthBytes.size() &&
                   state.outline.depthScale == depth && state.stateDirty,
               "depth-scale boundary was lost in FIFO"))
        return 1;
    state.stateDirty = false;
    aurora::gx::fifo::process(depthBytes.data(), depthBytes.size(), true);
    if (!check(!state.stateDirty, "unchanged depth scale unnecessarily broke draw merging"))
        return 1;
    std::array<uint8_t, 52> worldBytes{GX_LOAD_AURORA, 0, GX_LOAD_AURORA_OUTLINE_WORLD_NORMALS,
                                       0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1};
    const std::array<float, 9> world{1, 0, 0, 0, 1, 0, 0, 0, 2};
    for (unsigned i = 0; i < world.size(); ++i) {
        const auto bits = std::bit_cast<uint32_t>(world[i]);
        for (unsigned j = 0; j < 4; ++j)
            worldBytes[16 + i * 4 + j] = uint8_t(bits >> (24 - j * 8));
    }
    aurora::gx::fifo::process(worldBytes.data(), worldBytes.size(), true);
    if (!check(state.outline.worldNormals.size() == 1 && state.outline.worldNormals[0] == world &&
                   state.outline.worldValid[0],
               "world normal palette did not survive FIFO decoding"))
        return 1;
    aurora::gx::fifo::process(worldBytes.data(), worldBytes.size() - 1, true);
    if (!check(state.outline.worldNormals.size() == 1 && state.outline.worldNormals[0] == world,
               "truncated world palette partially changed decoder state"))
        return 1;
    worldBytes[16] = 0x7f;
    worldBytes[17] = 0xc0; // NaN must never become a valid shader matrix.
    aurora::gx::fifo::process(worldBytes.data(), worldBytes.size(), true);
    if (!check(!state.outline.worldValid[0], "non-finite world matrix was accepted"))
        return 1;
    worldBytes[14] = 0;
    aurora::gx::fifo::process(worldBytes.data(), 15, true);
    if (!check(state.outline.worldNormals.empty() && state.outline.worldValid.empty(),
               "clearing the world palette retained prior fighter metadata"))
        return 1;
    for (uint32_t mode = 0; mode < 6; ++mode) {
        const auto hull = aurora::gfx::outline::pipeline_config(model, true, mode);
        if (!check(bool(hull), "valid edge mode was excluded"))
            return 1;
        if (mode == 0 || mode == 4) {
            if (!check(hull->blendFacSrc == GX_BL_DSTCLR && hull->blendFacDst == GX_BL_ZERO,
                       "multiply mode has wrong factors"))
                return 1;
        } else if (mode == 1) {
            if (!check(hull->blendFacSrc == GX_BL_ONE && hull->blendFacDst == GX_BL_ONE, "add mode has wrong factors"))
                return 1;
        } else if (mode == 2) {
            if (!check(hull->blendMode == GX_BM_NONE, "opaque mode still blends"))
                return 1;
        } else if (!check(hull->blendFacSrc == GX_BL_SRCALPHA && hull->blendFacDst == GX_BL_INVSRCALPHA,
                          "alpha mode has wrong factors"))
            return 1;
    }
    return 0;
}
