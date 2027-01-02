#ifndef AURORA_AURORA_H
#define AURORA_AURORA_H

#ifdef __cplusplus
#include <cstddef>
#include <cstdint>

extern "C" {
#else
#include "stdbool.h"
#include "stddef.h"
#include "stdint.h"
#endif

typedef enum {
  BACKEND_AUTO,
  BACKEND_D3D11,
  BACKEND_D3D12,
  BACKEND_METAL,
  BACKEND_VULKAN,
  BACKEND_OPENGL,
  BACKEND_OPENGLES,
  BACKEND_WEBGPU,
  BACKEND_NULL,
} AuroraBackend;

typedef enum {
  LOG_DEBUG,
  LOG_INFO,
  LOG_WARNING,
  LOG_ERROR,
  LOG_FATAL,
} AuroraLogLevel;

typedef enum {
  AURORA_DISPLAY_MODE_WINDOWED,
  AURORA_DISPLAY_MODE_BORDERLESS,
  AURORA_DISPLAY_MODE_EXCLUSIVE,
} AuroraDisplayMode;

typedef struct {
  int32_t x;
  int32_t y;
} AuroraWindowPos;

typedef struct {
  uint32_t width;
  uint32_t height;

  /**
   * Width of the main GX framebuffer.
   */
  uint32_t fb_width;

  /**
   * Height of the main GX framebuffer.
   */
  uint32_t fb_height;

  /**
   * The size of the framebuffer used to present to the operating system.
   * May differ from fb_width if Aurora is instructed to force an aspect ratio or resolution configuration.
   */
  uint32_t native_fb_width;

  /**
   * The size of the framebuffer used to present to the operating system.
   * May differ from fb_height if Aurora is instructed to force an aspect ratio or resolution configuration.
   */
  uint32_t native_fb_height;
  float scale;
} AuroraWindowSize;

typedef struct SDL_Window SDL_Window;
typedef struct AuroraEvent AuroraEvent;

typedef void (*AuroraLogCallback)(AuroraLogLevel level, const char* module, const char* message, unsigned int len);
typedef void (*AuroraImGuiInitCallback)(const AuroraWindowSize* size);

// GPU driver workarounds. AUTO picks them from the graphics adapter in use (see AuroraInfo.gpuName);
// ON and OFF force them, for a device the detection gets wrong.
typedef enum {
  AURORA_GPU_COMPAT_AUTO = 0,
  AURORA_GPU_COMPAT_ON = 1,
  AURORA_GPU_COMPAT_OFF = 2,
} AuroraGpuCompat;

typedef struct {
  const char* appName;
  const char* userPath;
  const char* cachePath;
  // Read-only application resources. Defaults to SDL_GetBasePath().
  const char* resourcesPath;
  AuroraBackend desiredBackend;
  uint32_t msaa;
  uint16_t maxTextureAnisotropy;
  // No vsync knob exists: the swapchain is always configured for a
  // non-blocking present mode (Immediate, else Mailbox). See best_present_mode.
  bool startFullscreen;
  bool allowJoystickBackgroundEvents;
  bool pauseOnFocusLost;
  bool allowTextureReplacements;
  bool allowTextureDumps;
  bool disableCopyFilter;
  // When false, Aurora centers the first window. When true, windowPosX/Y are restored verbatim,
  // including negative coordinates on monitors left of or above the primary display.
  bool hasWindowPosition;
  int32_t windowPosX;
  int32_t windowPosY;
  uint32_t windowWidth;
  uint32_t windowHeight;
  void* iconRGBA8;
  uint32_t iconWidth;
  uint32_t iconHeight;
  AuroraLogCallback logCallback;
  AuroraLogLevel logLevel;
  AuroraImGuiInitCallback imGuiInitCallback;

  /*
   * The size of the GameCube's main memory, or MEM1 on the Wii.
   * Note that it will not be allocated at the exact 0x80000000 address, as that cannot be guaranteed.
   * This can be set to 0 to disable allocating this region.
   */
  uint32_t mem1Size;

  /*
   * The size of the GameCube's ARAM, or MEM2 on the Wii.
   * This can be set to 0 to disable allocating this region.
   */
  uint32_t mem2Size;

  // Optional directory for the portable GX pipeline database. When null, the
  // database is stored in cachePath with Dawn's machine-specific cache.
  const char* pipelineCachePath;

  AuroraGpuCompat gpuCompat;
} AuroraConfig;

typedef enum {
  AURORA_INITIALIZATION_SUCCESS = 0,
  AURORA_INITIALIZATION_GRAPHICS_UNAVAILABLE = 1,
} AuroraInitializationStatus;

typedef struct {
  AuroraBackend backend;
  const char* userPath;
  const char* cachePath;
  SDL_Window* window;
  AuroraWindowSize windowSize;
  AuroraInitializationStatus initializationStatus;
  // On failure, owned by SDL on the calling thread. Copy before another SDL call.
  const char* initializationError;
  // The graphics adapter ("Adreno (TM) 840") and whether the GPU driver workarounds are on.
  const char* gpuName;
  bool gpuCompatActive;
  bool gpuIntegrated;  // an integrated GPU: shares the CPU's memory, so high render scales cost far more
  uint64_t gpuMemoryBytes;  // the GPU's memory (its largest device-local heap); 0 when unknown
} AuroraInfo;

AuroraInfo aurora_initialize(int argc, char* argv[], const AuroraConfig* config);
void aurora_shutdown();
// Raises the calling thread's scheduling priority on a phone or tablet (iOS: the user-interactive QoS class; Android: SDL's
// high priority, nice -10), for the threads a frame waits on (the game's, GX decoding, the frame worker, the presenter,
// the audio mix, netplay). Elsewhere it does nothing, so desktop scheduling is unchanged. `name` is for the log.
void aurora_raise_thread_priority(const char* name);
const AuroraEvent* aurora_update();
bool aurora_begin_frame();
void aurora_end_frame();
// aurora_end_frame for a frame nobody sees (a frame rollback replays to catch up): sealed, rendered and submitted the
// same way, so its frame-latent EFB readbacks land on the same schedule, but no presentation image, present or capture.
void aurora_end_frame_unpresented();
typedef void (*AuroraFrameWorkerWaitCallback)();
// Called from the producer thread at bounded intervals while Aurora waits for
// the asynchronous frame worker. The callback must not enter Aurora.
void aurora_set_frame_worker_wait_callback(AuroraFrameWorkerWaitCallback callback);
void aurora_wait_for_frame_worker();
bool aurora_wait_for_frame_worker_for(uint32_t timeoutMicros);
// Absolute schedule for the next sealed frame, on steady_clock: baseNanos anchors the group and
// intervalNanos is the period, so slot k of N+1 fires at base + k*interval/(N+1). Zeros clear it.
void aurora_set_present_schedule(uint64_t baseNanos, uint64_t intervalNanos);
// Reports whether the frame about to be sealed met its display boundary. Interpolation sizes its
// slot group from this, backing off after misses. Only paced presents may report.
void aurora_report_producer_paced(bool paced);
void aurora_request_frame_capture(uint32_t frame, const char* outputPath);
// Diagnostics: with AURORA_DRAW_DUMP=<dir> set, the next whole frame's draws (decoded state per draw) go to <dir>/<name>.
void aurora_request_draw_dump(const char* name);
bool aurora_flush_efb_copies_to_ram();
bool aurora_flush_efb_copy_to_ram(void* dest);
// The frame on screen (the last display copy), scaled to width x height RGBA8. False when there is none yet.
bool aurora_read_display_copy(uint8_t* rgba, uint32_t width, uint32_t height);
// Button prompt textures for the controller in use: 0 xbox, 1 playstation, 2 nintendo, -1 the game's own.
void aurora_set_button_icon_style(int style);
// Folders of custom textures (Dolphin's names) per game: UTF-8 lines "<key>\t<folder>", a line with an empty key for
// every game. Before aurora_initialize, which indexes them all. The user's own folders come first.
void aurora_set_texture_sets(const char* list);
// The key of the game that runs now, at any time (none has it: only the folders for every game).
void aurora_select_texture_set(const char* key);
// The icon set in use (-1 = the game's own), and whether a texture from button_icons/<style>/marker<id> was drawn
// in the last couple of frames.
int aurora_button_icon_style();
bool aurora_button_icon_marker(int id);

void aurora_set_log_level(AuroraLogLevel level);
void aurora_set_pause_on_focus_lost(bool value);
void aurora_set_background_input(bool value);
void aurora_set_display_mode(AuroraDisplayMode mode);
AuroraDisplayMode aurora_get_display_mode();
// The screens connected, in the system's order (0 when there is no window).
int aurora_get_display_count();
// The screen the game is on now, also after it was moved there by hand (Win+Shift+Arrow); -1 when unknown.
int aurora_get_window_display();
// A screen's name as the system gives it ("" when it has none).
const char* aurora_get_display_name(int index);
// Moves the game to another screen in the display mode it is in (a window centred on it, or fullscreen there).
void aurora_move_to_display(int index);
// Whether the window has the keyboard focus (false when there is no window).
bool aurora_window_focused();
// The window's screen's scale (SDL_GetWindowDisplayScale): 2 on a Windows screen at 200 % and on a Retina Mac, where
// the window's coordinates are pixels on the one and points of 2 x 2 pixels on the other; 1 when there is no window.
float aurora_get_display_scale();
// Puts the window's client area at (x, y), w x h, without a frame (`borderless`) or with one, and (`raise`) in
// front of the other windows without taking the focus: Brawl Online's Multiview, where the launcher lays the game
// windows out. Windows: physical pixels (the system's own); elsewhere SDL's screen coordinates. Leaves fullscreen.
void aurora_place_window(int32_t x, int32_t y, uint32_t w, uint32_t h, bool borderless, bool raise);
// Where a window of w x h would sit centred on the screen the game is on now, when the window's place (x, y, or none
// yet: centred on the main screen) is on another screen. False when it is on that screen already. A fullscreen game
// remembers its screen this way: the next start opens the window there, and fullscreen follows it.
bool aurora_window_place_on_current_display(bool hasPosition, int32_t x, int32_t y, uint32_t w, uint32_t h,
                                            int32_t* outX, int32_t* outY);

typedef enum {
  AURORA_METALFX_DISABLED,
  AURORA_METALFX_UNSUPPORTED,
  AURORA_METALFX_NOT_UPSCALING,
  AURORA_METALFX_ACTIVE,
  AURORA_METALFX_ERROR,
} AuroraMetalFXStatus;

// Changes are consumed at the next sealed frame boundary. MetalFX only applies
// when both source dimensions are smaller than the aspect-fitted output.
void aurora_set_metalfx_spatial(bool enabled);
bool aurora_get_metalfx_spatial();
bool aurora_is_metalfx_spatial_supported();
AuroraMetalFXStatus aurora_get_metalfx_status();

AuroraBackend aurora_get_backend();
const AuroraBackend* aurora_get_available_backends(size_t* count);

// A lost graphics device (a driver reset or a GPU fault) is replaced by a new one at the next frame, at most 3 times a
// run; on Windows the second loss on Vulkan moves to Direct3D 12, which Automatic then picks first on this PC.
// How many times a new device was made: a caller that shows it polls this.
uint32_t aurora_get_device_recoveries();
// The game is closing because the graphics device was lost for good (the 4th time, or no new one could be made).
bool aurora_closing_for_lost_device();
// The game is ending on purpose (the window closed, a restart, a clean exit): Automatic's Vulkan start mark, if this
// process left one, goes, so the next start does not take this run for a Vulkan start that crashed. The runtime's
// clean exits end the process with TerminateProcess, which skips every shutdown that would otherwise remove it.
void aurora_forget_vulkan_start();
// Saves the graphics driver's data of the pipelines built since the last save, for a process about to end without
// aurora_shutdown. Returns at once when little is new.
void aurora_save_pipeline_cache();

#ifdef __cplusplus
}
#endif

#endif
