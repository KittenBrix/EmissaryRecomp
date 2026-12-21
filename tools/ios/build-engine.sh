#!/usr/bin/env bash
# EmissaryRecomp's engine for the iOS app (docs/ios.md, section 1): the runtime as a static library
# (MKW_IOS_EMBEDDED) for arm64 iPhones and iPads, with Brawl Online's core in-process, merged with every static
# library it links into one archive, wiicompiled/ios/App/EmissaryBridge/libEmissaryRecomp.a, which the Xcode
# project links (-force_load). The iOS twin of the native half of tools/android/build.ps1.
#
#   tools/ios/build-engine.sh -Game <extracted disc DATA> [-BuildDir build/ios] [-Jobs N] [-CodeVariants <spec.txt>]
#                             [-Source <staged wiicompiled/runtime>] [-AppVersion <x.y.z>]
#
# 1. tools/build.py --translate-only stages the sources into <BuildDir>/source and translates the game's code there
#    (only again when the sources or the game change). -Source skips this and builds an already staged runtime
#    (a macOS build's build/macos/source/wiicompiled/runtime, say).
# 2. Brawl Online's core at brawl_online.lock's commit, in <BuildDir>/../brawl-online-ios with
#    brawl-online-core-ios.patch applied file by file (as build.ps1 does Android's).
# 3. CMake + Ninja in <BuildDir>/native, then libtool -static of libWiiCompiled.a and the archives its link uses.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
build="$root/build/ios" game="" jobs=$(sysctl -n hw.ncpu) variants="" source=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        -Game) game=$2; shift 2 ;;
        -BuildDir) build=$2; shift 2 ;;
        -Jobs) jobs=$2; shift 2 ;;
        -CodeVariants) variants=$2; shift 2 ;;
        -Source) source=$2; shift 2 ;;
        # The Brawl Online release the core reports to matchmaking (Android's build.ps1 -AppVersion: the
        # app's android.lock / ios appVersion), else brawl_online.lock's.
        -AppVersion) app_version_arg=$2; shift 2 ;;
        *) echo "unknown argument: $1" >&2; exit 1 ;;
    esac
done
mkdir -p "$build"
build=$(cd "$build" && pwd)
# tools/build.py and fetch_brawl_online.py need Python 3.10 or newer; macOS's own python3 is older.
python=$(command -v python3.13 || command -v python3.12 || command -v python3.11 || command -v python3.10 || command -v python3)

if [[ -z $source ]]; then
    [[ -f "$game/sys/main.dol" ]] || { echo "-Game: no extracted disc (sys/main.dol) in '$game'" >&2; exit 1; }
    "$python" "$root/tools/build.py" --cmake cmake --game "$game" --build-dir "$build" --jobs "$jobs" --translate-only \
        ${variants:+--code-variants "$variants"}
    source="$build/source/wiicompiled/runtime"
fi
[[ -f "$source/CMakeLists.txt" ]] || { echo "not a staged runtime: $source" >&2; exit 1; }

core="$(dirname "$build")/brawl-online-ios"
"$python" "$root/tools/fetch_brawl_online.py" "$core"
patch="$root/tools/ios/brawl-online-core-ios.patch"
for file in $(grep -oE '^diff --git a/[^ ]+' "$patch" | cut -c14-); do
    git -C "$core" apply --reverse --check --include="$file" "$patch" 2>/dev/null && continue
    # An earlier version of the patch on it (a kept build folder): the file as fetched, then this one.
    git -C "$core" apply --check --include="$file" "$patch" 2>/dev/null || git -C "$core" checkout -- "$file"
    git -C "$core" apply --whitespace=nowarn --include="$file" "$patch"
    echo "core: brawl-online-core-ios.patch applied to $file"
done
app_version=$("$python" -c "import json,sys; print(json.load(open(sys.argv[1])).get('appVersion',''))" "$root/brawl_online.lock")
if [[ -n "${app_version_arg:-}" ]]; then
    [[ "$app_version_arg" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "-AppVersion must be major.minor.patch, not $app_version_arg" >&2; exit 1; }
    app_version=$app_version_arg
fi

cmake -S "$source" -B "$build/native" -G Ninja \
    -DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_SYSROOT=iphoneos -DCMAKE_OSX_ARCHITECTURES=arm64 \
    -DCMAKE_OSX_DEPLOYMENT_TARGET="${IOS_DEPLOYMENT_TARGET:-15.0}" -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_C_FLAGS="${IOS_EXTRA_FLAGS:-}" -DCMAKE_CXX_FLAGS="${IOS_EXTRA_FLAGS:-}" -DCMAKE_OBJC_FLAGS="${IOS_EXTRA_FLAGS:-}" -DCMAKE_OBJCXX_FLAGS="${IOS_EXTRA_FLAGS:-}" \
    -DAURORA_SDL3_PROVIDER=vendor -DCMAKE_IGNORE_PREFIX_PATH='/opt/homebrew;/usr/local;/opt/X11;/usr/X11R6' \
    -DMKW_IOS_EMBEDDED=ON -DMKW_TRANSLATED_COMPILE_JOBS="$jobs" \
    -DBRAWL_ONLINE_ROOT="$core" -DBRAWL_ONLINE_APP_VERSION="$app_version" \
    -DMKW_RELEASE_VERSION="$(tr -d '\r\n ' < "$root/VERSION")"
ninja -C "$build/native" -j "$jobs" WiiCompiled

# The archives the standalone program's link would use, without the SDK's own: libtool -static keeps every object
# of each. That link line (build.ninja's WiiCompiled.app/WiiCompiled) exists only with MKW_IOS_EMBEDDED off, so a
# reconfigure writes it (and nothing is built); the next run's configure turns it on again.
cmake -DMKW_IOS_EMBEDDED=OFF "$build/native" >/dev/null
( cd "$build/native" && {
    echo libWiiCompiled.a
    grep '^build WiiCompiled.app/WiiCompiled:' build.ninja | grep -oE '[A-Za-z0-9_./-]*\.a' | sort -u |
        grep -v '^/Applications' | grep -v '^WiiCompiled\.a$'
} > archives.txt )
# Every one of them built: some (libpng16.a) are only ever built for that link, not for the WiiCompiled target.
( cd "$build/native" && grep -v '^libWiiCompiled\.a$' archives.txt | xargs ninja -j "$jobs" >/dev/null )
out="$root/wiicompiled/ios/App/EmissaryBridge/libEmissaryRecomp.a"
( cd "$build/native" && libtool -static -no_warning_for_no_symbols -filelist archives.txt -o "$out" )
# What the library is, for the app that links it (the launcher's install record of the built-in engine).
release="v$(tr -d '\r\n ' < "$root/VERSION")"
printf '{\n  "version": "%s",\n  "appVersion": "%s",\n  "commit": "%s"\n}\n' "$release" "$app_version" \
    "$(git -C "$root" rev-parse HEAD)" > "${out%.a}.json"
# What the engine reads beside its program, as cmake/PublicProducts.cmake puts it beside the desktop
# one, for the app to ship at its bundle's top (engine-assets/, which the launcher's Xcode build copies):
# the audio mixer's DSP coefficient ROM (ax_mix.cpp), a new NAND's first-run files (nand_path.h,
# wii_bootstrap) and the online menus' own fonts and art, added to Dolphin's Sys/Resources.
assets="$(dirname "$out")/engine-assets"
rm -rf "$assets" "$(dirname "$out")/dsp_coef.bin"
mkdir -p "$assets/Sys/Resources"
cp "$root/wiicompiled/runtime/assets/dsp/dsp_coef.bin" "$assets/"
cp -R "$root/wiicompiled/runtime/assets/wii" "$assets/wii_bootstrap"
for f in BarlowCondensed-BlackItalic.ttf BarlowCondensed-SemiBold.ttf BarlowCondensed-OFL.txt emissary_mask.png \
    emissary_wordmark.png locals_room.jpg locals_cover.png locals_light.jpg locals_glass.png locals_crowd.ogg; do
    cp "$root/wiicompiled/runtime/assets/brawl_online/$f" "$assets/Sys/Resources/"
done
cp "$root/wiicompiled/runtime/assets/icon/emissary.png" "$assets/Sys/Resources/"
echo "Built: $out ($(wc -l < "$build/native/archives.txt" | tr -d ' ') archives, $(du -h "$out" | cut -f1)), core appVersion $app_version"
