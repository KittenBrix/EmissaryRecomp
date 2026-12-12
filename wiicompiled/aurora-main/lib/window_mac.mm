#import <AppKit/AppKit.h>

namespace aurora::window {
// A program run unseen (window.cpp hidden_mode): an accessory app, which has no Dock icon or menu bar and is never
// activated unless one of its windows is clicked (its window never shows). After SDL made NSApp.
void mac_background_app() noexcept {
  @autoreleasepool {
    if (NSApp != nil) {
      [NSApp setActivationPolicy:NSApplicationActivationPolicyAccessory];
    }
  }
}
} // namespace aurora::window
