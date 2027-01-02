#pragma once

#include "common.hpp"

#include <functional>

namespace aurora::gfx::clear {
struct PipelineConfig;
} // namespace aurora::gfx::clear

namespace aurora::gx {
struct PipelineConfig;
} // namespace aurora::gx

namespace aurora::gfx {

using NewPipelineCallback = std::function<gpu::GraphicsPipeline()>;

void initialize_pipeline_cache();
// Queues the cached pipelines again for the EFB's new MSAA count or depth format, or the looks now on, in the background;
// what was still queued for the old ones goes.
void prewarm_for_sample_count(uint32_t samples);
// The Shading option changed since the cached pipelines were queued: they are to be queued again.
bool take_look_change() noexcept;
// The window closes and the process ends without shutdown_pipeline_cache: the driver's data is saved, if enough is new.
void save_driver_cache_at_exit() noexcept;
void shutdown_pipeline_cache();
void begin_pipeline_frame();
void end_pipeline_frame();
void set_skip_unready_pipelines(bool enabled) noexcept;
bool skip_unready_pipelines() noexcept;
uint32_t queued_pipeline_count() noexcept;

template <typename Config>
PipelineRef find_pipeline(ShaderType type, const Config& config, NewPipelineCallback&& cb);

bool wait_pipeline(PipelineRef ref, gpu::GraphicsPipeline& pipeline);
bool try_pipeline(PipelineRef ref, gpu::GraphicsPipeline& pipeline);
// Waits indefinitely for a draw about to be committed to a persistent texture with no re-issue
// path. Separate from wait_pipeline so skip-unready mode never becomes blocking for other passes.
bool wait_pipeline_for_persistent_pass(PipelineRef ref, gpu::GraphicsPipeline& pipeline);

} // namespace aurora::gfx
