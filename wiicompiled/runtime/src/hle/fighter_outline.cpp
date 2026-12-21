#include "fighter_outline_runtime.h"
#include "abi_bridge.h"
#include <aurora/gfx.h>
#include <aurora/outline.h>

namespace FighterOutline {
thread_local ModelState current;

namespace {
class ModelScope {
    ModelState previous = current;

public:
    ModelScope(uint32_t model, uint8_t pass) {
        current.pass = pass;
        current.character = IsMainFighterModel(model, Memory::TryRead32);
        current.metal = current.character && UsesMetalMaterial(model, Memory::TryRead32);
        current.flatMaterial = current.character && UsesFlatOutlineMaterial(model, Memory::TryRead32);
        current.teamBattle = current.character && IsTeamBattle(Memory::TryRead32);
        current.depthScale = current.character ? DepthScale(model, Memory::TryRead32)
                                               : std::array<float, 4>{0.f, 0.f, 1.f, 1.f};
        current.worldNormals = current.character ? SingularWorldNormals(model, Memory::TryRead32) : nullptr;
        current.distance = current.character ? std::abs(std::bit_cast<float>(MemoryInline::FlatRead32(model + 0x98)))
                                             : 0.0f;
        current.Emit();
    }
    ~ModelScope() {
        previous.Emit();
        current = previous;
    }
};
} // namespace

void ModelState::Emit() const {
    GXSetOutlineModel(character, pass, distance, metal, flatMaterial, teamBattle);
    GXSetOutlineDepthScale(depthScale[0], depthScale[1], depthScale[2], depthScale[3]);
    GXSetOutlineWorldNormals(worldNormals ? worldNormals->matrices.front().data() : nullptr,
                            worldNormals ? worldNormals->valid.data() : nullptr,
                            worldNormals ? static_cast<uint32_t>(worldNormals->matrices.size()) : 0,
                            worldNormals ? Memory::GetPointer(worldNormals->viewPositions) : nullptr);
}

template <void (*Body)(CpuContext*), uint8_t Pass = 0> void DrawModel(CpuContext* ctx) {
    // Every Shading mode but Normal (0) shades only the characters, by these marks, outlines on or off.
    if ((Pass == 0 && ctx->gpr[4] != 6 && ctx->gpr[4] != 7) || g3dn::IsDrawSuppressed() ||
        (!aurora_get_outlines_on() && aurora_get_shading() == 0)) {
        Body(ctx);
        return;
    }
    ModelScope scope(ctx->gpr[3], Pass ? Pass : (ctx->gpr[4] == 6 ? 1 : 2));
    Body(ctx);
}
} // namespace FighterOutline

extern "C" void func_801AE668_body(CpuContext* ctx);
extern "C" void func_801B21E8_body(CpuContext* ctx);
extern "C" void func_801B1F50_body(CpuContext* ctx);
extern "C" void func_801B2078_body(CpuContext* ctx);

MKW_NATIVE_BODY(0x801AE668u, OutlineDrawSceneModel);
void OutlineDrawSceneModel(CpuContext* ctx) { FighterOutline::DrawModel<func_801AE668_body>(ctx); }
MKW_NATIVE_BODY(0x801B21E8u, OutlineDrawSceneModelAnimation);
void OutlineDrawSceneModelAnimation(CpuContext* ctx) { FighterOutline::DrawModel<func_801B21E8_body>(ctx); }
MKW_NATIVE_BODY(0x801B1F50u, OutlineDrawOpaque);
void OutlineDrawOpaque(CpuContext* ctx) { FighterOutline::DrawModel<func_801B1F50_body, 1>(ctx); }
MKW_NATIVE_BODY(0x801B2078u, OutlineDrawTranslucent);
void OutlineDrawTranslucent(CpuContext* ctx) { FighterOutline::DrawModel<func_801B2078_body, 2>(ctx); }
