// Host Vulkan capability probe for VoxDeck's Mali/Venus route.
//
// Runs in the app process, loads the phone's own Vulkan loader (libvulkan.so) and answers one
// question: can this GPU host the DXVK requirement set and the external-memory/semaphore path
// the Venus route needs? It never assumes a driver feature: every pointer is checked, every
// VkResult is checked, and any failure comes back as a line for the caller to speak and log.
//
// Output is key=value lines. On failure:
//   ok=0
//   failed=<token>        (loader, vulkan_version, instance, functions, device, extensions,
//                          external_memory_fd, external_semaphore_fd, features,
//                          feature_<name>, memory_types)
//   detail=<human text>
// Diagnostics gathered before the failure (device, api, ext_*, feat_*, mem_*) are still printed.
//
// DXVK refuses a GPU without these six (DroidDeck layer: tools/venus/layer/mali_compat.h):
// fillModeNonSolid, multiViewport, shaderClipDistance, shaderCullDistance, textureCompressionBC
// and robustBufferAccess2.

#include <dlfcn.h>
#include <jni.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

#define PROBE_OUT_SIZE 4096
#define PROBE_MAX_DEVICES 16
#define PROBE_MAX_EXTENSIONS 4096

typedef struct {
    char *buf;
    size_t cap;
    size_t len;
} Writer;

static void write_line(Writer *w, const char *fmt, ...) {
    if (w->len >= w->cap) return;
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(w->buf + w->len, w->cap - w->len, fmt, ap);
    va_end(ap);
    if (n < 0) return;
    if ((size_t)n >= w->cap - w->len) w->len = w->cap - 1;
    else w->len += (size_t)n;
}

static void copy_sanitized(char *dst, size_t cap, const char *src) {
    if (!dst || cap == 0) return;
    if (!src) src = "";
    size_t j = 0;
    for (size_t i = 0; src[i] != '\0' && j + 1 < cap; i++) {
        char c = src[i];
        if (c == '\n' || c == '\r') c = ' ';
        dst[j++] = c;
    }
    dst[j] = '\0';
}

static bool extension_present(const VkExtensionProperties *exts, uint32_t count, const char *name) {
    if (!exts || !name) return false;
    for (uint32_t i = 0; i < count; i++) {
        if (strcmp(exts[i].extensionName, name) == 0) return true;
    }
    return false;
}

static const char *result_name(VkResult res) {
    switch (res) {
        case VK_SUCCESS: return "VK_SUCCESS";
        case VK_ERROR_OUT_OF_HOST_MEMORY: return "VK_ERROR_OUT_OF_HOST_MEMORY";
        case VK_ERROR_OUT_OF_DEVICE_MEMORY: return "VK_ERROR_OUT_OF_DEVICE_MEMORY";
        case VK_ERROR_INITIALIZATION_FAILED: return "VK_ERROR_INITIALIZATION_FAILED";
        case VK_ERROR_EXTENSION_NOT_PRESENT: return "VK_ERROR_EXTENSION_NOT_PRESENT";
        case VK_ERROR_INCOMPATIBLE_DRIVER: return "VK_ERROR_INCOMPATIBLE_DRIVER";
        case VK_ERROR_FEATURE_NOT_PRESENT: return "VK_ERROR_FEATURE_NOT_PRESENT";
        default: return "VkResult error";
    }
}

static void probe(char *out, size_t out_size) {
    Writer w = { out, out_size, 0 };
    if (out_size > 0) out[0] = '\0';

    void *lib = NULL;
    VkInstance instance = VK_NULL_HANDLE;
    PFN_vkDestroyInstance destroyInstance = NULL;
    VkPhysicalDevice *devices = NULL;
    VkExtensionProperties *exts = NULL;

    char failed[64] = "";
    char detail[256] = "";
    char device_name[256] = "";
    uint32_t api_major = 0, api_minor = 0, api_patch = 0;
    uint32_t loader_major = 0, loader_minor = 0, loader_patch = 0;
    bool ext_external_memory_fd = false;
    bool ext_external_semaphore_fd = false;
    bool ext_robustness2 = false;
    bool feat_fill_mode = false;
    bool feat_multi_viewport = false;
    bool feat_clip_distance = false;
    bool feat_cull_distance = false;
    bool feat_bc = false;
    bool feat_robust_buffer_access2 = false;
    uint32_t mem_type_count = 0;
    bool mem_device_local = false;
    bool mem_host_visible = false;
    bool mem_unified = false;
    unsigned long long mem_device_heap_mb = 0;
    bool ok = false;

#define FAIL(token, ...) do { \
        snprintf(failed, sizeof(failed), "%s", token); \
        snprintf(detail, sizeof(detail), __VA_ARGS__); \
        goto done; \
    } while (0)

    lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) lib = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!lib) FAIL("loader", "cannot load libvulkan.so: %s", dlerror() ? dlerror() : "unknown error");

    PFN_vkGetInstanceProcAddr gipa = (PFN_vkGetInstanceProcAddr) dlsym(lib, "vkGetInstanceProcAddr");
    if (!gipa) FAIL("loader", "libvulkan.so has no vkGetInstanceProcAddr");
    PFN_vkCreateInstance createInstance = (PFN_vkCreateInstance) gipa(NULL, "vkCreateInstance");
    if (!createInstance) FAIL("loader", "libvulkan.so has no vkCreateInstance");

    uint32_t loader_version = VK_API_VERSION_1_0;
    PFN_vkEnumerateInstanceVersion enumerateInstanceVersion =
        (PFN_vkEnumerateInstanceVersion) gipa(NULL, "vkEnumerateInstanceVersion");
    if (enumerateInstanceVersion) {
        VkResult res = enumerateInstanceVersion(&loader_version);
        if (res != VK_SUCCESS) loader_version = VK_API_VERSION_1_0;
    }
    loader_major = VK_API_VERSION_MAJOR(loader_version);
    loader_minor = VK_API_VERSION_MINOR(loader_version);
    loader_patch = VK_API_VERSION_PATCH(loader_version);
    if (loader_version < VK_API_VERSION_1_2) {
        FAIL("vulkan_version", "Vulkan loader %u.%u is below 1.2", loader_major, loader_minor);
    }

    VkApplicationInfo app_info;
    memset(&app_info, 0, sizeof(app_info));
    app_info.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app_info.pApplicationName = "VoxDeck host Vulkan probe";
    app_info.applicationVersion = 1;
    app_info.pEngineName = "VoxDeck";
    app_info.engineVersion = 1;
    app_info.apiVersion = VK_API_VERSION_1_2;

    VkInstanceCreateInfo instance_info;
    memset(&instance_info, 0, sizeof(instance_info));
    instance_info.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instance_info.pApplicationInfo = &app_info;

    VkResult res = createInstance(&instance_info, NULL, &instance);
    if (res != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        instance = VK_NULL_HANDLE;
        FAIL("instance", "vkCreateInstance failed: %s (%d)", result_name(res), (int) res);
    }

    destroyInstance = (PFN_vkDestroyInstance) gipa(instance, "vkDestroyInstance");
    PFN_vkEnumeratePhysicalDevices enumerateDevices =
        (PFN_vkEnumeratePhysicalDevices) gipa(instance, "vkEnumeratePhysicalDevices");
    PFN_vkGetPhysicalDeviceProperties getProperties =
        (PFN_vkGetPhysicalDeviceProperties) gipa(instance, "vkGetPhysicalDeviceProperties");
    PFN_vkGetPhysicalDeviceFeatures2 getFeatures2 =
        (PFN_vkGetPhysicalDeviceFeatures2) gipa(instance, "vkGetPhysicalDeviceFeatures2");
    PFN_vkEnumerateDeviceExtensionProperties enumerateExtensions =
        (PFN_vkEnumerateDeviceExtensionProperties) gipa(instance, "vkEnumerateDeviceExtensionProperties");
    PFN_vkGetPhysicalDeviceMemoryProperties getMemoryProperties =
        (PFN_vkGetPhysicalDeviceMemoryProperties) gipa(instance, "vkGetPhysicalDeviceMemoryProperties");
    if (!enumerateDevices || !getProperties || !getFeatures2 ||
        !enumerateExtensions || !getMemoryProperties) {
        FAIL("functions", "Vulkan 1.2 entry points are missing from the instance");
    }

    uint32_t device_count = 0;
    res = enumerateDevices(instance, &device_count, NULL);
    if (res != VK_SUCCESS || device_count == 0) {
        FAIL("device", "vkEnumeratePhysicalDevices found no device: %s (%d)", result_name(res), (int) res);
    }
    if (device_count > PROBE_MAX_DEVICES) device_count = PROBE_MAX_DEVICES;
    devices = (VkPhysicalDevice *) calloc(device_count, sizeof(VkPhysicalDevice));
    if (!devices) FAIL("device", "out of memory listing Vulkan devices");
    uint32_t listed = device_count;
    res = enumerateDevices(instance, &listed, devices);
    if ((res != VK_SUCCESS && res != VK_INCOMPLETE) || listed == 0) {
        FAIL("device", "vkEnumeratePhysicalDevices failed: %s (%d)", result_name(res), (int) res);
    }
    if (listed > device_count) listed = device_count;

    VkPhysicalDevice device = VK_NULL_HANDLE;
    VkPhysicalDeviceProperties props;
    memset(&props, 0, sizeof(props));
    for (uint32_t i = 0; i < listed; i++) {
        VkPhysicalDeviceProperties candidate;
        memset(&candidate, 0, sizeof(candidate));
        getProperties(devices[i], &candidate);
        if (device == VK_NULL_HANDLE) {
            device = devices[i];
            props = candidate;
        } else if (candidate.deviceType != VK_PHYSICAL_DEVICE_TYPE_CPU &&
                   props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) {
            device = devices[i];
            props = candidate;
        }
        if (candidate.apiVersion >= VK_API_VERSION_1_2 &&
            candidate.deviceType != VK_PHYSICAL_DEVICE_TYPE_CPU) {
            device = devices[i];
            props = candidate;
            break;
        }
    }
    if (device == VK_NULL_HANDLE) FAIL("device", "no Vulkan device handle");

    copy_sanitized(device_name, sizeof(device_name), props.deviceName);
    api_major = VK_API_VERSION_MAJOR(props.apiVersion);
    api_minor = VK_API_VERSION_MINOR(props.apiVersion);
    api_patch = VK_API_VERSION_PATCH(props.apiVersion);

    // Memory types are filled before the version check so the failure report has them too.
    VkPhysicalDeviceMemoryProperties mem;
    memset(&mem, 0, sizeof(mem));
    getMemoryProperties(device, &mem);
    mem_type_count = mem.memoryTypeCount;
    if (mem_type_count > VK_MAX_MEMORY_TYPES) mem_type_count = VK_MAX_MEMORY_TYPES;
    for (uint32_t i = 0; i < mem_type_count; i++) {
        VkMemoryPropertyFlags f = mem.memoryTypes[i].propertyFlags;
        bool local = (f & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0;
        bool host = (f & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) != 0;
        mem_device_local |= local;
        mem_host_visible |= host;
        mem_unified |= local && host;
    }
    for (uint32_t i = 0; i < mem.memoryHeapCount && i < VK_MAX_MEMORY_HEAPS; i++) {
        if (mem.memoryHeaps[i].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) {
            unsigned long long mb = (unsigned long long) (mem.memoryHeaps[i].size >> 20);
            if (mb > mem_device_heap_mb) mem_device_heap_mb = mb;
        }
    }

    if (props.apiVersion < VK_API_VERSION_1_2) {
        FAIL("vulkan_version", "device Vulkan %u.%u is below 1.2", api_major, api_minor);
    }

    uint32_t ext_count = 0;
    res = enumerateExtensions(device, NULL, &ext_count, NULL);
    if (res != VK_SUCCESS) {
        FAIL("extensions", "vkEnumerateDeviceExtensionProperties count failed: %s (%d)", result_name(res), (int) res);
    }
    if (ext_count > PROBE_MAX_EXTENSIONS) ext_count = PROBE_MAX_EXTENSIONS;
    if (ext_count > 0) {
        exts = (VkExtensionProperties *) calloc(ext_count, sizeof(VkExtensionProperties));
        if (!exts) FAIL("extensions", "out of memory listing device extensions");
        uint32_t written = ext_count;
        res = enumerateExtensions(device, NULL, &written, exts);
        if (res != VK_SUCCESS && res != VK_INCOMPLETE) {
            FAIL("extensions", "vkEnumerateDeviceExtensionProperties failed: %s (%d)", result_name(res), (int) res);
        }
        ext_count = written > ext_count ? ext_count : written;
    }
    ext_external_memory_fd = extension_present(exts, ext_count, "VK_KHR_external_memory_fd");
    ext_external_semaphore_fd = extension_present(exts, ext_count, "VK_KHR_external_semaphore_fd");
    ext_robustness2 = extension_present(exts, ext_count, "VK_EXT_robustness2");

    VkPhysicalDeviceRobustness2FeaturesEXT robust;
    memset(&robust, 0, sizeof(robust));
    robust.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT;
    VkPhysicalDeviceFeatures2 features2;
    memset(&features2, 0, sizeof(features2));
    features2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
    features2.pNext = ext_robustness2 ? &robust : NULL;
    // vkGetPhysicalDeviceFeatures2 returns void: every field is false unless the driver sets it.
    getFeatures2(device, &features2);
    feat_fill_mode = features2.features.fillModeNonSolid == VK_TRUE;
    feat_multi_viewport = features2.features.multiViewport == VK_TRUE;
    feat_clip_distance = features2.features.shaderClipDistance == VK_TRUE;
    feat_cull_distance = features2.features.shaderCullDistance == VK_TRUE;
    feat_bc = features2.features.textureCompressionBC == VK_TRUE;
    feat_robust_buffer_access2 = ext_robustness2 && robust.robustBufferAccess2 == VK_TRUE;

    if (!ext_external_memory_fd) {
        FAIL("external_memory_fd", "device has no VK_KHR_external_memory_fd");
    }
    if (!ext_external_semaphore_fd) {
        FAIL("external_semaphore_fd", "device has no VK_KHR_external_semaphore_fd");
    }
    if (!feat_fill_mode) FAIL("feature_fillModeNonSolid", "feature fillModeNonSolid is missing");
    if (!feat_multi_viewport) FAIL("feature_multiViewport", "feature multiViewport is missing");
    if (!feat_clip_distance) FAIL("feature_shaderClipDistance", "feature shaderClipDistance is missing");
    if (!feat_cull_distance) FAIL("feature_shaderCullDistance", "feature shaderCullDistance is missing");
    if (!feat_bc) FAIL("feature_textureCompressionBC", "feature textureCompressionBC is missing");
    if (!feat_robust_buffer_access2) {
        if (!ext_robustness2) FAIL("feature_robustBufferAccess2", "VK_EXT_robustness2 is missing");
        FAIL("feature_robustBufferAccess2", "feature robustBufferAccess2 is missing");
    }
    if (mem_type_count == 0 || !mem_device_local || !mem_host_visible) {
        FAIL("memory_types", "no %s%s%s memory type", !mem_device_local ? "device-local" : "",
             (!mem_device_local && !mem_host_visible) ? " and " : "",
             !mem_host_visible ? "host-visible" : "");
    }
    ok = true;

done:
    if (ok) {
        write_line(&w, "ok=1\n");
    } else {
        write_line(&w, "ok=0\n");
        write_line(&w, "failed=%s\n", failed[0] ? failed : "unknown");
        write_line(&w, "detail=%s\n", detail[0] ? detail : "probe failed");
    }
    write_line(&w, "device=%s\n", device_name);
    write_line(&w, "api=%u.%u.%u\n", api_major, api_minor, api_patch);
    write_line(&w, "loader=%u.%u.%u\n", loader_major, loader_minor, loader_patch);
    write_line(&w, "ext_external_memory_fd=%s\n", ext_external_memory_fd ? "yes" : "no");
    write_line(&w, "ext_external_semaphore_fd=%s\n", ext_external_semaphore_fd ? "yes" : "no");
    write_line(&w, "ext_robustness2=%s\n", ext_robustness2 ? "yes" : "no");
    write_line(&w, "feat_fillModeNonSolid=%s\n", feat_fill_mode ? "yes" : "no");
    write_line(&w, "feat_multiViewport=%s\n", feat_multi_viewport ? "yes" : "no");
    write_line(&w, "feat_shaderClipDistance=%s\n", feat_clip_distance ? "yes" : "no");
    write_line(&w, "feat_shaderCullDistance=%s\n", feat_cull_distance ? "yes" : "no");
    write_line(&w, "feat_textureCompressionBC=%s\n", feat_bc ? "yes" : "no");
    write_line(&w, "feat_robustBufferAccess2=%s\n", feat_robust_buffer_access2 ? "yes" : "no");
    write_line(&w, "mem_types=%u\n", mem_type_count);
    write_line(&w, "mem_device_local=%s\n", mem_device_local ? "yes" : "no");
    write_line(&w, "mem_host_visible=%s\n", mem_host_visible ? "yes" : "no");
    write_line(&w, "mem_unified=%s\n", mem_unified ? "yes" : "no");
    write_line(&w, "device_heap_mb=%llu\n", mem_device_heap_mb);

    free(exts);
    free(devices);
    if (instance != VK_NULL_HANDLE && destroyInstance) destroyInstance(instance, NULL);
    if (lib) dlclose(lib);
#undef FAIL
}

JNIEXPORT jstring JNICALL
Java_app_gamenative_mali_HostVulkanProbe_nativeProbe(JNIEnv *env, jclass clazz) {
    (void) clazz;
    char out[PROBE_OUT_SIZE];
    probe(out, sizeof(out));
    out[sizeof(out) - 1] = '\0';
    if (!env) return NULL;
    return (*env)->NewStringUTF(env, out);
}
