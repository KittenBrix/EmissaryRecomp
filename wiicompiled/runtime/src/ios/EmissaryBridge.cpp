#include "EmissaryBridge.h"

#if defined(__APPLE__)
#include <TargetConditionals.h>
#endif

#if defined(__APPLE__) && TARGET_OS_IPHONE && defined(MKW_IOS_EMBEDDED)

#include <atomic>
#include <thread>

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

#endif  // __APPLE__ && TARGET_OS_IPHONE && MKW_IOS_EMBEDDED
