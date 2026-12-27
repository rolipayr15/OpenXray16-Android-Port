# Android build and test guide

The Android project builds an engine-only development preview. No commercial game data
is embedded in the APK.

## Current target

- Android API 26+;
- `arm64-v8a` only for the current stabilization cycle;
- native Vulkan renderer;
- pinned JDK 17, Gradle 8.13, Android SDK 36, NDK r29 and CMake 4.1.2.

ARMv7 source support is retained but its build is temporarily disabled until the ARM64
gameplay renderer is functional.

## Fresh checkout

Initialize the repository and submodules:

```powershell
git submodule update --init --recursive
```

The port carries reproducible compatibility patches for upstream submodules. Apply them
directly, or let the SDK bootstrap do it automatically:

```powershell
./misc/android/apply-submodule-patches.ps1
./misc/android/bootstrap-sdk.ps1 -AcceptLicenses
```

The patch command is idempotent: already-applied patches are detected and left alone.

## Build

From the repository root:

```powershell
$env:ANDROID_SDK_ROOT = (Resolve-Path ../.toolchains/android-sdk)
./android/gradlew.bat -p android assembleDebug
```

The APK is written to `android/app/build/outputs/apk/debug/app-debug.apk`.

Run Android Lint with:

```powershell
./android/gradlew.bat -p android lintDebug
```

The lint baseline only suppresses findings inherited from pinned SDL2. New launcher or
host findings still fail the task.

## Install and run

```powershell
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n org.openxray.android/.LauncherActivity
```

Choose the root of a legally obtained Shadow of Chernobyl installation. The launcher
retains read permission through Android's Storage Access Framework and passes the URI to
native C++; it is never treated as an ordinary filesystem path.

For logs:

```powershell
adb logcat -s OpenXRay
```

## Unpacked installations

For Call of Pripyat, select the folder containing `gamedata` and, if available,
`Stalker-COP.exe` and `fsgame.ltx`. The Windows executable is a title marker
only. Selecting `gamedata` itself also works with standard level names such as
`levels/zaton`. A full loose tree needs `configs/system.ltx`, `configs/game.ltx`,
`scripts/_g.script` and the rest of the original game resources. Shadow of
Chernobyl uses `config` instead of `configs`.

The first launch indexes loose files in the profile's private storage. The
importer copies startup assets using up to four workers. Most files in
`textures`, `sounds`, `meshes` and `levels` are registered with the VFS by
path and size. The first regular or streaming read copies an indexed file
atomically, then subsequent reads use the local copy. Keep the source
available throughout gameplay. The first visit to a level can take longer and
the local cache can grow to the size of the complete loose installation. The launcher retains read-only
access to the source. It never writes the PC installation or imports PC saves.
When no archives are present the host generates Android paths instead of
using the PC's absolute paths. Mods requiring custom aliases or native Windows
libraries may still fail.

### Background preparation and cache refresh

The first launch for a profile and source URI starts a foreground data-sync
service. Android 13+ asks for notification permission. You can leave the
preparation screen and return by tapping the progress notification or launching
the same profile again. If notifications are disabled, use the launcher.
The game starts only when the preparation screen is in the foreground.
Force-stopping the app, restarting the device or reaching Android's service
time limit can interrupt the job. Launch again to retry.

**Запустить** reuses the completed index without walking the source tree.
Archives are reopened from the selected directory, so retain access to it.
After modifying files in place, use **Обновить кэш и запустить**. Selecting
a different source triggers preparation automatically. A pre-index installation
needs one initial scan even when a loose mirror already exists.

During refresh, files with matching sizes and positive
modification times are reused within the same source. Providers without this
metadata may require recopying. If a mod preserves both size and timestamp, update
the changed file's timestamp to trigger a refresh. Case-only duplicates are
rejected. The log shows `gamedata ready` and the number of files copied.

Run `bash misc/android/tests/check-loose.sh` from the repository root with a JDK
and C++17 compiler to check detection and mirror updates on a desktop.

## Collecting a device report

After leaving the game or relaunching the launcher after a crash, select
**Сохранить логи последних 5 запусков (.zip)**. The ZIP groups each launch
by time and identifier. The `prepare` folder records background work when
needed and `game` records SDL and engine activity. A normal native return writes
`engineExit` into `result.txt`. A process crash can prevent that write. No upload is performed. Inspect the ZIP
before sharing it, since logs and system traces may include private data.

- `session.txt` records the build, device, render settings and, when available
  on API 30+, the process exit reason. `exit.trace` is optional and may be binary.
- `start.log`, `previous.log` and `latest.log` hold the first and most recent
  segments of the process log, up to about 6 MiB per phase. Android may restrict
  logcat access or drop the last messages during a crash.
- `Present` records summarize 120 CPU-side intervals between successful Vulkan
  presents. They include simulation and stalls and do not measure display scanout.
- Match the build SHA with the Actions ARM64 symbols artifact, retained for
  seven days. Use the NDK llvm-addr2line with module-relative PCs and the
  matching libmain.so.debug. Verify the ELF build ID first.

## Runtime architecture

The APK contains the SDL activity, launcher, SAF bridge and one native engine library.
The native graph includes `xrCore`, Lua/LuaJIT compatibility code, scripting, physics,
OpenAL Soft/OpenSL ES, Vorbis, Theora, image codecs, `xrEngine`, `xrGame` and the Android
Vulkan bridge.

The preparation service detects the title, synchronizes loose resources and
publishes the profile index only after successful import. The SDL host then

1. reads the profile index with the resolved configuration and archive paths;
2. mirrors every archive into
   app-private storage through descriptor-backed symlinks, preserving the layout;
3. emits (or reuses, with only writable paths redirected) an `fsgame.ltx` and mounts
   the real engine VFS/configuration graph;
4. initializes the real engine and game module;
5. creates the SDL surface and native Vulkan device;
6. runs the original startup sequencer, UI and main menu.

The Vulkan bootstrap uploads DDS UI textures, renders font alpha correctly, animates
`.seq` textures, decodes OGM/Theora frames on the CPU and updates live Vulkan textures.
Intro movies and the animated main-menu background use original game resources and timing.

## Known limitations

- The renderer is a bespoke forward Vulkan pass: no dynamic shadows, particles,
  sky/clouds, rain, lens flares, wallmarks or post-processing are rendered yet
  (their render services are still no-ops).
- World normals use the model rotation. Non-uniform scale still needs an
  inverse-transpose normal transform. Distance fog uses the active weather.
- Loose assets consume additional private storage per profile. Overlay priority
  with modified archives still needs testing on devices.
- Encrypted/corrupted `*.db.ntp` archives (ransomware damage) are skipped, not
  recovered; replace them with clean copies.
- Textures accumulate across level loads (the UI texture cache is only cleared on
  full detach), which can grow memory on long sessions.
- Dynamic video upload uses synchronous staging and queue waits; persistent
  asynchronous uploads are planned.
- Android pause/resume and surface loss need broader device testing.
- ARMv7 builds are disabled until the ARM64 gameplay renderer stabilizes.

## Local archive fixture

After building a desktop baseline, create a freely redistributable archive fixture with:

```powershell
./misc/android/build-xrarchive-fixture.ps1
```

The ignored `build/android-fixtures/gamedata.db0` output is only for local SAF/VFS tests
and is never packaged into the APK.
