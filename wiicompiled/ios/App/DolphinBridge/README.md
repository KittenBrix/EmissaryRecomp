# libdolphinbridge.dylib

Built from brawlonline.net/dolphin (Source/iOS/bridge), for iOS device (arm64) or Simulator (x86_64/arm64)
depending on which `cmake`/`ninja` invocation produced it. Not committed here: it's a large build artifact that
has to match the exact Dolphin commit this app is linked against, so it's copied in by hand/by a build script
rather than tracked in git.

To (re)build and copy it in, from brawlonline.net (checked out as a sibling of this repo):

    cmake -S dolphin -B build-ios-device -G Ninja \
      -DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_SYSROOT=iphoneos -DCMAKE_OSX_ARCHITECTURES=arm64 \
      -DCMAKE_SYSTEM_PROCESSOR=arm64 -DCMAKE_OSX_DEPLOYMENT_TARGET=17.0 -DCMAKE_BUILD_TYPE=Release \
      -DENABLE_QT=OFF -DENABLE_NOGUI=OFF -DENABLE_TESTS=OFF -DENABLE_AUTOUPDATE=OFF -DENABLE_CLI_TOOL=OFF \
      -DUSE_DISCORD_PRESENCE=OFF -DENABLE_ANALYTICS=OFF -DDSPTOOL=OFF -DUSE_SYSTEM_LIBS=OFF \
      -DBRAWL_ONLINE_ROOT="$(pwd)" -DBRAWL_ONLINE_APP_VERSION=0.2.35
    ninja -C build-ios-device dolphinbridge
    cp build-ios-device/Source/iOS/bridge/libdolphinbridge.dylib \
      ../emissaryrecomp/wiicompiled/ios/App/DolphinBridge/libdolphinbridge.dylib
