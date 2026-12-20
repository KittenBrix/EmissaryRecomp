#include "minimal_texture.hpp"

#include "../internal.hpp"
#include "../gpu/gpu.hpp"
#include "../gpu/shader.hpp"
#include "texture.hpp"

#include <absl/container/flat_hash_map.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <mutex>
#include <thread>

namespace aurora::gfx::minimal_texture {
static Module Log("aurora::gfx::minimal_texture");

using namespace std::string_view_literals;

namespace {
constexpr std::string_view VertexBody = R"(
  vec2 p = vidx == 0u ? vec2(-1.0, 1.0) : (vidx == 1u ? vec2(-1.0, -3.0) : vec2(3.0, 1.0));
  out_pos = vec4(p, 0.0, 1.0);
  vout.uv = vec2(0.0, 0.0);)"sv;

// Every pass reads texel centres with a nearest sampler (SAMPLE_LEVEL, not LOAD: Metal cannot read() a compressed
// texture), keeps the centre's alpha, and leaves a transparent texel's colour out of an opaque one's neighbourhood.
constexpr std::string_view Prologue = R"(
  vec2 dims = vec2(DIMS(src));
  vec2 centrePos = floor(frag_pos.xy);
  vec4 centre = SAMPLE_LEVEL(src, (centrePos + vec2(0.5, 0.5)) / dims, 0.0);)"sv;

// A painted line: a near-black texel with lighter colour on both sides of it, along any of four directions, within
// the radius. It takes the average of the two lighter colours, so a line between two areas closes over, while a dark
// area (black trousers, a stripe that is not near black) keeps its colour: its texels have no lighter colour on both
// sides.
std::string line_fill_body(uint8_t radius) {
  return fmt::format(R"({0}
  float centreL = dot(centre.rgb, vec3(0.299, 0.587, 0.114));
  vec3 fill = centre.rgb;
  if (centreL < 0.22 && centre.a >= 0.5) {{
    float bestSpan = 1e30;
    for (int d = 0; d < 4; d++) {{
      vec2 dir = d == 0 ? vec2(1.0, 0.0) : (d == 1 ? vec2(0.0, 1.0) : (d == 2 ? vec2(1.0, 1.0) : vec2(1.0, -1.0)));
      vec3 sideA = vec3(0.0, 0.0, 0.0);
      vec3 sideB = vec3(0.0, 0.0, 0.0);
      float stepA = 0.0;
      float stepB = 0.0;
      for (int i = 1; i <= {1}; i++) {{
        vec4 a = SAMPLE_LEVEL(src, (clamp(centrePos + dir * float(i), vec2(0.0, 0.0), dims - vec2(1.0, 1.0)) + vec2(0.5, 0.5)) / dims, 0.0);
        vec4 b = SAMPLE_LEVEL(src, (clamp(centrePos - dir * float(i), vec2(0.0, 0.0), dims - vec2(1.0, 1.0)) + vec2(0.5, 0.5)) / dims, 0.0);
        if (stepA == 0.0 && a.a >= 0.5 && dot(a.rgb, vec3(0.299, 0.587, 0.114)) >= 0.22) {{
          sideA = a.rgb;
          stepA = float(i);
        }}
        if (stepB == 0.0 && b.a >= 0.5 && dot(b.rgb, vec3(0.299, 0.587, 0.114)) >= 0.22) {{
          sideB = b.rgb;
          stepB = float(i);
        }}
      }}
      if (stepA > 0.0 && stepB > 0.0 && stepA + stepB < bestSpan) {{
        bestSpan = stepA + stepB;
        fill = stepA <= stepB ? sideA : sideB;
      }}
    }}
  }}
  out_color = vec4(fill, centre.a);)",
                     Prologue, radius);
}

// Merges a texel with the neighbours whose colour is close to its own (a bilateral filter with a flat window).
// Repeated, a painted gradient inside one area evens out into a single colour while the jump between two areas,
// being larger than the threshold, is never crossed.
std::string merge_body(uint8_t radius) {
  return fmt::format(R"({0}
  vec3 sum = vec3(0.0, 0.0, 0.0);
  float weight = 0.0;
  for (int y = -{1}; y <= {1}; y++) {{
    for (int x = -{1}; x <= {1}; x++) {{
      vec4 t = SAMPLE_LEVEL(src, (clamp(centrePos + vec2(float(x), float(y)), vec2(0.0, 0.0), dims - vec2(1.0, 1.0)) + vec2(0.5, 0.5)) / dims, 0.0);
      vec3 d = t.rgb - centre.rgb;
      float w = (t.a >= 0.5 || centre.a < 0.5) ? exp2(-dot(d, d) * 120.0) : 0.0;
      sum = sum + t.rgb * w;
      weight = weight + w;
    }}
  }}
  out_color = vec4(sum / max(weight, 0.0001), centre.a);)",
                     Prologue, radius);
}

// Its own few colours for each texture, by k-means over a 32x32 grid of it (the texture after its lines are filled and
// its colours merged), in a 1-texel-high palette texture: rgb a colour, alpha its share of the grid. A palette texel
// computes only its own entry, so each pass loops the whole grid; it runs once per texture.
constexpr int PaletteSize = 10;
constexpr std::string_view GridSample = R"(
      vec4 t = SAMPLE_LEVEL(src, (vec2(float(g % 32), float(g / 32)) + vec2(0.5, 0.5)) / 32.0, 0.0);)";

// The seeds, farthest point first: the first is the grid's mean colour, each next the grid colour farthest from all
// seeds before it, so a small area of its own colour (a stripe, a shoe) gets an entry; a texture of one painted
// gradient (hair) stops after a seed or two instead of splitting it into ten bands.
std::string palette_seed_body() {
  return fmt::format(R"(
  int k = int(floor(frag_pos.x));
  vec3 seeds[{0}];
  for (int i = 0; i < {0}; i++) {{
    seeds[i] = vec3(0.0, 0.0, 0.0);
  }}
  vec3 mean = vec3(0.0, 0.0, 0.0);
  float n = 0.0;
  for (int g = 0; g < 1024; g++) {{{1}
    if (t.a >= 0.5) {{
      mean = mean + t.rgb;
      n = n + 1.0;
    }}
  }}
  seeds[0] = mean / max(n, 1.0);
  bool done = false;
  for (int j = 1; j <= k; j++) {{
    float farthest = done ? 0.0 : -1.0;
    vec3 pick = seeds[0];
    for (int g = 0; g < (done ? 0 : 1024); g++) {{{1}
      if (t.a >= 0.5) {{
        float nearest = 1e30;
        for (int i = 0; i < j; i++) {{
          nearest = min(nearest, colour_distance(t.rgb, seeds[i]));
        }}
        if (nearest > farthest) {{
          farthest = nearest;
          pick = t.rgb;
        }}
      }}
    }}
    // A colour this close to a seed is a shade of it, not an area of its own: the palette ends there (a repeated
    // seed gets no grid colours in the k-means steps, so the map leaves it out).
    done = done || farthest < 0.07;
    seeds[j] = done ? seeds[j - 1] : pick;
  }}
  out_color = vec4(seeds[k], 0.0);)",
                     PaletteSize, GridSample);
}

// One k-means step: entry k becomes the mean of the grid colours nearest it (unchanged if none are), with their share.
std::string palette_step_body(bool byHue) {
  return fmt::format(R"(
  int k = int(floor(frag_pos.x));
  vec4 own = SAMPLE_LEVEL(pal, vec2((float(k) + 0.5) / {0}.0, 0.5), 0.0);
  vec3 sum = vec3(0.0, 0.0, 0.0);
  float n = 0.0;
  float opaque = 0.0;
  float brightest = 0.0;
  for (int g = 0; g < 1024; g++) {{{1}
    if (t.a >= 0.5) {{
      opaque = opaque + 1.0;
      int best = 0;
      float bestD = 1e30;
      for (int i = 0; i < {0}; i++) {{
        float dd = colour_distance(t.rgb, SAMPLE_LEVEL(pal, vec2((float(i) + 0.5) / {0}.0, 0.5), 0.0).rgb);
        if (dd < bestD) {{
          bestD = dd;
          best = i;
        }}
      }}
      if (best == k) {{
        sum = sum + t.rgb;
        n = n + 1.0;
        float y = dot(t.rgb, vec3(0.299, 0.587, 0.114));
        brightest = max(brightest, y);
      }}
    }}
  }}
  vec3 mean = sum / max(n, 1.0);
  float meanY = max(dot(mean, vec3(0.299, 0.587, 0.114)), 0.0001);
  // Minimal: an area merged from a colour and its shadow takes the lit side of it, not their average.
  vec3 colour = {2} ? clamp(mean * (0.5 + 0.5 * brightest / meanY), vec3(0.0, 0.0, 0.0), vec3(1.0, 1.0, 1.0)) : mean;
  out_color = n > 0.0 ? vec4(colour, n / max(opaque, 1.0)) : vec4(own.rgb, 0.0);)",
                     PaletteSize, GridSample, byHue ? "true" : "false");
}

// Each texel takes its nearest palette colour; among the entries close to that one (a gradient's bands), the one
// covering most of the texture wins, so a painted gradient becomes a single colour.
std::string palette_map_body() {
  return fmt::format(R"({1}
  int best = 0;
  float bestD = 1e30;
  for (int i = 0; i < {0}; i++) {{
    vec4 p = SAMPLE_LEVEL(pal, vec2((float(i) + 0.5) / {0}.0, 0.5), 0.0);
    float dd = colour_distance(centre.rgb, p.rgb);
    if (p.a > 0.0 && dd < bestD) {{
      bestD = dd;
      best = i;
    }}
  }}
  vec4 chosen = SAMPLE_LEVEL(pal, vec2((float(best) + 0.5) / {0}.0, 0.5), 0.0);
  vec3 colour = chosen.rgb;
  float share = chosen.a;
  for (int i = 0; i < {0}; i++) {{
    vec4 p = SAMPLE_LEVEL(pal, vec2((float(i) + 0.5) / {0}.0, 0.5), 0.0);
    if (p.a > share && colour_distance(p.rgb, chosen.rgb) < 0.05) {{
      share = p.a;
      colour = p.rgb;
    }}
  }}
  out_color = vec4(centre.a >= 0.5 ? colour : centre.rgb, centre.a);)",
                     PaletteSize, Prologue);
}

// How far apart two colours are for the palette. Anime's textures: plain RGB. Minimal's: by hue and saturation (the
// colour divided by its brightness, which a painted shadow keeps), so a texture's lit and shadowed yellow are one
// colour; brightness counts in full only for greys, so black and white stay apart.
constexpr std::string_view RgbDistance = R"(
float colour_distance(vec3 a, vec3 b) {
  vec3 d = a - b;
  return dot(d, d);
}
)";
constexpr std::string_view HueDistance = R"(
float colour_saturation(vec3 c) {
  float hi = max(max(c.r, c.g), c.b);
  float lo = min(min(c.r, c.g), c.b);
  return (hi - lo) / max(hi, 0.05);
}
float colour_distance(vec3 a, vec3 b) {
  float ya = dot(a, vec3(0.299, 0.587, 0.114));
  float yb = dot(b, vec3(0.299, 0.587, 0.114));
  vec3 dc = a / max(ya, 0.05) - b / max(yb, 0.05);
  float w = mix(1.0, 0.08, min(colour_saturation(a), colour_saturation(b)));
  return dot(dc, dc) * 0.6 + (ya - yb) * (ya - yb) * w;
}
)";

enum class Pass : uint8_t { LineFill, Merge, PaletteSeed, PaletteStep, PaletteMap };

// A texture's radii follow its size (texture_for), within these.
constexpr uint8_t MinRadius = 2;
constexpr uint8_t MaxLineRadius = 6;
constexpr uint8_t MaxFlatRadius = 5;
// At most this many textures are simplified in one frame; the rest keep their own texture until a later frame, so a
// burst of new textures (a stage, an item, a fighter's effects) costs a few frames a little each, not one a lot.
constexpr uint32_t BakesPerFrame = 4;

std::mutex g_mutex;
// Each palette's pipelines, every pass at every radius, by (pass << 8) | radius. A worker builds them all
// (start_pipelines) and only then marks them ready, so the render thread reads a map nothing writes any more and never
// waits for a compile: one took up to 0.9 s on an iPad, which as a draw's first use froze a match.
std::array<absl::flat_hash_map<uint32_t, gpu::GraphicsPipeline>, 2> g_pipelines; // [byHue]
enum : uint8_t { PipelinesNone, PipelinesBuilding, PipelinesReady };
std::array<std::atomic<uint8_t>, 2> g_pipelineState{};
std::array<std::thread, 2> g_builders;
std::atomic<bool> g_stopping = false;
uint32_t g_budgetFrame = UINT32_MAX;
uint32_t g_budgetUsed = 0;
gpu::Sampler g_sampler;

struct Entry {
  std::weak_ptr<TextureRef> src;
  TextureHandle dst;
};
absl::flat_hash_map<std::pair<const TextureRef*, bool>, Entry> g_copies; // (source, byHue)

gpu::GraphicsPipeline build_pipeline(Pass pass, uint8_t radius, bool byHue) {
  const gpu::shader::Interface vs{
      .stage = SDL_GPU_SHADERSTAGE_VERTEX,
      .varyings = {{"vec2", "uv"}},
  };
  const gpu::shader::Interface fs{
      .stage = SDL_GPU_SHADERSTAGE_FRAGMENT,
      .varyings = {{"vec2", "uv"}},
  };
  auto fsWithTextures = fs;
  fsWithTextures.textures.push_back({"src", gpu::shader::TextureKind::Float});
  if (pass == Pass::PaletteStep || pass == Pass::PaletteMap)
    fsWithTextures.textures.push_back({"pal", gpu::shader::TextureKind::Float});
  std::string body;
  switch (pass) {
  case Pass::LineFill: body = line_fill_body(radius); break;
  case Pass::Merge: body = merge_body(radius); break;
  case Pass::PaletteSeed: body = palette_seed_body(); break;
  case Pass::PaletteStep: body = palette_step_body(byHue); break;
  case Pass::PaletteMap: body = palette_map_body(); break;
  }
  const auto label = fmt::format("Minimal texture pass {} r{}", static_cast<int>(pass), radius);
  const auto vertex = gpu::shader::create(vs, {}, VertexBody, label.c_str());
  const auto fragment = gpu::shader::create(fsWithTextures, byHue ? HueDistance : RgbDistance, body, label.c_str());
  if (!vertex || !fragment)
    return {};
  const SDL_GPUColorTargetDescription colorTarget{.format = SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM};
  const SDL_GPUGraphicsPipelineCreateInfo info{
      .vertex_shader = vertex->handle,
      .fragment_shader = fragment->handle,
      .primitive_type = SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
      .rasterizer_state = {.fill_mode = SDL_GPU_FILLMODE_FILL, .cull_mode = SDL_GPU_CULLMODE_NONE, .enable_depth_clip = true},
      .target_info = {.color_target_descriptions = &colorTarget, .num_color_targets = 1},
  };
  return gpu::create_graphics_pipeline(info, label.c_str());
}

constexpr uint32_t pipeline_key(Pass pass, uint8_t radius) { return (static_cast<uint32_t>(pass) << 8) | radius; }

void build_pipelines(bool byHue) {
  absl::flat_hash_map<uint32_t, gpu::GraphicsPipeline> built;
  const auto add = [&](Pass pass, uint8_t radius) {
    if (!g_stopping.load(std::memory_order_relaxed))
      built[pipeline_key(pass, radius)] = build_pipeline(pass, radius, byHue);
  };
  for (uint8_t r = MinRadius; r <= MaxLineRadius; ++r)
    add(Pass::LineFill, r);
  for (uint8_t r = MinRadius; r <= MaxFlatRadius; ++r)
    add(Pass::Merge, r);
  add(Pass::PaletteSeed, 0);
  add(Pass::PaletteStep, 0);
  add(Pass::PaletteMap, 0);
  g_pipelines[byHue] = std::move(built);
  g_pipelineState[byHue].store(PipelinesReady, std::memory_order_release);
}

// Called with g_mutex held, after initialize.
void start_pipelines(bool byHue) {
  uint8_t none = PipelinesNone;
  if (!g_pipelineState[byHue].compare_exchange_strong(none, PipelinesBuilding))
    return;
  g_builders[byHue] = std::thread([byHue] { build_pipelines(byHue); });
}

const gpu::GraphicsPipeline& pipeline(Pass pass, uint8_t radius, bool byHue) {
  static const gpu::GraphicsPipeline none{};
  if (g_pipelineState[byHue].load(std::memory_order_acquire) != PipelinesReady)
    return none;
  const auto it = g_pipelines[byHue].find(pipeline_key(pass, radius));
  return it != g_pipelines[byHue].end() ? it->second : none;
}

void draw_pass(gpu::Encoder& enc, Pass pass, uint8_t radius, bool byHue, const TextureHandle& from,
               const TextureHandle& to, const TextureHandle& palette = {}) {
  const auto& pipe = pipeline(pass, radius, byHue);
  if (!pipe)
    return;
  const SDL_GPUColorTargetInfo target{
      .texture = to->texture->handle,
      .clear_color = {0.f, 0.f, 0.f, 0.f},
      .load_op = SDL_GPU_LOADOP_DONT_CARE,
      .store_op = SDL_GPU_STOREOP_STORE,
  };
  SDL_GPURenderPass* rp = enc.begin_render_pass(&target, 1, nullptr);
  if (rp == nullptr) {
    Log.error("Minimal texture: failed to begin render pass: {}", SDL_GetError());
    return;
  }
  SDL_BindGPUGraphicsPipeline(rp, pipe->handle);
  const std::array bindings{
      SDL_GPUTextureSamplerBinding{.texture = from->texture->handle, .sampler = g_sampler->handle},
      SDL_GPUTextureSamplerBinding{.texture = palette ? palette->texture->handle : from->texture->handle,
                                   .sampler = g_sampler->handle},
  };
  SDL_BindGPUFragmentSamplers(rp, 0, bindings.data(), palette ? 2 : 1);
  SDL_DrawGPUPrimitives(rp, 3, 1, 0, 0);
  SDL_EndGPURenderPass(rp);
}
} // namespace

void initialize() {
  constexpr SDL_GPUSamplerCreateInfo samplerInfo{
      .min_filter = SDL_GPU_FILTER_NEAREST,
      .mag_filter = SDL_GPU_FILTER_NEAREST,
      .mipmap_mode = SDL_GPU_SAMPLERMIPMAPMODE_NEAREST,
      .address_mode_u = SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
      .address_mode_v = SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
      .address_mode_w = SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
  };
  g_sampler = gpu::create_sampler(samplerInfo);
}

void prewarm(bool byHue) {
  std::lock_guard lock{g_mutex};
  if (g_sampler)
    start_pipelines(byHue);
}

void shutdown() {
  g_stopping = true;
  for (auto& builder : g_builders) {
    if (builder.joinable())
      builder.join();
  }
  std::lock_guard lock{g_mutex};
  g_copies.clear();
  for (bool byHue : {false, true}) {
    g_pipelines[byHue].clear();
    g_pipelineState[byHue] = PipelinesNone;
  }
  g_stopping = false;
  g_sampler = {};
}

gpu::Texture texture_for(const TextureHandle& src, bool byHue) {
  const uint32_t w = src->size.width;
  const uint32_t h = src->size.height;
  if (!src->staticImage || w < 16 || h < 16)
    return src->texture;
  std::lock_guard lock{g_mutex};
  if (!g_sampler)
    return src->texture;
  if (const auto it = g_copies.find(std::pair{src.get(), byHue}); it != g_copies.end()) {
    if (it->second.src.lock() == src)
      return it->second.dst->texture;
    g_copies.erase(it); // another texture now lives at a freed one's address
  }
  // Until the passes' pipelines are built, and past this frame's share of bakes, the draw keeps its own texture and
  // asks again in a later frame (the bind groups are rebuilt each frame).
  if (g_pipelineState[byHue].load(std::memory_order_acquire) != PipelinesReady) {
    start_pipelines(byHue);
    return src->texture;
  }
  if (const uint32_t frame = current_frame(); frame != g_budgetFrame) {
    g_budgetFrame = frame;
    g_budgetUsed = 0;
  }
  if (g_budgetUsed >= BakesPerFrame)
    return src->texture;
  ++g_budgetUsed;
  if (g_copies.size() >= 1024)
    absl::erase_if(g_copies, [](const auto& item) { return item.second.src.expired(); });
  // Radii follow the texture's size, so a 512 texture loses the same share of detail as a 128 one.
  const uint32_t side = std::min(w, h);
  const auto lineRadius = static_cast<uint8_t>(std::clamp<uint32_t>(side / 64, MinRadius, MaxLineRadius));
  const auto flatRadius = static_cast<uint8_t>(std::clamp<uint32_t>(side / 64, MinRadius, MaxFlatRadius));
  BakeRequest req{
      .src = src,
      .scratchA = new_conv_texture(w, h, GX_TF_RGBA8, "Minimal texture scratch"),
      .scratchB = new_conv_texture(w, h, GX_TF_RGBA8, "Minimal texture scratch"),
      .dst = new_conv_texture(w, h, GX_TF_RGBA8, "Minimal texture"),
      .paletteA = new_conv_texture(PaletteSize, 1, GX_TF_RGBA8, "Minimal texture palette"),
      .paletteB = new_conv_texture(PaletteSize, 1, GX_TF_RGBA8, "Minimal texture palette"),
      .lineRadius = lineRadius,
      .flatRadius = flatRadius,
      .byHue = byHue,
  };
  auto dst = req.dst;
  g_copies[std::pair{src.get(), byHue}] = Entry{.src = src, .dst = dst};
  queue_minimal_bake(std::move(req));
  return dst->texture;
}

void run(gpu::Encoder& enc, const BakeRequest& req) {
  std::lock_guard lock{g_mutex};
  if (!g_sampler)
    return;
  // Lines closed twice (a crossing of two lines needs the second), colours merged four times, then the texture's own
  // palette (seeds and six k-means steps) and each texel snapped to it.
  draw_pass(enc, Pass::LineFill, req.lineRadius, req.byHue, req.src, req.scratchA);
  draw_pass(enc, Pass::LineFill, req.lineRadius, req.byHue, req.scratchA, req.scratchB);
  for (int i = 0; i < 2; ++i) {
    draw_pass(enc, Pass::Merge, req.flatRadius, req.byHue, req.scratchB, req.scratchA);
    draw_pass(enc, Pass::Merge, req.flatRadius, req.byHue, req.scratchA, req.scratchB);
  }
  draw_pass(enc, Pass::PaletteSeed, 0, req.byHue, req.scratchB, req.paletteA);
  for (int i = 0; i < 3; ++i) {
    draw_pass(enc, Pass::PaletteStep, 0, req.byHue, req.scratchB, req.paletteB, req.paletteA);
    draw_pass(enc, Pass::PaletteStep, 0, req.byHue, req.scratchB, req.paletteA, req.paletteB);
  }
  draw_pass(enc, Pass::PaletteMap, 0, req.byHue, req.scratchB, req.dst, req.paletteA);
}

} // namespace aurora::gfx::minimal_texture
