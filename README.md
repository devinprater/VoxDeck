# VoxDeck

**VoxDeck** is an open-source, screen-reader-first Android launcher for playing blind-accessible Windows audio games, PC games with community accessibility mods, and accessible Linux/web games directly on Android — no PC streaming required.

Built as an accessibility-focused fork of [GameNative](https://github.com/utkarshdalal/GameNative), VoxDeck routes game speech directly to Android screen readers (**SandFly**, **BackTalk**, or Android TTS) and supports both physical keyboards and screen-reader **Direct Touch Regions**.

## Key Features

- **Screen-Reader-First Interface**
  - Clean tab layout (**My Library**, **Audiogame Manager**, **Accessibility Mods**, **Linux Games**, **Stores & Settings**) designed for SandFly, BackTalk, TalkBack, and hardware keyboard navigation.
  - Spoken progress updates for downloads, extraction, installation, and game boot.
  - Instant switching to GameNative's classic visual view whenever needed.
- **Native Windows Speech Bridges (No PC Screen Reader Required)**
  - **NVDA Controller & Tolk:** Pure Windows PE `nvdaControllerClient32/64.dll` and `Tolk.dll` bridges forwarding speech over localhost TCP (`127.0.0.1:3458`).
  - **Win32 & UIA (`android-wine-access`):** Port of Stormux `wine-access` reading Win32 dialogs, menus, standard Edit/Scintilla boxes, and UIA notifications (Prism mods).
  - **SAPI 5:** Lightweight COM `sapi.dll` bridge for older VB6/SAPI 5 audio games.
  - **Smart SandFly Rate-Limit Coalescing:** Matches SandFly's `ISpeechControl` burst/refill policy so rapid menu swipes never drop silently, plus an optional **Direct Android TTS** toggle for unlimited speech speed.
- **Direct Touch & Keyboard Input**
  - Native **SandFly** and **BackTalk** Direct Touch Regions (`dev.nvgt.capability.DIRECT_TOUCH_REGIONS`) on the in-game Play Pad, while keeping Explore by Touch on menus and toolbars.
  - Full physical keyboard passthrough, accessible **Type Text** dialog (also reachable via 3-finger swipe up), **Repeat Speech**, and **VoxDeck Menu**.
- **Stormux Audiogame Manager (206 Windows Audio Games)**
  - Searchable catalog with IPFS gateway fallback, automatic 32/64-bit `Tolk.dll` and `nvdaControllerClient` patching, smart multi-EXE launcher detection, and clean uninstall.
- **Accessibility Mod Manager & Community Catalog**
  - Bundled offline seed of **291 blind-accessible games** from `ChristendomStrategist/blind-accessible-games-list` plus live sync with `blindgaming.net/changes.rss`.
  - **Blind-Accessible** filter chip in **My Library** across Steam, GOG, Epic, Amazon, and local games.
  - One-tap mod installers for **Final Fantasy I–VI Pixel Remaster** (MelonLoader + `FFPRCore-Screen-Reader` / `FF6ScreenReader`), **Persona 4 Golden** (Reloaded-II + `Persona-4-Golden-Access`), **Slay the Spire** (ModTheSpire + BaseMod + `say-the-spire`), **Stardew Valley** (SMAPI + `stardew-access`), and **Balatro** (Lovely + `blindfold`).
- **Stormux Linux Game Manager (57 Games)**
  - Instant-play browser audio games (**Aliens**, **QuentinC Play Room**, **Echo Commander**, **Oriol Gomez Minigames**, **Battle Weary**, **Cacophony**, **Trigaea**) inside an accessible WebView with a `window.speechSynthesis` bridge to SandFly/BackTalk/TTS.
  - Native ARM64 `spd-say` / `espeak-ng` binary, drop-in Python `speechd` shim, and localhost Speech Dispatcher SSIP server (`SPEECHD_ADDRESS=inet_socket:127.0.0.1:6560`).

## Installation

1. Download the latest `voxdeck-*-modern-arm64.apk` from [GitHub Releases](https://github.com/devinprater/VoxDeck/releases/latest).
2. Install the APK on your Android 10+ (ARM64) device.
3. Open **VoxDeck**. If you use **SandFly** or **BackTalk**, VoxDeck automatically detects `ISpeechControl` and Direct Touch Regions.
4. Browse **Audiogame Manager**, **Linux Games**, or **Accessibility Mods**, or sign into Steam/GOG/Epic/Amazon under **Stores & Settings**.

## Building from Source

1. Clone this repository with submodules:
   ```bash
   git clone --recursive https://github.com/devinprater/VoxDeck.git
   cd VoxDeck
   ```
2. Build the modern ARM64 APK:
   ```bash
   ./gradlew :app:testModernDebugUnitTest --tests "app.gamenative.accessibility.*" :app:assembleModernRelease
   ```
3. Optional: rebuild the Windows PE speech bridges (`native/speech-bridge`, `native/sapi-bridge`, `native/wine-access-android`) with `mingw-w64`, or rebuild `tools/linux-speech/spd-say.c` with the Android NDK. Prebuilt copies are already staged under `app/src/main/assets/voxdeck/`.

## Credits & Licenses

- **VoxDeck** is licensed under the **GNU General Public License v3.0** ([LICENSE](LICENSE)), derived from [utkarshdalal/GameNative](https://github.com/utkarshdalal/GameNative) (GPL-3.0).
- **Windows Accessibility Bridge** (`native/wine-access-android/`) incorporates and adapts code from Stormux [wine-access](https://git.stormux.org/storm/wine-access) under **LGPL-2.1** (see `native/wine-access-android/LICENSE`).
- **Game Catalogs & Community Data:**
  - [Stormux Audiogame Manager](https://git.stormux.org/storm/audiogame-manager)
  - [Stormux Linux Game Manager](https://git.stormux.org/storm/linux-game-manager)
  - [blind-accessible-games-list](https://github.com/ChristendomStrategist/blind-accessible-games-list)
  - [blindgaming.net](https://blindgaming.net/)
- **Android Screen Reader Protocols:** [SandFly](https://github.com/aaron-gh/SandFly) and **BackTalk** (`ISpeechControl` & Direct Touch Regions).
