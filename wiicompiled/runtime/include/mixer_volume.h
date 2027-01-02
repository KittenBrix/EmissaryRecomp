#pragma once
// This program's volume in Windows' volume mixer, for the launcher's playback program.
//
// Windows keeps a mixer volume for each program file and sound device. The launcher plays replays and watched games
// with a second copy of this program (docs: Brawl Online's brawl-online-core.md 12.1), so a player who had turned Brawl
// down in the mixer got every first replay, and every first one on another sound device, at 100%.
//
// Play notes its mixer volume in its UserData (mixer-volume.txt) whenever it changes. The launcher copies that file
// into the playback program's UserData as mixer-volume-play.txt before each start, and the playback program sets its
// own from it before it makes a sound. Nothing here reads or changes the volume in the Options menu.

#include <cmath>
#include <optional>

namespace MixerVolume {

// The mixer volume the playback program starts with, or nothing to leave it as Windows remembers it. `own`: what it has
// on this device. `play`: Play's. `taken`: Play's when this was last asked. Play's counts when it was changed since, and
// when this program is at 100% (Windows' value for a program it does not know); otherwise the player's own for replays.
inline std::optional<float> ForPlayback(float own, std::optional<float> play, std::optional<float> taken) {
    constexpr float kSame = 0.005f;
    if (!play || !(*play >= 0.0f && *play <= 1.0f) || std::abs(*play - own) < kSame) return std::nullopt;
    if (own > 1.0f - kSame) return play;
    if (taken && std::abs(*play - *taken) >= kSame) return play;
    return std::nullopt;
}

// Before the sound device is opened, from any thread; only the first call does something. Play: starts noting its volume.
// The playback program: sets its volume, and again when the default sound device changes. Nothing outside Windows.
void Start();

}  // namespace MixerVolume
