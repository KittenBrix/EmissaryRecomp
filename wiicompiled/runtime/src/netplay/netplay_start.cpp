#include "netplay_start.h"

#include "aurora_events.h"
#include "nand_path.h"
#include "runtime_config.h"
#include "runtime_log.h"
#include "platform/host_platform.h"
#include "netplay/session_save.h"

#include <cerrno>
#include <climits>
#include <cstring>
#include <chrono>
#include <cstdlib>
#include <ctime>
#include <filesystem>
#include <fstream>
#include <sstream>

#if defined(_WIN32)
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#endif

#if !defined(_WIN32) && !defined(__ANDROID__)
#include <fcntl.h>
#include <unistd.h>
#if defined(__linux__) && __has_include(<linux/close_range.h>)
#include <linux/close_range.h>
#include <sys/syscall.h>
#endif
void RuntimeShutdownProcessTranscript();  // main.cpp
#endif

#if defined(__ANDROID__)
namespace AndroidBridge {
bool RestartGame();
}
#endif

namespace SdCard { void Shutdown(); }  // hle/storage/sd_card.h

namespace NetplayStart {
namespace {

std::filesystem::path NetplayDirectory() {
    return RuntimeConfigFile::ApplicationDataDirectory() / "Netplay";
}
std::filesystem::path SessionFile() {
    return NetplayDirectory() / "session.txt";
}
std::filesystem::path SessionNand() {
    return NetplayDirectory() / "SessionNAND";
}

std::filesystem::path HostMarker() {
    return SessionNand() / ".host";
}

std::vector<std::string> g_names;
bool g_isHost = false;

// Brawl's save, both copies of each part: what the host keeps from a session.
constexpr const char* kSaveFiles[] = {
    "title/00010000/52534245/data/autosv0.bin",
    "title/00010000/52534245/data/autosv1.bin",
    "title/00010000/52534245/data/advsv0.bin",
    "title/00010000/52534245/data/advsv1.bin",
    "title/00010000/52534245/data/collect.vff",
};

// Copies the session's save over the player's own. Call with the NAND override cleared.
bool KeepSessionSave(const char* what) {
    bool complete = true;
    for (const char* file : kSaveFiles) {
        std::error_code ec;
        const auto played = SessionNand() / std::filesystem::u8path(file);
        const auto mine = RuntimeNandPath::ResolveNandRootPath() / std::filesystem::u8path(file);
        const bool exists = std::filesystem::exists(played, ec);
        if (!ec && !exists) continue;
        if (!ec) std::filesystem::create_directories(mine.parent_path(), ec);
        if (!ec) std::filesystem::copy_file(played, mine, std::filesystem::copy_options::overwrite_existing, ec);
        if (ec) {
            complete = false;
            RT_LOGF(RT_TAG_RUNTIME, "netplay: could not keep %s %s: %s\n", what, file, ec.message().c_str());
        } else {
            RT_LOGF(RT_TAG_RUNTIME, "netplay: kept %s %s\n", what, file);
        }
    }
    return complete;
}

[[noreturn]] void RestartProcess() {
    aurora_forget_vulkan_start();  // a restart is not a Vulkan start that crashed (bug reports #791/#793)
#if !defined(__ANDROID__)
    const auto exe = RuntimePlatform::ExecutablePath();
    if (!exe) {
        RT_LOGF(RT_TAG_RUNTIME, "netplay: could not resolve the executable for restart\n");
        std::_Exit(EXIT_FAILURE);
    }
#endif
#if defined(_WIN32)
    std::wstring command = L"\"" + exe->native() + L"\"";
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    PROCESS_INFORMATION pi{};
    if (CreateProcessW(exe->c_str(), command.data(), nullptr, nullptr, FALSE, 0, nullptr, nullptr, &si, &pi)) {
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
    } else {
        RT_LOGF(RT_TAG_RUNTIME, "netplay: could not start the game again (error %lu)\n", GetLastError());
        std::_Exit(EXIT_FAILURE);
    }
    TerminateProcess(GetCurrentProcess(), 0);
#elif defined(__ANDROID__)
    if (!AndroidBridge::RestartGame()) {
        RT_LOGF(RT_TAG_RUNTIME, "netplay: Android activity restart failed\n");
        std::_Exit(EXIT_FAILURE);
    }
#else
    // Restore console output before replacing this process.
    RuntimeShutdownProcessTranscript();
    bool descriptorsReady = false;
#if defined(SYS_close_range) && defined(CLOSE_RANGE_UNSHARE) && defined(CLOSE_RANGE_CLOEXEC)
    // Isolate this thread's descriptor table so concurrent opens cannot leak through exec.
    if (syscall(SYS_close_range, 3u, ~0u, CLOSE_RANGE_UNSHARE | CLOSE_RANGE_CLOEXEC) == 0) {
        descriptorsReady = true;
    } else if (errno != ENOSYS && errno != EINVAL) {
        RT_LOGF(RT_TAG_RUNTIME, "netplay: could not isolate restart descriptors: %s\n", std::strerror(errno));
        std::_Exit(EXIT_FAILURE);
    }
#endif
    if (!descriptorsReady) {
        // Older kernels and other POSIX hosts: use the reported limit, not a guessed cutoff.
        // This scan still requires quiescent descriptor creation and an unchanged descriptor limit.
        const long descriptorLimit = sysconf(_SC_OPEN_MAX);
        if (descriptorLimit < 0) {
            RT_LOGF(RT_TAG_RUNTIME, "netplay: could not determine descriptor limit for restart\n");
            std::_Exit(EXIT_FAILURE);
        }
        for (int64_t fd = 3; fd < descriptorLimit && fd <= INT_MAX; ++fd) {
            const int flags = fcntl(static_cast<int>(fd), F_GETFD);
            if (flags < 0 && errno == EBADF) continue;
            if (flags < 0 && errno == EINTR) { --fd; continue; }
            if (flags >= 0 && ((flags & FD_CLOEXEC) != 0 ||
                              fcntl(static_cast<int>(fd), F_SETFD, flags | FD_CLOEXEC) == 0)) continue;
            if (errno == EBADF) continue;  // Another thread closed it between calls.
            if (errno == EINTR) { --fd; continue; }
            RT_LOGF(RT_TAG_RUNTIME, "netplay: could not mark descriptor %lld close-on-exec: %s\n",
                    static_cast<long long>(fd), std::strerror(errno));
            std::_Exit(EXIT_FAILURE);
        }
    }
    char* argv[] = {const_cast<char*>(exe->c_str()), nullptr};
    execv(exe->c_str(), argv);
    RT_LOGF(RT_TAG_RUNTIME, "netplay: could not start the game again: %s\n", std::strerror(errno));
    std::_Exit(EXIT_FAILURE);
#endif
    std::_Exit(0);
}

} // namespace

bool Restart(const NetplayLobby::Plan& plan) {
    std::error_code ec;
    if (std::filesystem::exists(HostMarker(), ec) || ec) {
        RT_LOGF(RT_TAG_RUNTIME, "netplay: cannot replace session NAND while host-save recovery is pending or inaccessible\n");
        return false;
    }
    // A fresh NAND: the runtime's standard seeds (written at boot) plus the host's files.
    std::filesystem::remove_all(SessionNand(), ec);
    if (ec) {
        RT_LOGF(RT_TAG_RUNTIME, "netplay: could not clear the session NAND: %s\n", ec.message().c_str());
        return false;
    }
    std::filesystem::create_directories(SessionNand(), ec);
    if (ec) {
        RT_LOGF(RT_TAG_RUNTIME, "netplay: could not create the session NAND: %s\n", ec.message().c_str());
        return false;
    }
    for (const auto& [path, bytes] : plan.nandFiles) {
        if (!NetplaySave::IsSaveFile(path)) {  // the lobby takes no other from a host
            RT_LOGF(RT_TAG_RUNTIME, "netplay: the session's save has a file that is not a save file\n");
            return false;
        }
        const auto target = SessionNand() / std::filesystem::u8path(path);
        std::filesystem::create_directories(target.parent_path(), ec);
        if (ec) {
            RT_LOGF(RT_TAG_RUNTIME, "netplay: could not create the parent directory for %s: %s\n",
                    path.c_str(), ec.message().c_str());
            return false;
        }
        std::ofstream out(target, std::ios::binary | std::ios::trunc);
        out.write(reinterpret_cast<const char*>(bytes.data()), static_cast<std::streamsize>(bytes.size()));
        out.close();  // Small writes may not reach the filesystem until close flushes the buffer.
        if (!out) {
            RT_LOGF(RT_TAG_RUNTIME, "netplay: could not write %s\n", path.c_str());
            return false;
        }
    }
    std::ofstream session(SessionFile(), std::ios::trunc);
    session << "created=" << static_cast<long long>(std::time(nullptr)) << "\n";
    session << "id=" << plan.sessionId << "\n";
    session << "slot=" << static_cast<int>(plan.localSlot) << "\n";
    session << "players=" << static_cast<int>(plan.players) << "\n";
    session << "delay=" << plan.inputDelay << "\n";
    session << "host=" << plan.host << "\n";
    for (const auto& name : plan.names) {
        session << "name=" << NetplaySave::OneLine(name) << "\n";
    }
    session.close();
    if (!session) {
        return false;
    }
    RT_LOGF(RT_TAG_RUNTIME, "netplay: restarting into session %llu as player %u of %u\n",
            static_cast<unsigned long long>(plan.sessionId), plan.localSlot + 1, plan.players);
    WindowPlacementPersistence::Flush(true);
    RestartProcess();
}

// A host that closed the game during a session never went through EndSession: bring the session's
// save back now, before anything reads the NAND.
void RecoverHostSave() {
    std::error_code ec;
    if (!std::filesystem::exists(HostMarker(), ec)) {
        return;
    }
    if (KeepSessionSave("from the last session you hosted:")) {
        std::filesystem::remove(HostMarker(), ec);
    }
}

bool TakePendingSession(NetplaySession::Config& config) {
    std::ifstream in(SessionFile());
    if (!in) {
        RecoverHostSave();
        return false;
    }
    std::map<std::string, std::string> values;
    std::vector<std::string> names;
    std::string line;
    while (std::getline(in, line)) {
        while (!line.empty() && (line.back() == '\r' || line.back() == '\n')) {
            line.pop_back();
        }
        const size_t eq = line.find('=');
        if (eq == std::string::npos) {
            continue;
        }
        const std::string key = line.substr(0, eq), value = line.substr(eq + 1);
        if (key == "name") {
            names.push_back(value);
        } else {
            values[key] = value;
        }
    }
    in.close();
    std::error_code ec;
    std::filesystem::remove(SessionFile(), ec);  // a session is started once
    const long long created = std::atoll(values["created"].c_str());
    const long long now = static_cast<long long>(std::time(nullptr));
    if (created <= 0 || now - created > 120 || now < created - 5) {
        RT_LOGF(RT_TAG_RUNTIME, "netplay: ignoring a stale session file\n");
        return false;
    }
    config = {};
    config.sessionId = std::strtoull(values["id"].c_str(), nullptr, 10);
    config.localSlot = static_cast<uint8_t>(std::atoi(values["slot"].c_str()));
    config.playerCount = static_cast<uint8_t>(std::atoi(values["players"].c_str()));
    config.inputDelay = static_cast<uint32_t>(std::atoi(values["delay"].c_str()));
    config.host = values["host"];
    if (config.sessionId == 0 || config.playerCount < 2 || config.localSlot >= config.playerCount ||
        config.inputDelay == 0 || (config.localSlot != 0 && config.host.empty())) {
        return false;
    }
    if (config.localSlot == 0) {
        std::ofstream marker(HostMarker());
        marker << "1\n";
        marker.close();
        if (!marker) {
            RT_LOGF(RT_TAG_RUNTIME, "netplay: could not create the host-save recovery marker\n");
            return false;
        }
    }
    g_names = names;
    g_isHost = config.localSlot == 0;
    RuntimeNandPath::NandRootOverride() = SessionNand();
    return true;
}

const std::vector<std::string>& SessionNames() {
    return g_names;
}

void PrepareToLeave() {
    // The host keeps what was played: the session's save goes back over the player's own.
    if (g_isHost) {
        std::error_code markerError;
        RuntimeNandPath::NandRootOverride().clear();
        if (KeepSessionSave("from the session:")) {
            std::filesystem::remove(HostMarker(), markerError);
        }
    }
    std::error_code ec;
    std::filesystem::remove(SessionFile(), ec);
}

void RestartGame() {
    SdCard::Shutdown();  // what the game wrote on the SD card goes back into UserData/SD first
    RestartProcess();
}

void EndSession() {
    PrepareToLeave();
    WindowPlacementPersistence::Flush(true);
    RestartProcess();
}

} // namespace NetplayStart
