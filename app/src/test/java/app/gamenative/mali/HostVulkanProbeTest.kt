package app.gamenative.mali

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostVulkanProbeTest {
    @Test
    fun `passing probe output is parsed with its diagnostics`() {
        val result = HostVulkanProbe.parse(
            """
            ok=1
            device=Mali-G715
            api=1.3.0
            ext_external_memory_fd=yes
            ext_external_semaphore_fd=yes
            feat_fillModeNonSolid=yes
            mem_unified=yes
            """.trimIndent(),
        )
        assertTrue(result.ok)
        assertEquals("", result.failed)
        assertEquals("Mali-G715", result.device)
        assertEquals("1.3.0", result.api)
        assertEquals("yes", result.fields["mem_unified"])
        assertEquals("", result.failureText)
    }

    @Test
    fun `failed probe names the check that failed`() {
        val result = HostVulkanProbe.parse(
            "ok=0\nfailed=feature_fillModeNonSolid\ndetail=feature fillModeNonSolid is missing\ndevice=Mali-G715\napi=1.3.0\n",
        )
        assertFalse(result.ok)
        assertEquals("feature_fillModeNonSolid", result.failed)
        assertEquals("feature fillModeNonSolid is missing", result.failureText)

        val old = HostVulkanProbe.parse("ok=0\nfailed=vulkan_version\ndetail=device Vulkan 1.1 is below 1.2\ndevice=Mali-G57\napi=1.1.0\n")
        assertFalse(old.ok)
        assertEquals("Vulkan 1.1.0 is below 1.2", old.failureText)
    }

    @Test
    fun `every probe check has a short honest phrase`() {
        assertEquals("Vulkan loader is unavailable", HostVulkanProbe.failureText("loader"))
        assertEquals("VK_KHR_external_memory_fd is missing", HostVulkanProbe.failureText("external_memory_fd"))
        assertEquals("VK_KHR_external_semaphore_fd is missing", HostVulkanProbe.failureText("external_semaphore_fd"))
        assertEquals("feature robustBufferAccess2 is missing", HostVulkanProbe.failureText("feature_robustBufferAccess2"))
        assertEquals("no device-local or host-visible memory type", HostVulkanProbe.failureText("memory_types"))
        assertEquals("probe library could not run", HostVulkanProbe.failureText("native"))
    }

    @Test
    fun `garbled or empty output is a failed probe, not a crash`() {
        listOf(null, "", "garbage", "ok=1\n", "failed=loader\n").forEach { raw ->
            val result = HostVulkanProbe.parse(raw)
            if (raw == "ok=1\n") {
                assertTrue(result.ok)
            } else {
                assertFalse("$raw must fail", result.ok)
                assertTrue(result.failed.isNotEmpty())
                assertTrue(result.failureText.isNotEmpty())
            }
        }
    }
}
