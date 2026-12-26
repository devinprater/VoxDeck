# Mali (Venus) Vulkan stack for VoxDeck

Ported from DroidDeck (`Droid-Deck/DroidDeck`, `tools/venus`, `VenusComponent.kt`,
`MaliCompatLayer.kt`, `MaliAutoRoute.kt`). On a Mali GPU, VoxDeck's modern (bionic) container
routes Vulkan through Mesa's Venus ICD, over a unix socket to virglrenderer's vtest server on the
Android side, which replays the calls on the phone's own Mali driver. Every other GPU keeps
VoxDeck's normal wrapper path; see "Where it is wired" below.

## What is in this branch

| Part | Source | Notes |
| --- | --- | --- |
| `assets/venus/libvulkan_virtio.so` | **Built here** (`tools/venus/build-icd.sh`) | Mesa 26.2.5 + DroidDeck's `mesa-venus-vtest.patch`, arm64 bionic, exports `vk_icd*` + `HMI`. DroidDeck's own ICD is glibc and cannot load in VoxDeck's bionic guest. |
| `assets/venus/linuxfs/usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so` | **Built here** (`tools/venus/build-layer.sh`) | DroidDeck's layer source (`tools/venus/layer`: BCn decode, dual-source blend, clip/cull distance, multi-viewport, fill mode, robustness2, SPIR-V 1.3, etc.), built with NDK clang for bionic. Only `getprogname()` replaces glibc's `program_invocation_short_name`. |
| `assets/venus/linuxfs/usr/local/share/vulkan/implicit_layer.d/VkLayer_droiddeck_mali_compat.json` | DroidDeck | VoxDeck writes the manifest with the layer's absolute imagefs path at session start. |
| `jniLibs/arm64-v8a/libvirgl_test_server.so`, `libvirgl_render_server.so`, `libepoxy.so` | **DroidDeck prebuilt** | Bionic virglrenderer 1.3.0 vtest server from `Droid-Deck/DroidDeck-Components` release `venus-dualsrc-463ba9ef` (`venus.tzst`, SHA-256 verified, see `release.env`). |
| `jniLibs/arm64-v8a/libvenus_virglrenderer.so` | **DroidDeck prebuilt**, renamed | The same release's `libvirglrenderer.so`, SONAME and the test server's `NEEDED` changed to `libvenus_virglrenderer.so` with `patchelf`. VoxDeck already ships its own `libvirglrenderer.so` for `VirGLRendererComponent`; the normal path is untouched. |

`build-icd.sh` needs `ANDROID_NDK_HOME` (VoxDeck pins NDK 27.3.13750724), `meson`/`ninja` and a
python3 with `mako` first on `PATH`, and `IMAGE_LIBS` pointing at an extracted VoxDeck
`imagefs/usr/lib` (from the `imagefs_bionic` component) for the bionic XCB libraries to link
against. `build-icd.sh` fetches the build-time X11/XCB headers from
`zchwen-stack/Virtio-Venus-for-Android` at pinned commit `e2b7b16b1f36` (MIT-style licenses).
`ci-build.sh` repeats the whole build (DroidDeck release download, ICD, layer, assembly into
`app/src/main` layout) and packs `venus.tzst`.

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
  `VTEST_SOCKET_NAME=<files>/venus/vtest.sock`, `MESA_VK_WSI_DEBUG=sw`,
  `DROIDDECK_MALI_COMPAT=1`, `DD_VENUS=1`, `GAMESCOPE_NO_YCBCR_SAMPLERS=1`,
  `GAMESCOPE_DISABLE_EXPLICIT_SYNC=1`. VoxDeck already sets `XWAYLAND_NO_GLAMOR=1` on
  non-Adreno gamescope sessions and `GALLIUM_DRIVER=zink`.

## gamescope WSI patches

`tools/gamescope/patches` carries the WSI-layer and Mali/Venus gamescope patches from DroidDeck
(0117, 0119, 0920-0936, 0998, 0999) with `tools/gamescope/PATCHES.md`. DroidDeck builds gamescope
3.16.29 from source; VoxDeck's modern gamescope payload is GameNative's bionic build
(`gamescope-gamenative-20261121.1.tzst`) and is not built from these patches in this branch. The
X11 display server is the path that needs no gamescope change. On the gamescope display server
the Venus env is applied and gamescope itself runs on Venus, but a phone test is needed; the
strongly recommended patches there are 0927 (wl_shm upload every commit), 0930/0931 (no immutable
YCbCr samplers / memory type fallback) and 0933-0936 (flippable image modifiers / swapchain
remake retries).

## Not verified here

Build and JVM unit tests only: this workspace has no Mali phone. The ICD, layer and server
libraries were built and inspected (`readelf`: bionic, arm64, 16 KB-aligned LOAD segments,
expected `NEEDED`/exports), not run on a device. The phone test must show DXVK accepts the GPU
(layer reports the missing features), the vtest server starts on `vtest.sock`, and a game
presents on the X11 display server.
