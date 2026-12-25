# Hearthstone Access on Android through VoxDeck — build plan

Recon job. No app code changed.

Read: VoxDeck `main` at `5f9b022` (v0.1.11, 2026-12-24). Read-only reference: DroidDeck (only its Battle.net sign-in and install), Hearthstone Access patchers.

Design (Landon's words):

1. An accessible Battle.net sign-in. Battle.net has no accessible interface today.
2. Download Hearthstone.
3. When VoxDeck configures the Hearthstone container, a boot hook carries the patcher and runs it.

Plan follows VoxDeck's own patterns: recipe list, installer, setup runner, mod hooks.

---

## What VoxDeck has today

### Battle.net

Only two pieces, both native C++ in `native/wine-access-android/`:

- `bootstrapper_controls.cpp` reads the setup wizard ("Blizzard Bootstrapper") through UI Automation. It only accepts that one window class (`is_bootstrapper_window`). `bootstrapper_hook.c` copies checkbox state in-process.
- `android_wine_access.cpp` excludes `Battle.net.exe` and `Battle.net Launcher.exe` from the Win32 hooks. Comment: it is a Chromium (CEF) app, so the hooks have nothing to read.

Built binaries are staged in `app/src/main/assets/voxdeck/wine-access/`. Added in v0.1.6 (commit `b4e4a34`); v0.1.8 only rebuilt the helpers.

There is no Kotlin code for Battle.net. No sign-in, no download, no install, no launch, no launch options. `GameSource` (`data/LibraryItem.kt`) has only STEAM, CUSTOM_GAME, GOG, EPIC, AMAZON, EA, UBISOFT. Hearthstone appears once, as a text record in `assets/voxdeck/blind-accessible-seed.json` (a catalog link, not an installer).

### Recipe list, installer, setup runner (the parts to reuse)

- `accessibility/agm/AudiogameCatalog.kt` reads `assets/voxdeck/agm-catalog.json`: 206 recipes with `id`, `name`, `installType` (`installer_exe`, `zip`, `7z`, `archive`), `downloads`, `launcherExe`, `silentArgs`, `winVer`, `wineArch`, `winetricks`, `usesSapi`, `usesTolkOrNvda`, `notes`. Do not hand-edit `agm-catalog.json`: `tools/generate_agm_catalog.py` regenerates it from Stormux audiogame-manager. A Hearthstone list should be its own small catalog file.
- `accessibility/agm/AudiogameInstaller.kt`: downloads with gateway fallback, extracts zip/7z, stages `.exe` installers, puts games in `filesDir/VoxDeck/Audiogames/<id>` (internal storage), swaps bundled `nvdaControllerClient32/64.dll` and `Tolk.dll` for VoxDeck bridge DLLs (`patchBundledSpeechDlls`), records a launcher hint.
- `accessibility/agm/AudiogameInstallController.kt`: one install at a time, spoken progress, durable folder registration into `PrefManager.customGameManualFolders` plus `CustomGameScanner.invalidateCache()`. The game then shows in My Library and `CustomGameScanner.createLibraryItemFromFolder` gives it `CUSTOM_GAME_<id>`.
- `utils/ContainerUtils.kt` (`createNewContainer`, `getOrCreateContainer`): on first launch the custom game container is created and its A: drive is mapped to the game folder. `StoreGames.windowsDir` / `ContainerUtils.getADrivePath` read that mapping.
- Boot hook precedent 1: `ui/PluviaMain.kt` (around line 2777) calls `AudiogameSetupRunner.prepareLaunch(context, container)` before every `CUSTOM_GAME` launch. `AudiogameSetupRunner.kt` silently runs the staged Inno/NSIS installer by changing `container.executablePath` and `execArgs`, then on the next launch finds the installed exe and points the container at it. Spoken messages go through `VoxDeckSpeechRouter.announce`.
- Boot hook precedent 2: `utils/PreInstallSteps.kt` with `StoreFirstRunStep.kt` runs a command inside the prefix before launch, tracked by markers. `UbisoftLaunchSupport.kt` (line 124) shows writing `user.reg` with `WineRegistryEditor` before launch.
- Mod hooks: `accessibility/mods/AccessibilityModRecipes.kt` reads `assets/voxdeck/accessibility-mod-recipes.json` (10 recipes; GitHub releases, asset patterns, loader, `wineDllOverrides`). `AccessibilityModInstaller.installRecipe` finds the library item, extracts files into the game dir, runs `patchBundledSpeechDlls`, sets container DLL overrides, writes a manifest. The schema is GitHub-release based, so Hearthstone Access (served from hearthstoneaccess.com) does not fit it without changes.
- Speech bridge: `accessibility/speech/VoxDeckSpeechBridgeInjector.kt` stages `nvdaControllerClient64.dll`, `Tolk.dll`, `sapi.dll` into prefix system32 and sets `sapi=n,b`. `android-wine-access.exe` starts from HKLM Run.
- Store layer (used by EA and Ubisoft): `service/store/StoreAdapter.kt` + `StoreGames.kt` + `GameSource.<SOURCE>_` container prefixes. Adding a new `GameSource` touches many exhaustive `when` blocks (13+ files reference `GameSource.EA`).

---

## Step 1 — Accessible Battle.net sign-in

### What DroidDeck does (read-only reference, Kotlin only)

Doc: `DroidDeck/docs/development/battlenet-store.md`. Code: `app/src/main/java/com/droiddeck/launcher/stores/battlenet/` and `runtime/BattleNet.kt`.

- Sign-in is a WebView flow. First the account pages (`account.battle.net/oauth2/authorization/account-settings`) to get a session, email, country, BattleTag and owned games. Then the game-ticket login: `https://<region>.battle.net/login/en/?externalChallenge=login&app=<code>`. It ends on `http://localhost:0/?ST=<REGION>-<32 hex>-<account id>`. That ticket is what a Blizzard game takes from the Battle.net app.
- Tickets are per game code. Hearthstone: title uid `hs_beta`, code `WTCG`, product `hsb` (`runtime/BattleNet.kt` TITLES).
- No account password is handled by the app. It is typed on Blizzard's own page.
- `BattleNetAuth.kt` holds the URLs, redirect check, ticket regex, region mapping and ticket storage. `BattleNetLogin.kt` / `BattleNetTicketLogin.kt` are the WebView flows. `BattleNetLibrary.kt` reads the account pages. `WineDpapi.kt` writes the Wine-compatible DPAPI blobs in Kotlin (protected values: `ACCOUNT`, `ACCOUNT_STATE`, `WEB_TOKEN`).
- `BattleNetLaunch.kt` builds the launch-options values: `ACCOUNT`, `ACCOUNT_STATE`, `ACCOUNT_TS`, `CONNECTION_STRING`, `GAME_ACCOUNT`, `LAUNCH_64BIT`, `LOCALE`, `LOCALE_AUDIO`, `REGION`, `WEB_TOKEN`, plus `BNA` key with `REGION`. Missing keys can crash Hearthstone's sign-in SDK.
- `BattleNetInstall.kt` is not a downloader. It does version checks and Agent orchestration and depends on DroidDeck's `CatalogItem`, `DownloadQueue`, `GuestCommand`, `StoreInstallRoot`. It cannot be copied; rewrite its small helpers (versions URL, locale list, country map) in VoxDeck.

### Copy or rewrite?

- Copy and adapt: `BattleNetAuth.kt`, `BattleNetLogin.kt`, `BattleNetTicketLogin.kt`, `BattleNetLibrary.kt`, `WineDpapi.kt`, the launch-options value builder from `BattleNetLaunch.kt`. Their core logic is plain Kotlin with no store-engine dependency.
- Rewrite the glue. DroidDeck depends on `StoreLoginActivity`, `StoreAccounts` + `CredentialCipher` (Android Keystore, AES-GCM file), `WebCookies`, `StoresState` events and its string resources. VoxDeck has its own patterns to use instead: `ui/screen/auth/EaOAuthActivity.kt` + `service/ea/EaLoginGate.kt` for the WebView flow, and `service/ea/EaAuthManager.kt` (`filesDir/ea_credentials.enc`) for the credential file.
- `BattleNetNative.kt` and the Rust part are only needed for Step 2.

### Files to add/change in VoxDeck

New package `app/src/main/java/app/gamenative/service/battlenet/`:

- `BattleNetAuth.kt` — login URLs, ticket parser, region map, ticket store (adapted copy).
- `BattleNetLogin.kt` and `BattleNetTicketLogin.kt` — the two-page WebView flow (adapted copy).
- `BattleNetLibrary.kt` — account pages: email, country, BattleTag, owned games (adapted copy).
- `BattleNetCredentials.kt` — app-private credential file, modeled on `EaAuthManager.kt`. No secret or account in code.
- `WineDpapi.kt` — Wine DPAPI blob for protected launch options (adapted copy).
- `BattleNetLaunchOptions.kt` — writes or clears `HKCU\Software\Blizzard Entertainment\Battle.net\Launch Options\WTCG` and `BNA` in `<container>/.wine/user.reg` with `WineRegistryEditor` (`setStringValue` for `REG_SZ`, `setHexValue` for `REG_BINARY`), following `UbisoftLaunchSupport.kt`. Takes the prefix Windows user name as a parameter.

New activity and gate:

- `app/src/main/java/app/gamenative/ui/screen/auth/BattleNetLoginGate.kt` — modeled on `EaLoginGate.kt`.
- `app/src/main/java/app/gamenative/ui/screen/auth/BattleNetOAuthActivity.kt` — modeled on `EaOAuthActivity.kt`. Loads the account pages, then the `WTCG` ticket login, watches for `http://localhost:0/?ST=...`, returns the ticket.
- `app/src/main/AndroidManifest.xml` — declare the activity beside `EaOAuthActivity` (around line 183).

UI entry (first use):

- New `app/src/main/java/app/gamenative/accessibility/hearthstone/HearthstoneTab.kt` with a "Sign in to Battle.net" card that shows account state and opens the activity.
- `app/src/main/java/app/gamenative/accessibility/ui/VoxDeckAccessibleHomeScreen.kt` — add `HEARTHSTONE("Hearthstone")` to `VoxDeckTab` and wire the tab.

---

## Step 2 — Download Hearthstone

### What is required from DroidDeck (and why the engine is needed)

- Nothing in VoxDeck downloads Battle.net content.
- In DroidDeck the actual download is Rust, in the shared library `libdroiddeckstores.so`: `app/src/main/rust/stores/src/battlenet/{mod,ffi,tact,casc,install}.rs` (about 3,100 lines). It uses Blizzard TACT/CASC from Blizzard's CDN and writes the folder layout the Battle.net Agent writes: `.build.info`, data/config/indices, flavor files. Doc: "Hearthstone and the classic games are `containerless`: loose files only, no storage."
- Kotlin `BattleNetDownload.kt` only builds the JSON request (`product`, `uid`, `region`, `locale`, `keepLocale`, `gameDir`, `maxWorkers`, `processWorkers`, `caBundle`, `arm64`) and wraps the native install. It is tied to DroidDeck's `DownloadQueue`/`StoreGameSidecar`; rewrite for VoxDeck's flow.
- Could the Battle.net client inside the container do the download instead? Today it is a Chromium window that VoxDeck excludes from hooks. The wizard reader only accepts the `Blizzard Bootstrapper` window class. Whether `Battle.net.exe` exposes anything to VoxDeck's UIA reader or its OCR "Read Screen Text" is unknown. Signing in to the client blind is not solved. So the native TACT/CASC code is the only proven download path. This is the one part that needs native code.
- Do not import DroidDeck's whole store engine. VoxDeck already has a Rust download crate: `app/src/main/cpp/gn-download/rust` (`libgndownload.so`) with `fetch_core.rs`, `md5_small.rs` and `store_dl/{steam,epic,gog,amazon}`. Port only the `battlenet` module into it.

### Files to add/change in VoxDeck

Rust crate (`app/src/main/cpp/gn-download/rust/`):

- `src/store_dl/battlenet/mod.rs`, `tact.rs`, `casc.rs`, `install.rs`, `ffi.rs` — ported from DroidDeck's `src/battlenet/`. Change the imports that pointed at DroidDeck's shared code (`crate::amazon::install::{Stop, Events, cancel_requested}`, `crate::amazon::net::user_agent`, `crate::ea::ffi::{read_string, new_string, Listener}`, `crate::priority`) to VoxDeck-side helpers in the same crate. Keep `crate::fetch_core` and `crate::md5_small` (both exist here).
- `src/store_dl/mod.rs` — add `pub mod battlenet;`.
- `app/src/main/jniLibs/arm64-v8a/libgndownload.so` and `app/src/main/jniLibs/armeabi-v7a/libgndownload.so` — rebuild with `tools/build-gn-download.sh` (needs Rust Android targets and Android NDK r27c). The built `.so` files are committed in the repo; there is no Gradle Rust build.

Kotlin:

- New `app/src/main/java/app/gamenative/service/download/NativeBattleNetDownload.kt` — JNI facade, modeled on `NativeAmazonDownload.kt` and `GameDownloadNative.kt`.
- New `app/src/main/java/app/gamenative/service/battlenet/BattleNetInstall.kt` — rewritten small helpers from DroidDeck: version URL (`https://<region>.version.battle.net/v2/products/hsb/versions`, CN uses `cn.version.battlenet.com.cn`), locale list and country map, update check that compares `.build.info` with the version service, and the install call into `NativeBattleNetDownload`. Hearthstone data: uid `hs_beta`, code `WTCG`, product `hsb`.
- New `app/src/main/java/app/gamenative/accessibility/hearthstone/HearthstoneCatalog.kt` and `app/src/main/assets/voxdeck/hearthstone-catalog.json` — a one-entry catalog modeled on `AudiogameCatalog.kt`, fields `id`, `name`, `launcherExe`, `product`, `code`, `uid`. Separate from the generated `agm-catalog.json`.
- New `app/src/main/java/app/gamenative/accessibility/hearthstone/HearthstoneInstaller.kt` — modeled on `AudiogameInstaller.kt` and `AudiogameInstallController.kt`: requires sign-in, downloads into `File(context.filesDir, "VoxDeck/Hearthstone")`, speaks progress, registers the folder in `PrefManager.customGameManualFolders` and calls `CustomGameScanner.invalidateCache()`. `CustomGameScanner.createLibraryItemFromFolder` then gives it `CUSTOM_GAME_<id>`; `ContainerUtils` maps A: to that folder on first launch.
- `HearthstoneTab.kt` — "Install Hearthstone" card, state (not installed, downloading, installed, patch state).
- `VoxDeckAccessibleHomeScreen.kt` — already gets the tab from Step 1.

Recommendation: use the recipe/custom-game path above, not a new `GameSource.BATTLENET` store adapter. It reuses the installer, folder registration, container mapping and boot hook, and avoids editing the exhaustive `GameSource` switches in 13+ files. A store adapter can be added later if Battle.net should list more Blizzard games.

---

## Step 3 — Container setup, boot hook, patcher

### Patcher facts (read-only reference)

- `HearthstoneAccess/Patcher` (2021, last release 1.0.2) is a WPF `.NET Framework` app. It finds Hearthstone by scanning drives 3 levels deep for a folder named `Hearthstone` that has `Hearthstone_Data/Managed/Assembly-CSharp.dll` and `.product.db`. It reads the Hearthstone version from `.product.db`, downloads `patch.zip` and `hsa-version` from a branch of `HearthstoneAccess/HearthstoneAccess` named after that version (last branch `24.6.0.154818`, 2022). It shows Yes/No MessageBoxes and needs clicks. It is too old for the current game.
- The current community patch is on hearthstoneaccess.com. `https://hearthstoneaccess.com/api/v1/release-channels` returns the stable channel: `hearthstone_version` 37.2.0.258741, `accessibility_version` 196, `assembly_csharp_sha256`, and `url` (`https://hearthstoneaccess.com/api-files/HearthstoneAccess-37.2.0.258741-196.zip`, 15,372,765 bytes; fallback `https://hearthstoneaccess.com/files/pre_patch.zip`). The zip contains `patch/Accessibility/...` (sounds, `hsa_manifest.json`), `patch/Hearthstone_Data/Managed/...` (`Assembly-CSharp.dll`, other managed DLLs, `Accessibility/nvdaControllerClient64.dll`, `Tolk.dll`, `SAAPI64.dll`) and `patch/Strings/<locale>/ACCESSIBILITY.txt`. Install means copying the contents of `patch/` over the Hearthstone folder and replacing existing files.
- The current community patcher (`leibylucw/hearthstone-access-patcher`) is a WinForms GUI (.NET 10, x86 single exe). It reads `HEARTHSTONE_HOME` or `Program Files (x86)\Hearthstone`, downloads the channel URL, unzips `patch/`, and needs the user to press "Patch Hearthstone" and dismiss MessageBoxes. It has no command-line mode. It is not unattended.
- Running either patcher exe inside the container is unverified: .NET WPF / .NET 10 WinForms under VoxDeck's Proton and FEX is unknown, both need clicks, and VoxDeck's reader only reads the `Blizzard Bootstrapper` window class, so the patcher window would not be read. Not recommended.

### Plan for the boot hook

Carry the patch, not the GUI. The hook downloads the community patch and applies the same file copy the patcher does. This follows Landon's "boot hook that has the patcher and runs it", and it is fully unattended.

New files in `app/src/main/java/app/gamenative/accessibility/hearthstone/`:

- `HearthstoneAccessPatcher.kt` — modeled on how `AudiogameInstaller` downloads and how the community patcher works: query the release-channels API, read `hearthstone_version` and `url`, download the zip to `context.cacheDir`, extract only `patch/...` entries into the Hearthstone folder (replace files, zip-slip guard like `extractZipSafely`), save a small record (`.hearthstone-access.json` in the game dir with `hearthstone_version` and `accessibility_version` from `hsa_manifest.json`). Then call `AudiogameInstaller.patchBundledSpeechDlls(context, gameDir)` so VoxDeck's bridge replaces the patch's `nvdaControllerClient64.dll` and `Tolk.dll`.
- `HearthstoneSetupRunner.kt` — modeled on `AudiogameSetupRunner.kt`: called before launch for the Hearthstone folder. It:
  1. Writes the launch options with `BattleNetLaunchOptions` (or clears them when signed out / no ticket).
  2. Applies the patch if the record is missing or its `hearthstone_version` differs from the installed game's `.build.info` / version.
  3. Sets `container.executablePath` to Hearthstone's exe (from the layout the download returned; `Hearthstone.exe` for the containerless layout) and `execArgs = ""`, calls `container.saveData()`.
  4. Announces what it does through `VoxDeckSpeechRouter.announce`.

Files to change:

- `app/src/main/java/app/gamenative/ui/PluviaMain.kt` — call `HearthstoneSetupRunner.prepareLaunch(context, container)` right after the `AudiogameSetupRunner.prepareLaunch` block (around line 2777, `GameSource.CUSTOM_GAME` branch).
- Reuse `AudiogameInstaller.patchBundledSpeechDlls` unchanged.
- If the team prefers the other boot hook, the same logic fits a `PreInstallStep` (like `StoreFirstRunStep.kt`) registered in `utils/PreInstallSteps.kt`; the `PluviaMain` call is smaller.

---

## Order and the smallest first code change

Order:

1. Step 1 — sign-in (pure Kotlin; no native build).
2. Step 2 — Hearthstone download (Rust port and `libgndownload.so` rebuild).
3. Step 3 — boot hook and patch.

Smallest first change to try on the phone:

- Add `BattleNetAuth.kt` (only the login URLs, the `http://localhost:0/?ST=...` ticket parser, region map and ticket storage), `BattleNetLoginGate.kt`, `BattleNetOAuthActivity.kt` (WebView: account pages, then the `WTCG` ticket login), the manifest entry, and a single "Sign in to Battle.net" button in a minimal Hearthstone tab. On success it stores the ticket and announces "Signed in to Battle.net". On failure it announces what went wrong.
- Why this first: it has no native work and no download. It tests the riskiest unknown on the Pixel 9a with TalkBack — whether Blizzard's login pages complete inside an Android WebView and return `http://localhost:0/?ST=...`.
- It must not log the ticket or any account value, and no account or secret goes in code or assets.

---

## Risks and unknowns

### Battle.net sign-in in the app WebView

- Some game codes get Google sign-in (WoW, WTCG on `identity.battle.net`). Whether Google sign-in works inside an Android WebView is unknown. Needs the phone test in the first change.
- Blizzard can answer a login with the account overview instead of a ticket. DroidDeck clears the cookies and tries once more, then reports that sign-in could not be verified. Keep that behaviour.
- Tickets are per code and must be stored securely (app-private file, like `ea_credentials.enc`). Never print them to logs.

### Battle.net sign-in inside Wine

- VoxDeck's current path is the spoken `Blizzard Bootstrapper` setup wizard only. The Battle.net client itself (Chromium) is hook-excluded and unread;
  whether OCR reads it is untested.
- Hearthstone launched without the client needs the ten launch-options values plus the `BNA` key in `HKCU\Software\Blizzard Entertainment\Battle.net\Launch Options\WTCG`. Missing keys can crash the game's sign-in SDK. They must be written before Wine starts and cleared when signed out, so the last account's token does not stay in the prefix.
- `WineDpapi` needs the prefix's Windows user name. DroidDeck reports `steamuser` under Proton. Unknown for VoxDeck containers until checked in `user.reg`.

### Hearthstone download

- Size: Blizzard lists 12 GB minimum, 13 GB recommended disk space. The exact download size is unknown until the engine's describe/plan step runs. The Pixel 9a needs that free space, and the download will be long.
- The Rust port into `gn-download` will need import fixes to compile; the build needs Rust targets and NDK r27c. Two ABIs in `jniLibs`.
- DroidDeck passes an `arm64` flag and uses `relative_path_arm64` when the product config has one. Unknown whether current Hearthstone has an arm64 build; unverified.
- No automatic updates without the Battle.net client: after a game update, Hearthstone Access stops working and the patch must be reapplied, and the files come from rerunning the install (`.build.info` vs version service), as DroidDeck does.

### Patcher

- Both existing patchers are GUI tools that need clicks; the old repo is outdated (last HS 24.6). Applying the community patch files directly in Kotlin is the reliable route. The patch is Blizzard-derived and has no licence, so do not bundle it in the APK; download it at patch time from hearthstoneaccess.com.
- The patch is tied to a Hearthstone version (`hearthstone_version` 37.2.0.258741 today) and is removed by Hearthstone updates.

### Speech

- Hearthstone Access speaks through NVDA (`nvdaControllerClient`) and falls back to Microsoft SAPI.
- The patch puts its own `nvdaControllerClient64.dll`, `Tolk.dll` and `SAAPI64.dll` in `Hearthstone_Data/Managed/Accessibility/`. Local DLLs win over prefix system32, so VoxDeck's bridge copies would be bypassed. `patchBundledSpeechDlls` replaces `nvdaControllerClient*` and `Tolk.dll` in the game folder, so run it after the patch. `SAAPI64.dll` is not covered by VoxDeck's bridge; unknown whether HSA uses it as the SAPI fallback path.
- Current Hearthstone is 64-bit (32-bit support ended with patch 36.0) and moved to a new Unity engine in 36.2. Whether Hearthstone 37.2 and the .NET mod run under VoxDeck's Proton/FEX on the Pixel 9a, and whether speech reaches TalkBack, is unknown until tested.

### Container and boot hook

- The hook must run only for the Hearthstone folder, before `Hearthstone.exe` starts, and must write the launch options and patch before launch. Use a marker in the game dir and re-patch when the Hearthstone version changes.
- `AudiogameSetupRunner` only runs for `GameSource.CUSTOM_GAME`; the Hearthstone folder is a custom game, so that branch is the place for the call.
- Hearthstone needs 1024x768 minimum; keyboard input and the VoxDeck Play Pad / Direct Touch layout for Hearthstone are not designed yet.

### Unknowns, plainly

- Whether Blizzard/Google sign-in completes in VoxDeck's WebView and returns a `WTCG` ticket.
- The prefix Windows user name in VoxDeck's Proton container (needed for `WineDpapi`).
- Exact Hearthstone manifest size and whether it ships an arm64 build.
- Whether Battle.net client UI can be read by OCR or UIA after setup.
- Whether ported custom game setup works with the `gn-download` crate as is (import/API drift vs DroidDeck's engine).
- Whether Hearthstone Access 37.2 speech works under VoxDeck Wine/FEX and whether `SAAPI64.dll` is needed.
