---
name: feedback-dont-chase-test-tooling-bugs
description: "On the emissaryrecomp iOS port, don't sink repeated loop ticks into test-harness-only problems (e.g. XCUITest coordinate calibration); find a bypass and move to real parity items"
metadata:
  type: feedback
---

When a problem only affects the automated test harness (not players), stop after a couple of failed attempts and
look for a way around it instead of iterating on it. The user said "stop chasing the coordinate bug, move to touch
controls verification" (2026-12-13) after ~4 loop ticks spent trying to calibrate XCUITest raw-coordinate taps
onto the engine's "First time settings" dialog.

**Why:** the coordinate mapping was a test-tooling detail with no player-facing impact; meanwhile real parity items
(touch controls verification on a live match) were waiting. The dialog turned out to be bypassable in one line
(`[video] first_time_settings_shown = true` in Config.toml, read by `FirstTimeSettingsWanted()` in
`settings_menu.inc`) - reading the source for a skip switch would have been faster than calibrating taps.

**How to apply:** in [[emissaryrecomp-ios-port]] work, when an automation obstacle stalls a second time, grep the
engine source for a config/env switch that skips the obstacle (`BRAWL_*` env vars, Config.toml keys) before
building more diagnostics. Spend loop ticks on parity items from `docs/ios.md`'s "remaining order" list.
