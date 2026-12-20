#!/usr/bin/env bash
# The iOS app as an unsigned .ipa for SideStore (docs/ios.md, "Builds and releases"): SideStore, like AltStore,
# re-signs whatever it installs with the player's own Apple ID, so the release ships unsigned - the iOS twin of the
# Android release's signed APK. Builds wiicompiled/ios/App in Release for a generic iOS device with code signing
# off, then zips Payload/BrawlOnlineLauncher.app.
#
#   tools/ios/package-ipa.sh -Tag ios-v<VERSION>[-<n>] -VersionName <name> -VersionCode <code> -Out <folder>
#
# Writes <folder>/EmissaryRecomp-<tag>-iOS.ipa. Expects what the app links and bundles to be in place first:
# EmissaryBridge/libEmissaryRecomp.a (the engine, MKW_IOS_EMBEDDED), DolphinBridge/libdolphinbridge.dylib and
# Resources/launcher (brawlonline.net's launcher bundle) and Resources/PPOnline.rel with PPOnline.json (its game
# plugin and manifest; the app puts the plugin on Project+'s SD card), as for any device build. VersionCode is the Android
# versionCode scheme (major*1000000 + minor*10000 + patch*100 + n): it becomes CFBundleVersion, and the app's update
# check (AppUpdate.swift) compares release tags with it.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
app_dir="$root/wiicompiled/ios/App"
tag="" version_name="" version_code="" out=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        -Tag) tag=$2; shift 2 ;;
        -VersionName) version_name=$2; shift 2 ;;
        -VersionCode) version_code=$2; shift 2 ;;
        -Out) out=$2; shift 2 ;;
        *) echo "unknown argument: $1" >&2; exit 1 ;;
    esac
done
[[ -n $tag && -n $version_name && $version_code =~ ^[0-9]+$ && -n $out ]] ||
    { echo "usage: $0 -Tag <tag> -VersionName <name> -VersionCode <number> -Out <folder>" >&2; exit 1; }
for need in EmissaryBridge/libEmissaryRecomp.a DolphinBridge/libdolphinbridge.dylib Resources/launcher/index.html \
    Resources/PPOnline.rel Resources/PPOnline.json; do
    [[ -f "$app_dir/$need" ]] || { echo "missing $app_dir/$need (see this script's header)" >&2; exit 1; }
done
command -v xcodegen >/dev/null || { echo "xcodegen not found on PATH" >&2; exit 1; }

work=$(mktemp -d "${TMPDIR:-/tmp}/ios-ipa.XXXXXX")
trap 'rm -rf "$work"' EXIT

( cd "$app_dir" && xcodegen generate --quiet )
# MARKETING_VERSION is CFBundleShortVersionString: Apple wants up to three numbers, so the build number goes in
# CFBundleVersion (the version code) only.
xcodebuild -project "$app_dir/BrawlOnlineLauncher.xcodeproj" -scheme BrawlOnlineLauncher -configuration Release \
    -destination 'generic/platform=iOS' -archivePath "$work/app.xcarchive" archive \
    MARKETING_VERSION="${version_name%%-*}" CURRENT_PROJECT_VERSION="$version_code" \
    CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY="" DEVELOPMENT_TEAM="" \
    | grep -E '^(\*\*|error:|.*: error:)' || true
app="$work/app.xcarchive/Products/Applications/BrawlOnlineLauncher.app"
[[ -x "$app/BrawlOnlineLauncher" ]] || { echo "the archive has no app (the build failed: rerun without the filter)" >&2; exit 1; }

mkdir -p "$work/ipa/Payload" "$out"
cp -R "$app" "$work/ipa/Payload/"
ipa="$(cd "$out" && pwd)/EmissaryRecomp-$tag-iOS.ipa"
rm -f "$ipa"
( cd "$work/ipa" && zip -qry "$ipa" Payload )
echo "Built: $ipa ($(du -h "$ipa" | cut -f1)), CFBundleShortVersionString ${version_name%%-*}, CFBundleVersion $version_code"
