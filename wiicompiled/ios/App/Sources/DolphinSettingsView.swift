import SwiftUI

/// A first Dolphin config screen (docs/ios.md): reads/writes real Dolphin settings through DolphinConfig (the
/// Swift wrapper around DolphinBridge.h), the same Config::Layer system DolphinQt's own settings panes and
/// Android's SettingsFragment edit - just four representative settings for now, to prove native UI <-> bridge
/// wiring end to end. More settings (and a real per-game layer, graphics backend picker, etc.) come later.
struct DolphinSettingsView: View {
    @Environment(\.dismiss) private var dismiss

    @State private var enableCheats: Bool
    @State private var cpuThread: Bool
    @State private var showFPS: Bool
    @State private var vsync: Bool

    init() {
        DolphinConfig.initializeIfNeeded()
        _enableCheats = State(initialValue: DolphinConfig.getBool(file: "Dolphin", section: "Core", key: "EnableCheats", default: true))
        _cpuThread = State(initialValue: DolphinConfig.getBool(file: "Dolphin", section: "Core", key: "CPUThread", default: true))
        _showFPS = State(initialValue: DolphinConfig.getBool(file: "GFX", section: "Settings", key: "ShowFPS", default: true))
        _vsync = State(initialValue: DolphinConfig.getBool(file: "GFX", section: "Hardware", key: "VSync", default: false))
    }

    var body: some View {
        NavigationView {
            List {
                Section("Core") {
                    Toggle("Enable Cheats", isOn: $enableCheats)
                        .onChange(of: enableCheats) { _, newValue in
                            DolphinConfig.setBool(file: "Dolphin", section: "Core", key: "EnableCheats", value: newValue)
                        }
                    Toggle("Dual Core", isOn: $cpuThread)
                        .onChange(of: cpuThread) { _, newValue in
                            DolphinConfig.setBool(file: "Dolphin", section: "Core", key: "CPUThread", value: newValue)
                        }
                }
                Section("Graphics") {
                    Toggle("Show FPS", isOn: $showFPS)
                        .onChange(of: showFPS) { _, newValue in
                            DolphinConfig.setBool(file: "GFX", section: "Settings", key: "ShowFPS", value: newValue)
                        }
                    Toggle("VSync", isOn: $vsync)
                        .onChange(of: vsync) { _, newValue in
                            DolphinConfig.setBool(file: "GFX", section: "Hardware", key: "VSync", value: newValue)
                        }
                }
                Section {
                    Text("Changes save immediately to Dolphin's own Config/Dolphin.ini and Config/GFX.ini, in this app's Application Support/DolphinUser folder.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
            }
            .navigationTitle("Dolphin Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
        }
    }
}
