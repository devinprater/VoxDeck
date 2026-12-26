# Mali (Venus) Vulkan stack for VoxDeck

Ported from DroidDeck (`Droid-Deck/DroidDeck`, `tools/venus`, `VenusComponent.kt`,
`MaliCompatLayer.kt`, `MaliAutoRoute.kt`). On a Mali GPU, VoxDeck's modern (bionic) container
routes Vulkan through Mesa's Venus ICD, over a unix socket to virglrenderer's vtest server on the
Android side, which replays the calls on the phone's own Mali driver. Every other GPU keeps
VoxDeck's normal wrapper path; see "Where it is wired" below.

## Libraries: all built from source, pinned

Nothing in `app/src/main/assets/venus` or the four Mali `jniLibs` is taken prebuilt. Every
library is compiled here from the revisions in `tools/venus/pins.env`:

| File | Built from | Recipe |
| --- | --- | --- |
| `assets/venus/libvulkan_virtio.so` | Mesa `MESA_VERSION` + DroidDeck's `tools/venus/mesa-venus-vtest.patch` at `DROIDDECK_COMMIT`; X11 headers from zchwen `HELPERS_COMMIT` | `build-icd.sh` (NDK, `-Dplatforms=android,x11`, `vk_icd*` exports added, XCB linked against empty SONAME stubs) |
| `assets/venus/linuxfs/usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so` and its `.json` manifest | DroidDeck `tools/venus/layer` at `DROIDDECK_COMMIT`, plus `layer-bionic.patch` (`getprogname()`) and `layer-device-fix.patch` (`geometryStreams`) | `build-layer.sh` (NDK clang, 16 KB alignment) |
| `jniLibs/arm64-v8a/libvirgl_test_server.so`, `libvirgl_render_server.so`, `libvenus_virglrenderer.so` | virglrenderer `VIRGLRENDERER_VERSION` at its tag + DroidDeck's three `virglrenderer-*.patch` at `DROIDDECK_COMMIT` | `build-vtest.sh` (NDK, `-Dvenus=true`, vtest server) |
| `jniLibs/arm64-v8a/libepoxy.so` | libepoxy `LIBEPOXY_VERSION` | `build-vtest.sh` (NDK, meson) |

The virglrenderer library is renamed to `libvenus_virglrenderer.so` (SONAME and the test
server's `NEEDED` changed with `patchelf`) so VoxDeck's own `libvirglrenderer.so` for
`VirGLRendererComponent` stays untouched.

`tools/venus/pins.env` also keeps `DROIDDECK_COMPONENTS_TAG`/`DROIDDECK_COMPONENTS_SHA256` for
reference only: that is the `Droid-Deck/DroidDeck-Components` release (`venus.tzst`) that held
these bionic vtest files before VoxDeck built them from source. No VoxDeck build step uses it.

### Rebuilding and updating

`ci-build.sh` fetches DroidDeck at `DROIDDECK_COMMIT` (`fetch-droiddeck.sh`, applying
`layer-bionic.patch` and `layer-device-fix.patch`), the upstream sources, then builds and stages
everything. It needs
`ANDROID_NDK_HOME` (VoxDeck pins NDK 27.3.13750724), `meson`/`ninja` and a python3 with
`mako`/`pyyaml`/`packaging` first on `PATH`, `patchelf` (`pip install patchelf`), `git`, `curl`,
`tar` and `patch`.

* Manual: set the pins in `tools/venus/pins.env`, run
  `tools/venus/ci-build.sh --stage`, commit the pin and the rebuilt files together.
* Release builds: pass `-PrefreshMaliVenus=true` to an `assemble*Release` / `bundle*Release` task
  (for example `./gradlew -PrefreshMaliVenus=true :app:bundleModernRelease`) to make it depend on
  the Gradle task `refreshMaliVenusLibraries`, which runs `ci-build.sh --stage` first, so that
  release never ships libraries that differ from `pins.env`. Without the property, release builds
  ship the committed, pinned files and need no extra tools; debug builds always reuse the
  committed files.
* Drift report: `tools/venus/check-updates.sh` compares the pins with upstream (DroidDeck
  `tools/venus` and `tools/gamescope` changes since `DROIDDECK_COMMIT`, DroidDeck-Components'
  newest `venus.tzst` release, Mesa, virglrenderer, libepoxy and Vulkan-Headers tags). The
  `Mali Venus pins` workflow runs it on PRs that touch `tools/venus` and weekly, and writes the
  report to the job summary. It exits non-zero when DroidDeck changed under `tools/venus` or
  `tools/gamescope`.

To take a newer DroidDeck or upstream version: bump the matching value in `pins.env` (and copy
any new DroidDeck patch names into `ci-build.sh`/`build-vtest.sh`/`build-icd.sh` if DroidDeck adds
files), run `tools/venus/ci-build.sh --stage`, run the Mali unit tests and a build, then commit
the pin and the rebuilt libraries together.

## Where it is wired

* `app/src/main/java/app/gamenative/mali/`
  * `VenusComponent.kt`: the ported DroidDeck component. Stages the ICD and the compat layer into
    `filesDir/venus` and `imagefs/usr/local/lib/droiddeck-mali`, writes both manifests, starts
    `libvirgl_test_server.so --venus --no-virgl --socket-path <files>/venus/vtest.sock` with
    `LD_LIBRARY_PATH=nativeLibraryDir`, `RENDER_SERVER_EXEC_PATH=<nativeLibraryDir>/libvirgl_render_server.so`,
    `TMPDIR=cacheDir`, and stops it with the session. Implements `EnvironmentComponent`, so
    `XEnvironment` starts it before the guest and stops it on exit.
  * `MaliAutoRoute.kt`: ported auto-route rules (DroidDeck's `BRIDGE` is VoxDeck's `NORMAL`).
  * `MaliCompatLayer.kt`: ported layer manifest/disable env.
  * `MaliVenus.kt`: the decision (Mali GPU + bionic container + toggle + component present) and
    the spoken/logged status.
* `XServerScreen.kt` (`setupXEnvironment`): decides the route on Mali, stages the component, adds
  `VenusComponent` to the `XEnvironment`, applies the Venus env after
  `extractGraphicsDriverFiles` and all container env vars, keeps the compat layer idle with
  `DROIDDECK_MALI_COMPAT_DISABLE=1`/`DROIDDECK_MALI_COMPAT=0` when a Mali session uses the normal
  path, and calls `VoxDeckSpeechRouter.announce` with "Mali Venus graphics active." or
  "Mali normal graphics active. …". On non-Mali GPUs nothing is decided or announced.
* `BionicProgramLauncherComponent.applyGamescopeEnv`: keeps `VK_ICD_FILENAMES` when
  `VTEST_SOCKET_NAME` is set (Venus), otherwise still sets the `adrenotools_gamescope` shim ICD
  exactly as before.
* `FossilizeManager`: skips its capture layer and the wrapper shader replay on a Venus session
  (Mesa's own shader cache is used); the normal path is unchanged.
* `GraphicsTab.kt` + `ContainerData.maliVenus` (stored as container extra `maliVenus`): a
  "Mali Venus (Vulkan)" switch shown only on Mali. Unset = auto (on unless the GPU is a G2-Ultra),
  matching DroidDeck's `MaliAutoRoute.venusStallsOn`. Toggling speaks "Mali Venus graphics on/off
  for the next launch".
* Env vars on the Venus route (`VenusComponent.guestEnv`, DroidDeck's list plus explicit sync):
  `VK_ICD_FILENAMES=<files>/venus/virtio_icd.json`, `VN_DEBUG=vtest`,
  `VTEST_SOCKET_NAME=<files>/venus/vtest.sock`, `MESA_VK_WSI_DEBUG=sw,noshm` on X11 (and
  `MESA_VK_WSI_DEBUG=sw` on gamescope), `DROIDDECK_MALI_COMPAT=1`, `DD_VENUS=1`,
  `GAMESCOPE_NO_YCBCR_SAMPLERS=1`, `GAMESCOPE_DISABLE_EXPLICIT_SYNC=1`. VoxDeck already sets
  `XWAYLAND_NO_GLAMOR=1` on non-Adreno gamescope sessions and `GALLIUM_DRIVER=zink`.

On X11, Mesa's software WSI would otherwise pick its SHM pixmap path: VoxDeck's X server
advertises MIT-SHM, DRI3 and Present, but `MITSHMExtension` has no CreatePixmap (opcode 5), so
`x11_image_init`'s `xcb_shm_create_pixmap` fails, `PresentExtension.presentPixmap` throws
`BadPixmap` on the missing pixmap, and no frame reaches the window while the game keeps
running. `noshm` clears `wants_shm`/`has_mit_shm`, so `x11_present_to_x11_sw` uses
`xcb_put_image`, which the X server implements (`DrawRequests.putImage`). Gamescope stays on
`sw` because its Wayland backend presents through shared memory.

## gamescope WSI patches and Mali payload

`tools/gamescope/patches` carries the WSI-layer and Mali/Venus gamescope patches from DroidDeck
(0117, 0119, 0920-0936, 0998, 0999) with `tools/gamescope/PATCHES.md`. VoxDeck now ships a second
bionic gamescope payload for Mali GPUs: `gamescope-gamenative-20261226.1-mali.tzst`, in
`app/src/main/assets`. It is GameNative's gamescope source rebuilt for arm64 with the applicable
DroidDeck patches (0921-0936; 0117/0119 and 0998/0999 are not built, see `PATCHES.md`). The
non-Mali path keeps downloading GameNative's current payload `gamescope-gamenative-20261121.1.tzst`.
`GamescopePayload.ensure(context, mali = ...)` stages the payload per GPU, and the Mali status
line adds "Mali gamescope payload active." on gamescope sessions.

On a Mali session the Venus env is applied and gamescope itself runs on Venus on both the X11
and gamescope display servers; the gamescope display server on Mali/Venus still needs a phone test.

## DXVK 1.10.3 and geometryStreams

DXVK 1.10.3 (VoxDeck's default DXVK on non-Turnip GPUs) always requests `geometryStreams` with
`transformFeedback`, although it only checks `transformFeedback` and never uses geometry streams.
Mali-G715 drivers report `transformFeedback` true and `geometryStreams` false (one stream), so
the Venus ICD refused `vkCreateDevice` with `VK_ERROR_FEATURE_NOT_PRESENT` on the phone.
`layer-device-fix.patch` clears the `geometryStreams` request for the driver call when the driver
reports it false, and puts it back afterwards, like the `robustBufferAccess2` handling. The layer
now also logs the result, gaps, feature chain and enabled extensions when `vkCreateDevice` fails.

## Host Vulkan probe

Before routing to Venus, `MaliVenus.decide` runs `HostVulkanProbe` (`libhostvkprobe.so`, source
and build script in `tools/hostvkprobe`). It probes the phone's real Vulkan driver for Vulkan 1.2,
`VK_KHR_external_memory_fd`/`VK_KHR_external_semaphore_fd`, and device-local/host-visible memory
types. The six DXVK-required features (`fillModeNonSolid`, `multiViewport`, `shaderClipDistance`,
`shaderCullDistance`, `textureCompressionBC`, `robustBufferAccess2`) are written to the output as
`feat_*` lines for diagnostics only and never fail the probe: Mali drivers lack them, and the
Mali compat Vulkan layer that the Venus route stages in the guest reports and emulates them for
DXVK. The full probe output is logged, so the next launch log shows every `feat_*` value. Only a
passing probe routes to Venus. A failure speaks one short line naming the failed check ("Mali
normal graphics active. Venus probe failed: ...") and uses the normal path; load, call and parse
failures are caught, so an unexpected Mali driver does not crash.

## Not verified here

Build and JVM unit tests only: this workspace has no Mali phone. The ICD, layer, server libraries
and the patched gamescope binary were built and inspected (`readelf`: bionic, arm64, 16 KB-aligned
LOAD segments, expected `NEEDED`/exports; gamescope payload contains the patched `bin/gamescope`),
not run on a device. The host Vulkan probe was built and its parser/status logic unit-tested, not
run on a phone driver. The phone test must show DXVK accepts the GPU (layer reports the missing
features), the vtest server starts on `vtest.sock`, a game presents on the X11 display server,
and gamescope on the gamescope display server shows a frame; the log should show the probe result
and the spoken status line.
