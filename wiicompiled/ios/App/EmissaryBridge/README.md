# libEmissaryRecomp.a

`wiicompiled/runtime`'s `WiiCompiled` target, built with `-DMKW_IOS_EMBEDDED=ON` (PublicProducts.cmake), merged
with every static library it links against (SDL3, aurora, Brawl Online's core, GekkoNet, abseil, mbedtls,
curl/enet/SFML, etc. - `libtool -static` doesn't pull a static library's own dependencies in automatically the
way a final executable link does, so they all have to be merged in up front here instead). `libtool -static`
also doesn't fail on the kind of across-archive symbol duplication a final link would catch, so this is not by
itself proof that the result links clean into an app - see "Verifying it links" below.

Not committed here (`.gitignore`): like `../DolphinBridge/libdolphinbridge.dylib`, it's a large build artifact
that has to match the exact engine commit the app is linked against, hand-copied in rather than tracked.

`EmissaryBridge.h` *is* committed - it's small, and it's the one thing Swift actually needs to see (via the
bridging header) to call into this.

## Building and merging it in

From a configured `build/ios-device/native` (or any `-DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_SYSROOT=iphoneos`
build directory for the real device - the Simulator is a dead end for the engine itself, see
emissaryrecomp_ios_build_notes.md):

    cmake -DMKW_IOS_EMBEDDED=ON build/ios-device/native
    ninja -C build/ios-device/native WiiCompiled
    cmake -DMKW_IOS_EMBEDDED=OFF build/ios-device/native   # put the build dir back to the standalone .app

Then, from `build/ios-device/native`, merge `libWiiCompiled.a` with every archive it depends on into one file
(the archive list below is exactly WiiCompiled's own link-library list minus system `.tbd`s, extracted from
`build.ninja`'s `WiiCompiled.app/WiiCompiled` rule - regenerate it the same way if the dependency set ever
changes, rather than hand-maintaining it):

    { echo libWiiCompiled.a; grep "^build WiiCompiled.app/WiiCompiled:" build.ninja \
        | grep -o '[A-Za-z0-9_./-]*\.a' | sort -u | grep -v '^/Applications' | grep -v '^WiiCompiled\.a$'; } \
      > /tmp/archives.txt
    libtool -static -filelist /tmp/archives.txt -o libEmissaryRecomp.a
    cp libEmissaryRecomp.a ../../../wiicompiled/ios/App/EmissaryBridge/libEmissaryRecomp.a

**Use `-filelist`, not a plain argument list** - `$ARCHIVES` (an 80-entry, newline-separated shell variable) is
not word-split by zsh the way it would be by bash, so passing it unquoted as `libtool -static ... $ARCHIVES`
silently hands libtool one giant mangled pathname instead of 80 separate ones (`cannot open() '...', errno=63`,
and a suspiciously small output file that's missing almost everything) - a filelist sidesteps the whole
word-splitting question, and also avoids any `ARG_MAX` concern from a command line this long.

## Verifying it links

Confirmed 2026-12-11: `lipo -info libEmissaryRecomp.a` → arm64; `ar -t libEmissaryRecomp.a | wc -l` → 1639
objects; `nm -g libEmissaryRecomp.a | grep EmissaryBridge_` shows `EmissaryBridge_Start`/`_IsRunning` defined
(`T`), `Aurora_SetIOSHostWindowScene` both defined and referenced (expected: `main.cpp`'s object defines it,
`EmissaryBridge.cpp`'s references it, both are in here now). This confirms the merge produced a complete,
correctly-architected archive with the right symbols - it does **not** yet confirm the whole thing links
cleanly into `BrawlOnlineLauncher` (duplicate-symbol clashes only surface at that final link, e.g. against
anything `DolphinBridge.dylib`/its own dependencies also happen to define) - that check is the next step after
wiring this into `project.yml`.
