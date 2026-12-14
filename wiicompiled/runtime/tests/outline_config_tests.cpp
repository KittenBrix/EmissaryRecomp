#include "gx/pipeline.hpp"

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
        const auto hull = outline_pipeline_config(model);
        if (!check(hull.has_value() && hull->shaderConfig.outlineHull &&
                   hull->cullMode == (cull == GX_CULL_FRONT ? GX_CULL_BACK : GX_CULL_FRONT),
                   "opaque skinned model did not get the opposite-cull shell")) return 1;
        if (!check(!model.shaderConfig.outlineHull && model.cullMode == cull,
                   "shell selection modified the game's original draw")) return 1;
    }
    for (int reason = 0; reason < 9; ++reason) {
        auto excluded = model;
        switch (reason) {
        case 0: excluded.shaderConfig.attrs[GX_VA_PNMTXIDX].attrType = GX_NONE; break; // stage/HUD
        case 1: excluded.shaderConfig.attrs[GX_VA_NRM].attrType = GX_NONE; break;
        case 2: excluded.shaderConfig.lineMode = 1; break;
        case 3: excluded.shaderConfig.zTexture = 1; break;
        case 4: excluded.cullMode = GX_CULL_ALL; break;
        case 5: excluded.blendMode = GX_BM_BLEND; break; // translucent effects
        case 6: excluded.depthCompare = false; break;
        case 7: excluded.depthUpdate = false; break;
        case 8: excluded.colorUpdate = false; break;
        }
        if (!check(!outline_pipeline_config(excluded), "excluded draw got an outline shell")) return 1;
    }
    return 0;
}
