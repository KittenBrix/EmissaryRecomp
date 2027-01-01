#include "mixer_volume.h"

#include <cstdio>

namespace {
int failures = 0;
void Expect(std::optional<float> got, std::optional<float> want, const char* what) {
    if (got == want) return;
    std::fprintf(stderr, "FAIL: %s (got %f, want %f)\n", what, got.value_or(-1.0f), want.value_or(-1.0f));
    ++failures;
}
}  // namespace

int main() {
    using MixerVolume::ForPlayback;
    const std::optional<float> none;
    Expect(ForPlayback(1.0f, 0.09f, none), 0.09f, "the first replay takes Play's volume");
    Expect(ForPlayback(1.0f, 0.09f, 0.09f), 0.09f, "so does the first one on another sound device");
    Expect(ForPlayback(0.3f, 0.09f, 0.09f), none, "a volume the player gave replays stays");
    Expect(ForPlayback(0.3f, 1.0f, none), none, "and is not raised by the first look at Play's");
    Expect(ForPlayback(0.3f, 0.5f, 0.09f), 0.5f, "Play's changed since: that one");
    Expect(ForPlayback(0.09f, 0.09f, 0.5f), none, "already the same");
    Expect(ForPlayback(1.0f, none, none), none, "nothing known of Play's");
    Expect(ForPlayback(1.0f, 7.0f, none), none, "a file with nonsense");
    if (failures == 0) std::puts("mixer volume: ok");
    return failures == 0 ? 0 : 1;
}
