#pragma once

#include "settings_overlay.h"
#include "runtime_config.h"
#include "display_settings.h"
#include "brawl_online_core.h"

#include <aurora/aurora.h>
#include <aurora/event.h>
#include <dolphin/gx/GXAurora.h>

#include <cstdio>
#include <cstdlib>
#include <atomic>
#include <memory>
#include <chrono>
#include <thread>

#if defined(_WIN32)
#include <windows.h>
#endif

namespace WindowPlacementPersistence {
inline bool sizeDirty = false;
inline bool positionDirty = false;
inline uint32_t width = 0;
inline uint32_t height = 0;
inline int32_t x = 0;
inline int32_t y = 0;
inline bool positionKnown = false;  // x, y came from a window moved this run
inline std::chrono::steady_clock::time_point changedAt{};

inline void Flush(bool force = false) {
    if (!sizeDirty && !positionDirty) {
        return;
    }
    constexpr auto kSaveDelay = std::chrono::milliseconds(300);
    if (!force && std::chrono::steady_clock::now() - changedAt < kSaveDelay) {
        return;
    }
    if (sizeDirty && width != 0 && height != 0) {
        RuntimeConfigFile::SetWindowSize(width, height);
    }
    if (positionDirty) {
        RuntimeConfigFile::SetWindowPosition(x, y);
    }
    sizeDirty = false;
    positionDirty = false;
}

// A fullscreen game on another screen than its window's saved place (moved there by hand, Win+Shift+Arrow, or with
// the options menu's Monitor row): the saved place moves to the middle of that screen, so the next start opens on it
// (bug #637). Its place stays as it was while it is on the same screen.
inline void FollowFullscreenScreen() {
    if (aurora_get_display_mode() == AURORA_DISPLAY_MODE_WINDOWED) {
        return;
    }
    int32_t placeX = x, placeY = y;
    bool hasPlace = positionKnown;
    if (!hasPlace) {
        hasPlace = RuntimeConfigFile::WindowPosition(placeX, placeY);
    }
    const uint32_t placeW = width != 0 ? width : RuntimeConfigFile::WindowWidth(854);
    const uint32_t placeH = height != 0 ? height : RuntimeConfigFile::WindowHeight(480);
    int32_t newX = 0, newY = 0;
    if (!aurora_window_place_on_current_display(hasPlace, placeX, placeY, placeW, placeH, &newX, &newY)) {
        return;
    }
    x = newX;
    y = newY;
    positionKnown = true;
    positionDirty = true;
    changedAt = std::chrono::steady_clock::now();
}
} // namespace WindowPlacementPersistence

// The close event can be consumed while execution is inside a guest fiber
// (for example, OSSleepThread).  Running normal C++/CRT shutdown from that
// fiber re-enters runtime teardown and can fault while the fiber machinery is
// still active.  A window close is an intentional successful exit, so end the
// process directly and do not run the crash/atexit paths.
namespace SdCard { void Shutdown(); }  // hle/storage/sd_card.h

// Brawl Online's core, if on, stops first as Dolphin's does when its window closes (Core::Stop,
// then the app's Online::Client::Shutdown): a Ranked set left at once ("the game is closing"), the
// replay finished, Rooms' connection closed, game-status.json removed. On a thread of its own (this
// may be a guest fiber); the window closes anyway after 4 s.
inline void StopBrawlOnlineForWindowClose() noexcept {
    if (!BrawlOnlineCore::Enabled()) {
        return;
    }
    // This close's own: the iOS app runs one game after another in its process, and a flag kept from the first close
    // had every later one go on before its core had stopped.
    const auto done = std::make_shared<std::atomic<bool>>(false);
    std::fputs("[brawl-online] the window closes: the core stops first\n", stderr);
    std::thread([done] {
        BrawlOnlineCore::Shutdown();
        *done = true;
    }).detach();
    const auto until = std::chrono::steady_clock::now() + std::chrono::seconds(4);
    while (!*done && std::chrono::steady_clock::now() < until) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    if (!*done) {
        std::fputs("[brawl-online] the core's stop took over 4 s: closing anyway\n", stderr);
    }
}

// The exit code when the game closes because the graphics device was lost for good (aurora_closing_for_lost_device):
// the Brawl Online launcher tells the player why (its handle_dolphin_exit_code.ts, 0x4c).
constexpr int kExitGraphicsDeviceLost = 0x4c;

// The exit code when no graphics API the game draws with (Vulkan or Direct3D 12 on Windows) starts at all: a GPU or
// driver without either, such as Intel's first HD Graphics (2010, Direct3D 10.1 and OpenGL 2.1 only; Brawl Online bug
// report #449). The launcher tells the player (its handle_dolphin_exit_code.ts, 0x4d); it is not a crash.
constexpr int kExitNoGraphicsApi = 0x4d;

#if defined(MKW_IOS_EMBEDDED)
extern "C" [[noreturn]] void EmissaryBridge_EndSession(int exitCode);
#endif

// What a run's end leaves done, however it ended: the core stopped, the controllers let go, the SD card's writes
// back in UserData/SD. Also the iOS app's session that ended by itself (EmissaryBridge.cpp), where no atexit runs.
inline void FinishRunForClose() noexcept {
    // Closed before the first picture (by the player, or the launcher's Stop) is not a Vulkan start that crashed:
    // the mark goes, or the next start pins Automatic to Direct3D 12 (bug reports #791/#793).
    aurora_forget_vulkan_start();
    StopBrawlOnlineForWindowClose();
    settings_overlay::ReleaseControllers();
    WindowPlacementPersistence::Flush(true);
    // What the game saved on the SD card (a mod's settings, replays) goes back into UserData/SD: the atexit handler
    // that does it never runs on this path.
    SdCard::Shutdown();
}

[[noreturn]] inline void ExitForAuroraWindowClose() noexcept {
    const int exitCode = aurora_closing_for_lost_device() ? kExitGraphicsDeviceLost : EXIT_SUCCESS;
    FinishRunForClose();
    // Last, as it can take a few seconds: shaders built since the last save, so the next start has them.
    aurora_save_pipeline_cache();
#if defined(_WIN32)
    // Not ExitProcess: the engine is a DLL, and ExitProcess runs its static destructors after
    // the other threads are gone; a still-joinable std::thread then calls std::terminate and the fatal popup hangs
    // the close (issue #38).
    std::fflush(nullptr);
    ::TerminateProcess(::GetCurrentProcess(), static_cast<UINT>(exitCode));
    std::_Exit(exitCode);
#elif defined(MKW_IOS_EMBEDDED)
    // The engine shares the launcher's process: ending it would close the app. The host takes over (EmissaryBridge.cpp).
    EmissaryBridge_EndSession(exitCode);
#else
    std::_Exit(exitCode);
#endif
}

// Brawl's own shutdown on a close (hle/os/os_reset.cpp), as Dolphin's Stop presses the Wii's power button: the game
// writes its save (name tags, rules, records), and its next step (gfApplication::reset, on its way to OSShutdownSystem)
// closes the window (ExitForAuroraWindowClose). Begin: true when the game was asked (the close waits for it; after 8 s, or at a second
// close, it closes anyway); false when it closes at once: asked already, a match's session or a replay on (Dolphin
// closes those at once too), or the game not where its shutdown runs (still booting).
namespace GameShutdown {
bool Begin() noexcept;
}

// The window's close, the options menu's Quit and the exit prompt's Exit.
inline void RequestWindowClose() noexcept {
    if (GameShutdown::Begin()) {
        return;
    }
    ExitForAuroraWindowClose();
}

// Update cached Aurora window/framebuffer dimensions based on pending events.
inline void ProcessAuroraEvents(const AuroraEvent* events) {
    if (!events) {
        return;
    }

    for (const AuroraEvent* event = events; event->type != AURORA_NONE; ++event) {
        switch (event->type) {
        case AURORA_WINDOW_MOVED:
            if (aurora_get_display_mode() == AURORA_DISPLAY_MODE_WINDOWED) {
                WindowPlacementPersistence::x = event->windowPos.x;
                WindowPlacementPersistence::y = event->windowPos.y;
                WindowPlacementPersistence::positionKnown = true;
                WindowPlacementPersistence::positionDirty = true;
                WindowPlacementPersistence::changedAt = std::chrono::steady_clock::now();
            } else {
                WindowPlacementPersistence::FollowFullscreenScreen();
            }
            break;
        case AURORA_WINDOW_RESIZED:
            if (aurora_get_display_mode() == AURORA_DISPLAY_MODE_WINDOWED &&
                event->windowSize.width != 0 && event->windowSize.height != 0) {
                WindowPlacementPersistence::width = event->windowSize.width;
                WindowPlacementPersistence::height = event->windowSize.height;
                WindowPlacementPersistence::sizeDirty = true;
                WindowPlacementPersistence::changedAt = std::chrono::steady_clock::now();
            }
            break;
        case AURORA_EXIT:
            RequestWindowClose();
            break;
        default:
            break;
        }
    }

    WindowPlacementPersistence::Flush();

    settings_overlay::HandleEvents(events);
}

inline bool BeginAuroraFrame() {
    if (!aurora_begin_frame()) {
        return false;
    }
    // Apply only after begin_frame: changing viewport policy during event dispatch
    // can deadlock the asynchronous frame worker. Re-read every frame because the
    // OS can resize a window without delivering a resize event.
    uint32_t surfaceWidth = 0;
    uint32_t surfaceHeight = 0;
    AuroraGetSurfaceSize(&surfaceWidth, &surfaceHeight);
    DisplaySettings::OnFrameBoundary(surfaceWidth, surfaceHeight);
    return true;
}

// Poll Aurora events and update cached window/framebuffer dimensions.
inline void UpdateAuroraAndProcessEvents() {
    ProcessAuroraEvents(aurora_update());
}
