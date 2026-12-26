# gamescope WSI and Mali/Venus patches (ported from DroidDeck)

These patches come from DroidDeck's `tools/gamescope/patches` (gamescope 3.16.29). They are the
WSI-layer patches (0117, 0119), the non-Adreno/Mali-Venus series (0920-0936) and the forwarded
producer fence patches (0998, 0999). They are kept here as source for a patched gamescope build.

**Status in VoxDeck:** VoxDeck's modern gamescope payload is built by GameNative
(`gamescope-gamenative-20261121.1.tzst`, bionic, with its own `libadrenotools_gamescope.so`
WSI shim and `libgndrm_shim.so`). It is not built from these patches in this branch, so they are
not compiled or verified here. The X11 display server is the path that works with VoxDeck's
existing images. To support the gamescope display server on Mali/Venus, rebuild the payload from
GameNative's gamescope source with at least 0927, 0930, 0931 and 0933-0936 applied (plus 0926,
0929, 0932 for diagnostics); the Venus route already exports `GAMESCOPE_NO_YCBCR_SAMPLERS=1`,
`GAMESCOPE_DISABLE_EXPLICIT_SYNC=1` and `MESA_VK_WSI_DEBUG=sw` for it.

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
