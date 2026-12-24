#pragma once

#include <algorithm>
#include <chrono>

namespace aurora {

// NVIDIA's X11 driver can hold a present for ~2 s, and the whole X server with it: the mouse and every other program
// stand still (Brawl Online bug reports #885, #960 and #1036: Ubuntu, i3, an RTX A5000 laptop whose Intel chip runs
// the desktop). It comes back every few seconds while the player uses another window and the game idles behind it.
// What sets it off is inside the driver, so this only keeps the game from asking again and again: after one such
// present, with the game neither focused nor played, the game runs on without showing frames for a while. The focus
// or a controller input shows frames again at once. Presenter thread only.
class PresentStallHold {
public:
  using Clock = std::chrono::steady_clock;

  static constexpr auto kStall = std::chrono::milliseconds(1500);
  // A player with the focus elsewhere still plays with a controller: never hold the picture of a game being played.
  static constexpr auto kPlaying = std::chrono::seconds(5);
  static constexpr auto kFirstHold = std::chrono::seconds(10);
  static constexpr auto kLongestHold = std::chrono::seconds(60);
  // A stall this soon after a hold is the same trouble going on: the next hold is twice as long.
  static constexpr auto kSameTrouble = std::chrono::seconds(30);

  // Whether to leave the frame unshown.
  bool holding(Clock::time_point now, bool focused, Clock::time_point lastInput) {
    if (focused) {
      *this = {};
      return false;
    }
    if (m_until == Clock::time_point{}) {
      return false;
    }
    if (now >= m_until || played(now, lastInput)) {
      m_until = {};
      m_ended = now;
      return false;
    }
    return true;
  }

  // After a present that took `took`. The length of the hold it starts, or zero.
  Clock::duration note_present(Clock::time_point now, Clock::duration took, bool focused,
                               Clock::time_point lastInput) {
    if (took < kStall || focused || played(now, lastInput)) {
      return {};
    }
    const bool again = m_ended != Clock::time_point{} && now - m_ended < kSameTrouble;
    m_length = again ? std::min<Clock::duration>(m_length * 2, kLongestHold) : Clock::duration(kFirstHold);
    m_until = now + m_length;
    return m_length;
  }

private:
  static bool played(Clock::time_point now, Clock::time_point lastInput) {
    return lastInput != Clock::time_point{} && now - lastInput < kPlaying;
  }

  Clock::time_point m_until{};
  Clock::time_point m_ended{};
  Clock::duration m_length{kFirstHold};
};

} // namespace aurora
