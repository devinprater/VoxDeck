package app.gamenative.mali

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MaliCompatLayerTest {
    private fun repoFile(rel: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, rel).isFile) dir = dir.parentFile
        return File(dir!!, rel)
    }

    @Test
    fun manifestMatchesTheLayersOwnDisableKey() {
        // org.json is a stub in plain unit tests: read the manifest's disable_environment by pattern.
        val json = repoFile(
            "app/src/main/assets/venus/linuxfs/usr/local/share/vulkan/implicit_layer.d/VkLayer_droiddeck_mali_compat.json",
        ).readText()
        val name = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1)
        val disable = Regex("\"disable_environment\"\\s*:\\s*\\{\\s*\"([A-Z0-9_]+)\"\\s*:\\s*\"([^\"]*)\"")
            .find(json)
        assertEquals(MaliCompatLayer.NAME, name)
        assertNotNull("no disable_environment in the layer manifest", disable)
        val manifest = MaliCompatLayer.manifest("/data/user/0/app.voxdeck/files/imagefs/${MaliCompatLayer.LIBRARY_PATH_IN_IMAGE}")
        assertTrue(manifest.contains("\"name\":\"${MaliCompatLayer.NAME}\""))
        assertTrue(manifest.contains("\"disable_environment\":{\"${disable!!.groupValues[1]}\":\"${disable.groupValues[2]}\"}"))
        assertTrue(MaliCompatLayer.env(venusActive = false).contains("${disable.groupValues[1]}=${disable.groupValues[2]}"))
    }

    @Test
    fun manifestQuotesTheLibraryPath() {
        val manifest = MaliCompatLayer.manifest("/data/user/0/app.voxdeck/files/imagefs/${MaliCompatLayer.LIBRARY_PATH_IN_IMAGE}")
        assertTrue(manifest.contains("\"library_path\":\"/data/user/0/app.voxdeck/files/imagefs/${MaliCompatLayer.LIBRARY_PATH_IN_IMAGE}\""))
        assertTrue(manifest.contains("\"vkNegotiateLoaderLayerInterfaceVersion\":\"vkNegotiateLoaderLayerInterfaceVersion\""))
    }

    @Test
    fun normalSessionsDisableTheLayerAndVenusSessionsLeaveItOn() {
        assertTrue(MaliCompatLayer.env(venusActive = false).contains("DROIDDECK_MALI_COMPAT_DISABLE=1"))
        assertTrue(MaliCompatLayer.env(venusActive = false).contains("DROIDDECK_MALI_COMPAT=0"))
        assertEquals(emptyList<String>(), MaliCompatLayer.env(venusActive = true))
        // The Venus route turns the layer on in every process (DroidDeck's VenusComponent.guestEnv).
        assertTrue(MaliCompatLayer.ASSET.endsWith("/${MaliCompatLayer.LAYER_LIB}"))
    }
}
