#!/usr/bin/env bash
# The BrawlOnline app's release APK without EmissaryRecomp's native build (Linux or macOS; build.ps1 does both on Windows):
# this folder's app (wiicompiled/android), the launcher, the game plugin, the launcher's native libraries and Dolphin.
# EmissaryRecomp's program is not in the APK, the app downloads its pack (EmissaryPack.java), so the app needs no wait for
# it: brawlonline.net's android.yml builds the two beside each other, and the pack only when something in it changed.
#
#   tools/android/app.sh --dolphin <brawlonline.net> --launcher <dir> --plugins <dir> --app-version 0.2.77 \
#     --version-name 0.2.77-1 --version-code 27701 [--library <lib.so>]... [--pack <EmissaryRecomp-...-arm64.zip>]
#
# --library: libbrawlskins.so, libbrawlbackend.so. --pack: EmissaryRecomp in the APK (build.ps1 -EmissaryInApk).
# Needs ANDROID_HOME with what build.gradle and Dolphin's library.gradle.kts name, a JDK 17, and gradle 9.6 (GRADLE, else
# gradle on PATH). The release key, the update feeds and DOLPHIN_CCACHE are read from the environment, as by build.ps1.
# Out: build/apk/emissary-arm64-v8a-release.apk.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
abi=arm64-v8a
dolphin='' launcher='' plugins='' app_version='' version_name='' version_code='' pack='' libraries=()
while [ $# -gt 0 ]; do
  [ $# -ge 2 ] || { echo "$1 needs a value" >&2; exit 2; }
  case $1 in
    --dolphin) dolphin=$2 ;;
    --launcher) launcher=$2 ;;
    --plugins) plugins=$2 ;;
    --app-version) app_version=$2 ;;
    --version-name) version_name=$2 ;;
    --version-code) version_code=$2 ;;
    --library) libraries+=("$2") ;;
    --pack) pack=$2 ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
  shift 2
done
for name in dolphin launcher plugins app_version version_name version_code; do
  [ -n "${!name}" ] || { echo "--${name//_/-} is missing" >&2; exit 2; }
done
[[ $app_version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "--app-version must be major.minor.patch, not $app_version" >&2; exit 2; }
dolphin_android=$(cd "$dolphin/dolphin/Source/Android" && pwd)
[ -f "$dolphin_android/app/library.gradle.kts" ] || { echo "no Brawl Online Dolphin in $dolphin" >&2; exit 1; }
[ -f "$launcher/index.html" ] || { echo "no launcher bundle in $launcher (npm run build:android)" >&2; exit 1; }
for file in PPOnline.rel PPOnline.json; do
  [ -f "$plugins/$file" ] || { echo "no $file in $plugins (npm run stage:plugin)" >&2; exit 1; }
done

# Staged as build.ps1 stages it (app/build.gradle's jniLibs and assets folders).
app=$root/wiicompiled/android
native=$app/native
rm -rf "$native"
mkdir -p "$native/jniLibs/$abi" "$native/assets/plugins"
cp -R "$launcher" "$native/assets/launcher"
cp "$plugins/PPOnline.rel" "$plugins/PPOnline.json" "$native/assets/plugins/"
for library in ${libraries[@]+"${libraries[@]}"}; do
  cp "$library" "$native/jniLibs/$abi/"
  echo "library: $library"
done
if [ -n "$pack" ]; then
  unpacked=$(mktemp -d)
  unzip -q "$pack" -d "$unpacked"
  cp "$unpacked/lib/libmain.so" "$native/jniLibs/$abi/"
  cp -R "$unpacked/runtime" "$native/assets/runtime"
  rm -rf "$unpacked"
  echo "EmissaryRecomp in the APK: $pack"
fi

echo "sdk.dir=${ANDROID_HOME:?}" > "$app/local.properties"
[ -n "${EMISSARY_KEYSTORE:-}" ] || echo "no EMISSARY_KEYSTORE: the release APK is signed with the debug key" >&2
"${GRADLE:-gradle}" -p "$app" assembleRelease "-Pabis=$abi" "-PversionName=$version_name" "-PversionCode=$version_code" \
  "-PbrawlOnlineDolphin=$dolphin_android" "-PbrawlOnlineVersion=$app_version" --no-daemon --console=plain
mkdir -p "$root/build/apk"
cp "$app/app/build/outputs/apk/release/app-release.apk" "$root/build/apk/emissary-$abi-release.apk"
ls -l "$root/build/apk/emissary-$abi-release.apk"
