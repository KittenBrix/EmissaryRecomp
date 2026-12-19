#pragma once

#include "gx.hpp"
#include <string>
#include <string_view>

namespace aurora::gx {
bool is_alpha_bump_channel(GXChannelID id) noexcept;
std::string color_arg_reg(GXTevColorArg arg, size_t stage, const ShaderConfig& config, const TevStage& operation);
std::string alpha_arg_reg(GXTevAlphaArg arg, size_t stage, const ShaderConfig& config, const TevStage& operation);
std::string tev_color_op(GXTevOp op, GXTevBias bias, GXTevScale scale, bool clamp,
                         std::string_view a, std::string_view b, std::string_view c, std::string_view d);
bool alpha_compare_uses_color_inputs(GXTevOp op) noexcept;
std::string tev_alpha_op(GXTevOp op, GXTevBias bias, GXTevScale scale, bool clamp,
                         std::string_view a, std::string_view b, std::string_view c, std::string_view d,
                         std::string_view colorA, std::string_view colorB);
std::string vtx_attr(const ShaderConfig& config, GXAttr attr);
std::string vertex_color_attr(const ShaderConfig& config, u32 channel);
}
