import SwiftUI

/// A first Dolphin config screen (docs/ios.md): reads/writes real Dolphin settings through DolphinConfig (the
/// Swift wrapper around DolphinBridge.h), the same Config::Layer system DolphinQt's own settings panes and
/// Android's SettingsFragment edit - a handful of representative settings, a GFX backend picker, and a per-game
/// layer demo, to prove native UI <-> bridge wiring end to end at every layer the bridge exposes. More real
/// settings come later; this isn't meant to approach DolphinQt's full settings surface.
struct DolphinSettingsView: View {
    @Environment(\.dismiss) private var dismiss

    @State private var enableCheats: Bool
    @State private var cpuThread: Bool
    @State private var showFPS: Bool
    @State private var vsync: Bool
    @State private var gfxBackend: String
    private let availableBackends: [String]

    init() {
        DolphinConfig.initializeIfNeeded()
        _enableCheats = State(initialValue: DolphinConfig.getBool(file: "Dolphin", section: "Core", key: "EnableCheats", default: true))
        _cpuThread = State(initialValue: DolphinConfig.getBool(file: "Dolphin", section: "Core", key: "CPUThread", default: true))
        _showFPS = State(initialValue: DolphinConfig.getBool(file: "GFX", section: "Settings", key: "ShowFPS", default: true))
        _vsync = State(initialValue: DolphinConfig.getBool(file: "GFX", section: "Hardware", key: "VSync", default: false))
        let backends = DolphinConfig.availableBackends()
        availableBackends = backends
        _gfxBackend = State(initialValue: DolphinConfig.getString(file: "Dolphin", section: "Core", key: "GFXBackend", default: backends.first ?? "Null"))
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
                    Picker("Backend", selection: $gfxBackend) {
                        ForEach(availableBackends, id: \.self) { backend in
                            Text(Self.backendDisplayName(backend)).tag(backend)
                        }
                    }
                    .onChange(of: gfxBackend) { _, newValue in
                        DolphinConfig.setString(file: "Dolphin", section: "Core", key: "GFXBackend", value: newValue)
                    }
                }
                Section {
                    PerGameSettingsSection()
                }
                Section {
                    Text("Core/Graphics changes save immediately to Dolphin's own Config/Dolphin.ini and Config/GFX.ini, in this app's Application Support/DolphinUser folder.")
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

    /// OGL has no iOS context backend yet (Common/GL/GLContext.cpp - AGL.mm is macOS-only, no EGL/EAGL wired up),
    /// so it's labeled accordingly rather than hidden: Dolphin still lets it be picked (DolphinQt does too, for
    /// any compiled-in backend), it just won't do anything useful here until that's built.
    private static func backendDisplayName(_ configName: String) -> String {
        switch configName {
        case "OGL": return "OpenGL (no iOS backend yet)"
        case "Vulkan": return "Vulkan (MoltenVK)"
        case "Software Renderer": return "Software Renderer"
        case "Null": return "Null (no rendering)"
        default: return configName
        }
    }
}

/// Demonstrates the per-game layer (Config::LayerType::LocalGame): load a game's INI by ID/revision, flip a
/// setting that only applies to that game, and see DolphinBridge_IsOverridden flip to confirm it took - the same
/// loadGameInis/unloadGameInis pair Core would call around an actual game session (DolphinBridge.h), just
/// triggered by hand here since there's no disc-boot flow on iOS yet to call it automatically.
private struct PerGameSettingsSection: View {
    @State private var gameID = "GALE01"
    @State private var revision: Int32 = 0
    @State private var gameInisLoaded = false
    @State private var perGameEnableCheats = true
    @State private var isOverridden = false

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Per-Game Layer").font(.headline)

            if !gameInisLoaded {
                TextField("Game ID (e.g. GALE01)", text: $gameID)
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled()
                Stepper("Revision: \(revision)", value: $revision, in: 0...99)
                Button("Load Game INIs") {
                    DolphinConfig.loadGameInis(gameID: gameID, revision: revision)
                    gameInisLoaded = true
                    refreshFromLocalGameLayer()
                }
            } else {
                Text("Loaded: \(gameID) (rev \(revision))").foregroundStyle(.secondary)
                Toggle("Enable Cheats (this game only)", isOn: $perGameEnableCheats)
                    .onChange(of: perGameEnableCheats) { _, newValue in
                        DolphinConfig.setBool(file: "Dolphin", section: "Core", key: "EnableCheats",
                                               value: newValue, layer: DolphinConfig.layerLocalGame)
                        isOverridden = DolphinConfig.isOverridden(file: "Dolphin", section: "Core", key: "EnableCheats")
                    }
                Label(isOverridden ? "Overridden for this game" : "Using the global setting",
                      systemImage: isOverridden ? "checkmark.circle.fill" : "circle")
                    .font(.footnote)
                    .foregroundStyle(isOverridden ? .green : .secondary)
                Button("Unload Game INIs", role: .destructive) {
                    DolphinConfig.unloadGameInis()
                    gameInisLoaded = false
                    isOverridden = false
                }
            }
        }
        .padding(.vertical, 4)
    }

    private func refreshFromLocalGameLayer() {
        perGameEnableCheats = DolphinConfig.getBool(file: "Dolphin", section: "Core", key: "EnableCheats",
                                                     default: true, layer: DolphinConfig.layerLocalGame)
        isOverridden = DolphinConfig.isOverridden(file: "Dolphin", section: "Core", key: "EnableCheats")
    }
}
