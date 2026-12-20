#pragma once

#include <cstdint>
#include <dolphin/pad.h>

// The app's on-screen GameCube controller (Android's TouchControls.java, iOS's TouchControls.swift): A B X Y Z
// L R, Start, the D-pad and the control and C stick regions. The app sets its state here whenever a touch
// changes it (Android over JNI, iOS through EmissaryBridge's plain C++ calls - SetEnabled/SetPad below are that
// shared, platform-neutral surface); every read of the local pads (pad.cpp's ReadLocalPads and
// PAD_HLE_PeekLocalPads) then plays it on port 1, over whatever a controller there holds. Off (the control
// device is not touch), it changes nothing.
namespace TouchPad {

void Apply(PADStatus* statuses);

// The settings' "Control device": touch (the on-screen controls, the default) or a controller (Config.toml
// [controller] control_device). Not touch, the app shows no controls and Apply changes nothing.
bool IsSelected();
void SetSelected(bool touch);
// The control device read again from Config.toml (the iOS app's next session: the launcher wrote it anew).
void ReloadSelected();

// The overlay is attached/visible (Android: TouchControls.onAttachedToWindow/onDetachedFromWindow; iOS: the
// overlay window's own lifecycle, see EmissaryBridge). false also zeroes the held state, same as a release.
void SetEnabled(bool enabled);

// buttons: PAD_BUTTON_*/PAD_TRIGGER_* bits. Sticks: -127..127, up and right positive (the GameCube's).
// Triggers: 0..255. Called whenever the overlay's held state changes (a finger moves/lifts).
void SetPad(int buttons, int stickX, int stickY, int substickX, int substickY, int triggerLeft, int triggerRight);

// The on-screen controls as they are held now, for the menus (which read controllers themselves, not the game's
// pad). false while the controls are not attached or the control device is not touch.
struct Held {
    uint16_t buttons;  // PAD_BUTTON_* bits
    int8_t stickX, stickY;
    uint8_t triggerLeft, triggerRight;
};
bool GetHeld(Held* out);

}  // namespace TouchPad
