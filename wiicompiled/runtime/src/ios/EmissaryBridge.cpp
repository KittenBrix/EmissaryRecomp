#include "EmissaryBridge.h"

#if defined(__APPLE__)
#include <TargetConditionals.h>
#endif

#if defined(__APPLE__) && TARGET_OS_IPHONE && defined(MKW_IOS_EMBEDDED)

#include <SDL3/SDL.h>

#include <atomic>
#include <mach/mach.h>
#include <mach-o/dyld.h>
#include <pthread.h>
#include <cstdio>
#include <thread>

#include <chrono>
#include <dispatch/dispatch.h>

#include <aurora/aurora.h>

#include "audio_backend.h"
#include "fiber_manager.h"
#include "touch_pad.h"
#include "dvd_root.h"
#include <filesystem>

// main.cpp (only compiled in under MKW_IOS_EMBEDDED, see the #elif branch beside the standalone iOS main()).
extern "C" int EmissaryBridge_Run(int argc, char** argv);
// aurora-main/lib/window.cpp (iOS-only, always compiled in - a no-op setter when never called).
extern "C" void Aurora_SetIOSHostWindowScene(void* window_scene);

namespace {
std::atomic<bool> g_running{false};
EmissaryBridge_ExitCallback g_onExit = nullptr;
}  // namespace

extern "C" void EmissaryBridge_PrepareSession();  // main.cpp
extern "C" void EmissaryBridge_FinishRun();  // main.cpp: a window close's teardown (FinishRunForClose)
static void ResetEngineForNewSession();  // below

bool EmissaryBridge_Start(void* window_scene, EmissaryBridge_ExitCallback on_exit) {
    bool expected = false;
    if (!g_running.compare_exchange_strong(expected, true)) return false;  // already running
    // Here, on the caller's (main) thread before the session's thread: the touch controls the caller
    // shows next read the same settings, and none of the engine's threads reads them meanwhile.
    EmissaryBridge_PrepareSession();

    Aurora_SetIOSHostWindowScene(window_scene);
    g_onExit = on_exit;
    std::thread([on_exit]() {
        // argc/argv carry nothing real: config comes from env vars and launch.env
        // (ApplyIOSEmbeddedLaunchEnvironment, main.cpp), the same convention Android's SDL_main(argc, argv) call
        // already uses - GameActivity never passes real CLI args either.
        static char program_name[] = "WiiCompiled";
        char* argv[] = {program_name, nullptr};
        const int exit_code = EmissaryBridge_Run(1, argv);
        // Returned by itself (the game's main returned, or a fatal error ended it): its window is shut already
        // (RuntimeMain, on the main thread); what the next session needs reset is reset here.
        EmissaryBridge_FinishRun();
        ResetEngineForNewSession();
        g_running.store(false);
        if (on_exit != nullptr) on_exit(exit_code);
    }).detach();
    return true;
}

// The game closed (ExitForAuroraWindowClose): not the process, as a standalone build's exit is - it is the launcher's.
// The session's work is done (saves flushed, the core stopped); the audio goes quiet and this thread, the one the
// guest code runs on, stops here for good, so the host gets back its screen.
// What the engine keeps once per process: each session starts it over (a module's "initialized" flag, its tables).
extern "C" void ResetDataSections();    // generated/data_sections_init.cpp
extern "C" void DVDResetForNewSession();  // hle/storage/dvd.cpp
extern "C" void GameShutdownResetForNewSession();  // hle/os/os_reset.cpp
extern "C" void BrawlOnlineUiResetForNewSession();  // brawl_online/brawl_online_ui.cpp
extern "C" void GuestCodePatchResetForNewSession();  // guest_code_patch.cpp
extern "C" void VIResetForNewSession();   // hle/vi.cpp  // hle/storage/dvd.cpp

// What every session's end resets, whichever way it ended (EndSession; RuntimeMain returning by itself).
static void ResetEngineForNewSession() {
    // First: a close's 8 s limit still waiting (os_reset.cpp) must not end the next session.
    GameShutdownResetForNewSession();
    ResetDataSections();
    DVDResetForNewSession();
    VIResetForNewSession();
    GuestCodePatchResetForNewSession();
    BrawlOnlineUiResetForNewSession();
    Fiber::GuestFiberManager::AbandonForNewSession();
    AudioBackend::Instance().Shutdown();
}

extern "C" [[noreturn]] void EmissaryBridge_EndSession(int exit_code) {
    ResetEngineForNewSession();
    // The window and the graphics device go the way a finished run's do (RuntimeMain's end); SDL's video side is
    // the main thread's, and the next session creates them again.
    dispatch_sync_f(dispatch_get_main_queue(), nullptr, [](void*) { aurora_shutdown(); });
    g_running.store(false);
    if (g_onExit != nullptr) g_onExit(exit_code);
    for (;;) std::this_thread::sleep_for(std::chrono::hours(24));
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

int EmissaryBridge_ProbeDisc(const char* image_path) {
    if (image_path == nullptr) return 4;
    return DvdRoot::Probe(std::filesystem::path(image_path));
}

#endif  // __APPLE__ && TARGET_OS_IPHONE && MKW_IOS_EMBEDDED
