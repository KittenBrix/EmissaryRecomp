#include "mixer_volume.h"

#ifndef _WIN32

void MixerVolume::Start() {}

#else

#include "env_utf8.h"
#include "runtime_config.h"
#include "runtime_log.h"

#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <audiopolicy.h>
#include <mmdeviceapi.h>

namespace {

struct Releaser {
    void operator()(IUnknown* object) const { object->Release(); }
};
template <class T>
using Com = std::unique_ptr<T, Releaser>;

std::optional<float> ReadVolume(const std::filesystem::path& path) {
    std::ifstream file(path);
    float value = 0.0f;
    if (!(file >> value)) return std::nullopt;
    return value;
}

void WriteVolume(const std::filesystem::path& path, float value) {
    std::ofstream file(path, std::ios::trunc);
    file << value << "\n";
}

// The default sound device's session of this process: the one SDL's stream plays in (no session GUID of its own), made
// here when the stream is not open yet.
class Session {
public:
    // False without a sound device. `changed`: it is another device than before.
    bool Update(bool& changed) {
        changed = false;
        if (!m_devices) {
            IMMDeviceEnumerator* devices = nullptr;
            if (FAILED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator),
                                        reinterpret_cast<void**>(&devices)))) {
                return false;
            }
            m_devices.reset(devices);
        }
        IMMDevice* found = nullptr;
        if (FAILED(m_devices->GetDefaultAudioEndpoint(eRender, eConsole, &found))) {
            m_volume.reset();
            m_id.clear();
            return false;
        }
        const Com<IMMDevice> device(found);
        LPWSTR text = nullptr;
        if (FAILED(device->GetId(&text))) return false;
        const std::wstring id = text;
        CoTaskMemFree(text);
        if (m_volume && id == m_id) return true;

        m_volume.reset();
        IAudioSessionManager* opened = nullptr;
        if (FAILED(device->Activate(__uuidof(IAudioSessionManager), CLSCTX_ALL, nullptr,
                                    reinterpret_cast<void**>(&opened)))) {
            return false;
        }
        const Com<IAudioSessionManager> manager(opened);
        ISimpleAudioVolume* volume = nullptr;
        if (FAILED(manager->GetSimpleAudioVolume(nullptr, FALSE, &volume))) return false;
        m_volume.reset(volume);
        m_id = id;
        changed = true;
        return true;
    }

    std::optional<float> Get() const {
        float value = 0.0f;
        if (!m_volume || FAILED(m_volume->GetMasterVolume(&value))) return std::nullopt;
        return value;
    }

    bool Set(float value) { return m_volume && SUCCEEDED(m_volume->SetMasterVolume(value, nullptr)); }

private:
    Com<IMMDeviceEnumerator> m_devices;
    Com<ISimpleAudioVolume> m_volume;
    std::wstring m_id;
};

// What Start waits for, shared with the thread (which may outlive the wait).
struct Ready {
    std::mutex mutex;
    std::condition_variable wake;
    bool done = false;
};

void Watch(bool playback, const std::shared_ptr<Ready>& ready) {
    const HRESULT com = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    const std::filesystem::path folder = RuntimeConfigFile::ApplicationDataDirectory();
    const std::filesystem::path noted = folder / "mixer-volume.txt";
    const std::filesystem::path fromPlay = folder / "mixer-volume-play.txt";
    const std::filesystem::path takenFile = folder / "mixer-volume-taken.txt";
    Session session;
    std::optional<float> last = playback ? std::nullopt : ReadVolume(noted);
    for (;;) {
        bool changed = false;
        if (SUCCEEDED(com) && session.Update(changed)) {
            const std::optional<float> own = session.Get();
            if (playback) {
                if (changed && own) {
                    const std::optional<float> play = ReadVolume(fromPlay);
                    if (const auto volume = MixerVolume::ForPlayback(*own, play, ReadVolume(takenFile))) {
                        const bool set = session.Set(*volume);
                        RT_LOGF(RT_TAG_AUDIO, "Windows' mixer: %.0f%% as Play has it, was %.0f%%%s\n", *volume * 100.0f,
                                *own * 100.0f, set ? "" : " (not set)");
                    }
                    if (play) WriteVolume(takenFile, *play);
                }
            } else if (own && (!last || std::abs(*own - *last) >= 0.005f)) {
                WriteVolume(noted, *own);
                last = own;
            }
        }
        {
            const std::lock_guard<std::mutex> lock(ready->mutex);
            ready->done = true;
        }
        ready->wake.notify_all();
        if (FAILED(com)) return;
        std::this_thread::sleep_for(std::chrono::seconds(1));
    }
}

}  // namespace

void MixerVolume::Start() {
    static std::once_flag once;
    std::call_once(once, [] {
        // A hidden snapshot maker is muted and nobody's Play.
        if (!EnvUtf8::Get("BRAWL_ONLINE_SNAPSHOT_MAKER").empty()) return;
        const bool playback = !EnvUtf8::Get("BRAWL_ONLINE_REPLAY_COMM").empty();
        const auto ready = std::make_shared<Ready>();
        std::thread(Watch, playback, ready).detach();  // lives as long as the process
        if (!playback) return;
        // Set before the first sound; a sound service that does not answer holds the game up no longer than this.
        std::unique_lock<std::mutex> lock(ready->mutex);
        ready->wake.wait_for(lock, std::chrono::seconds(1), [&] { return ready->done; });
    });
}

#endif
