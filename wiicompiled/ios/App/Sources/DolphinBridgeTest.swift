import Foundation

/// Smoke test for the Dolphin iOS bridge (brawlonline.net/dolphin/Source/iOS/bridge/DolphinBridge.h, linked in
/// as libdolphinbridge.dylib): calls DolphinBridge_Init, then a Set/Get round-trip on the in-memory CurrentRun
/// layer (layer 4 - never touches disk, so this is safe to run even before any real Dolphin User folder setup
/// is decided on). Exists only to prove the bridge links and runs on-device; delete once a real config screen
/// exercises it instead.
enum DolphinBridgeTest {
    private static let layerCurrentRun: Int32 = 4

    /// Returns a human-readable line for display (LauncherViewController shows this in an alert on launch).
    static func run() -> String {
        let fm = FileManager.default
        guard let support = try? fm.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true) else {
            return "DolphinBridge: couldn't resolve Application Support directory"
        }
        let userDir = support.appendingPathComponent("DolphinUser")
        try? fm.createDirectory(at: userDir, withIntermediateDirectories: true)

        userDir.path.withCString { DolphinBridge_Init($0) }

        let testValue = "ios-bridge-\(Int.random(in: 0..<1_000_000))"
        "Dolphin".withCString { file in
            "BridgeTest".withCString { section in
                "smokeTestKey".withCString { key in
                    testValue.withCString { value in
                        DolphinBridge_SetString(layerCurrentRun, file, section, key, value)
                    }
                }
            }
        }

        var readBack = ""
        "Dolphin".withCString { file in
            "BridgeTest".withCString { section in
                "smokeTestKey".withCString { key in
                    "".withCString { defaultValue in
                        if let cString = DolphinBridge_GetString(layerCurrentRun, file, section, key, defaultValue) {
                            readBack = String(cString: cString)
                        }
                    }
                }
            }
        }

        if readBack == testValue {
            return "DolphinBridge OK: wrote/read \"\(testValue)\" via Config::Layer round-trip"
        } else {
            return "DolphinBridge MISMATCH: wrote \"\(testValue)\", read back \"\(readBack)\""
        }
    }
}
