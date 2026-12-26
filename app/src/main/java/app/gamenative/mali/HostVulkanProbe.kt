package app.gamenative.mali

import timber.log.Timber

/**
 * Host Vulkan capability probe for the Mali/Venus route.
 *
 * The probe itself is `libhostvkprobe.so` (source and build recipe in `tools/hostvkprobe`). It asks
 * the phone's own Vulkan loader (not Venus) for the checks the route depends on: Vulkan 1.2,
 * `VK_KHR_external_memory_fd` and `VK_KHR_external_semaphore_fd`, and device-local/host-visible
 * memory types. The `feat_*` lines (the six DXVK-required features and more) are diagnostics only:
 * the Mali compat Vulkan layer that the Venus route stages reports and emulates those features in
 * the guest, so a Mali driver that lacks them still routes to Venus. The full probe output is
 * logged as one line, so a device report shows every `feat_*` value. Every native failure and
 * every parse/load failure comes back as a [Result] with a short [failureText]; nothing here
 * throws to the caller, so an unexpected Mali driver falls back to the normal path.
 */
object HostVulkanProbe {
    data class Result(
        val ok: Boolean,
        val failed: String,
        val detail: String,
        val device: String,
        val api: String,
        val fields: Map<String, String>,
    ) {
        /** Short phrase naming the failed check, for the one-line spoken status. */
        val failureText: String
            get() = failureText(failed, api, detail)
    }

    /** Implemented in libhostvkprobe.so; returns key=value lines. */
    @JvmStatic
    external fun nativeProbe(): String

    @Volatile
    private var cached: Result? = null

    /** Runs the probe once per process and caches the result. Never throws. */
    @JvmStatic
    fun probe(): Result {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val result = runProbe()
            cached = result
            if (result.ok) {
                Timber.i("Host Vulkan probe passed: %s (Vulkan %s)", result.device, result.api)
            } else {
                Timber.w("Host Vulkan probe failed: %s (%s)", result.failed, result.detail)
            }
            return result
        }
    }

    private fun runProbe(): Result {
        val raw = try {
            System.loadLibrary("hostvkprobe")
            nativeProbe()
        } catch (t: Throwable) {
            Timber.w(t, "Host Vulkan probe could not run; using the normal path")
            return Result(false, "native", "probe library could not run", "", "", emptyMap())
        }
        // Full output as one line: the next launch log shows every feat_* value, also when ok=1.
        Timber.i("Host Vulkan probe raw output: %s", raw.orEmpty().replace("\n", " ").trim())
        return parse(raw)
    }

    /** Parses the probe's key=value output. Any missing/garbled output is a failed probe. */
    @JvmStatic
    fun parse(raw: String?): Result {
        val fields = HashMap<String, String>()
        raw.orEmpty().lineSequence().forEach { line ->
            val i = line.indexOf('=')
            if (i > 0) fields[line.substring(0, i).trim()] = line.substring(i + 1).trim()
        }
        val ok = fields["ok"] == "1"
        val failed = if (ok) "" else fields["failed"].orEmpty().ifEmpty { "protocol" }
        return Result(
            ok = ok,
            failed = failed,
            detail = fields["detail"].orEmpty(),
            device = fields["device"].orEmpty(),
            api = fields["api"].orEmpty(),
            fields = fields,
        )
    }

    /** A short honest phrase for the failed check, used in the spoken one-liner. */
    @JvmStatic
    fun failureText(failed: String, api: String = "", detail: String = ""): String = when {
        failed.isEmpty() -> ""
        failed == "loader" -> "Vulkan loader is unavailable"
        failed == "vulkan_version" ->
            if (api.isNotEmpty() && detail.contains("device")) "Vulkan $api is below 1.2" else "Vulkan loader is below 1.2"
        failed == "instance" -> "Vulkan instance could not be created"
        failed == "functions" -> "Vulkan 1.2 functions are missing"
        failed == "device" -> "no Vulkan device"
        failed == "extensions" -> "device extensions could not be listed"
        failed == "external_memory_fd" -> "VK_KHR_external_memory_fd is missing"
        failed == "external_semaphore_fd" -> "VK_KHR_external_semaphore_fd is missing"
        failed == "features" -> "Vulkan features could not be queried"
        failed.startsWith("feature_") -> "feature ${failed.removePrefix("feature_")} is missing"
        failed == "memory_types" -> "no device-local or host-visible memory type"
        failed == "native" -> "probe library could not run"
        failed == "protocol" -> "probe returned no result"
        else -> "probe check $failed failed"
    }
}
