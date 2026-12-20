#include "memory.h"
#include "hle/audio/ax_dsp.h"
#include "hle_stubs.h"
#include "ppc_runtime.h"
#include "runtime_log.h"
#include "system_bridge.h"
#include "aurora_events.h"
#include "brawl_dirty_memory.h"
#include "brawl_online_core.h"
#if defined(MKW_IOS_EMBEDDED)
#include "ios/EmissaryBridge.h"
#endif

#include <cstdlib>
#include <cstdio>
#include <cstdint>
#include <string>
#include <chrono>
#include <thread>
#include <atomic>

namespace {

static std::string ReadGuestStringSafe(uint32_t addr)
{
    if (addr == 0) {
        return "";
    }
    std::string out;
    out.reserve(64);
    try {
        for (size_t i = 0; i < 512; ++i) {
            uint8_t b = Memory::Read8(addr + static_cast<uint32_t>(i));
            if (b == 0) break;
            out.push_back(static_cast<char>(b));
        }
    } catch (const Memory::AccessViolation&) {
        out = "<invalid_guest_ptr>";
    }
    return out;
}

} // namespace

// 0x801A9BA0 -> PPCHalt
extern "C" void PPCHalt_HLE()
{
    // A halt is never a clean shutdown: the guest reaches it after OSPanic or an
    // unrecoverable OS error. Report it like every other fatal path so the run
    // folder gets the same artifact set, and exit non-zero.
    RT_LOGF(RT_TAG_OS, "PPCHalt called, exiting process\n");
    std::fflush(stderr);
    RuntimeCrash::WriteCrashArtifacts("halt", "The guest executed PPCHalt.");
    SetRuntimeExitCode(EXIT_FAILURE);
    ShowRuntimeFatalPopup("the guest operating system halted the console",
                          "Super Smash Bros. Brawl executed PPCHalt, which the console only reaches after an "
                          "unrecoverable error.");
    MarkFatalErrorReported();
    std::exit(EXIT_FAILURE);
}

PPC_NATIVE_OVERRIDE_VOID(801D50A8, PPCHalt_HLE, (), ());

// 0x801AD4E0 -> OS::Panic
extern "C" void OS__Panic_801A2660_Cpu(CpuContext* ctx)
{
    const uint32_t file_ptr = ctx ? ctx->gpr[3] : 0;
    const int line = ctx ? static_cast<int>(ctx->gpr[4]) : 0;
    const uint32_t fmt_ptr = ctx ? ctx->gpr[5] : 0;

    const std::string file = ReadGuestStringSafe(file_ptr);
    const std::string fmt = ReadGuestStringSafe(fmt_ptr);

    std::fprintf(stderr, "\n\n");
    std::fprintf(stderr, "========================================\n");
    RT_LOGF(RT_TAG_OS, "OS::Panic called!\n");
    std::fprintf(stderr, "========================================\n");
    RT_LOGF(RT_TAG_OS, "Location: %s:%d\n", file.empty() ? "<null>" : file.c_str(), line);
    if (!fmt.empty()) {
        RT_LOGF(RT_TAG_OS, "Message: %s\n", fmt.c_str());
        // SPM asserts pass the failed condition (and sometimes a name) as %s arguments in r6/r7.
        if (ctx) {
            const std::string a6 = ReadGuestStringSafe(ctx->gpr[6]);
            const std::string a7 = ReadGuestStringSafe(ctx->gpr[7]);
            RT_LOGF(RT_TAG_OS, "Args: r6=\"%s\" r7=\"%s\"\n", a6.c_str(), a7.c_str());
        }
    }
    std::fprintf(stderr, "========================================\n");
    std::fflush(stderr);
    
    RT_LOGF(RT_TAG_OS, "Dumping CPU state...\n");
    std::fflush(stderr);
    
    
    RT_LOGF(RT_TAG_OS, "CPU registers:\n");
    if (ctx) {
        std::fprintf(stderr, "  PC: 0x%08X  LR: 0x%08X  CTR: 0x%08X\n", ctx->pc, ctx->lr, ctx->ctr);
        std::fprintf(stderr, "  r1: 0x%08X  r2: 0x%08X  r13: 0x%08X\n", ctx->gpr[1], ctx->gpr[2], ctx->gpr[13]);
        std::fprintf(stderr, "  r3: 0x%08X  r4: 0x%08X  r5: 0x%08X\n", ctx->gpr[3], ctx->gpr[4], ctx->gpr[5]);
    } else {
        std::fprintf(stderr, "  (CPU context is NULL)\n");
    }
    
    std::fprintf(stderr, "========================================\n");
    RT_LOGF(RT_TAG_OS, "Flushing output and exiting...\n");
    std::fflush(stderr);
    std::fflush(stdout);

    std::string details = "Super Smash Bros. Brawl reported an OS panic";
    if (!file.empty()) {
        details += " at ";
        details += file;
        details += ":";
        details += std::to_string(line);
    }
    if (!fmt.empty()) {
        details += "\n\n";
        details += fmt;
    }
    RuntimeCrash::WriteCrashArtifacts("panic", details);
    SetRuntimeExitCode(EXIT_FAILURE);
    ShowRuntimeFatalPopup("the guest operating system reported a panic", details);
    MarkFatalErrorReported();

    // Give extra time for output to flush with PowerShell redirection
    std::this_thread::sleep_for(std::chrono::milliseconds(200));
    
    std::exit(EXIT_FAILURE);
}

PPC_NATIVE_OVERRIDE_VOID(801D8690, OS__Panic_801A2660_Cpu, (CpuContext* ctx), (ctx));

// 0x801B3CC0 -> OSResetSystem
extern "C" uint32_t OSResetSystem()
{
    RT_LOGF(RT_TAG_OS, "OSResetSystem: simulating console reset\n");
    std::fflush(stderr);
    // The AX mix worker holds resolved host pointers into the guest regions;
    // it must be stopped before those mappings are torn down.
    AxDspHle::ShutdownMixWorker();
    Memory::Reset();
    SetRuntimeExitCode(0);
    std::exit(EXIT_SUCCESS);
    return 0; // unreachable, but keeps the signature consistent with callers
}

PPC_NATIVE_OVERRIDE(801DF82C, OSResetSystem, uint32_t, (), ());

// 0x801B89E0 -> exit(int status)
extern "C" uint32_t Exit_HLE(int status)
{
    RT_LOGF(RT_TAG_OS, "exit(status=%d) called via 0x801E41A8\n", status);
    std::fflush(stderr);
    if (status != 0) {
        const std::string details =
            "Super Smash Bros. Brawl called exit(" + std::to_string(status) + ").";
        RuntimeCrash::WriteCrashArtifacts("exit", details);
        ShowRuntimeFatalPopup("the game exited with an error status", details);
        MarkFatalErrorReported();
    }
    SetRuntimeExitCode(status);
    std::exit(status);
    return static_cast<uint32_t>(status);
}

PPC_NATIVE_OVERRIDE(801E41A8, Exit_HLE, uint32_t, (int status), (status));

// ---- Brawl's own shutdown on a close ------------------------------------------------------------------------------
// Dolphin's Stop presses the Wii's power button unless a session or a replay runs (DolphinQt MainWindow::RequestStop,
// UICommon::TriggerSTMPowerEvent), and Brawl then shuts down as a Wii does: its power callback
// (gfShutdownManager::PowerOffCallback, 0x80030388) only sets g_gfShutdownManager's m_powerOff (bit 0x20 of its first
// byte, 0x80495390), and gfShutdownManager::update, every frame, writes the save (a gmSysSave task: autosv0/1.bin,
// with the name tags, rules and records), stops the motors, resets the application and calls OSShutdownSystem
// (decomp sora/gf/gf_shutdown_manager.cpp). The close here ended the process at once, so whatever the save had only
// in memory was lost: a name tag made on a character select is written when the select is left, so a tag made on an
// online CSS was gone at the next start (Brawl Online's board, 2026-12-18). Here the close does what the callback
// does, and the update's next step after the save (gfApplication::reset, below) closes the window.
namespace {

constexpr uint32_t kShutdownManager = 0x80495390u;  // g_gfShutdownManager (.bss)
constexpr uint8_t kResetBits = 0x70u;               // m_reset, m_powerOff, m_returnToWiiMenu
constexpr uint8_t kPowerOffBit = 0x20u;             // m_powerOff
constexpr uint32_t kUpdateRuns = kShutdownManager + 0xCu;  // unkC, unkD: update goes on only while both are set
// PowerOffCallback's code: lis r3,0x8049 / lbz r0,0x5390(r3) / ori r0,r0,0x20 / stb r0,0x5390(r3). The flag is set only
// when the game in memory is the one whose layout this is.
constexpr uint32_t kPowerOffCallback = 0x80030388u;
constexpr uint32_t kPowerOffCode[] = {0x3C608049u, 0x88035390u, 0x60000020u, 0x98035390u};
// How long the close waits for the game's shutdown (Brawl's own takes well under a second: the save and a reset).
constexpr auto kShutdownLimit = std::chrono::seconds(8);

std::atomic<bool> g_shutdownAsked{false};
// Which session of the process this is (the iOS app runs one after another in its own process): the limit's
// thread closes only the session that asked, never one started after it.
std::atomic<uint32_t> g_session{0};

const char* WhyNoGameShutdown() {
    if (BrawlOnlineCore::InSession()) return "a match's session or a replay is on";
    try {
        for (size_t i = 0; i < std::size(kPowerOffCode); ++i) {
            if (Memory::Read32(kPowerOffCallback + static_cast<uint32_t>(i) * 4u) != kPowerOffCode[i])
                return "not Brawl's power-off callback";
        }
        if (Memory::Read8(kShutdownManager) & kResetBits) return "the game's own reset or shutdown is under way";
        if (!Memory::Read8(kUpdateRuns) || !Memory::Read8(kUpdateRuns + 1u)) return "the game's shutdown does not run yet";
    } catch (const Memory::AccessViolation&) {
        return "the game's memory is not readable";
    }
    return nullptr;
}

}  // namespace

bool GameShutdown::Begin() noexcept {
    if (g_shutdownAsked.exchange(true)) {
        RT_LOGF(RT_TAG_OS, "close: asked again while the game shuts down: closing now\n");
        return false;
    }
    if (const char* why = WhyNoGameShutdown()) {
        RT_LOGF(RT_TAG_OS, "close: closing at once (%s)\n", why);
        return false;
    }
    try {
        Memory::Write8(kShutdownManager, static_cast<uint8_t>(Memory::Read8(kShutdownManager) | kPowerOffBit));
        BrawlDirtyMemory::Mark(kShutdownManager, 1);
    } catch (const Memory::AccessViolation&) {
        return false;
    }
    RT_LOGF(RT_TAG_OS, "close: the game's power button pressed: it writes its save, then shuts down\n");
    std::fflush(stderr);
    std::thread([session = g_session.load()] {
        std::this_thread::sleep_for(kShutdownLimit);
        if (g_session.load() != session || !g_shutdownAsked.load()) {
            return;  // that session closed already (its own shutdown, or the window): this one is not its
        }
        RT_LOGF(RT_TAG_OS, "close: the game did not shut down within %d s: closing anyway\n",
                static_cast<int>(std::chrono::duration_cast<std::chrono::seconds>(kShutdownLimit).count()));
#if defined(MKW_IOS_EMBEDDED)
        // In the iOS app a close ends the session, not the process, and only on the game's own thread
        // (EmissaryBridge_EndSession resets what the game uses): this thread asks it again, which the
        // game's thread takes as "closing now" (GameShutdown::Begin, asked twice).
        EmissaryBridge_Stop();
        // A game thread that takes no event any more (stuck) can't end its session, and nothing else may end it
        // under that thread: the app ends, as a desktop game's process does at this limit.
        std::this_thread::sleep_for(kShutdownLimit);
        if (g_session.load() == session && g_shutdownAsked.load() && EmissaryBridge_IsRunning()) {
            RT_LOGF(RT_TAG_OS, "close: the game is stuck and took no close: ending the app\n");
            std::fflush(nullptr);
            std::_Exit(EXIT_FAILURE);
        }
#else
        ExitForAuroraWindowClose();
#endif
    }).detach();
    return true;
}

// The session ended (the iOS app's EmissaryBridge_EndSession): the next one's close asks the game again, and a
// limit still waiting from this one does nothing.
extern "C" void GameShutdownResetForNewSession()
{
    g_session.fetch_add(1);
    g_shutdownAsked.store(false);
}

// 0x80016E70 -> gfApplication::reset, which only gfShutdownManager::update calls, once its save task is done and just
// before OSShutdownSystem or OSReturnToMenu: the game has shut down (its save written), and the window closes as at a
// close of its own (the core stopped, the SD card written back, exit code 0). reset's own steps (VISetBlack, VIFlush,
// two VIWaitForRetrace) never returned here: the game's thread stood in them until the 8 s limit closed the window.
extern "C" void gfApplicationReset_HLE()
{
    RT_LOGF(RT_TAG_OS, "gfApplication::reset: the game shut down (its save written), closing\n");
    std::fflush(stderr);
    ExitForAuroraWindowClose();
}

PPC_NATIVE_OVERRIDE_VOID(80016E70, gfApplicationReset_HLE, (), ());

// 0x801DF318 -> OSShutdownSystem, 0x801DF604 -> OSReturnToMenu (also the SDK's own way out of the game): the window
// closes the same way.
extern "C" void OSShutdownSystem_HLE()
{
    RT_LOGF(RT_TAG_OS, "OSShutdownSystem: the game shut down, closing\n");
    std::fflush(stderr);
    ExitForAuroraWindowClose();
}

PPC_NATIVE_OVERRIDE_VOID(801DF318, OSShutdownSystem_HLE, (), ());

extern "C" void OSReturnToMenu_HLE()
{
    RT_LOGF(RT_TAG_OS, "OSReturnToMenu: the game shut down, closing\n");
    std::fflush(stderr);
    ExitForAuroraWindowClose();
}

PPC_NATIVE_OVERRIDE_VOID(801DF604, OSReturnToMenu_HLE, (), ());
