#include "window.hpp"
#include "exclusive_mode.hpp"

#ifdef AURORA_ENABLE_GX
#include "imgui.hpp"
#include "gpu/gpu.hpp"
#endif
#include "input.hpp"
#include "internal.hpp"

#include <aurora/aurora.h>
#include <aurora/event.h>
#include <aurora/gfx.h>
#include <aurora/render_size_limits.hpp>
#include <SDL3/SDL_error.h>
#include <SDL3/SDL_events.h>
#include <SDL3/SDL_keyboard.h>
#include <SDL3/SDL_properties.h>
#include <SDL3/SDL_render.h>
#include <SDL3/SDL_surface.h>
#include <SDL3/SDL_video.h>
#include <SDL3/SDL_init.h>
#include <SDL3/SDL_hints.h>
#include <SDL3/SDL_stdinc.h>
#include <SDL3/SDL_pixels.h>
#if defined(_WIN32)
#include <windows.h>
#endif

#if defined(__APPLE__)
#include <TargetConditionals.h>
#endif
#if defined(__APPLE__) && !TARGET_OS_IPHONE
namespace aurora::window {
void mac_background_app() noexcept;  // window_mac.mm, not built for iOS (no AppKit there)
}
#endif

#if defined(__APPLE__) && TARGET_OS_IPHONE
#include <dispatch/dispatch.h>
#include <pthread.h>

namespace {
// Set by the embedded-iOS launcher (via EmissaryBridge, not yet written - see main.cpp's
// EmissaryBridge_Run) before starting the engine, so create_window below hands SDL the launcher's
// own UIWindowScene instead of SDL defaulting to "the active window scene"
// (SDL_PROP_WINDOW_CREATE_WINDOWSCENE_POINTER's documented default - fine for the standalone
// WiiCompiled.app, where the engine's own UIApplication only ever has the one scene it created
// itself, but the embedded case needs to be explicit about which scene is the launcher's).
void* g_iosHostWindowScene = nullptr;
}  // namespace

extern "C" __attribute__((visibility("default"))) void Aurora_SetIOSHostWindowScene(void* window_scene) {
  g_iosHostWindowScene = window_scene;
}
#endif

#if defined(SDL_PLATFORM_ANDROID)
#include <jni.h>
extern "C" void Android_LockActivityMutex(void);
extern "C" void Android_UnlockActivityMutex(void);
#endif

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdlib>
#include <tuple>
#include <utility>
#include <vector>

#include "dolphin/vi/vi_internal.hpp"

namespace aurora {
void note_display_refresh(float hz) noexcept;  // aurora.cpp: inserted frames keep a refresh apart
} // namespace aurora

namespace aurora::window {
namespace {
Module Log("aurora::window");

SDL_Window* g_window;
SDL_Renderer* g_renderer;
float g_frameBufferScale = 0.f;
// Render height in lines (VISetFrameBufferLines); 0 leaves the size to g_frameBufferScale.
float g_frameBufferLines = 0.f;
bool g_frameBufferAspectFit = true;
std::atomic<float> g_fixedAspect{0.f};  // see set_fixed_aspect
bool g_presentSurfaceFill = false;
int g_presentAspectWidth = 0;
int g_presentAspectHeight = 0;
AuroraWindowSize g_windowSize;
std::vector<AuroraEvent> g_events;
std::atomic_bool g_backgrounded = false;
std::atomic_bool g_nativeResizePending = false;
std::atomic<AuroraDisplayMode> g_displayMode{AURORA_DISPLAY_MODE_WINDOWED};
#if defined(SDL_PLATFORM_ANDROID)
std::atomic_bool g_surfaceReady = false;
#else
std::atomic_bool g_surfaceReady = true;
#endif
bool g_lastPaused = false;
bool g_gotFocus = false;
#if defined(_WIN32)
WNDPROC g_prevWindowProc = nullptr;
// Native window handle captured once when the hook is installed. The presenter checks the native
// size several times per slot, which used to be an SDL lookup for a handle that never changes.
HWND g_nativeWindowHandle = nullptr;
// Packed native client size ((width << 32) | height) kept by the window procedure; zero means
// unknown. Atomic because that procedure runs on the SDL thread while the presenter reads it.
std::atomic<uint64_t> g_nativeClientSize{0};

constexpr uint64_t pack_native_size(uint32_t width, uint32_t height) noexcept {
  return (static_cast<uint64_t>(width) << 32) | static_cast<uint64_t>(height);
}

LRESULT CALLBACK aurora_window_proc(HWND hwnd, UINT msg, WPARAM wparam, LPARAM lparam) {
  bool sizeChanged = msg == WM_SIZE;
  if (msg == WM_WINDOWPOSCHANGED) {
    const auto* pos = reinterpret_cast<const WINDOWPOS*>(lparam);
    sizeChanged = pos != nullptr && (pos->flags & SWP_NOSIZE) == 0;
  }
  if (sizeChanged) {
    g_nativeResizePending.store(true, std::memory_order_release);
    if (msg == WM_SIZE) {
      // WM_SIZE carries the new client size directly.
      g_nativeClientSize.store(pack_native_size(static_cast<uint32_t>(LOWORD(lparam)),
                                                static_cast<uint32_t>(HIWORD(lparam))),
                               std::memory_order_release);
    } else {
      // WM_WINDOWPOSCHANGED carries no client size. Invalidate before forwarding: DefWindowProc turns
      // it into a nested WM_SIZE through this procedure, which refills the cache authoritatively.
      g_nativeClientSize.store(0, std::memory_order_release);
    }
  }
  if (g_prevWindowProc == nullptr) {
    return DefWindowProc(hwnd, msg, wparam, lparam);
  }
  return CallWindowProc(g_prevWindowProc, hwnd, msg, wparam, lparam);
}

void install_window_proc_hook() noexcept {
  const auto props = SDL_GetWindowProperties(g_window);
  auto* hwnd = static_cast<HWND>(SDL_GetPointerProperty(props, SDL_PROP_WINDOW_WIN32_HWND_POINTER, nullptr));
  if (hwnd == nullptr) {
    return;
  }
  g_nativeWindowHandle = hwnd;
  g_nativeClientSize.store(0, std::memory_order_release);
  g_prevWindowProc = reinterpret_cast<WNDPROC>(SetWindowLongPtr(hwnd, GWLP_WNDPROC,
                                                                reinterpret_cast<LONG_PTR>(aurora_window_proc)));
}

void uninstall_window_proc_hook() noexcept {
  if (g_window == nullptr || g_prevWindowProc == nullptr) {
    g_nativeWindowHandle = nullptr;
    g_nativeClientSize.store(0, std::memory_order_release);
    return;
  }
  const auto props = SDL_GetWindowProperties(g_window);
  auto* hwnd = static_cast<HWND>(SDL_GetPointerProperty(props, SDL_PROP_WINDOW_WIN32_HWND_POINTER, nullptr));
  if (hwnd != nullptr) {
    SetWindowLongPtr(hwnd, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(g_prevWindowProc));
  }
  g_prevWindowProc = nullptr;
  g_nativeWindowHandle = nullptr;
  g_nativeClientSize.store(0, std::memory_order_release);
}
#endif

// Native client size of the window without going through SDL. Returns false when the platform has
// no cheap native query, in which case callers fall back to get_window_size().
bool query_native_client_size(uint32_t& width, uint32_t& height) noexcept {
#if defined(_WIN32)
  const uint64_t cached = g_nativeClientSize.load(std::memory_order_acquire);
  if (cached != 0) {
    width = static_cast<uint32_t>(cached >> 32);
    height = static_cast<uint32_t>(cached & 0xffffffffull);
    return true;
  }
  if (g_nativeWindowHandle != nullptr) {
    RECT client{};
    if (GetClientRect(g_nativeWindowHandle, &client) != 0) {
      width = static_cast<uint32_t>(std::max<LONG>(client.right - client.left, 0));
      height = static_cast<uint32_t>(std::max<LONG>(client.bottom - client.top, 0));
      if (width != 0 && height != 0) {
        g_nativeClientSize.store(pack_native_size(width, height), std::memory_order_release);
      }
      return true;
    }
  }
#else
  (void)width;
  (void)height;
#endif
  return false;
}

bool operator==(const AuroraWindowSize& lhs, const AuroraWindowSize& rhs) {
  return lhs.width == rhs.width && lhs.height == rhs.height && lhs.fb_width == rhs.fb_width &&
         lhs.fb_height == rhs.fb_height && lhs.native_fb_height == rhs.native_fb_height &&
         lhs.native_fb_width == rhs.native_fb_width && lhs.scale == rhs.scale;
}

Vec2<int> scale_frame_buffer_to_aspect(int w, int h, float scale, float aspect) {
  if (w <= 0 || h <= 0) {
    return {std::max(w, 1), std::max(h, 1)};
  }
  const auto size = render_size_limits::scale_framebuffer_to_aspect(
      static_cast<uint32_t>(w), static_cast<uint32_t>(h), scale, aspect);
  return {static_cast<int>(size.width), static_cast<int>(size.height)};
}

void resize_swapchain() noexcept {
#if defined(SDL_PLATFORM_ANDROID)
  SurfaceLock surfaceLock;
#endif
  // Consume only requests that preceded this synchronization; a native resize arriving mid-rebuild
  // stays flagged for the next ordered frame boundary.
  g_nativeResizePending.exchange(false, std::memory_order_acq_rel);
  const auto size = get_window_size();
  if (size == g_windowSize) {
    return;
  }
  if (size.scale != g_windowSize.scale) {
    if (g_windowSize.scale > 0.f) {
      Log.info("Display scale changed to {}", size.scale);
    }
  }
  g_windowSize = size;
  if (g_renderer != nullptr) {
    SDL_SetRenderLogicalPresentation(g_renderer, static_cast<int>(size.native_fb_width),
                                     static_cast<int>(size.native_fb_height), SDL_LOGICAL_PRESENTATION_DISABLED);
    SDL_SetRenderScale(g_renderer, size.scale, size.scale);
  }
#ifdef AURORA_ENABLE_GX
  gpu::resize_swapchain(size.fb_width, size.fb_height, size.native_fb_width, size.native_fb_height);
#endif
}

void set_window_icon() noexcept {
  if (g_config.iconRGBA8 == nullptr) {
    return;
  }
  auto* iconSurface =
      SDL_CreateSurfaceFrom(static_cast<int>(g_config.iconWidth), static_cast<int>(g_config.iconHeight),
                            SDL_GetPixelFormatForMasks(32, 0x000000ff, 0x0000ff00, 0x00ff0000, 0xff000000),
                            g_config.iconRGBA8, static_cast<int>(4 * g_config.iconWidth));
  ASSERT(iconSurface != nullptr, "Failed to create icon surface: {}", SDL_GetError());
  TRY_WARN(SDL_SetWindowIcon(g_window, iconSurface), "Failed to set window icon: {}", SDL_GetError());
  SDL_DestroySurface(iconSurface);
}

// The refresh rate of the screen the window is on, for the presenter's spacing of inserted frames.
void update_display_refresh() noexcept {
  const SDL_DisplayID display = g_window != nullptr ? SDL_GetDisplayForWindow(g_window) : 0;
  const SDL_DisplayMode* mode = display != 0 ? SDL_GetCurrentDisplayMode(display) : nullptr;
  note_display_refresh(mode != nullptr ? mode->refresh_rate : 0.0f);
}

bool SDLCALL lifecycle_event_watch(void*, SDL_Event* event) {
  switch (event->type) {
  case SDL_EVENT_WINDOW_RESIZED:
  case SDL_EVENT_WINDOW_PIXEL_SIZE_CHANGED:
  case SDL_EVENT_WINDOW_DISPLAY_SCALE_CHANGED:
    g_nativeResizePending.store(true, std::memory_order_release);
    break;
#if defined(SDL_PLATFORM_IOS)
  // UIKit's SDL sends MINIMIZED when the app only goes inactive (Control Center, Notification Center, a banner),
  // where an app may keep running and drawing: a netplay match must not stop there. Only a real background
  // (no GPU work allowed) stops the frames.
  case SDL_EVENT_DID_ENTER_BACKGROUND:
    g_backgrounded.store(true, std::memory_order_relaxed);
    break;
  case SDL_EVENT_WILL_ENTER_FOREGROUND:
  case SDL_EVENT_DID_ENTER_FOREGROUND:
  case SDL_EVENT_WINDOW_RESTORED:
    g_backgrounded.store(false, std::memory_order_relaxed);
    break;
#elif defined(SDL_PLATFORM_ANDROID) || defined(SDL_PLATFORM_APPLE)
  case SDL_EVENT_WINDOW_MINIMIZED:
    g_backgrounded.store(true, std::memory_order_relaxed);
    break;
  case SDL_EVENT_WINDOW_RESTORED:
    g_backgrounded.store(false, std::memory_order_relaxed);
    break;
#endif
  default:
    break;
  }
  return true;
}

void sync_paused() {
  const bool paused = is_paused();
  if (g_lastPaused == paused) {
    return;
  }
  g_lastPaused = paused;
  g_events.push_back(AuroraEvent{
      .type = paused ? AURORA_PAUSED : AURORA_UNPAUSED,
  });
}

bool is_alt_enter_event(const SDL_Event& event) noexcept {
  if (event.type != SDL_EVENT_KEY_DOWN || event.key.repeat) {
    return false;
  }

  const SDL_Keymod altMask = static_cast<SDL_Keymod>(SDL_KMOD_LALT | SDL_KMOD_RALT | SDL_KMOD_ALT);
  return (event.key.key == SDLK_RETURN || event.key.key == SDLK_KP_ENTER) && (event.key.mod & altMask) != 0;
}

void process_event(SDL_Event& event) {
#ifdef AURORA_ENABLE_GX
  imgui::process_event(event);
#endif

  switch (event.type) {
  case SDL_EVENT_KEY_DOWN:
    if (is_alt_enter_event(event)) {
      Log.info("Alt+Enter: {}", get_fullscreen() ? "to a window" : "to fullscreen");
      set_display_mode(get_fullscreen() ? AURORA_DISPLAY_MODE_WINDOWED : AURORA_DISPLAY_MODE_BORDERLESS);
      g_nativeResizePending.store(true, std::memory_order_release);
    }
    break;
  case SDL_EVENT_WINDOW_DISPLAY_CHANGED:
  case SDL_EVENT_DISPLAY_CURRENT_MODE_CHANGED:
    update_display_refresh();
    break;
  case SDL_EVENT_WINDOW_MOVED: {
    g_events.push_back(AuroraEvent{
        .type = AURORA_WINDOW_MOVED,
        .windowPos = {.x = event.window.data1, .y = event.window.data2},
    });
    break;
  }
  case SDL_EVENT_WINDOW_DISPLAY_SCALE_CHANGED: {
    g_events.push_back(AuroraEvent{
        .type = AURORA_DISPLAY_SCALE_CHANGED,
        .windowSize = get_window_size(),
    });
    break;
  }
  case SDL_EVENT_WINDOW_RESIZED:
  case SDL_EVENT_WINDOW_PIXEL_SIZE_CHANGED: {
    g_events.push_back(AuroraEvent{
        .type = AURORA_WINDOW_RESIZED,
        .windowSize = get_window_size(),
    });
    break;
  }
  case SDL_EVENT_GAMEPAD_ADDED: {
    auto instance = input::add_controller(event.gdevice.which);
    g_events.push_back(AuroraEvent{
        .type = AURORA_CONTROLLER_ADDED,
        .controller = instance,
    });
    break;
  }
  case SDL_EVENT_GAMEPAD_REMAPPED: {
    if (input::refresh_controller(event.gdevice.which)) {
      g_events.push_back(AuroraEvent{
          .type = AURORA_CONTROLLER_ADDED,
          .controller = event.gdevice.which,
      });
    }
    break;
  }
  case SDL_EVENT_GAMEPAD_REMOVED: {
    input::remove_controller(event.gdevice.which);
    g_events.push_back(AuroraEvent{
        .type = AURORA_CONTROLLER_REMOVED,
        .controller = event.gdevice.which,
    });
    break;
  }
  case SDL_EVENT_MOUSE_WHEEL:
    input::set_mouse_scroll(event.wheel.x, event.wheel.y);
    break;
  case SDL_EVENT_QUIT:
    g_events.push_back(AuroraEvent{
        .type = AURORA_EXIT,
    });
    break;
  default:
    if (event.type == g_sdlCustomEventsStart + CustomEvent::FutureResize) {
      // The request flag is set before this wakeup is queued. Renderer resource mutation belongs to
      // begin/end_frame_impl, which may be running on the frame worker.
      g_events.push_back(AuroraEvent{
          .type = AURORA_WINDOW_RESIZED,
          .windowSize = get_window_size(),
      });
    } else if (event.type == g_sdlCustomEventsStart + CustomEvent::RefreshSurface) {
      // This event only wakes the window loop; the frame worker applies the pending surface
      // configuration at its next ordered frame boundary.
    }
    break;
  }

  sync_paused();
  g_events.push_back(AuroraEvent{
      .type = AURORA_SDL_EVENT,
      .sdl = event,
  });
}
} // namespace

const AuroraEvent* poll_events() {
  g_events.clear();
  SDL_Event event;
  // Clear out the previous scroll values to prevent ghost input
  input::set_mouse_scroll(0, 0);
  if (is_paused()) {
    if (SDL_WaitEvent(&event)) {
      process_event(event);
    } else {
      Log.warn("SDL_WaitEvent failed: {}", SDL_GetError());
    }
  }
  imgui::apply_platform_ime();
  while (SDL_PollEvent(&event)) {
    process_event(event);
  }
  g_events.push_back(AuroraEvent{
      .type = AURORA_NONE,
  });
  return g_events.data();
}

bool create_window(AuroraBackend backend) {
  SDL_WindowFlags flags = SDL_WINDOW_HIGH_PIXEL_DENSITY;
#if TARGET_OS_IOS || TARGET_OS_TV
  flags |= SDL_WINDOW_FULLSCREEN;
#else
  flags |= SDL_WINDOW_HIDDEN | SDL_WINDOW_RESIZABLE;
  if (g_config.startFullscreen) {
    flags |= SDL_WINDOW_FULLSCREEN;
  }
#endif
  switch (backend) {
#ifdef AURORA_ENABLE_GX
#ifdef DAWN_ENABLE_BACKEND_VULKAN
  case BACKEND_VULKAN:
    flags |= SDL_WINDOW_VULKAN;
    break;
#endif
#ifdef DAWN_ENABLE_BACKEND_METAL
  case BACKEND_METAL:
    flags |= SDL_WINDOW_METAL;
    break;
#endif
#ifdef DAWN_ENABLE_BACKEND_OPENGL
  case BACKEND_OPENGL:
  case BACKEND_OPENGLES:
    flags |= SDL_WINDOW_OPENGL;
    break;
#endif
#endif
  default:
    break;
  }
  auto width = static_cast<Sint32>(g_config.windowWidth);
  auto height = static_cast<Sint32>(g_config.windowHeight);
  if (width == 0 || height == 0) {
    width = 1280;
    height = 960;
  }
  if (width < 640) {
    width = 640;
  }
  if (height < 480) {
    height = 480;
  }

  const Sint32 posX = g_config.hasWindowPosition ? g_config.windowPosX : SDL_WINDOWPOS_CENTERED;
  const Sint32 posY = g_config.hasWindowPosition ? g_config.windowPosY : SDL_WINDOWPOS_CENTERED;

  const auto props = SDL_CreateProperties();
  TRY(SDL_SetStringProperty(props, SDL_PROP_WINDOW_CREATE_TITLE_STRING, g_config.appName), "Failed to set {}: {}",
      SDL_PROP_WINDOW_CREATE_TITLE_STRING, SDL_GetError());
  TRY(SDL_SetNumberProperty(props, SDL_PROP_WINDOW_CREATE_X_NUMBER, posX), "Failed to set {}: {}",
      SDL_PROP_WINDOW_CREATE_X_NUMBER, SDL_GetError());
  TRY(SDL_SetNumberProperty(props, SDL_PROP_WINDOW_CREATE_Y_NUMBER, posY), "Failed to set {}: {}",
      SDL_PROP_WINDOW_CREATE_Y_NUMBER, SDL_GetError());
  TRY(SDL_SetNumberProperty(props, SDL_PROP_WINDOW_CREATE_WIDTH_NUMBER, width), "Failed to set {}: {}",
      SDL_PROP_WINDOW_CREATE_WIDTH_NUMBER, SDL_GetError());
  TRY(SDL_SetNumberProperty(props, SDL_PROP_WINDOW_CREATE_HEIGHT_NUMBER, height), "Failed to set {}: {}",
      SDL_PROP_WINDOW_CREATE_HEIGHT_NUMBER, SDL_GetError());
  TRY(SDL_SetNumberProperty(props, SDL_PROP_WINDOW_CREATE_FLAGS_NUMBER, flags), "Failed to set {}: {}",
      SDL_PROP_WINDOW_CREATE_FLAGS_NUMBER, SDL_GetError());
#if defined(__APPLE__) && TARGET_OS_IPHONE
  if (g_iosHostWindowScene != nullptr) {
    TRY(SDL_SetPointerProperty(props, SDL_PROP_WINDOW_CREATE_WINDOWSCENE_POINTER, g_iosHostWindowScene),
        "Failed to set {}: {}", SDL_PROP_WINDOW_CREATE_WINDOWSCENE_POINTER, SDL_GetError());
  }
#endif
  gpu::load_custom_vulkan_driver();
  g_window = SDL_CreateWindowWithProperties(props);
  if (g_window == nullptr) {
    Log.error("Failed to create window: {}", SDL_GetError());
    return false;
  }
  SDL_SetWindowMinimumSize(g_window, 640, 480);
  g_displayMode.store(g_config.startFullscreen ? AURORA_DISPLAY_MODE_BORDERLESS : AURORA_DISPLAY_MODE_WINDOWED,
                      std::memory_order_release);
#if defined(_WIN32)
  install_window_proc_hook();
#endif
  set_window_icon();
  update_display_refresh();
  return true;
}

bool create_renderer() {
  if (g_window == nullptr) {
    return false;
  }
  const auto props = SDL_CreateProperties();
  TRY(SDL_SetPointerProperty(props, SDL_PROP_RENDERER_CREATE_WINDOW_POINTER, g_window), "Failed to set {}: {}",
      SDL_PROP_RENDERER_CREATE_WINDOW_POINTER, SDL_GetError());
  // Never vsync: presentation must not throttle the guest's own pacing.
  TRY(SDL_SetNumberProperty(props, SDL_PROP_RENDERER_CREATE_PRESENT_VSYNC_NUMBER, SDL_RENDERER_VSYNC_DISABLED),
      "Failed to set {}: {}", SDL_PROP_RENDERER_CREATE_PRESENT_VSYNC_NUMBER, SDL_GetError());
  g_renderer = SDL_CreateRendererWithProperties(props);
  if (g_renderer == nullptr) {
    Log.error("Failed to create renderer: {}", SDL_GetError());
    return false;
  }
  return true;
}

void destroy_window() {
#if defined(_WIN32)
  uninstall_window_proc_hook();
#endif
  if (g_renderer != nullptr) {
    SDL_DestroyRenderer(g_renderer);
    g_renderer = nullptr;
  }
  if (g_window != nullptr) {
    SDL_DestroyWindow(g_window);
    g_window = nullptr;
  }
}

// AURORA_HIDDEN_WINDOW=1: the window is never shown and the game runs as if it were (no pause for a
// hidden or unfocused window): a program that runs a game unseen (Brawl Online's game switch snapshot
// maker, which boots a game in the background and quits).
bool hidden_mode() noexcept {
  static const bool on = [] {
    const char* v = std::getenv("AURORA_HIDDEN_WINDOW");
    return v != nullptr && v[0] == '1';
  }();
  return on;
}

void show_window() {
  if (hidden_mode()) {
    return;
  }
  if (g_window != nullptr) {
    // AURORA_SHOW_INACTIVE=1: shown without taking the keyboard (Brawl Online's Multiview cells: a cell's new game
    // took it, so it was heard at once and silenced the game the player had clicked).
    if (const char* v = std::getenv("AURORA_SHOW_INACTIVE"); v != nullptr && v[0] == '1') {
      SDL_SetHint(SDL_HINT_WINDOW_ACTIVATE_WHEN_SHOWN, "0");
    }
    TRY_WARN(SDL_ShowWindow(g_window), "Failed to show window: {}", SDL_GetError());
  }
}

bool initialize() {
  /* We don't want to initialize anything input related here, otherwise the add events will get lost to the void */
  // A hint SDL refuses is only logged: SDL_SetHint fails when an environment variable of the same name is set ("An
  // environment variable is taking priority"), and the player's variable then wins, as SDL means it to. These were
  // fatal ("Error initializing window", exit 1 at every start): the reporter's session sets
  // SDL_VIDEO_MINIMIZE_ON_FOCUS_LOSS (as gaming distributions and launchers do), so v0.7.32's new Linux hint below
  // stopped the game at every start (Brawl Online bug report #907, launcher 0.2.64, v0.7.32, Nobara 44 on KDE Wayland,
  // RTX 2060).
  TRY_WARN(SDL_SetHint(SDL_HINT_ORIENTATIONS, "LandscapeLeft LandscapeRight"), "Error setting {}: {}",
           SDL_HINT_ORIENTATIONS, SDL_GetError());
#ifdef __APPLE__
  // Unseen (hidden_mode, Brawl Online's snapshot maker), Emissary.app is no app the player sees: no Dock icon, menu bar
  // or Cmd-Tab entry, and it never takes the focus. SDL leaves the activation policy alone with this hint; the app's
  // bundle still makes it a regular one, so it is made an accessory as soon as SDL has made NSApp (it was a regular
  // one for ~60 ms: Brawl Online's launcher gives its maker's copy of the app an Info.plist with LSUIElement).
  if (hidden_mode()) {
    TRY_WARN(SDL_SetHint(SDL_HINT_MAC_BACKGROUND_APP, "1"), "Error setting {}: {}", SDL_HINT_MAC_BACKGROUND_APP,
        SDL_GetError());
  }
#endif
  TRY(SDL_InitSubSystem(SDL_INIT_EVENTS | SDL_INIT_VIDEO), "Error initializing SDL: {}", SDL_GetError());
#if defined(__APPLE__) && !TARGET_OS_IPHONE
  if (hidden_mode()) {
    mac_background_app();
  }
#endif

#if !defined(_WIN32) && !defined(__APPLE__)
  TRY_WARN(SDL_SetHint(SDL_HINT_VIDEO_X11_NET_WM_BYPASS_COMPOSITOR, "0"), "Error setting {}: {}",
      SDL_HINT_VIDEO_X11_NET_WM_BYPASS_COMPOSITOR, SDL_GetError());
#endif
#if defined(_WIN32) || (defined(__linux__) && !defined(__ANDROID__))
  // Display EXCLUSIVE stays up when another window takes the focus, as BORDERLESS does. SDL's "auto" minimizes an
  // exclusive window on focus loss.
  // Windows: any program that took the focus for a moment threw the game off the screen ("my game is randomly alt
  // tabbing", a player on Discord, 2026-12-25), as did a click on another screen (Brawl Online bug report #760).
  // Linux: minimizing puts the desktop's mode back: on X11 that is an XRandR mode switch at every focus change (click
  // on the launcher on the other screen, and again back on the game), and on NVIDIA each one stalled the whole X server
  // for about 2 s: mouse frozen, the launcher stuttering, the game's presents blocked 2 s (Brawl Online bug report
  // #885, Ubuntu 24.04 with i3 on X11, RTX A5000 Laptop on driver 580, two screens, Exclusive at the desktop's
  // 2560x1440 120 Hz). Wayland only emulates mode switches, where this was already off.
  TRY_WARN(SDL_SetHint(SDL_HINT_VIDEO_MINIMIZE_ON_FOCUS_LOSS, "0"), "Error setting {}: {}",
      SDL_HINT_VIDEO_MINIMIZE_ON_FOCUS_LOSS, SDL_GetError());
#endif
  TRY_WARN(SDL_SetHint(SDL_HINT_SCREENSAVER_INHIBIT_ACTIVITY_NAME, g_config.appName), "Error setting {}: {}",
      SDL_HINT_SCREENSAVER_INHIBIT_ACTIVITY_NAME, SDL_GetError());
  TRY_WARN(SDL_SetHint(SDL_HINT_JOYSTICK_HIDAPI_GAMECUBE_RUMBLE_BRAKE, "1"), "Error setting {}: {}",
      SDL_HINT_JOYSTICK_HIDAPI_GAMECUBE_RUMBLE_BRAKE, SDL_GetError());

  TRY(SDL_DisableScreenSaver(), "Error disabling screensaver: {}", SDL_GetError());
  if (g_config.allowJoystickBackgroundEvents) {
    TRY_WARN(SDL_SetHint(SDL_HINT_JOYSTICK_ALLOW_BACKGROUND_EVENTS, "1"), "Error setting {}: {}",
        SDL_HINT_JOYSTICK_ALLOW_BACKGROUND_EVENTS, SDL_GetError());
  }

  return true;
}

bool initialize_event_watch() {
  TRY(SDL_AddEventWatch(lifecycle_event_watch, nullptr), "Error adding SDL event watch: {}", SDL_GetError());
  return true;
}

void shutdown() {
  SDL_RemoveEventWatch(lifecycle_event_watch, nullptr);
  destroy_window();
  TRY_WARN(SDL_EnableScreenSaver(), "Error enabling screensaver: {}", SDL_GetError());
  SDL_Quit();
}

AuroraWindowSize get_window_size() {
  int width = 0;
  int height = 0;
  int native_fb_w = 0;
  int native_fb_h = 0;
  ASSERT(SDL_GetWindowSize(g_window, &width, &height), "Failed to get window size: {}", SDL_GetError());
  ASSERT(SDL_GetWindowSizeInPixels(g_window, &native_fb_w, &native_fb_h), "Failed to get window size in pixels: {}",
         SDL_GetError());

  int fb_w = native_fb_w;
  int fb_h = native_fb_h;
  const auto [baseW, baseH] = vi::configured_fb_size();
  // A line target (VISetFrameBufferLines) sizes the picture the game shows: its visible EFB lines
  // become exactly that many rows (the EFB workspace below them scales along), and with 16:9 or
  // the surface's aspect the width is the line count times that aspect, so the pixels are square.
  const uint32_t visibleH = vi::visible_fb_size().y;
  const bool lineTarget = g_frameBufferLines > 0.f && baseH > 0 && visibleH > 0;
  const float frameBufferScale =
      lineTarget ? g_frameBufferLines / static_cast<float>(visibleH) : g_frameBufferScale;
  const auto lineTargetSize = [&](float aspect) {
    return std::pair{
        std::max(1, static_cast<int>(std::lround(g_frameBufferLines *
                                                 render_size_limits::clamp_dynamic_aspect(aspect)))),
        std::max(1, static_cast<int>(std::lround(static_cast<float>(baseH) * frameBufferScale))),
    };
  };
  const float fixedAspect = g_fixedAspect.load(std::memory_order_acquire);
  if (fixedAspect > 0.f && native_fb_w > 0 && native_fb_h > 0) {
    if (lineTarget) {
      std::tie(fb_w, fb_h) = lineTargetSize(fixedAspect);
    } else if (frameBufferScale > 0.f && baseW > 0 && baseH > 0) {
      const auto [scaledW, scaledH] =
          scale_frame_buffer_to_aspect(static_cast<int>(baseW), static_cast<int>(baseH),
                                       frameBufferScale, fixedAspect);
      fb_w = scaledW;
      fb_h = scaledH;
    } else {
      fb_w = std::min(native_fb_w,
                      std::max(1, static_cast<int>(std::lround(native_fb_h * fixedAspect))));
      fb_h = std::min(native_fb_h,
                      std::max(1, static_cast<int>(std::lround(native_fb_w / fixedAspect))));
    }
  } else if (g_frameBufferAspectFit && baseW > 0 && baseH > 0) {
    float renderScale = frameBufferScale > 0.f ? frameBufferScale : 1.f;
    if (frameBufferScale <= 0.f) {
      renderScale = std::min(static_cast<float>(native_fb_w) / static_cast<float>(baseW),
                             static_cast<float>(native_fb_h) / static_cast<float>(baseH));
      if (renderScale < 1.f) {
        renderScale = 1.f;
      }
    }
    fb_w = std::max(1, static_cast<int>(std::lround(static_cast<float>(baseW) * renderScale)));
    fb_h = std::max(1, static_cast<int>(std::lround(static_cast<float>(baseH) * renderScale)));
  } else if (lineTarget && native_fb_w > 0 && native_fb_h > 0) {
    std::tie(fb_w, fb_h) =
        lineTargetSize(static_cast<float>(native_fb_w) / static_cast<float>(native_fb_h));
  } else if (frameBufferScale > 0.f && baseW > 0 && baseH > 0) {
    const auto [scaledW, scaledH] =
        scale_frame_buffer_to_aspect(static_cast<int>(baseW), static_cast<int>(baseH), frameBufferScale,
                                     static_cast<float>(fb_w) / static_cast<float>(fb_h));
    fb_w = scaledW;
    fb_h = scaledH;
  }

  float scale = SDL_GetWindowDisplayScale(g_window);
  // AURORA_TEST_SCALE_FLIP=<n> (tests): every n reads the display scale changes between its own and
  // half again as much, as when the window moves between monitors of different DPI, so the code a
  // scale change runs (ImGui's device objects recreated, imgui.cpp new_frame) runs again and again.
  static const int scaleFlip = [] {
    const char* v = std::getenv("AURORA_TEST_SCALE_FLIP");
    return v != nullptr ? std::atoi(v) : 0;
  }();
  if (scaleFlip > 0) {
    static std::atomic<uint64_t> reads{0};
    if ((reads.fetch_add(1, std::memory_order_relaxed) / static_cast<uint64_t>(scaleFlip)) % 2 == 1) {
      scale *= 1.5f;
    }
  }
  return {
      .width = static_cast<uint32_t>(width),
      .height = static_cast<uint32_t>(height),
      .fb_width = static_cast<uint32_t>(fb_w),
      .fb_height = static_cast<uint32_t>(fb_h),
      .native_fb_width = static_cast<uint32_t>(native_fb_w),
      .native_fb_height = static_cast<uint32_t>(native_fb_h),
      .scale = scale,
  };
}

SDL_Window* get_sdl_window() { return g_window; }

SDL_Renderer* get_sdl_renderer() { return g_renderer; }

bool is_paused() noexcept {
  if (!is_presentable()) {
    return true;
  }
  if (hidden_mode()) {
    return false;
  }
  const auto flags = SDL_GetWindowFlags(g_window);
  if ((flags & SDL_WINDOW_HIDDEN) != 0u) {
    return true;
  }
  // Wait until the window has received focus before respecting pauseOnFocusLost
  if (!g_gotFocus) {
    g_gotFocus = (flags & SDL_WINDOW_INPUT_FOCUS) != 0u;
    return false;
  }
  return g_config.pauseOnFocusLost && ((flags & SDL_WINDOW_INPUT_FOCUS) == 0u || (flags & SDL_WINDOW_MINIMIZED) != 0u);
}

bool is_presentable() noexcept {
  return g_window != nullptr && !g_backgrounded.load(std::memory_order_acquire) &&
         g_surfaceReady.load(std::memory_order_acquire);
}

void pump_events() noexcept {
  // Window changes arrive through SDL events. SyncWindow waits for window-manager
  // operations to finish and can sleep even when called on an ordinary frame.
  imgui::apply_platform_ime();
  SDL_PumpEvents();
}

bool native_resize_pending() noexcept { return g_nativeResizePending.load(std::memory_order_acquire); }

bool native_window_size_matches(uint32_t width, uint32_t height) noexcept {
  if (g_window == nullptr || width == 0 || height == 0) {
    return true;
  }
  uint32_t nativeWidth = 0;
  uint32_t nativeHeight = 0;
  if (query_native_client_size(nativeWidth, nativeHeight)) {
    return nativeWidth == width && nativeHeight == height;
  }
  const auto size = get_window_size();
  return size.native_fb_width == width && size.native_fb_height == height;
}

void set_surface_ready(bool ready) noexcept { g_surfaceReady.store(ready, std::memory_order_release); }

SurfaceLock::SurfaceLock() noexcept {
#if defined(SDL_PLATFORM_ANDROID)
  Android_LockActivityMutex();
#endif
}

SurfaceLock::~SurfaceLock() {
#if defined(SDL_PLATFORM_ANDROID)
  Android_UnlockActivityMutex();
#endif
}

bool push_custom_event(CustomEvent eventType) {
  SDL_Event event{.type = g_sdlCustomEventsStart + eventType};
  return SDL_PushEvent(&event);
}

void set_title(const char* title) {
  TRY_WARN(SDL_SetWindowTitle(g_window, title), "Failed to set window title: {}", SDL_GetError());
}

void set_fullscreen(bool fullscreen) {
  set_display_mode(fullscreen ? AURORA_DISPLAY_MODE_BORDERLESS : AURORA_DISPLAY_MODE_WINDOWED);
}

bool get_fullscreen() { return (SDL_GetWindowFlags(g_window) & SDL_WINDOW_FULLSCREEN) != 0u; }

namespace {
// The screen holding most of the window as it is placed now (SDL_GetDisplayForWindow answers a
// fullscreen window's requested screen, not where it was moved since).
SDL_DisplayID display_for_window_rect() {
  SDL_Rect rect{};
  if (!SDL_GetWindowPosition(g_window, &rect.x, &rect.y) || !SDL_GetWindowSize(g_window, &rect.w, &rect.h)) {
    return 0;
  }
  return SDL_GetDisplayForRect(&rect);
}
} // namespace

void set_display_mode(AuroraDisplayMode mode) {
#if defined(__APPLE__) && TARGET_OS_IPHONE
  // SDL's window/fullscreen-mode calls below touch UIKit (UIWindow/UIView) directly, which iOS requires happen on
  // the main thread - true in both builds that reach here: the standalone WiiCompiled.app (where this already runs
  // on the main thread, since SDL itself owns UIApplicationMain there) and the embedded build (where
  // EmissaryBridge_Start runs the whole engine, this included, on its own detached background thread, including
  // calls from HandleEvents' F11 toggle at runtime, not just startup). Hop to the main thread only when not
  // already on it - dispatch_sync onto the thread already running deadlocks.
  if (!pthread_main_np()) {
    dispatch_sync_f(dispatch_get_main_queue(), &mode, [](void* raw_mode) {
      set_display_mode(*static_cast<AuroraDisplayMode*>(raw_mode));
    });
    return;
  }
#endif
  if (g_window == nullptr) {
    return;
  }
  if (mode < AURORA_DISPLAY_MODE_WINDOWED || mode > AURORA_DISPLAY_MODE_EXCLUSIVE) {
    Log.warn("Ignoring invalid display mode {}", static_cast<int>(mode));
    return;
  }
  const AuroraDisplayMode currentMode = g_displayMode.load(std::memory_order_acquire);
  // Exclusive mode is re-applied even when already active: the desired refresh
  // rate tracks the frame interpolation target, which can change at runtime.
  if (mode == currentMode && mode != AURORA_DISPLAY_MODE_EXCLUSIVE) {
    return;
  }

  bool success = true;
  if (mode == AURORA_DISPLAY_MODE_WINDOWED) {
    // The screen the fullscreen window covers now. Win+Shift+Arrow moves a fullscreen window to
    // another screen, but SDL gives the window back its place from before it went fullscreen, on
    // the old screen: the game left the TV it had been moved to, and the next toggle filled the old
    // screen again. The window stays on the screen it was on instead.
    const SDL_DisplayID fullscreenDisplay = get_fullscreen() ? display_for_window_rect() : 0;
    success = SDL_SetWindowFullscreen(g_window, false);
    if (success) {
      success = SDL_SetWindowFullscreenMode(g_window, nullptr);
    }
    if (success && fullscreenDisplay != 0) {
      SDL_SyncWindow(g_window);
      if (display_for_window_rect() != fullscreenDisplay) {
        Log.info("Back to a window on the screen it was fullscreen on");
        TRY_WARN(SDL_SetWindowPosition(g_window, SDL_WINDOWPOS_CENTERED_DISPLAY(fullscreenDisplay),
                                       SDL_WINDOWPOS_CENTERED_DISPLAY(fullscreenDisplay)),
                 "Failed to move the window: {}", SDL_GetError());
      }
    }
  } else if (mode == AURORA_DISPLAY_MODE_BORDERLESS) {
    if (SDL_GetWindowFullscreenMode(g_window) != nullptr) {
      success = SDL_SetWindowFullscreen(g_window, false);
    }
    if (success) {
      success = SDL_SetWindowFullscreenMode(g_window, nullptr);
    }
    if (success) {
      success = SDL_SetWindowFullscreen(g_window, true);
    }
  } else {
    // The screen the window is on now. A fullscreen window moved to another screen (Win+Shift+Arrow) is still on its
    // old screen for SDL_GetDisplayForWindow, so Exclusive took the old screen's mode and the game jumped back there:
    // moved to the TV in borderless, Exclusive filled the 240 Hz monitor at 2560x1440 instead (Sarah's board, v0.7.7).
    SDL_DisplayID display = get_fullscreen() ? display_for_window_rect() : 0;
    if (display == 0) {
      display = SDL_GetDisplayForWindow(g_window);
    }
    const SDL_DisplayMode* desktop = display != 0 ? SDL_GetDesktopDisplayMode(display) : nullptr;
    const uint32_t interpolationFps = aurora_get_frame_interpolation_fps();
    const float targetHz = interpolationFps > 60 ? static_cast<float>(interpolationFps) : 60.0f;
    if (desktop == nullptr) {
      Log.warn("No exclusive fullscreen mode near {:.0f} Hz is available: {}", targetHz, SDL_GetError());
      return;
    }
    int modeCount = 0;
    SDL_DisplayMode** modes = SDL_GetFullscreenDisplayModes(display, &modeCount);
    const SDL_DisplayMode closest = pick_exclusive_mode(modes, modeCount, *desktop, targetHz);
    SDL_free(modes);
#if defined(__linux__) && !defined(__ANDROID__)
    // Linux: the desktop's own mode is taken as the desktop's fullscreen (no mode of the window's own), so SDL makes
    // no mode switch for it. The picture is the same; the switch is not free on X11: an XRandR mode set that stalls
    // the whole X server on NVIDIA (bug report #885), and with i3 SDL's switch timed out ("no window becoming
    // fullscreen; reverting"). X11 has no exclusive scanout to win from it either.
    const bool desktopMode = is_desktop_mode(closest, *desktop);
#else
    constexpr bool desktopMode = false;
#endif
    // Unchanged only while it is fullscreen on that same screen: move_to_display leaves fullscreen and asks for
    // Exclusive again on the other screen, whose mode can be the same size and refresh.
    const SDL_DisplayMode* active = SDL_GetWindowFullscreenMode(g_window);
    if (mode == currentMode && get_fullscreen() &&
        (desktopMode ? active == nullptr
                     : active != nullptr && active->displayID == closest.displayID && active->w == closest.w &&
                           active->h == closest.h && active->refresh_rate == closest.refresh_rate)) {
      return;
    }
    if (get_fullscreen() && mode != currentMode && !desktopMode) {
      success = SDL_SetWindowFullscreen(g_window, false);
    }
    if (success) {
      success = SDL_SetWindowFullscreenMode(g_window, desktopMode ? nullptr : &closest);
    }
    if (success) {
      success = SDL_SetWindowFullscreen(g_window, true);
    }
    if (success) {
      Log.info("Exclusive fullscreen requested at {}x{} {:.3f} Hz (desktop {:.3f} Hz){}", closest.w, closest.h,
               closest.refresh_rate, desktop->refresh_rate,
               desktopMode ? ": the desktop's mode, kept without a mode switch" : "");
    }
  }

  if (!success) {
    Log.warn("Failed to change display mode: {}", SDL_GetError());
    return;
  }
  g_displayMode.store(mode, std::memory_order_release);
  if (mode != AURORA_DISPLAY_MODE_EXCLUSIVE) {
    Log.info("Display mode: {}", mode == AURORA_DISPLAY_MODE_WINDOWED ? "window" : "borderless fullscreen");
  }
  g_nativeResizePending.store(true, std::memory_order_release);
  TRY_WARN(push_custom_event(CustomEvent::FutureResize), "Failed to queue fullscreen resize event: {}",
           SDL_GetError());
}

AuroraDisplayMode get_display_mode() { return g_displayMode.load(std::memory_order_acquire); }

namespace {
std::vector<SDL_DisplayID> connected_displays() {
  int count = 0;
  SDL_DisplayID* ids = SDL_GetDisplays(&count);
  std::vector<SDL_DisplayID> out;
  if (ids != nullptr) {
    out.assign(ids, ids + std::max(count, 0));
    SDL_free(ids);
  }
  return out;
}

// The screen the game is on now: for a fullscreen window moved by hand, where it is, not the screen it was put on.
SDL_DisplayID current_display() {
  if (g_window == nullptr) {
    return 0;
  }
  const SDL_DisplayID display = display_for_window_rect();
  return display != 0 ? display : SDL_GetDisplayForWindow(g_window);
}
} // namespace

int get_display_count() { return g_window != nullptr ? static_cast<int>(connected_displays().size()) : 0; }

int get_window_display() {
  const SDL_DisplayID display = current_display();
  const auto ids = connected_displays();
  const auto it = std::find(ids.begin(), ids.end(), display);
  return display != 0 && it != ids.end() ? static_cast<int>(it - ids.begin()) : -1;
}

const char* get_display_name(int index) {
  const auto ids = connected_displays();
  if (index < 0 || index >= static_cast<int>(ids.size())) {
    return "";
  }
  const char* name = SDL_GetDisplayName(ids[static_cast<size_t>(index)]);
  return name != nullptr ? name : "";
}

bool window_focused() {
  return g_window != nullptr && (SDL_GetWindowFlags(g_window) & SDL_WINDOW_INPUT_FOCUS) != 0u;
}

float get_display_scale() {
  const float scale = g_window != nullptr ? SDL_GetWindowDisplayScale(g_window) : 0.f;
  return scale > 0.f ? scale : 1.f;
}

void place_window(int32_t x, int32_t y, uint32_t w, uint32_t h, bool borderless, bool raise) {
  if (g_window == nullptr || w == 0 || h == 0) {
    return;
  }
  if (get_fullscreen()) {
    set_display_mode(AURORA_DISPLAY_MODE_WINDOWED);
  }
  TRY_WARN(SDL_SetWindowBordered(g_window, !borderless), "Failed to set the window's frame: {}", SDL_GetError());
  // A frameless window (a Multiview cell) can be smaller than the 640x480 a player's window keeps.
  SDL_SetWindowMinimumSize(g_window, borderless ? 0 : 640, borderless ? 0 : 480);
#if defined(_WIN32)
  const auto props = SDL_GetWindowProperties(g_window);
  auto* hwnd = static_cast<HWND>(SDL_GetPointerProperty(props, SDL_PROP_WINDOW_WIN32_HWND_POINTER, nullptr));
  if (hwnd != nullptr) {
    // The client area at the rectangle: the window is larger by its frame as it is now. (Not from the style: SDL
    // keeps WS_CAPTION on a borderless window and hides the frame itself.)
    RECT outer{};
    RECT inner{};
    POINT origin{0, 0};
    GetWindowRect(hwnd, &outer);
    GetClientRect(hwnd, &inner);
    ClientToScreen(hwnd, &origin);
    const LONG left = origin.x - outer.left;
    const LONG top = origin.y - outer.top;
    const LONG right = outer.right - (origin.x + inner.right);
    const LONG bottom = outer.bottom - (origin.y + inner.bottom);
    SetWindowPos(hwnd, raise ? HWND_TOP : nullptr, x - left, y - top, static_cast<int>(w) + left + right,
                 static_cast<int>(h) + top + bottom, SWP_NOACTIVATE | (raise ? 0 : SWP_NOZORDER));
    return;
  }
#endif
  TRY_WARN(SDL_SetWindowPosition(g_window, x, y), "Failed to move the window: {}", SDL_GetError());
  TRY_WARN(SDL_SetWindowSize(g_window, static_cast<int>(w), static_cast<int>(h)), "Failed to size the window: {}",
           SDL_GetError());
  if (raise) {
    SDL_SetHint(SDL_HINT_WINDOW_ACTIVATE_WHEN_RAISED, "0");
    SDL_RaiseWindow(g_window);
  }
}

void move_to_display(int index) {
  const auto ids = connected_displays();
  if (g_window == nullptr || index < 0 || index >= static_cast<int>(ids.size())) {
    return;
  }
  const SDL_DisplayID target = ids[static_cast<size_t>(index)];
  if (target == current_display()) {
    return;
  }
  const AuroraDisplayMode mode = get_display_mode();
  const char* name = SDL_GetDisplayName(target);
  Log.info("Moving the game to screen {} ({})", index + 1, name != nullptr ? name : "");
  // A fullscreen window goes back to a window, is centred on the other screen, and goes fullscreen again there: the
  // window's own place is then on that screen too, so going to a window later stays there.
  if (get_fullscreen()) {
    if (!SDL_SetWindowFullscreen(g_window, false)) {
      Log.warn("Failed to leave fullscreen to change screens: {}", SDL_GetError());
      return;
    }
    SDL_SyncWindow(g_window);
  }
  TRY_WARN(SDL_SetWindowPosition(g_window, SDL_WINDOWPOS_CENTERED_DISPLAY(target), SDL_WINDOWPOS_CENTERED_DISPLAY(target)),
           "Failed to move the window: {}", SDL_GetError());
  SDL_SyncWindow(g_window);
  if (mode == AURORA_DISPLAY_MODE_BORDERLESS) {
    bool success = SDL_SetWindowFullscreenMode(g_window, nullptr);
    if (success) {
      success = SDL_SetWindowFullscreen(g_window, true);
    }
    if (!success) {
      Log.warn("Failed to go fullscreen on the other screen: {}", SDL_GetError());
    }
  } else if (mode == AURORA_DISPLAY_MODE_EXCLUSIVE) {
    set_display_mode(AURORA_DISPLAY_MODE_EXCLUSIVE);
  }
  update_display_refresh();
  g_nativeResizePending.store(true, std::memory_order_release);
  TRY_WARN(push_custom_event(CustomEvent::FutureResize), "Failed to queue the resize after a screen change: {}",
           SDL_GetError());
}

bool window_place_on_current_display(bool hasPosition, int32_t x, int32_t y, uint32_t w, uint32_t h, int32_t* outX,
                                     int32_t* outY) {
  const SDL_DisplayID display = current_display();
  if (display == 0 || w == 0 || h == 0 || outX == nullptr || outY == nullptr) {
    return false;
  }
  // The screen SDL opens the window on at the next start: the one nearest its centre, or the main one when it has no
  // place yet (it is then centred there).
  SDL_DisplayID placed = SDL_GetPrimaryDisplay();
  if (hasPosition) {
    const SDL_Rect rect{x, y, static_cast<int>(w), static_cast<int>(h)};
    placed = SDL_GetDisplayForRect(&rect);
  }
  if (placed == display) {
    return false;
  }
  SDL_Rect bounds{};
  if (!SDL_GetDisplayUsableBounds(display, &bounds) || bounds.w <= 0 || bounds.h <= 0) {
    if (!SDL_GetDisplayBounds(display, &bounds)) {
      return false;
    }
  }
  *outX = bounds.x + std::max(0, (bounds.w - static_cast<int>(w)) / 2);
  *outY = bounds.y + std::max(0, (bounds.h - static_cast<int>(h)) / 2);
  return true;
}

void set_window_size(uint32_t width, uint32_t height) {
  TRY_WARN(SDL_RestoreWindow(g_window), "Failed to un-maximize window: {}", SDL_GetError());
  TRY_WARN(SDL_SetWindowSize(g_window, width, height), "Failed to set window size: {}", SDL_GetError());
}

void set_window_position(uint32_t x, uint32_t y) {
  TRY_WARN(SDL_SetWindowPosition(g_window, x, y), "Failed to set window position: {}", SDL_GetError());
}

void center_window() {
  TRY_WARN(SDL_SetWindowPosition(g_window, SDL_WINDOWPOS_CENTERED, SDL_WINDOWPOS_CENTERED),
           "Failed to center window: {}", SDL_GetError());
}

void sync_frame_buffer_size() noexcept {
  if (g_window != nullptr) {
    resize_swapchain();
  }
}

static void push_future_resize_event() {
  TRY_WARN(push_custom_event(CustomEvent::FutureResize), "Failed to push SDL event for future resize: {}",
           SDL_GetError());
}

void request_frame_buffer_resize() {
  if (g_window != nullptr) {
    // Publish the request before waking the SDL loop: the render worker consumes it at an ordered
    // frame boundary, and the main thread must never recreate WebGPU targets mid-frame.
    g_nativeResizePending.store(true, std::memory_order_release);
    push_future_resize_event();
  }
}

void set_frame_buffer_scale(float scale) {
  if (scale < 0.f) {
    scale = 0.f;
  }
  if (g_frameBufferScale == scale) {
    return;
  }
  g_frameBufferScale = scale;
  request_frame_buffer_resize();
}

void set_frame_buffer_lines(float lines) {
  if (!std::isfinite(lines) || lines < 0.f) {
    lines = 0.f;
  }
  if (g_frameBufferLines == lines) {
    return;
  }
  g_frameBufferLines = lines;
  request_frame_buffer_resize();
}

bool frame_buffer_line_target() noexcept { return g_frameBufferLines > 0.f; }

void set_frame_buffer_aspect_fit(bool fit) {
  if (g_frameBufferAspectFit == fit) {
    return;
  }

  g_frameBufferAspectFit = fit;
  request_frame_buffer_resize();
}

void set_fixed_aspect(float aspect) {
  if (g_fixedAspect.load(std::memory_order_relaxed) == aspect) {
    return;
  }
  g_fixedAspect.store(aspect, std::memory_order_release);
  request_frame_buffer_resize();
}

void set_present_surface_fill(bool fill) {
  g_presentSurfaceFill = fill;
}

void lock_present_aspect_ratio(int width, int height) {
  if (width <= 0 || height <= 0) {
    unlock_present_aspect_ratio();
    return;
  }
  if (g_presentAspectWidth == width && g_presentAspectHeight == height) {
    return;
  }
  g_presentAspectWidth = width;
  g_presentAspectHeight = height;
}

void unlock_present_aspect_ratio() {
  g_presentAspectWidth = 0;
  g_presentAspectHeight = 0;
}

bool get_present_aspect_ratio(float& aspect) noexcept {
  if (const float fixed = g_fixedAspect.load(std::memory_order_acquire); fixed > 0.f) {
    aspect = fixed;
    return true;
  }
  if (g_presentSurfaceFill && g_window != nullptr) {
    // Queried once per presentation snapshot; use the cached native client size
    // instead of re-entering SDL for a value the window procedure already knows.
    uint32_t nativeWidth = 0;
    uint32_t nativeHeight = 0;
    if (query_native_client_size(nativeWidth, nativeHeight) && nativeWidth > 0 && nativeHeight > 0) {
      aspect = static_cast<float>(nativeWidth) / static_cast<float>(nativeHeight);
      return true;
    }
    int width = 0;
    int height = 0;
    if (SDL_GetWindowSizeInPixels(g_window, &width, &height) && width > 0 && height > 0) {
      aspect = static_cast<float>(width) / static_cast<float>(height);
      return true;
    }
  }
  if (g_presentAspectWidth <= 0 || g_presentAspectHeight <= 0) {
    aspect = 0.f;
    return false;
  }
  aspect = (static_cast<float>(g_presentAspectWidth) / static_cast<float>(g_presentAspectHeight)) *
           vi::present_aspect_correction();
  return aspect > 0.f;
}

void set_background_input(bool value) { SDL_SetHint(SDL_HINT_JOYSTICK_ALLOW_BACKGROUND_EVENTS, value ? "1" : "0"); }

} // namespace aurora::window

#if defined(SDL_PLATFORM_ANDROID)
extern "C" JNIEXPORT void JNICALL Java_org_libsdl_app_SDLSurface_auroraNativeSetSurfaceReady(JNIEnv*, jclass,
                                                                                             jboolean ready) {
  aurora::window::set_surface_ready(ready == JNI_TRUE);
}
#endif
