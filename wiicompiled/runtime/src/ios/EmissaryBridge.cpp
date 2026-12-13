#include "EmissaryBridge.h"

#if defined(__APPLE__)
#include <TargetConditionals.h>
#endif

#if defined(__APPLE__) && TARGET_OS_IPHONE && defined(MKW_IOS_EMBEDDED)

#include <SDL3/SDL.h>

#include <atomic>
#include <thread>

#include "touch_pad.h"

// main.cpp (only compiled in under MKW_IOS_EMBEDDED, see the #elif branch beside the standalone iOS main()).
extern "C" int EmissaryBridge_Run(int argc, char** argv);
// aurora-main/lib/window.cpp (iOS-only, always compiled in - a no-op setter when never called).
extern "C" void Aurora_SetIOSHostWindowScene(void* window_scene);

namespace {
std::atomic<bool> g_running{false};
}  // namespace

bool EmissaryBridge_Start(void* window_scene, EmissaryBridge_ExitCallback on_exit) {
    bool expected = false;
    if (!g_running.compare_exchange_strong(expected, true)) return false;  // already running

    Aurora_SetIOSHostWindowScene(window_scene);
    std::thread([on_exit]() {
        // argc/argv carry nothing real: config comes from env vars and launch.env
        // (ApplyIOSEmbeddedLaunchEnvironment, main.cpp), the same convention Android's SDL_main(argc, argv) call
        // already uses - GameActivity never passes real CLI args either.
        static char program_name[] = "WiiCompiled";
        char* argv[] = {program_name, nullptr};
        const int exit_code = EmissaryBridge_Run(1, argv);
        g_running.store(false);
        if (on_exit != nullptr) on_exit(exit_code);
    }).detach();
    return true;
}

bool EmissaryBridge_IsRunning(void) {
    return g_running.load();
}

void EmissaryBridge_Stop(void) {
    if (!g_running.load()) return;
    // The same path a standalone window's close button already takes (window.cpp's SDL_EVENT_QUIT case pushes
    // AURORA_EXIT) - SDL's event queue is documented thread-safe to push to from any thread, so this reaches the
    // engine's own main loop exactly as if the player had closed its window, no separate shutdown path to keep
    // in sync with that one.
    SDL_Event event{};
    event.type = SDL_EVENT_QUIT;
    SDL_PushEvent(&event);
}

void EmissaryBridge_SetTouchEnabled(bool enabled) {
    TouchPad::SetEnabled(enabled);
}

bool EmissaryBridge_TouchSelected(void) {
    return TouchPad::IsSelected();
}

void EmissaryBridge_SetTouchPad(int buttons, int stickX, int stickY, int substickX, int substickY,
                                 int triggerLeft, int triggerRight) {
    TouchPad::SetPad(buttons, stickX, stickY, substickX, substickY, triggerLeft, triggerRight);
}

#endif  // __APPLE__ && TARGET_OS_IPHONE && MKW_IOS_EMBEDDED
