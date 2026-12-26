# Host Vulkan probe (`libhostvkprobe.so`)

`MaliVenus.decide` runs this probe on the host GPU before it routes a Mali session to Venus. It
loads the phone's own Vulkan loader (`libvulkan.so`), not Venus, and returns `key=value` lines
that `HostVulkanProbe.kt` parses into a route decision and a one-line spoken reason on failure.

Checks, in order:

1. Vulkan loader and device API version are at least 1.2.
2. Device extensions `VK_KHR_external_memory_fd` and `VK_KHR_external_semaphore_fd`.
3. The six DXVK-required features (the same six DroidDeck's Mali compat layer makes up for):
   `fillModeNonSolid`, `multiViewport`, `shaderClipDistance`, `shaderCullDistance`,
   `textureCompressionBC`, and `robustBufferAccess2` (with `VK_EXT_robustness2`).
4. Memory types: at least one `DEVICE_LOCAL` and one `HOST_VISIBLE` type (unified memory is
   reported but not required; gamescope patch 0931 handles a device without a combined type).

Any failure is `ok=0` with `failed=<check>` and a short detail. The native code checks every
function pointer and `VkResult`, never assumes an extension or feature, and the Kotlin side
catches every load/call/parse failure, so an unexpected driver falls back to the normal path with
a spoken line naming the check.

Source: `tools/hostvkprobe/hostvkprobe.c`. Rebuild and stage into the APK's modern jniLibs with:

```bash
ANDROID_NDK_HOME=/path/to/ndk-27.3.13750724 tools/hostvkprobe/build.sh
```

The result is `app/src/modern/jniLibs/arm64-v8a/libhostvkprobe.so` (stripped, 16 KB-aligned).
