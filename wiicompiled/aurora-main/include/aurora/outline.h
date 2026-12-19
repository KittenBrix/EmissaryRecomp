#pragma once

#include <dolphin/types.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

void aurora_set_outline_3ds_style(float width);
void aurora_set_outline_3ds_profile(uint32_t profile);
uint32_t aurora_get_outline_3ds_profile_count();
const char* aurora_get_outline_3ds_profile_name(uint32_t profile);

#define GX_LOAD_AURORA_OUTLINE_CHARACTER 0x0036
#define GX_LOAD_AURORA_OUTLINE_DEPTH_SCALE 0x0037
#define GX_LOAD_AURORA_OUTLINE_WORLD_NORMALS 0x0038

void GXSetOutlineModel(BOOL character, u8 pass, f32 distance, BOOL metal, BOOL flatMaterial, BOOL teamBattle);
void GXSetOutlineDepthScale(f32 axisX, f32 axisY, f32 axisZ, f32 scale);
void GXSetOutlineWorldNormals(const f32* matrices, const u8* valid, u32 count, const void* positionArray);

#ifdef __cplusplus
}
#endif
