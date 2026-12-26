# gamescope WSI and Mali/Venus patches (ported from DroidDeck)

These patches come from DroidDeck's `tools/gamescope/patches` (gamescope 3.16.29). They are the
WSI-layer patches (0117, 0119), the non-Adreno/Mali-Venus series (0920-0936) and the forwarded
producer fence patches (0998, 0999). They are kept here as source for a patched gamescope build.

**Status in VoxDeck:** VoxDeck keeps two bionic gamescope payloads, both shipped in the APK assets
(`app/src/main/assets/`):

* `gamescope-gamenative-20261226.1-voxdeck.tzst` is the standard payload for non-Mali GPUs and for
  Mali GPUs without the active Venus route. Its `bin/gamescope` is GameNative's published binary
  unchanged (GameNative's own `libadrenotools_gamescope.so` WSI shim and `libgndrm_shim.so`).
* `gamescope-gamenative-20261226.2-mali.tzst` is the Mali payload. Its `bin/gamescope` is
  GameNative's gamescope bionic build (GameNative/gamescope branch `gamenative`, commit `f604d2d`)
  rebuilt for arm64 with these DroidDeck patches applied (same `NEEDED` list, same payload layout).
  `GamescopePayload` stages this payload only when `MaliVenus.maliGamescopePayload` is true (the
  Venus route is active on a gamescope session); with Venus off, or on any other GPU, it stages the
  standard payload, as on main. `MaliVenus.statusText` says "Mali gamescope payload active." only
  in that state.

Both payloads replace `bin/Xwayland` with a rebuild that takes the payload directory from
`WLR_XWAYLAND` (see "Xwayland payload path" below). GameNative's published payload
`gamescope-gamenative-20261121.1.tzst` remains only as a download fallback when a build ships no
standard asset. The gamescope display server on Mali/Venus runs on the patched binary; the X11
display server uses the same patched payload (no X11-specific gamescope change was needed).

### Xwayland payload path

GameNative's payload `bin/Xwayland` is built with
`GN_XWAYLAND_PREFIX=/data/user/0/app.gamenative/files/gamescope` and bakes that prefix into
Xwayland (`XKB_BASE_DIRECTORY`/`XKB_BIN_DIRECTORY`, the xkbcomp output directory, the server lock
directory and the adm file). VoxDeck's package is `app.voxdeck` (test build `app.voxdeck.hstest`),
so Xwayland cannot read `share/X11/xkb`, cannot run `bin/xkbcomp` and fails the virtual core
keyboard (`XKB: Failed to compile keymap` / `Failed to activate virtual core keyboard: 2`), then
wlroots reports `Xwayland startup failed, not setting up xwm` and gamescope
`Failed to initialize wlserver`.

The payload `bin/Xwayland` is rebuilt from GameNative/xserver branch `gamenative-xwayland-24.1.15`
(project version 24.1.15) with these changes on top of its Android tree:

* new `os/gn_runtime.h`: `gn_runtime_prefix()` reads `VOXDECK_GAMESCOPE_DIR`, else
  `WLR_XWAYLAND` with `/bin/Xwayland` removed, else the compile-time GameNative prefix;
* `xkb/xkbInit.c`: a constructor sets `XkbBaseDirectory=<prefix>/share/X11/xkb` and
  `XkbBinDirectory=<prefix>/bin` from `gn_runtime_prefix()`;
* `xkb/ddxLoad.c`: `OutputDirectory()` uses `<prefix>/tmp/xkb` first;
* `os/utils.c`: the server lock directory uses `<prefix>/tmp`;
* `os/osinit.c`: the adm file uses `<prefix>/adm`.

Build environment: NDK 27.3.13750724; Termux aarch64 prefix from `termuxfs-aarch64.tar` plus
`android/ci/termux-prefix.sh` (needs host `m4`); host `wayland-scanner` 1.24 (its pkg-config file
visible to the build and `hw/xwayland/meson.build`'s scanner lookup pointed at it);
`android/build-xwayland.sh` environment with `GN_XWAYLAND_DEPS_PREFIX` pointing at the Termux
prefix; after `meson setup`, remove the empty `-Wl,-rpath, ` from `build-android/build.ninja` and
run `ninja -C build-android`. The result keeps the stock `NEEDED` list and 16 KB page alignment.
Payloads: the stock and Mali payload trees extracted, `bin/Xwayland` replaced, repacked
deterministically (`tar --sort=name --mtime=@<epoch> --owner=0 --group=0 --numeric-owner -C stage
-cf - bin lib share tmp | zstd -19`) as `gamescope-gamenative-20261226.1-voxdeck.tzst` and
`gamescope-gamenative-20261226.2-mali.tzst`.

### Bionic build recipe

Source: `https://github.com/GameNative/gamescope`, branch `gamenative`, commit `f604d2d`
(submodules including `thirdparty/SPIRV-Headers`). Build environment:

* NDK 27.3.13750724; termux aarch64 prefix from GameNative's `termuxfs-aarch64.tar`
  (`android/ci/termux-prefix.sh` builds wayland-protocols 1.49, luajit, hwdata, libXres,
  libxkbfile, xcb-util-wm, libXfont2, libxcvt and GL headers).
* Host tools: wayland-scanner 1.24, glslangValidator; a host `xwayland.pc` and a host hwdata.pc
  are needed by wlroots/libdisplay-info (the prefix's own wayland-scanner is aarch64 and cannot
  run on the build machine). wlroots' generated `include/wayland-protocols/*-enum.h` were made
  with `wayland-scanner enum-header` because the prefix's wayland-protocols was built without a
  host scanner.
* `android/build-gamescope.sh --setup-only` applied the GameNative patch train (0001-0054);
  wlroots patches W1-W4 (`android/patches/wlroots`) were applied to the wlroots submodule.
  Then `tools/gamescope/bionic/droiddeck-on-gamenative.patch` (the DroidDeck delta adapted to
  that tree, relative to GameNative's patched `src/`) was applied with `git apply`.
  It touches only `src/rendervulkan.cpp`/`.hpp`, `src/steamcompmgr.cpp`, `src/waitable.h`,
  `src/Backends/WaylandBackend.cpp`, `src/Backends/SDLBackend.cpp` and five new headers.
* Meson options: `--cross-file android/cross/aarch64-linux-android.txt --buildtype=release
  -Ddrm_backend=enabled -Dsdl2_backend=disabled -Denable_openvr_support=false
  -Denable_gamescope_wsi_layer=false -Denable_tests=false -Denable_zenity=false
  -Dpipewire=disabled -Dinput_emulation=disabled -Davif_screenshots=disabled -Drt_cap=disabled
  -Dwlroots:backends= -Dwlroots:session=disabled -Dwlroots:examples=false`.
* Build only the servers: `ninja -C build-android src/gamescope src/gamescopereaper`. The build
  recipe must remove the empty ` -Wl,-rpath, ` argument Meson emits in `build.ninja` (lld then
  reports `stray --end-group`); libliftoff examples are not built.
* Payload: the current payload extracted, `bin/gamescope` replaced with the built binary,
  repacked deterministically (`tar --sort=name --mtime=@<epoch> --owner=0 --group=0
  --numeric-owner -C stage -cf - bin lib share tmp | zstd -19`) as the Mali payload
  (`gamescope-gamenative-20261226.1-mali.tzst`, superseded by `20261226.2-mali.tzst` with the
  rebuilt `bin/Xwayland`; the `bin/gamescope` binary is unchanged).

### Patch status on the bionic build

| Patch | Status in `20261226.2-mali` |
| --- | --- |
| 0117, 0119 | Not compiled: they patch the gamescope WSI layer, and GameNative builds with `-Denable_gamescope_wsi_layer=false` (its `libadrenotools_gamescope.so` shim replaces the layer). |
| 0921 | Applied (Imagination vendor ID 0x1010 uses the single-pixel RCAS shader). |
| 0922 | Applied (PowerVR linear DMA-BUF import, FD memory type intersection; `dmabuf_import.hpp`). |
| 0923 | Applied (`nested_surface_format.hpp` keeps an RGBA SDR copy surface for PowerVR). |
| 0924, 0925 | Applied to source; SDL backend is disabled in the bionic build (`-Dsdl2_backend=disabled`), so they are not in the binary. |
| 0926 | Applied (`GAMESCOPE_DISABLE_EXPLICIT_SYNC=1` turns explicit sync off in Wayland/SDL backends). |
| 0927 | Applied (shm buffers are not memoized; every shm commit uploads). |
| 0928 | Native equivalent in GameNative (`m_bNullDescriptor`, `nullImageView`/`nullYcbcrImageView`); DroidDeck's duplicate was not added. |
| 0929 | Applied on top of GameNative's existing pipeline-failure log (adds SPIR-V capability list). |
| 0930 | Adapted: GameNative's `GAMESCOPE_MALI_NO_IMMUTABLE_YCBCR` path also accepts VoxDeck's `GAMESCOPE_NO_YCBCR_SAMPLERS=1` and skips the probe. |
| 0931 | Adapted into GameNative's `findMemoryType`: host-visible fallback without DEVICE_LOCAL and memory-type failure log. |
| 0932 | Applied (waitable name/fd/target in the hung-up log; Wayland input thread names its display error). |
| 0933, 0934, 0935, 0936 | Applied (flippable image modifier fallbacks + linear retry + swapchain remake retries/release); 0936's include hunk added by hand. |
| 0998, 0999 | Skipped: they target DroidDeck's Wayland-host `droiddeck_frame_acquire_v1` producer-fence protocol, which GameNative's Android DRM backend does not implement. |

Descriptions below are DroidDeck's, with the app name adjusted.

## WSI layer

- `0117-wsi-cache-present-bypass-check.patch`: `QueuePresentKHR` in the WSI layer calls
  `canBypassXWayland` for every swapchain on every present, making several synchronous X requests.
  `DROIDDECK_WSI_BYPASS_CHECK_MS` keeps the result for that many milliseconds (unset/0 keeps the
  per-present check; surface creation and capability queries still check every time).
- `0119-wsi-default-images-under-limiter.patch`: while Steam's frame limiter forces FIFO, the
  layer reports and enforces its default minimum of 3 images instead of the raised
  `GAMESCOPE_WSI_MIN_IMAGE_COUNT` (8), so a limited game no longer queues up to seven frames
  inside gamescope. DXVK/VKD3D-Proton recreate their swapchain on the limiter change.

## Non-Adreno / Mali-Venus series

- `0920-nested-swapchain-capability-fallback.patch`: negotiate the surface's usages,
  mutable-format support, image count, alpha and extent; use offscreen composition and GPU copies
  when required.
- `0921-powervr-single-pixel-rcas.patch`: use the single-pixel RCAS shader on PowerVR, where the
  quad variant fails compilation.
- `0922-powervr-linear-dmabuf-import.patch`: retain the explicit linear layout when PowerVR
  rejects the mutable-format query, and intersect imported-image and FD memory-type masks.
- `0923-powervr-rgba-copy-surface.patch`: require an advertised RGBA SDR copy surface matching the
  shader's `rgba8` storage view.
- `0924-sdl-preserve-explicit-refresh.patch`, `0925-sdl-wait-before-present.patch`: preserve the
  configured refresh across SDL events and finish composition before presenting without a
  render-finished semaphore.
- `0926-explicit-sync-switch.patch`: `GAMESCOPE_DISABLE_EXPLICIT_SYNC=1` makes the nested
  (Wayland and SDL) backends report no explicit sync, so gamescope does not offer
  `wp_linux_drm_syncobj_manager_v1` and clients use implicit sync. The Venus route sets it
  because Mali has no DRM syncobjs.
- `0927-shm-buffers-upload-every-commit.patch` (David Cimo, for Mali through Venus): with no DRM
  node, Xwayland has no glamor and commits a few `wl_shm` buffers over and over with new pixels.
  gamescope memoizes one texture per `wlr_buffer`, and a shm buffer's texture is a copy taken at
  import, so the screen cycled through the first frames. Only dma-buf textures are memoized now;
  a shm buffer is uploaded on every commit.
- `0928-robustness2-optional.patch`: treats `VK_EXT_robustness2` as optional.
- `0929-log-failing-compute-pipeline.patch`: when `vkCreateComputePipelines` fails, one extra line
  per shader type names the pipeline and the SPIR-V capabilities its shader declares.
- `0930-composite-without-immutable-ycbcr-samplers.patch`: when the driver refuses the start-up
  composite pipeline, rebuild the descriptor layout without binding 4's immutable YCbCr samplers
  and probe again; `GAMESCOPE_NO_YCBCR_SAMPLERS=1` forces it (set by the Venus route).
- `0931-memory-type-fallback-keep-probe.patch`: `findMemoryType` asks for
  DEVICE_LOCAL|HOST_VISIBLE memory and falls back to host-visible memory without DEVICE_LOCAL,
  logging the requested properties, type bits and every memory type when it fails; keeps 0930's
  probe pipeline instead of destroying it (destroying a pipeline the Venus host refused killed
  the render server) and skips it when `GAMESCOPE_NO_YCBCR_SAMPLERS=1`.
- `0932-name-hung-up-waitable.patch`: "IWaitable hung up. Aborting." names the waitable's class,
  its fd and what the fd is; the Wayland input thread says why the compositor connection ended.
- `0933-flippable-image-unexportable-modifiers.patch`: a flippable (dma-buf exported) image whose
  modifiers the driver supports but does not report EXPORTABLE uses them anyway; an image with no
  usable modifier fails with a log line instead of asserting in `CVulkanTexture::BInit`.
- `0934-flippable-image-no-backend-modifiers.patch`: when the nested backend offers no modifier
  for a flippable image's format, `BInit` tries linear and logs instead of asserting
  `!modifiers.empty()` (NieR Replicant on a Pixel 9a under Venus).
- `0935-flippable-image-linear-when-driver-rejects-all.patch`: when the driver rejects every
  offered modifier and linear was among them, try linear anyway.
- `0936-nested-swapchain-remake-retries.patch`: log the VkResult of failed swapchain calls,
  release a half-built swapchain so retries succeed, retry up to 10 times 100 ms apart, end
  gamescope with a logged reason instead of an assertion if it still cannot be made, and destroy
  a texture's `VkImage` when memory allocation fails.

## Forwarded producer fences

- `0998-forward-verified-producer-acquire-fences.patch`: when the host advertises
  `droiddeck_frame_acquire_v1`, validate a native sync_file against one surface attachment and
  commit generation and forward it only for a forwarded, unchanged source buffer.
- `0999-forward-pending-producer-fences.patch`: a host offering version 2 accepts a pending
  fence, so a frame goes on at once while its producer is still writing (version 1 hosts still
  get signaled fences only; a failed fence is never shown).
