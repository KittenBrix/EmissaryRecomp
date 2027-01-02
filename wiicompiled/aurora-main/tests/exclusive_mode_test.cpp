#include "exclusive_mode.hpp"

#include <gtest/gtest.h>

#include <vector>

namespace {

SDL_DisplayMode Mode(int w, int h, float hz) {
  SDL_DisplayMode mode{};
  mode.w = w;
  mode.h = h;
  mode.pixel_density = 1.0f;
  mode.refresh_rate = hz;
  return mode;
}

float Pick(const std::vector<SDL_DisplayMode>& list, float desktopHz, float targetHz) {
  std::vector<const SDL_DisplayMode*> modes;
  for (const SDL_DisplayMode& mode : list) {
    modes.push_back(&mode);
  }
  const SDL_DisplayMode desktop = Mode(1920, 1080, desktopHz);
  return aurora::window::pick_exclusive_mode(modes.data(), static_cast<int>(modes.size()), desktop, targetHz)
      .refresh_rate;
}

} // namespace

// Bug report #429: no 120 Hz mode; the mode closest to 120 was faster than the desktop's and the screen went black.
TEST(ExclusiveMode, NeverFasterThanTheDesktop) {
  const std::vector<SDL_DisplayMode> modes = {Mode(1920, 1080, 60.010f), Mode(1920, 1080, 60.0f),
                                              Mode(1920, 1080, 59.94f), Mode(1920, 1080, 50.0f)};
  EXPECT_FLOAT_EQ(Pick(modes, 60.0f, 120.0f), 60.0f);
  EXPECT_FLOAT_EQ(Pick(modes, 60.0f, 180.0f), 60.0f);
  EXPECT_FLOAT_EQ(Pick(modes, 60.0f, 60.0f), 60.0f);
  const std::vector<SDL_DisplayMode> fast = {Mode(1920, 1080, 144.0f), Mode(1920, 1080, 120.0f),
                                             Mode(1920, 1080, 60.0f)};
  EXPECT_FLOAT_EQ(Pick(fast, 60.0f, 120.0f), 60.0f);
}

// Bug report #419: a 240 Hz G-Sync screen keeps 240 Hz for 60 and 120 frames.
TEST(ExclusiveMode, FastestWholeMultiple) {
  const std::vector<SDL_DisplayMode> modes = {Mode(1920, 1080, 239.76f), Mode(1920, 1080, 200.0f),
                                              Mode(1920, 1080, 144.0f), Mode(1920, 1080, 120.0f),
                                              Mode(1920, 1080, 60.0f)};
  EXPECT_FLOAT_EQ(Pick(modes, 239.76f, 120.0f), 239.76f);
  EXPECT_FLOAT_EQ(Pick(modes, 239.76f, 60.0f), 239.76f);
  EXPECT_FLOAT_EQ(Pick(modes, 239.76f, 180.0f), 200.0f);
}

TEST(ExclusiveMode, SlowerModesStillTaken) {
  const std::vector<SDL_DisplayMode> modes = {Mode(1920, 1080, 144.0f), Mode(1920, 1080, 120.0f),
                                              Mode(1920, 1080, 100.0f), Mode(1920, 1080, 60.0f)};
  EXPECT_FLOAT_EQ(Pick(modes, 144.0f, 60.0f), 120.0f);
  EXPECT_FLOAT_EQ(Pick(modes, 144.0f, 120.0f), 120.0f);
  EXPECT_FLOAT_EQ(Pick(modes, 144.0f, 180.0f), 144.0f);
}

// Bug report #1189: a 165 Hz laptop screen with no 120 Hz mode went to 60 Hz for 60 frames and stuttered.
TEST(ExclusiveMode, FastDesktopNotLeftForTheFrameRateItself) {
  const std::vector<SDL_DisplayMode> laptop = {Mode(1920, 1080, 165.0f), Mode(1920, 1080, 60.0f),
                                               Mode(1920, 1080, 59.94f)};
  EXPECT_FLOAT_EQ(Pick(laptop, 165.0f, 60.0f), 165.0f);
  EXPECT_FLOAT_EQ(Pick(laptop, 165.0f, 180.0f), 165.0f);
  // Twice the frames is still taken, and so is the frame rate itself on a desktop not much faster.
  const std::vector<SDL_DisplayMode> with120 = {Mode(1920, 1080, 165.0f), Mode(1920, 1080, 120.0f),
                                                Mode(1920, 1080, 60.0f)};
  EXPECT_FLOAT_EQ(Pick(with120, 165.0f, 60.0f), 120.0f);
  EXPECT_FLOAT_EQ(Pick(with120, 165.0f, 120.0f), 120.0f);
  // Nor for a slower mode that is no multiple.
  const std::vector<SDL_DisplayMode> with100 = {Mode(1920, 1080, 165.0f), Mode(1920, 1080, 100.0f),
                                                Mode(1920, 1080, 60.0f)};
  EXPECT_FLOAT_EQ(Pick(with100, 165.0f, 60.0f), 165.0f);
  const std::vector<SDL_DisplayMode> slow = {Mode(1920, 1080, 75.0f), Mode(1920, 1080, 60.0f)};
  EXPECT_FLOAT_EQ(Pick(slow, 75.0f, 60.0f), 60.0f);
}

TEST(ExclusiveMode, DesktopWhenNothingElse) {
  EXPECT_FLOAT_EQ(Pick({}, 75.0f, 60.0f), 75.0f);
  EXPECT_FLOAT_EQ(Pick({Mode(2560, 1440, 60.0f)}, 75.0f, 60.0f), 75.0f);
  const SDL_DisplayMode desktop = Mode(1920, 1080, 59.94f);
  EXPECT_FLOAT_EQ(aurora::window::pick_exclusive_mode(nullptr, 0, desktop, 60.0f).refresh_rate, 59.94f);
}

// Bug report #885: on Linux an Exclusive that picks the desktop's own mode skips SDL's mode switch. The reporter's
// 120 Hz desktop for 60 frames (and 120) picks the desktop's mode; a slower multiple on a faster screen does not.
TEST(ExclusiveMode, DesktopModeIsKnown) {
  const SDL_DisplayMode desktop = Mode(2560, 1440, 120.0f);
  std::vector<SDL_DisplayMode> list = {Mode(2560, 1440, 120.0f), Mode(2560, 1440, 60.0f)};
  std::vector<const SDL_DisplayMode*> modes;
  for (const SDL_DisplayMode& mode : list) {
    modes.push_back(&mode);
  }
  using aurora::window::is_desktop_mode;
  using aurora::window::pick_exclusive_mode;
  EXPECT_TRUE(is_desktop_mode(pick_exclusive_mode(modes.data(), 2, desktop, 60.0f), desktop));
  EXPECT_TRUE(is_desktop_mode(pick_exclusive_mode(modes.data(), 2, desktop, 120.0f), desktop));
  EXPECT_TRUE(is_desktop_mode(pick_exclusive_mode(nullptr, 0, desktop, 60.0f), desktop));
  const SDL_DisplayMode fast = Mode(1920, 1080, 239.76f);
  EXPECT_FALSE(is_desktop_mode(Mode(1920, 1080, 120.0f), fast));
  EXPECT_FALSE(is_desktop_mode(Mode(1280, 720, 239.76f), fast));
}
