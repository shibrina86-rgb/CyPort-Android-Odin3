<p align="center">
  <img src="android-app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="128" alt="CyPort-Android icon">
</p>

<h1 align="center">CyPort-Android (AYN Odin 3 Edition)</h1>

<p align="center">
  Runs the <b>macOS (Apple silicon) build of Cyberpunk 2077</b> natively on Android ARM64 devices,<br>
  optimized for <b>AYN Odin 3 / Odin 3 Portal (Snapdragon 8 Elite, Adreno 830, Android 15)</b>.
</p>

## Odin 3 전용 판 (Odin 3 Edition) 안내

- **패키지명 및 저장 위치**: `com.cyport.android.odin3` (`사이버펑크 2077 Odin3`) — 기존 `com.cyport.android` 앱과 나란히 별도 설치 가능하며, 기본 게임 폴더를 앱 전용 경로(`/sdcard/Android/data/com.cyport.android.odin3/files/game`)로 사용해 **앱 삭제 시 게임 데이터·로그·세이브도 함께 자동 삭제**됩니다. 기존 `/sdcard/cyport-android/game` 폴더를 사용 중이라면 `시스템 -> 02 파일`의 `앱 전용 폴더로 이동` 버튼으로 옮길 수 있습니다.
- **Odin 3 / Adreno 830 주요 최적화**:
  - Turnip Gen8 V39-patched 드라이버 내장 및 자동 선택, 포렌식 GPU 브레드크럼 비활성화, Ray Query 기본 비활성화
  - 지연 `cb_start_barrier`, 렌더 패스 `HOST_BIT` 통합, 연속 compute encoder 플러시 지연, 단일 `vkQueueSubmit` 배치, FP16 프래그먼트 셰이더 (`RelaxedPrecision`)
  - `redDispatcher` / `AK` / `GameMod` 코어 `0-5` 분산 배치, `800 ns` 세마포어 스핀, Android 15 `ADPF_EFFICIENT`
  - 한국어 UI + 원터치 발열·성능 프리셋 (`균형 저발열 (추천)`, `최대 성능·초저발열`, `원본(울트라)`) — 첫 실행 시 `균형 저발열` 및 기본 `720p` 해상도 자동 적용
  - **실내 하얀 과노출 수정**: `균형 저발열` / `최대 성능·초저발열` 프리셋이 `GlobalIllumination` (`lighting = OFF`)을 꺼서 Adreno 실내 조명 과노출을 제거하고 GPU 부하를 추가 절감
- **`Lossless.dll` (LSFG 프레임 생성)**:
  - 저작권 준수를 위해 공개 저장소와 GitHub 릴리스 APK에는 `Lossless.dll`이 포함되지 않습니다.
  - 기기의 `/sdcard/cyport-android/Lossless.dll` 경로에 두면 첫 실행 시 자동으로 인식·복사되며, 런처 `그래픽` 탭에서 직접 선택할 수도 있습니다.
- **업스트림([K1rAQu/CyPort-Android](https://github.com/K1rAQu/CyPort-Android)) 선택형 연동 및 앱 내 업데이트**:
  - **GitHub 저장소**: `Sync Upstream CyPort-Android` 워크플로우가 6시간마다(또는 수동 실행 시) 업스트림 커밋을 확인해 `main`을 덮어쓰지 않고 **Pull Request**로 생성합니다. 사용자가 PR을 **Merge**하면 `Build Odin3 APK`가 자동으로 Odin 3 APK를 빌드·릴리스합니다(원치 않으면 PR Close).
  - **Odin 3 기기 앱 내**: `시스템 -> 06 앱 업데이트`에서 **실행 시 자동 확인 ON/OFF**, **지금 업데이트 확인**, 새 버전 감지 시 **업데이트 설치 / 나중에 / 이 버전 건너뛰기**를 직접 선택할 수 있습니다.

---

CyPort-Android is a small, purpose-built runtime. It loads the game's own ARM64 Mach-O binary and runs it directly
on the phone's CPU. It provides only what that one binary needs: the Darwin system interface, the Objective-C
runtime, the macOS frameworks the game calls, and a Metal → Vulkan layer with its own AIR → SPIR-V shader
translator. It is not a general macOS emulator. Anything the game asks for that is not implemented is written to the
log by name.

The project is named after, and was guided by, [CyPort](https://github.com/Thijs2004/CyPort), which runs the same
macOS build on iOS. CyPort-Android is a separate implementation for Android: see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

> **You need your own copy of Cyberpunk 2077 for macOS.** No game files are included, and none will be. Do not open
> issues asking for them, and do not attach them anywhere.

## Status

Experimental, and developed and tested on a single phone: **OPPO K13 Turbo Pro** (Snapdragon 8s Gen 4, Adreno 825,
Android 16, 12 GB RAM, not rooted). On that phone:

- the base game and **Phantom Liberty** start, saves load, and the world is playable, at roughly 15-30 fps depending
  on settings, resolution and heat;
- it works on Qualcomm's own Vulkan driver and on Mesa Turnip drivers installed through the launcher.

Other Snapdragon / Adreno phones may work. Other GPUs (Mali, Xclipse, PowerVR) have not been tried. Expect bugs,
long first starts while shaders compile, and heat.

## Features

- Mach-O loader and Darwin / Objective-C runtime for the game binary (no `dyld`, no Darwin kernel).
- Metal → Vulkan translation, with an AIR → SPIR-V shader translator and a persistent pipeline cache.
- Output upscaling with **AMD FSR 1** or **Snapdragon GSR 1**, a render-resolution setting and a widescreen mode.
- The game's own upscalers: **AMD FSR 3** is added to the game's Resolution Scaling menu (the default on the first
  run, quality "Quality"), and the game's **MetalFX** upscaler runs either on the port's own implementation or on
  **Snapdragon GSR 2**.
- Frame generation:
  - the game's own **AMD FSR 3** frame generation (with Resolution Scaling = AMD FSR 3);
  - the game's own **MetalFX Frame Interpolation** option, reimplemented on Vulkan;
  - **LSFG** (Lossless Scaling frame generation), using the shaders from *your own* `Lossless.dll`;
  - while any of them runs, the app asks the display for its fastest refresh rate.
- Custom Vulkan drivers: install Mesa Turnip or Qualcomm driver packages (adrenotools `.zip`) from the launcher.
- Optional ray tracing through Vulkan ray query, on drivers that expose it (experimental).
- In-game overlay: HUD (FPS, temperatures, CPU / GPU / RAM load), per-group graphics presets, upscaler, frame
  generation, FPS limit, CPU core selection, GPU Turbo, low latency, Android ADPF hints.
- On-screen gamepad, plus USB / Bluetooth controllers.
- An offline GOG Galaxy shim, so the game and its DLC start without the GOG client.
- English interface by default, Russian available (the EN / RU switch at the top of the launcher).

## Requirements

**Phone**

- Android 12 or newer (API 31+), 64-bit ARM (arm64-v8a).
- A Snapdragon SoC with an Adreno GPU. This is the only tested hardware.
- RAM: 12 GB is the only tested size. The launcher can tell the game that the phone has less (SYSTEM tab, "Memory for
  the game"), in case the system closes it for lack of memory.
- Free storage for the installed game, plus room for the shader cache.

**Game files** (yours)

- *Cyberpunk 2077* for **macOS, version 2.5** (the GOG release), optionally with *Phantom Liberty*. The launcher
  needs the installed game folder: the folder that contains `Cyberpunk2077.app`. This project has no installer for the
  `.pkg` files. Install the game the way you normally would and copy that folder to the phone.
- Default location on the phone: `/sdcard/cyport-android/game`. Another folder can be chosen on the **SYSTEM** tab.

**Optional**

- `Lossless.dll` from your own installation of [Lossless Scaling](https://store.steampowered.com/app/993090/)
  (Steam), for LSFG frame generation. Choose it on the launcher's **GRAPHICS** tab. It is copied into the app's
  private storage and never leaves the phone. The game's MetalFX frame generation works without it.
- Vulkan driver packages (Mesa Turnip builds in the adrenotools `.zip` format), installed on the **GRAPHICS** tab.

## Install and run

1. Build the APK (below), or take one from the releases if there are any. Install it on the phone.
2. Copy the game folder to `/sdcard/cyport-android/game`, or to another folder that you then choose on the
   **SYSTEM** tab.
3. On the **SYSTEM** tab, grant *All files access*. The runtime needs it to read the game files and write logs.
4. Tap **Start** on the **GAME** tab. The first start compiles a large number of shaders. Later starts reuse the
   cache.

Before a start, the launcher checks the game folder against the files of a complete 2.5.0 install: names and sizes,
not contents. It also checks again each time you return to the launcher. If a file is missing or has the wrong size
(a copy cut short, or another game version), a red box above **Start** says so, and the game does not start. Tap the
box to see the list of files, grouped by folder. **Check** on the **SYSTEM** tab runs the same check. Phantom Liberty
and the voice-over languages are optional: only those that are installed are checked, and the game needs at least
one voice-over language. `tools/game_manifest.py` writes the list from a complete game folder.

Logs go to the `logs` subfolder of the game folder, for example `/sdcard/cyport-android/game/logs`. The **LOGS** tab
shows the latest one and can share it. Please attach the log when you report a problem.

## Building

The build does not use Gradle. `tools/build_apk.py` calls the Android tools directly: `clang++` from the NDK for the
native runtime, `kotlinc` and `d8` for the launcher, then `aapt2`, `zipalign` and `apksigner`. Before building, it
checks for each tool it needs and downloads any that are missing.

### Quick start

Windows:

```powershell
.\build.bat
```

Linux / macOS (Python 3.9+ must be on `PATH`):

```sh
./build.sh
```

The APK is written to `work/CyPort-Android.apk`.

### Modes

| Command | What it does |
|---|---|
| `build.bat` / `./build.sh` | Build `work/CyPort-Android.apk` |
| `build.bat install` | Build, install over USB (`adb`, USB debugging on) and start the launcher |
| `build.bat deps` | Only check and download the toolchain |
| `build.bat clean` | Rebuild every native object (drop the object cache) |
| `build.bat ludashi` | Also build `work/CyPort-Android-ludashi.apk`, install both and start that one |

The `ludashi` variant is the same app under the package name `com.ludashi.benchmark` (label "CyPort LD"). Some vendor
firmwares lift their performance limits for known benchmark packages. It installs next to the normal app.

Any further arguments are passed to `tools/build_apk.py`; run `python tools/build_apk.py --help` for the full list. On
Windows, `nopause` skips the final "press a key".

Every build increases `versionCode` / `versionName` and prints the new version on the first line.

### Dependencies

These are used if found, and downloaded into `.deps/` if not:

| Tool | Looked for in | Downloaded from |
|---|---|---|
| Python 3.9+ (Windows only) | `py -3`, `python` | python.org embeddable package (SHA-256 checked) |
| JDK 17+ | `JAVA_HOME`, Android Studio's bundled JBR, common JDK folders, `PATH` | Eclipse Temurin 21 (Adoptium, SHA-256 checked) |
| Kotlin compiler 2.x | `KOTLIN_HOME`, Android Studio's Kotlin plugin, `PATH` | JetBrains GitHub release 2.3.10 (SHA-256 checked) |
| Android SDK: platform-tools, build-tools 36.0.0, platform android-36, NDK r26d | `ANDROID_HOME`, `ANDROID_SDK_ROOT`, the default Android Studio SDK folder | Google's command-line tools (SHA-1 checked), then Google's SDK installer |

- **Android SDK licence.** Before any SDK package is installed, the build shows the
  [Android SDK terms](https://developer.android.com/studio/terms) and asks you to accept them. Pass `--accept-licenses`
  only if you have read and accept them, for example on CI. The NDK alone is about 700 MB.
- `--no-download` never downloads anything. It fails with a hint instead.
- `CYPORT_DEPS_DIR` moves the download folder somewhere other than `.deps/`.
- `python tools/toolchain.py` checks (and fetches) the toolchain without building.

The APK is signed with a debug key that is created on the first build (`work/debug.keystore`). Keep that file if you
want to install later builds over earlier ones.

Gradle files exist under `android-app/` for IDE indexing only. They are not used to build and are not maintained.

## Repository layout

| Path | Contents |
|---|---|
| `runtime/` | The native runtime (C++20): Mach-O loader, Darwin / libSystem, Objective-C runtime, frameworks, Metal → Vulkan, shader translator, game-specific code |
| `android-app/` | The launcher, in-game overlay and gamepad (Kotlin), and the JNI bridge |
| `tools/` | Build scripts and Python analysis tools (Mach-O inspection, export labels, cvar scan, ...) |
| `tests/`, `probes/` | Test programs built with the NDK and run on the phone over `adb` (Darwin ABI, loader, Objective-C, shader translator), and the device probe |
| `runtime/third_party/` | The only third-party code: the LSFG engine (GPL-3.0) and DXVK's DXBC translator (zlib) |

## Licence

CyPort-Android's own code is released under the [MIT licence](LICENSE).

The APK also contains third-party code under other licences. The most important is the LSFG frame-generation engine
in `runtime/third_party/lsfg/`, which is **GPL-3.0**. It is built as a separate library (`libcyp_lsfg.so`) that the
runtime loads only when needed, and its full source is in this repository. Anyone who distributes the APK must follow
the GPL-3.0 terms for it. [runtime/third_party/README.md](runtime/third_party/README.md) explains what that means, and
how to build without it. [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) lists every component
with its licence. The APK carries the same texts in `assets/licenses/`.

## Disclaimer

CyPort-Android is an unofficial fan project. It is not affiliated with, endorsed by, or supported by CD PROJEKT RED,
CD PROJEKT S.A., GOG, Apple, Valve, the developers of Lossless Scaling, Qualcomm, AMD or Google. *Cyberpunk 2077* and
*Phantom Liberty* are trademarks of CD PROJEKT S.A. Other names are trademarks of their respective owners.

The project contains no game code or assets. It is meant for people who own the game and want to play it on their own
device. Use it at your own risk: it can make the phone very hot, and custom GPU drivers can be unstable.

## Credits

- [CyPort](https://github.com/Thijs2004/CyPort) by Thijs Mussig, the iOS port that showed this was possible and served
  as the specification.
- [Bannerlator](https://github.com/The412Banner/bannerlator) and the projects behind it (lsfg-vk, Winlator,
  WinNative, Eden), for the LSFG engine port.
- [DXVK](https://github.com/doitsujin/dxvk), whose DXBC → SPIR-V translator the LSFG engine uses.
- AMD [FidelityFX FSR 1](https://github.com/GPUOpen-Effects/FidelityFX-FSR) and Qualcomm
  [Snapdragon GSR](https://github.com/SnapdragonStudios/snapdragon-gsr), for the upscalers.
- [Mesa](https://gitlab.freedesktop.org/mesa/mesa) (Turnip / ir3) and
  [libadrenotools](https://github.com/bylaws/libadrenotools), as references for the GPU and driver loading.
