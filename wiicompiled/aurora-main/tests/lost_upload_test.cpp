// A texture whose upload the GPU lost (AURORA_TEST_LOSE_UPLOADS, as iOS does when out of memory) is made again from
// the game's memory. Draws one green GX texture over the whole frame for 5 s and writes the last frame to argv[1].
// Exit 0: the picture is green; 1: it is not; 2: setup failed.
#include <aurora/aurora.h>
#include <aurora/event.h>
#include <aurora/main.h>
#include <dolphin/gx.h>

#include <chrono>
#include <cstdint>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <thread>
#include <vector>

static void log_line(AuroraLogLevel level, const char* module, const char* message, unsigned int) {
  if (level >= LOG_WARNING) std::fprintf(stderr, "[%d %s] %s\n", static_cast<int>(level), module, message);
}

static void draw(GXTexObj& texture) {
  GXSetViewport(0.f, 0.f, 640.f, 480.f, 0.f, 1.f);
  GXSetScissor(0, 0, 640, 480);
  const float projection[]{1.f, 1.f, 0.f, 1.f, 0.f, 0.f, -0.5f};
  GXSetProjectionv(projection);
  GXSetCullMode(GX_CULL_NONE);
  GXSetZMode(false, GX_ALWAYS, false);
  GXSetBlendMode(GX_BM_NONE, GX_BL_ONE, GX_BL_ZERO, GX_LO_COPY);
  GXSetNumChans(0);
  GXSetNumTexGens(1);
  GXSetTexCoordGen(GX_TEXCOORD0, GX_TG_MTX2x4, GX_TG_TEX0, GX_IDENTITY);
  GXSetNumTevStages(1);
  GXSetTevOrder(GX_TEVSTAGE0, GX_TEXCOORD0, GX_TEXMAP0, GX_COLOR_NULL);
  GXSetTevOp(GX_TEVSTAGE0, GX_REPLACE);
  GXLoadTexObj(&texture, GX_TEXMAP0);
  GXClearVtxDesc();
  GXSetVtxDesc(GX_VA_POS, GX_DIRECT);
  GXSetVtxDesc(GX_VA_TEX0, GX_DIRECT);
  GXSetVtxAttrFmt(GX_VTXFMT0, GX_VA_POS, GX_POS_XYZ, GX_F32, 0);
  GXSetVtxAttrFmt(GX_VTXFMT0, GX_VA_TEX0, GX_TEX_ST, GX_F32, 0);
  GXBegin(GX_QUADS, GX_VTXFMT0, 4);
  GXPosition3f32(-1.f, 1.f, 0.f), GXTexCoord2f32(0.f, 0.f);
  GXPosition3f32(1.f, 1.f, 0.f), GXTexCoord2f32(1.f, 0.f);
  GXPosition3f32(1.f, -1.f, 0.f), GXTexCoord2f32(1.f, 1.f);
  GXPosition3f32(-1.f, -1.f, 0.f), GXTexCoord2f32(0.f, 1.f);
  GXEnd();
}

int main(int argc, char* argv[]) {
  if (argc < 2) return 2;
  const std::filesystem::path out = argv[1];
  std::filesystem::remove(out);
  const auto cache = (out.parent_path() / "lost-upload-cache").string();
  std::filesystem::create_directories(cache);
  AuroraConfig config{};
  config.appName = "Lost upload test";
  config.userPath = cache.c_str();
  config.cachePath = cache.c_str();
  config.windowWidth = 640;
  config.windowHeight = 480;
  config.logCallback = &log_line;
  aurora_initialize(argc, argv, &config);
  alignas(32) static uint8_t fifo[1 << 16];
  GXInit(fifo, sizeof(fifo));

  // GX RGBA8, 4x4 tiles: 32 bytes of A,R pairs and then 32 of G,B pairs. Opaque green.
  alignas(32) static uint8_t texels[64 * 64 * 4];
  for (size_t tile = 0; tile < sizeof(texels); tile += 64)
    for (size_t pair = 0; pair < 32; pair += 2) texels[tile + pair] = 255, texels[tile + 32 + pair] = 255;
  GXTexObj texture;
  GXInitTexObj(&texture, texels, 64, 64, GX_TF_RGBA8, GX_CLAMP, GX_CLAMP, GX_FALSE);

  using Clock = std::chrono::steady_clock;
  auto start = Clock::now();  // from the first frame drawn: starting can take seconds
  bool drawn = false;
  bool asked = false;
  while (Clock::now() - start < std::chrono::seconds(25) && !std::filesystem::exists(out)) {
    for (const AuroraEvent* event = aurora_update(); event != nullptr && event->type != AURORA_NONE; ++event) {}
    if (!aurora_begin_frame()) continue;
    if (!drawn) start = Clock::now(), drawn = true;
    if (!asked && Clock::now() - start > std::chrono::seconds(5)) {
      aurora_request_frame_capture(0, argv[1]);
      asked = true;
    }
    draw(texture);
    aurora_end_frame();
    std::this_thread::sleep_for(std::chrono::milliseconds(8));
  }
  aurora_shutdown();

  std::ifstream file(out, std::ios::binary);
  const std::vector<uint8_t> bmp{std::istreambuf_iterator<char>(file), {}};
  if (bmp.size() < 54) return std::fprintf(stderr, "no capture\n"), 2;
  const auto at = [&](size_t i) { return bmp[i] | bmp[i + 1] << 8 | bmp[i + 2] << 16 | bmp[i + 3] << 24; };
  const int width = at(18), height = std::abs(at(22)), depth = bmp[28] / 8;
  const size_t middle = at(10) + size_t(height / 2) * ((width * depth + 3) / 4 * 4) + size_t(width / 2) * depth;
  if (middle + 2 >= bmp.size()) return 2;
  std::printf("middle pixel: r %d g %d b %d\n", bmp[middle + 2], bmp[middle + 1], bmp[middle]);
  return bmp[middle + 1] > 200 && bmp[middle] < 50 && bmp[middle + 2] < 50 ? 0 : 1;
}
