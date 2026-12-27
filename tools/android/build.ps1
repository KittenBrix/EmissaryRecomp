<#
Builds Emissary for Android (arm64-v8a) and, with -Install, installs it on the connected device.

    powershell -ExecutionPolicy Bypass -File tools\android\build.ps1 [-Jobs 16] [-Install] [-SkipNative] [-Release]

Steps:
  1. tools/build.py --translate-only: the host side (the .NET translator) translates main.dol and the
     RELs into build/source/wiicompiled/generated, as a desktop build does.
  2. The runtime in build/source/wiicompiled/runtime, configured with the NDK's toolchain for
     arm64-v8a (API 30: memfd_create), static libc++, SDL built from source: libmain.so.
  3. Staging: stripped libmain.so into wiicompiled/android/native/jniLibs/arm64-v8a, and the runtime's
     data files (dsp_coef.bin, cacert.pem, wii_bootstrap/) into native/assets/runtime.
  4. Gradle (downloaded once into toolchain/) assembles the debug APK, or with -Release the release APK,
     signed with the key EMISSARY_KEYSTORE names (docs/android.md, "Releases").

Needs: the Windows host toolchain (toolchain/: llvm-mingw, CMake, Ninja; fetched by
wiicompiled/Launcher/Prepare-PortableTools.ps1 when missing), Python 3.12 (toolchain/py312 or on PATH), an
extracted disc (Disc/DATA, or -Game), and the Android SDK with NDK 29 and a JDK 17.
#>
[CmdletBinding()]
param(
    [int]$Jobs = 16,
    [switch]$Install,
    [switch]$SkipNative,
    [switch]$KeepGoing,
    # The rollback benchmark's probe in the core (tools/rollback_bench/bench.py instrument): for measuring re-runs on a
    # device (PPR_UNIFIED_BENCH_* in debug.env, a replay through BRAWL_ONLINE_REPLAY_COMM).
    [switch]$BenchProbe,
    # Project+'s code variants (docs/performance.md): a spec.txt made with tools/pplus_variants.py, or on a phone as
    # docs/android.md says. Default: EMISSARY_CODE_VARIANTS when set. Never public (P+'s code); keep it under build/.
    [string]$CodeVariants = $env:EMISSARY_CODE_VARIANTS,
    # Brawl Online's launcher for the app's start screen: a brawlonline.net launcher's `npm run build:android` output
    # (launcher/release/android). Default: BRAWL_LAUNCHER_ANDROID, else ..\bo-android-platform's when built. Without
    # it the app starts the game directly.
    [string]$LauncherBundle = $env:BRAWL_LAUNCHER_ANDROID,
    # Brawl Online's game plugin, for the setup screen's "Download Project+" (ProjectPlusDownload.java puts it on P+'s
    # card): a folder with PPOnline.rel and PPOnline.json, as a brawlonline.net launcher's `npm run stage:plugin`
    # makes (launcher/release/plugins) or an installed launcher has (resources/plugins). Default: BRAWL_ONLINE_PLUGINS,
    # else ..\bo-android-platform's staged one. Without it that button is not shown.
    [string]$Plugins = $env:BRAWL_ONLINE_PLUGINS,
    # The launcher's Skins page's library (app/SkinsNative.java): libbrawlskins.so for -Abi, built from a brawlonline.net
    # launcher/src-tauri/android. Default: BRAWL_ONLINE_SKINS. Without it the page says the build has no skins.
    [string]$SkinsLibrary = $env:BRAWL_ONLINE_SKINS,
    # The desktop's backend (app/BackendNative.java): libbrawlbackend.so for -Abi, built from a brawlonline.net
    # launcher/src-tauri/android-backend. Default: BRAWL_ONLINE_BACKEND. Without it Settings has no switch to it.
    [string]$BackendLibrary = $env:BRAWL_ONLINE_BACKEND,
    # arm64-v8a (phones), or x86_64 (the emulator, natively: no ARM translation; SSE4.2 baseline, as
    # emulators hide AVX). Each ABI has its own build directory and jniLibs folder; the APK carries
    # every ABI built so far, and a device runs its preferred one.
    [ValidateSet('arm64-v8a', 'x86_64')] [string]$Abi = 'arm64-v8a',
    [string]$BrawlOnline = 'lock',
    # Brawl Online's Dolphin, which the app carries beside EmissaryRecomp (the launcher's "Play Project+ with" picks one):
    # a brawlonline.net checkout with Dolphin's Android library build (dolphin/Source/Android/app/library.gradle.kts)
    # and Dolphin's submodules; built with NDK 30 and SDK platform 37. Default: BRAWL_ONLINE_DOLPHIN, else -BrawlOnline
    # when it is a checkout, else ..\bo-android-platform. -NoDolphin: an EmissaryRecomp-only app (quicker to build).
    [string]$Dolphin = $env:BRAWL_ONLINE_DOLPHIN,
    [switch]$NoDolphin,
    # EmissaryRecomp's program (libmain.so) and runtime files inside the APK, as before BrawlOnline downloaded them
    # (app/EmissaryPack.java): for development, no pack to publish and download. Without it they are left out of
    # the APK and go into build\apk\EmissaryRecomp-v<VERSION>-Android-<abi>.zip, the pack a release carries.
    [switch]$EmissaryInApk,
    # Only EmissaryRecomp's Android pack (build\apk\EmissaryRecomp-v<VERSION>-Android-<abi>.zip and
    # manifest-android.json): no launcher, plugin, Dolphin or APK. What EmissaryRecomp's own release carries
    # (.github/workflows/release.yml, android-pack) for the BrawlOnline app to download.
    [switch]$PackOnly,
    # The native build's folder under build\ (default android-arm64 / android-x86_64): another one keeps a differently
    # configured build (an experiment's) from rebuilding this one from scratch.
    [string]$BuildName = '',
    # The ABIs the APK packs (staged ones only): 'arm64-v8a' alone makes a phone-only APK about half the size.
    [string]$ApkAbis = 'arm64-v8a,x86_64',
    # Default: D:\WinPrograms\Android\{sdk,jdk17} when there, else ANDROID_HOME / ANDROID_SDK_ROOT and
    # JAVA_HOME_17_X64 / JAVA_HOME.
    [string]$Sdk = '',
    [string]$Jdk = '',
    [string]$NdkVersion = '29.0.14206865',
    # Gradle 9.6 for the Android Gradle Plugin 9.2 Brawl Online's Dolphin needs (wiicompiled/android/build.gradle).
    [string]$GradleVersion = '9.6.1',
    [string[]]$NativeArgs = @(),
    # The extracted disc's DATA folder. Default: EMISSARY_GAME, else Disc\DATA.
    [string]$Game = $env:EMISSARY_GAME,
    # The release APK (not debuggable: tools\android\device.ps1's run-as needs a debug build), signed with
    # EMISSARY_KEYSTORE when set, else with the debug key.
    [switch]$Release,
    # The app's version: versionName (default: VERSION) and versionCode (default 1; must grow for an update to install).
    [string]$VersionName = '',
    [int]$VersionCode = 0,
    # The Brawl Online release the core says it is (matchmaking's appVersion; Dolphin's too): default brawl_online.lock's.
    # brawlonline.net's android.yml passes its android.lock's, the launcher release its APK matches.
    [string]$AppVersion = ''
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot\..\..").Path
if (-not $AppVersion) { $AppVersion = (Get-Content (Join-Path $root 'brawl_online.lock') -Raw | ConvertFrom-Json).appVersion }
if ($AppVersion -notmatch '^\d+\.\d+\.\d+$') { throw "AppVersion must be major.minor.patch, not $AppVersion" }
$toolchain = Join-Path $root 'toolchain'
$build = Join-Path $root 'build'
$androidBuild = Join-Path $build $(if ($BuildName) { $BuildName } elseif ($Abi -eq 'x86_64') { 'android-x86_64' } else { 'android-arm64' })
$app = Join-Path $root 'wiicompiled\android'
$logs = Join-Path $build 'logs'
New-Item -ItemType Directory -Force $logs | Out-Null

function CMakePath([string]$Path) { [IO.Path]::GetFullPath($Path).Replace('\', '/') }

# Native programs print status on stderr; PowerShell 5.1 would turn those lines into errors.
function Run([string]$Log, [string]$Exe, [string[]]$Arguments) {
    Write-Host "+ $Exe $($Arguments -join ' ')"
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $Exe @Arguments 2>&1 | ForEach-Object { "$_" } | Tee-Object -FilePath (Join-Path $logs $Log) | Select-Object -Last 0
    $code = $LASTEXITCODE
    $ErrorActionPreference = $previous
    if ($code -ne 0) {
        Get-Content (Join-Path $logs $Log) | Select-String -Pattern ' error[: ]|FAILED|Error|error:' |
            Select-Object -First 25 | ForEach-Object Line
        throw "$Exe failed ($code); log: $(Join-Path $logs $Log)"
    }
}

function FirstOf([string[]]$Paths) { foreach ($p in $Paths) { if ($p -and (Test-Path $p)) { return (Resolve-Path $p).Path } }; return $null }
if (-not $Sdk) { $Sdk = FirstOf @('D:\WinPrograms\Android\sdk', $env:ANDROID_HOME, $env:ANDROID_SDK_ROOT) }
if (-not $Jdk) { $Jdk = FirstOf @('D:\WinPrograms\Android\jdk17', $env:JAVA_HOME_17_X64, $env:JAVA_HOME) }
if (-not $Sdk) { throw 'no Android SDK: pass -Sdk or set ANDROID_HOME' }
if (-not $Jdk) { throw 'no JDK 17: pass -Jdk or set JAVA_HOME' }
$ndk = Join-Path $Sdk "ndk\$NdkVersion"
if (-not (Test-Path (Join-Path $ndk 'build\cmake\android.toolchain.cmake'))) {
    throw "NDK missing: $ndk (sdkmanager `"ndk;$NdkVersion`")"
}
# The host toolchain (as tools\build-brawl.ps1 fetches it), and Python 3.12: the portable one in toolchain\py312 when
# there, else the one on PATH.
if (-not (Test-Path (Join-Path $toolchain 'llvm-mingw\bin\clang++.exe'))) {
    & (Join-Path $root 'wiicompiled\Launcher\Prepare-PortableTools.ps1') -Destination $toolchain
}
$pythonDir = FirstOf @((Join-Path $toolchain 'py312\tools'))
if (-not $pythonDir) { $pythonDir = Split-Path (Get-Command python -ErrorAction Stop).Source }
$gitDir = Split-Path (FirstOf @('C:\Program Files\Git\cmd\git.exe', (Get-Command git -ErrorAction SilentlyContinue).Source))
$env:PATH = "$pythonDir;$toolchain\llvm-mingw\bin;$toolchain\CMake\bin;$toolchain\Ninja;$gitDir;$env:SystemRoot\System32;$env:SystemRoot;$env:SystemRoot\System32\WindowsPowerShell\v1.0"
if (-not $Game) { $Game = Join-Path $root 'Disc\DATA' }
$cmake = Join-Path $toolchain 'CMake\bin\cmake.exe'
$ninja = Join-Path $toolchain 'Ninja\ninja.exe'

if (-not $SkipNative) {
    # 1. Translation (host).
    $translate = @((Join-Path $root 'tools\build.py'), '--cmake', $cmake, "--jobs=$Jobs", '--translate-only',
        '--game', $Game)
    if ($CodeVariants) {
        $translate += @('--code-variants', (Resolve-Path $CodeVariants).Path)
        "code variants: $CodeVariants"
    }
    $savedVariants = $env:EMISSARY_CODE_VARIANTS
    $env:EMISSARY_CODE_VARIANTS = $null  # only what -CodeVariants says
    Run 'translate.log' 'python' $translate
    $env:EMISSARY_CODE_VARIANTS = $savedVariants

    # Brawl Online's core, in-process (as the desktop releases): at brawl_online.lock's commit, or a
    # brawlonline.net checkout given with -BrawlOnline.
    $lock = Get-Content (Join-Path $root 'brawl_online.lock') -Raw | ConvertFrom-Json
    if ($BrawlOnline -eq 'lock') {
        # Its own copy (the desktop build's build/brawl-online stays as fetched), with the Android
        # changes the pinned core does not have yet (brawl-online-core-android.patch: the platform
        # "android" mm holds it to, logcat, the AndroidCommon stand-in). Once the lock names a core
        # that has them, the patch is empty and this is a plain fetch.
        $core = Join-Path $build 'brawl-online-android'
        Run 'fetch-core.log' 'python' @((Join-Path $root 'tools\fetch_brawl_online.py'), $core)
        $patch = Join-Path $PSScriptRoot 'brawl-online-core-android.patch'
        $git = Join-Path $gitDir 'git.exe'
        # A rollback benchmark probe from an earlier -BenchProbe build comes out first (the file back to the commit's),
        # so the patch below is checked and applied on the file as fetched.
        $session = 'core/src/Rollback/GameplaySession.cpp'
        if (Select-String -Quiet -SimpleMatch 'UNIFIED_BENCH_INSTRUMENTED' (Join-Path $core $session)) {
            Run 'bench-probe.log' $git @('-C', $core, 'checkout', '--', $session)
            'core: rollback benchmark probe taken out'
        }
        # File by file: a file whose part is already in is left alone, so a tree where only some are (a new hunk added
        # to the patch, a file checked out again) gets the rest.
        $ErrorActionPreference = 'Continue'  # git's "patch does not apply" on stderr is the answer, not an error
        $files = Select-String -Path $patch -Pattern '^diff --git a/(\S+) ' | ForEach-Object { $_.Matches[0].Groups[1].Value }
        foreach ($file in $files) {
            & $git -C $core apply --reverse --check "--include=$file" $patch 2>&1 | Out-Null
            if ($LASTEXITCODE -eq 0) { continue }
            $ErrorActionPreference = 'Stop'
            Run 'patch-core.log' $git @('-C', $core, 'apply', '--whitespace=nowarn', "--include=$file", $patch)
            $ErrorActionPreference = 'Continue'
            "core: brawl-online-core-android.patch applied to $file"
        }
        $ErrorActionPreference = 'Stop'
        # -BenchProbe: the rollback benchmark's probe and replay hand-over in the core (tools/rollback_bench; inert
        # unless PPR_UNIFIED_BENCH_OUTPUT is set), on top of the patch.
        if ($BenchProbe) {
            Run 'bench-probe.log' 'python' @((Join-Path $root 'tools\rollback_bench\bench.py'), 'instrument', $core)
            'core: rollback benchmark probe in'
        }
    } else {
        $core = (Resolve-Path $BrawlOnline).Path
    }

    # 2. The NDK build. Only the NDK's clang may be found: the host llvm-mingw leaves PATH.
    $savedPath = $env:PATH
    $env:PATH = "$toolchain\CMake\bin;$toolchain\Ninja;$pythonDir;$gitDir;$env:SystemRoot\System32;$env:SystemRoot"
    try {
        $configure = @(
            '-S', (CMakePath (Join-Path $build 'source\wiicompiled\runtime')),
            '-B', (CMakePath $androidBuild),
            '-G', 'Ninja',
            "-DCMAKE_MAKE_PROGRAM=$(CMakePath $ninja)",
            "-DCMAKE_TOOLCHAIN_FILE=$(CMakePath (Join-Path $ndk 'build\cmake\android.toolchain.cmake'))",
            "-DANDROID_ABI=$Abi",
            '-DANDROID_PLATFORM=android-30',
            '-DANDROID_STL=c++_static',
            '-DCMAKE_BUILD_TYPE=Release',
            '-DAURORA_SDL3_PROVIDER=vendor',
            '-DCMAKE_POLICY_DEFAULT_CMP0168=NEW',
            "-DPython3_EXECUTABLE=$(CMakePath (Join-Path $pythonDir 'python.exe'))",
            "-DMKW_TRANSLATED_COMPILE_JOBS=$Jobs",
            "-DBRAWL_ONLINE_ROOT=$(CMakePath $core)", "-DBRAWL_ONLINE_APP_VERSION=$AppVersion",
            '-DMKW_RELEASE_VERSION=',
            # Lean memory (one masked window, inline dirty marks, no write traps), as upstream's default; stated so a
            # build folder configured before that default (flat memory) changes too. On a Pixel 7 it made rollback
            # re-runs 13% faster and halved the APK (docs/android.md).
            '-DMKW_FLAT_MEMORY=OFF', '-DMKW_LEAN_MEMORY=ON',
            # Static third-party libraries from the first configure: Aurora's extern/ builds them shared (libpng16.so,
            # which the pack does not carry) while BUILD_SHARED_LIBS is not defined yet.
            '-DBUILD_SHARED_LIBS=OFF'
        ) + $(if ($Abi -eq 'x86_64') { @('-DMKW_HOST_ISA=v2') } else { @() }) + $NativeArgs
        Run 'android-configure.log' $cmake $configure
        $buildArgs = @('--build', $androidBuild, '--target', 'WiiCompiled', '--parallel', "$Jobs")
        if ($KeepGoing) { $buildArgs += @('--', '-k', '0') }
        Run 'android-build.log' $cmake $buildArgs
    } finally {
        $env:PATH = $savedPath
    }
}

# 3. Staging.
$strip = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe'
$lib = Join-Path $androidBuild 'libmain.so'
if (-not (Test-Path $lib)) { throw "libmain.so is missing: $lib" }
$native = Join-Path $app 'native'
$libDir = Join-Path $native "jniLibs\$Abi"
if (Test-Path $libDir) { Remove-Item -Recurse -Force $libDir }
New-Item -ItemType Directory -Force $libDir | Out-Null
& $strip --strip-unneeded -o (Join-Path $libDir 'libmain.so') $lib
if ($LASTEXITCODE -ne 0) { throw 'llvm-strip failed' }
# Shared libraries libmain.so depends on that the build made itself (none expected; system ones stay out).
# libadrenotools' hook libraries are not among them: they go with the Turnip driver below.
Get-ChildItem -LiteralPath $androidBuild -Recurse -Filter '*.so' | Where-Object { $_.Name -ne 'libmain.so' -and $_.FullName -notmatch '\\CMakeFiles\\' -and $_.FullName -notmatch '\\adrenotools\\' } |
    ForEach-Object {
        & $strip --strip-unneeded -o (Join-Path $libDir $_.Name) $_.FullName
        "bundled $($_.Name)"
    }
$assets = Join-Path $native 'assets\runtime'
if ($SkinsLibrary) {
    & $strip --strip-unneeded -o (Join-Path $libDir 'libbrawlskins.so') $SkinsLibrary
    if ($LASTEXITCODE -ne 0) { throw "llvm-strip failed: $SkinsLibrary" }
    "skins: $SkinsLibrary"
}
if ($BackendLibrary) {
    & $strip --strip-unneeded -o (Join-Path $libDir 'libbrawlbackend.so') $BackendLibrary
    if ($LASTEXITCODE -ne 0) { throw "llvm-strip failed: $BackendLibrary" }
    "backend: $BackendLibrary"
}
if (Test-Path $assets) { Remove-Item -Recurse -Force $assets }
New-Item -ItemType Directory -Force $assets | Out-Null
foreach ($file in 'dsp_coef.bin', 'cacert.pem', 'initial_pipeline_cache.db') {
    $source = Join-Path $androidBuild $file
    if (Test-Path $source) { Copy-Item $source $assets } else { Write-Warning "not in the build: $file" }
}
# Brawl Online's launcher (LauncherActivity), into assets/launcher.
$launcherAssets = Join-Path $native 'assets\launcher'
if (Test-Path $launcherAssets) { Remove-Item -Recurse -Force $launcherAssets }
if (-not $LauncherBundle) {
    $sibling = Join-Path (Split-Path $root) 'bo-android-platform\launcher\release\android'
    if (Test-Path (Join-Path $sibling 'index.html')) { $LauncherBundle = $sibling }
}
if ($LauncherBundle) {
    if (-not (Test-Path (Join-Path $LauncherBundle 'index.html'))) { throw "no launcher bundle at $LauncherBundle (npm run build:android)" }
    Copy-Item $LauncherBundle $launcherAssets -Recurse
    "launcher: $LauncherBundle"
} else {
    Write-Warning 'no launcher bundle: the app starts the game directly'
}
# Brawl Online's game plugin, into assets/plugins.
$pluginAssets = Join-Path $native 'assets\plugins'
if (Test-Path $pluginAssets) { Remove-Item -Recurse -Force $pluginAssets }
if (-not $Plugins) {
    $sibling = Join-Path (Split-Path $root) 'bo-android-platform\launcher\release\plugins'
    if (Test-Path (Join-Path $sibling 'PPOnline.rel')) { $Plugins = $sibling }
}
if ($Plugins) {
    foreach ($file in 'PPOnline.rel', 'PPOnline.json') {
        if (-not (Test-Path (Join-Path $Plugins $file))) { throw "no $file in $Plugins (npm run stage:plugin)" }
    }
    New-Item -ItemType Directory -Force $pluginAssets | Out-Null
    Copy-Item (Join-Path $Plugins 'PPOnline.rel'), (Join-Path $Plugins 'PPOnline.json') $pluginAssets
    "plugin: $Plugins"
} else {
    Write-Warning 'no game plugin: the setup screen cannot download Project+'
}
# Brawl Online's Sys/ (Rollback's data, the UI's fonts and art), as desktop builds keep beside the program.
foreach ($dir in 'wii_bootstrap', 'Sys') {
    if (Test-Path (Join-Path $androidBuild $dir)) { Copy-Item (Join-Path $androidBuild $dir) $assets -Recurse }
    else { Write-Warning "not in the build: $dir" }
}
# Mesa Turnip, the open-source Vulkan driver for Qualcomm Adreno GPUs (Settings > Graphics > GPU driver), with the
# libadrenotools hook libraries that load it in place of the phone's driver (aurora's lib/gpu/gpu.cpp). A pinned
# build, checked by hash, downloaded once into build/. arm64 only: Adreno phones are arm64.
if ($Abi -eq 'arm64-v8a') {
    $turnipUrl = 'https://github.com/K11MCH1/AdrenoToolsDrivers/releases/download/v26.0.0-rc08/Turnip_v26.0.0_R8.zip'
    $turnipHash = 'E634DB0F929E2205E95511C769071817D0390180EC72C8E690BC76375E813715'
    $turnipZip = Join-Path $root 'build\turnip\Turnip_v26.0.0_R8.zip'
    if (-not (Test-Path $turnipZip) -or (Get-FileHash $turnipZip -Algorithm SHA256).Hash -ne $turnipHash) {
        New-Item -ItemType Directory -Force (Split-Path $turnipZip) | Out-Null
        Invoke-WebRequest -Uri $turnipUrl -OutFile $turnipZip -UseBasicParsing
        if ((Get-FileHash $turnipZip -Algorithm SHA256).Hash -ne $turnipHash) { throw "Turnip download does not match its hash: $turnipZip" }
    }
    $turnipDir = Join-Path $assets 'gpu_drivers\turnip'
    New-Item -ItemType Directory -Force $turnipDir | Out-Null
    $unpacked = Join-Path $root 'build\turnip\unpacked'
    if (Test-Path $unpacked) { Remove-Item -Recurse -Force $unpacked }
    Expand-Archive -LiteralPath $turnipZip -DestinationPath $unpacked
    $meta = Get-Content -Raw (Join-Path $unpacked 'meta.json') | ConvertFrom-Json
    Copy-Item (Join-Path $unpacked $meta.libraryName) (Join-Path $turnipDir 'libvulkan_turnip.so')
    Copy-Item (Join-Path $unpacked 'meta.json') $turnipDir
    Get-ChildItem -LiteralPath (Join-Path $androidBuild 'adrenotools') -Recurse -Filter '*.so' | Where-Object { $_.FullName -notmatch '\\CMakeFiles\\' } |
        ForEach-Object { & $strip --strip-unneeded -o (Join-Path $turnipDir $_.Name) $_.FullName }
    "staged Turnip: $($meta.name)"
}
'{0:N1} MB libmain.so' -f ((Get-Item (Join-Path $libDir 'libmain.so')).Length / 1MB)

# EmissaryRecomp's pack (app/EmissaryPack.java): lib/libmain.so, runtime/ (as staged above) and manifest.json, what
# BrawlOnline downloads from the release; manifest-android.json is the same manifest beside it on the release.
$packVersion = 'v' + (Get-Content (Join-Path $root 'VERSION') -Raw).Trim()
$packAbi = if ($Abi -eq 'arm64-v8a') { 'arm64' } else { 'x86_64' }
$packLock = Get-Content (Join-Path $root 'brawl_online.lock') -Raw | ConvertFrom-Json
$packDir = Join-Path $build "pack\$Abi"
if (Test-Path $packDir) { Remove-Item -Recurse -Force $packDir }
New-Item -ItemType Directory -Force (Join-Path $packDir 'lib') | Out-Null
Copy-Item (Join-Path $libDir 'libmain.so') (Join-Path $packDir 'lib')
Copy-Item $assets (Join-Path $packDir 'runtime') -Recurse
$packBytes = (Get-ChildItem -LiteralPath $packDir -Recurse -File | Measure-Object -Sum Length).Sum
# The EmissaryRecomp commit it is built from: a runtime change between versions keeps the version, and the app takes a
# pack of the same version and core from another commit as an update (EmissaryPack.atLeast). None outside a checkout.
$packCommit = $null
try { $packCommit = (& git -C $root rev-parse HEAD 2>$null | Select-Object -First 1) } catch { }
if ($packCommit -notmatch '^[0-9a-f]{40}$') { $packCommit = $null }
$packManifest = [ordered]@{ version = $packVersion; brawlOnline = $AppVersion; protocol = $packLock.protocol;
    packFormat = 1; abi = $Abi; unpackedBytes = [long]$packBytes; commit = $packCommit } | ConvertTo-Json
[IO.File]::WriteAllText((Join-Path $packDir 'manifest.json'), $packManifest)
New-Item -ItemType Directory -Force (Join-Path $build 'apk') | Out-Null
$packZip = Join-Path $build "apk\EmissaryRecomp-$packVersion-Android-$packAbi.zip"
if (Test-Path $packZip) { Remove-Item -Force $packZip }
# Entry by entry: Windows PowerShell's ZipFile.CreateFromDirectory names them with backslashes, which unzip as such.
Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
$packStream = [IO.File]::Open($packZip, [IO.FileMode]::CreateNew)
$packArchive = New-Object IO.Compression.ZipArchive($packStream, [IO.Compression.ZipArchiveMode]::Create)
try {
    $packRoot = (Resolve-Path $packDir).Path.TrimEnd('\') + '\'
    Get-ChildItem -LiteralPath $packDir -Recurse -File | ForEach-Object {
        $name = $_.FullName.Substring($packRoot.Length).Replace('\', '/')
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($packArchive, $_.FullName, $name,
            [IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
} finally {
    $packArchive.Dispose()
    $packStream.Dispose()
}
[IO.File]::WriteAllText((Join-Path $build 'apk\manifest-android.json'), $packManifest)
'{0:N1} MB pack: {1}' -f ((Get-Item $packZip).Length / 1MB), $packZip
if ($PackOnly) {
    'PackOnly: no APK'
    return
}
if (-not $EmissaryInApk) {
    # Out of the APK: every ABI's staged program (an earlier build's too) and the runtime's files.
    Get-ChildItem (Join-Path $native 'jniLibs') -Recurse -Filter 'libmain.so' | Remove-Item -Force
    Remove-Item -Recurse -Force $assets
    'EmissaryRecomp: not in the APK (BrawlOnline downloads the pack)'
}

# 4. The APK. SDL's Java glue (app/src/main/java/org/libsdl/app) is SDL's own for the SDL aurora
# vendors, with the port's changes marked "port change" (the 64 MB SDLThread stack the guest fibers
# live in; aurora's surface-ready hook): keep them when updating SDL.
$gradleHome = Join-Path $toolchain "gradle-$GradleVersion"
if (-not (Test-Path (Join-Path $gradleHome 'bin\gradle.bat'))) {
    $zip = Join-Path $toolchain "gradle-$GradleVersion-bin.zip"
    Invoke-WebRequest -UseBasicParsing "https://services.gradle.org/distributions/gradle-$GradleVersion-bin.zip" -OutFile $zip
    Expand-Archive -Force $zip $toolchain
}
$env:JAVA_HOME = $Jdk
$env:ANDROID_HOME = $Sdk
$env:GRADLE_USER_HOME = Join-Path $toolchain 'gradle-home'
Set-Content -Path (Join-Path $app 'local.properties') -Value ("sdk.dir=" + $Sdk.Replace('\', '/')) -Encoding ASCII
# Through cmd with stdin from NUL: Gradle stops when it can't tell whether a piped stdin is a console.
$gradleBat = Join-Path $gradleHome 'bin\gradle.bat'
$variant = if ($Release) { 'release' } else { 'debug' }
$task = if ($Release) { 'assembleRelease' } else { 'assembleDebug' }
if (-not $VersionName) { $VersionName = (Get-Content (Join-Path $root 'VERSION') -Raw).Trim() }
$gradleArgs = "-Pabis=$ApkAbis -PversionName=$VersionName" + $(if ($VersionCode -gt 0) { " -PversionCode=$VersionCode" } else { '' })
if (-not $NoDolphin) {
    if (-not $Dolphin) {
        $sibling = Join-Path (Split-Path $root) 'bo-android-platform'
        $Dolphin = if ($BrawlOnline -ne 'lock') { $BrawlOnline } elseif (Test-Path $sibling) { $sibling } else { '' }
    }
    $dolphinAndroid = if ($Dolphin) { Join-Path (Resolve-Path $Dolphin).Path 'dolphin\Source\Android' } else { '' }
    if (-not $dolphinAndroid -or -not (Test-Path (Join-Path $dolphinAndroid 'app\library.gradle.kts'))) {
        throw "no Brawl Online Dolphin to build in ('$Dolphin'): pass -Dolphin <brawlonline.net checkout>, or -NoDolphin"
    }
    $gradleArgs += " -PbrawlOnlineDolphin=`"$($dolphinAndroid.Replace('\', '/'))`" -PbrawlOnlineVersion=$AppVersion"
    "Dolphin: $dolphinAndroid (appVersion $AppVersion)"
} else {
    'Dolphin: not in this build (-NoDolphin)'
}
if ($Release -and -not $env:EMISSARY_KEYSTORE) { Write-Warning 'no EMISSARY_KEYSTORE: the release APK is signed with the debug key' }
Run 'gradle.log' "$env:SystemRoot\System32\cmd.exe" @('/c', "`"`"$gradleBat`" -p `"$app`" $task $gradleArgs --no-daemon --console=plain < NUL`"")
$apk = Join-Path $app "app\build\outputs\apk\$variant\app-$variant.apk"
"version $VersionName ($(if ($VersionCode -gt 0) { $VersionCode } else { 1 })), $variant"
'{0:N1} MB {1}' -f ((Get-Item $apk).Length / 1MB), $apk
# A copy named for what it packs (build\apk\emissary-arm64-v8a.apk, emissary-arm64-v8a+x86_64.apk): the
# next build's app-debug.apk may pack other ABIs.
$named = Join-Path $build "apk\emissary-$($ApkAbis.Replace(',', '+'))$(if ($Release) { '-release' }).apk"
New-Item -ItemType Directory -Force (Split-Path $named) | Out-Null
Copy-Item -Force $apk $named
"copy: $named"

if ($Install) {
    Run 'install.log' (Join-Path $Sdk 'platform-tools\adb.exe') @('install', '-r', $apk)
    'installed'
}
