// A second game in one process (the iOS app's launcher starts the engine again after a quit), each on a thread of its
// own: the network HLE's store (src/hle/net/network_deferred.cpp, NetworkResetForNewSession) and the guest thread's
// guards (include/guest_thread_guard.h) start over. A lookup, a poll or a connect of the last game answers nobody in the
// next one, its sockets are closed, and the next game's thread is no stranger.
#include <netdb.h>

#include "platform/host_platform.h"

#include <condition_variable>
#include <filesystem>

// The resolver, held until the test lets it answer.
static int HeldGetAddrInfo(const char*, const char*, const addrinfo*, addrinfo**);
#define getaddrinfo HeldGetAddrInfo
#include "../src/hle/net/network_deferred.cpp"
#undef getaddrinfo

namespace {
std::mutex g_resolverMutex;
std::condition_variable g_resolverChanged;
bool g_resolverHeld = false;
int g_resolverWaiting = 0;

std::vector<uint32_t> g_callbacks;  // what the pump handed to the game (NandQueueIosCallback)
int g_failures = 0;

void Check(bool ok, const char* what) {
    if (!ok) {
        std::fprintf(stderr, "FAIL: %s\n", what);
        ++g_failures;
    }
}
}  // namespace

static int HeldGetAddrInfo(const char*, const char*, const addrinfo* hints, addrinfo** out) {
    {
        std::unique_lock<std::mutex> lock(g_resolverMutex);
        ++g_resolverWaiting;
        g_resolverChanged.notify_all();
        g_resolverChanged.wait(lock, [] { return !g_resolverHeld; });
        --g_resolverWaiting;
    }
    addrinfo numeric = hints != nullptr ? *hints : addrinfo{};
    numeric.ai_flags = AI_NUMERICHOST;
    return ::getaddrinfo("127.0.0.1", nullptr, &numeric, out);
}

// What the network HLE needs of the rest of the engine.
void OS_HLE_WakeupThreadNoReschedule(CpuContext*, uint32_t) {}
void NandQueueIosCallback(uint32_t callbackPtr, int32_t, uint32_t) { g_callbacks.push_back(callbackPtr); }
bool Fiber::GuestFiberManager::IsTerminated(uint32_t) { return false; }
// No Config.toml: the defaults (the network on).
std::optional<std::filesystem::path> RuntimePlatform::ExecutableDirectory() noexcept { return std::nullopt; }
std::filesystem::path RuntimePlatform::ApplicationDataDirectory(std::string_view) { return "/nonexistent"; }
namespace NetworkHle {
void ClearSslSessionsForSocket(uint32_t) {}
NasSslWriteAction PreparePlainNasTcpWrite(WiiSocket&, const uint8_t*, uint32_t, std::vector<uint8_t>&) {
    return NasSslWriteAction::PassThrough;
}
int32_t HandleSslIoctlv(uint32_t, const std::vector<IoVector>&, const std::vector<IoVector>&) { return 0; }
int32_t HandleKdTimeIoctl(uint32_t, uint32_t, uint32_t, uint32_t, uint32_t) { return 0; }
int32_t HandleKdIoctl(uint32_t, uint32_t, uint32_t, uint32_t, uint32_t) { return 0; }
int32_t HandleKdIoctlv(uint32_t, const std::vector<IoVector>&, const std::vector<IoVector>&) { return 0; }
int32_t HandleNcdIoctlv(uint32_t, const std::vector<IoVector>&, const std::vector<IoVector>&) { return 0; }
}  // namespace NetworkHle

namespace {
constexpr uint32_t kIn = 0x80400000u, kOut = 0x80401000u, kPollOut = 0x80403000u;

template <typename Fn>
void OnGameThread(Fn&& fn) {
    std::thread(std::forward<Fn>(fn)).join();
}

bool Pump() {
    CpuContext cpu{};
    return Network_HLE_ProcessCompletions(&cpu);
}

void StartLookup(uint32_t callback) {
    static constexpr char kName[] = "example.test";
    const uint32_t fd = static_cast<uint32_t>(Network_HLE_OpenDevice("/dev/net/ip/top", 0));
    for (uint32_t i = 0; i < sizeof kName; ++i) Memory::Write8(kIn + i, static_cast<uint8_t>(kName[i]));
    const auto started =
        Network_HLE_StartIoctlAsync(fd, IOCTL_SO_GETHOSTBYNAME, kIn, sizeof kName, kOut, 0x460, callback, 0);
    Check(started.disposition == NetworkDeferredContract::StartDisposition::Started, "a lookup starts");
}

void HoldResolver(bool held) {
    std::lock_guard<std::mutex> lock(g_resolverMutex);
    g_resolverHeld = held;
    g_resolverChanged.notify_all();
}

// The workers are detached: their answer (or its drop) is seen from outside.
template <typename Fn>
bool Eventually(Fn&& fn) {
    for (int i = 0; i < 500; ++i) {
        if (fn()) return true;
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    return false;
}

void TestGuards() {
    static GuestThreadGuard guard{"test guard"};
    const auto take = [] { std::lock_guard<GuestThreadGuard> lock(guard); };
    std::mutex m;
    std::condition_variable cv;
    bool leave = false, took = false;
    take();  // this thread plays the first game
    // The second game's thread lives on, as the app's do (a parked thread's tag is not another's).
    GuestThreadGuard::NewSession();
    std::thread second([&] {
        take();
        std::unique_lock<std::mutex> lock(m);
        took = true;
        cv.notify_all();
        cv.wait(lock, [&] { return leave; });
    });
    {
        std::unique_lock<std::mutex> lock(m);
        cv.wait(lock, [&] { return took; });
    }
    Check(!guard.Reported(), "a new session's thread owns the guards");
    take();
    Check(guard.Reported(), "the last session's thread is still a stranger");
    {
        std::lock_guard<std::mutex> lock(m);
        leave = true;
    }
    cv.notify_all();
    second.join();
}

void TestNetwork() {
    DeferredNetworkStore& store = GetDeferredNetworkStore();
    uint64_t token = 0;
    NativeSocket native = kInvalidSocket;

    OnGameThread([&] {  // the first game: a lookup answered and not pumped, one unanswered, a poll, a connect, a result
        StartLookup(0x80001000u);
        Check(Eventually([&] { return store.completedPending.load(); }), "the first lookup is answered");
        HoldResolver(true);
        StartLookup(0x80002000u);
        native = ::socket(AF_INET, SOCK_DGRAM, 0);
        const int32_t fd = AddWiiSocket(native, AF_INET, SOCK_DGRAM, 0);
        Check(fd >= 0, "a socket opens");
        DeferredPollWork poll{};
        poll.route.kind = DeferredNetworkCompletionKind::AsyncCallback;
        poll.route.callback = 0x80003000u;
        poll.outAddress = kPollOut;
        poll.outSize = 12;
        poll.timeout = NetworkPollContract::Timeout::FromMilliseconds(1);
        InstallDeferredPoll(std::move(poll));
        DeferredConnectWork connect{};
        connect.route.kind = DeferredNetworkCompletionKind::AsyncCallback;
        connect.route.callback = 0x80004000u;
        connect.wiiFd = 99;
        InstallDeferredConnect(std::move(connect));
        token = store.nextToken.fetch_add(1);
        store.syncResults.emplace(token, 7);
        NoteDeferredNetworkSchedulerThread("test");
        NetworkResetForNewSession();
    });
    Check(Eventually([] {
              std::lock_guard<std::mutex> lock(g_resolverMutex);
              return g_resolverWaiting == 1;
          }), "the second lookup is still running");
    Check(::fcntl(native, F_GETFD) == -1, "the last game's socket is closed");
    Check(GetWiiSocket(0) == nullptr, "its descriptor is free");

    GuestThreadGuard::NewSession();
    OnGameThread([&] {  // the next game
        std::this_thread::sleep_for(std::chrono::milliseconds(20));  // past the poll's time
        Check(!Pump(), "nothing of the last game completes in the next");
        HoldResolver(false);  // the last game's lookup answers now
        Check(Eventually([] {
                  std::lock_guard<std::mutex> lock(g_resolverMutex);
                  return g_resolverWaiting == 0;
              }), "the late lookup is answered");
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
        Check(!Pump(), "a late answer to the last game is dropped");
        Check(g_callbacks.empty(), "no callback of the last game is called");
        int32_t result = 0;
        Check(!Network_HLE_TakeSyncResult(token, &result), "a result of the last game is gone");
        Check(store.nextToken.load() > token, "its token is not given again");
        Check(store.schedulerThread == std::this_thread::get_id(), "the next game's thread is the scheduler's");
        Check(!store.schedulerThreadGuard.Reported() && !store.resultGuard.Reported(), "no guard reports it");

        StartLookup(0x80005000u);  // and its own lookups work
        Check(Eventually([] { return Pump(); }), "the next game's lookup completes");
        Check(g_callbacks == std::vector<uint32_t>{0x80005000u}, "with its own callback");
    });
}
}  // namespace

int main() {
    Memory::Init(Memory::Config::WiiDefaults());
    TestGuards();
    TestNetwork();
    std::printf("new session: %s\n", g_failures == 0 ? "passed" : "FAILED");
    return g_failures == 0 ? 0 : 1;
}
