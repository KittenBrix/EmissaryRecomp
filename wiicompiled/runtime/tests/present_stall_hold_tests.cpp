#include "present_stall_hold.hpp"

#include <cassert>
#include <cstdio>

using aurora::PresentStallHold;
using namespace std::chrono_literals;

int main() {
  const PresentStallHold::Clock::time_point t0{1000s};
  const PresentStallHold::Clock::time_point never{};

  { // One stall while the player is elsewhere: frames stay unshown for 10 s, then are tried again.
    PresentStallHold hold;
    assert(!hold.holding(t0, false, never));
    assert(hold.note_present(t0, 16ms, false, never) == 0s);
    assert(hold.note_present(t0, 2000ms, false, never) == 10s);
    assert(hold.holding(t0 + 9s, false, never));
    assert(!hold.holding(t0 + 10s, false, never));
    // Still stalling: 20, 40, then never more than 60 s.
    auto t = t0 + 12s;
    for (const auto expected : {20s, 40s, 60s, 60s}) {
      assert(hold.note_present(t, 2000ms, false, never) == expected);
      assert(hold.holding(t + expected - 1s, false, never));
      t += expected;
      assert(!hold.holding(t, false, never));
      t += 2s;
    }
    // A stall long after the last hold starts at 10 s again.
    assert(hold.note_present(t + 60s, 2000ms, false, never) == 10s);
  }
  { // The focus shows frames at once and forgets the earlier stalls.
    PresentStallHold hold;
    assert(hold.note_present(t0, 2000ms, false, never) == 10s);
    assert(!hold.holding(t0 + 1s, true, never));
    assert(!hold.holding(t0 + 2s, false, never));
    assert(hold.note_present(t0 + 3s, 2000ms, false, never) == 10s);
  }
  { // A controller input does too, and a game being played is never held, focused or not.
    PresentStallHold hold;
    assert(hold.note_present(t0, 2000ms, false, t0 - 6s) == 10s);
    assert(hold.holding(t0 + 1s, false, t0 - 6s));
    assert(!hold.holding(t0 + 2s, false, t0 + 2s));
    assert(hold.note_present(t0 + 4s, 2000ms, false, t0 + 2s) == 0s);
    assert(!hold.holding(t0 + 5s, false, t0 + 2s));
    assert(hold.note_present(t0 + 6s, 2000ms, true, never) == 0s);
  }
  std::puts("present stall hold: ok");
}
