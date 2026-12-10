#!/usr/bin/env bash
# The iOS app shell (docs/ios.md), the launcher-only milestone: builds wiicompiled/ios/App for the Simulator with
# brawlonline.net's launcher bundle embedded. The iOS twin of tools/android/build.ps1, scoped to what exists today
# (no EmissaryRecomp game engine linked in yet - that lands with docs/ios.md's "Core builds for iOS" milestone).
#
#   tools/ios/build.sh -LauncherBundle <brawlonline.net/launcher/release/ios> [-Simulator <name>] [-Install] [-Run]
#
# Needs: Xcode with an iOS Simulator runtime, and XcodeGen (github.com/yonaskolb/XcodeGen) on PATH - build it from
# source with `swift build -c release` if Homebrew is unavailable (its bottle install needs current Command Line
# Tools; building from source only needs the Swift toolchain Xcode already ships).
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
app_dir="$root/wiicompiled/ios/App"
simulator_name="iPad mini (A17 Pro)"
launcher_bundle=""
do_install=0
do_run=0

while [[ $# -gt 0 ]]; do
    case "$1" in
        -LauncherBundle) launcher_bundle=$2; shift 2 ;;
        -Simulator) simulator_name=$2; shift 2 ;;
        -Install) do_install=1; shift ;;
        -Run) do_run=1; shift ;;
        *) echo "unknown argument: $1" >&2; exit 1 ;;
    esac
done

command -v xcodegen >/dev/null || { echo "xcodegen not found on PATH (see this script's header)" >&2; exit 1; }

if [[ -n $launcher_bundle ]]; then
    [[ -f "$launcher_bundle/index.html" ]] || { echo "not a launcher bundle (no index.html): $launcher_bundle" >&2; exit 1; }
    echo "Launcher bundle: $launcher_bundle"
    rm -rf "$app_dir/Resources/launcher"
    mkdir -p "$app_dir/Resources/launcher"
    rsync -a --delete "$launcher_bundle/" "$app_dir/Resources/launcher/"
else
    echo "::notice::no -LauncherBundle: the app will show its \"no launcher bundle\" placeholder"
fi

echo "Generating the Xcode project (XcodeGen)"
( cd "$app_dir" && xcodegen generate )

echo "Building for the iOS Simulator"
xcodebuild -project "$app_dir/BrawlOnlineLauncher.xcodeproj" -scheme BrawlOnlineLauncher \
    -destination 'generic/platform=iOS Simulator' -configuration Debug build

app_path=$(find ~/Library/Developer/Xcode/DerivedData -path "*/Build/Products/Debug-iphonesimulator/BrawlOnlineLauncher.app" -print -quit)
[[ -n $app_path ]] || { echo "build succeeded but the .app was not found under DerivedData" >&2; exit 1; }
echo "Built: $app_path"

if [[ $do_install == 1 || $do_run == 1 ]]; then
    udid=$(xcrun simctl list devices available | grep -F "$simulator_name (" | grep -oE '[0-9A-F-]{36}' | head -1)
    [[ -n $udid ]] || { echo "no available Simulator matches \"$simulator_name\"" >&2; exit 1; }
    xcrun simctl bootstatus "$udid" -b >/dev/null 2>&1 || xcrun simctl boot "$udid"
    xcrun simctl bootstatus "$udid" -b
    xcrun simctl install "$udid" "$app_path"
    echo "Installed on $simulator_name ($udid)"
    if [[ $do_run == 1 ]]; then
        open -a Simulator --args -CurrentDeviceUDID "$udid"
        xcrun simctl launch "$udid" net.brawlonline.emissary
    fi
fi
