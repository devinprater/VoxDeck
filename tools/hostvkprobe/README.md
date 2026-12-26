# Host Vulkan probe (`libhostvkprobe.so`)

`MaliVenus.decide` runs this probe on the host GPU before it routes a Mali session to Venus. It
loads the phone's own Vulkan loader (`libvulkan.so`), not Venus, and returns `key=value` lines
that `HostVulkanProbe.kt` parses into a route decision and a one-line spoken reason on failure.

Checks, in order:

1. Vulkan loader and device API version are at least 1.2.
2. Device extensions `VK_KHR_external_memory_fd` and `VK_KHR_external_semaphore_fd`.
3. Memory types: at least one `DEVICE_LOCAL` and one `HOST_VISIBLE` type (unified memory is
   reported but not required; gamescope patch 0931 handles a device without a combined type).

Diagnostics only, never a failure:

- `feat_*`: the six DXVK-required features (`fillModeNonSolid`, `multiViewport`,
  `shaderClipDistance`, `shaderCullDistance`, `textureCompressionBC`, `robustBufferAccess2`) and
  the extensions `VK_EXT_robustness2`, plus `mem_*`. DXVK requires the six on the Vulkan device
  it sees. Mali drivers lack them, and the Mali compat Vulkan layer that the Venus route stages in
  the guest reports and emulates them (the same six DroidDeck's layer makes up for), so the phone
  driver does not need them for Venus.

Any real failure is `ok=0` with `failed=<check>` and a short detail. The native code checks every
function pointer and `VkResult`, never assumes an extension or feature, and the Kotlin side
catches every load/call/parse failure, so an unexpected driver falls back to the normal path with
a spoken line naming the check. `HostVulkanProbe` logs the full output as one line, so the next
launch log shows every `feat_*` value even when the probe passes.

Source: `tools/hostvkprobe/hostvkprobe.c`. Rebuild and stage into the APK's modern jniLibs with:

```bash
ANDROID_NDK_HOME=/path/to/ndk-27.3.13750724 tools/hostvkprobe/build.sh
```

The result is `app/src/modern/jniLibs/arm64-v8a/libhostvkprobe.so` (stripped, 16 KB-aligned).
