package app.gamenative.mali

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MaliVenusTest {
    @Test
    fun `mali renderers are detected by brand`() {
        assertTrue(MaliVenus.isMaliRenderer("Mali-G715"))
        assertTrue(MaliVenus.isMaliRenderer("Mali-G715-Immortalis MC11"))
        assertTrue(MaliVenus.isMaliRenderer("Immortalis-G925"))
        assertTrue(MaliVenus.isMaliRenderer("mali-g610"))
    }

    @Test
    fun `other GPUs are never routed to venus`() {
        assertFalse(MaliVenus.isMaliRenderer("Adreno (TM) 740"))
        assertFalse(MaliVenus.isMaliRenderer("Qualcomm Adreno 830"))
        assertFalse(MaliVenus.isMaliRenderer("PowerVR D-Series DXT-48-1536"))
        assertFalse(MaliVenus.isMaliRenderer(""))
        assertFalse(MaliVenus.isMaliRenderer(null))
    }

    @Test
    fun `speech status names the active path on Mali only`() {
        assertNull(MaliVenus.statusText(mali = false, venusActive = false, available = true, toggleOn = true))
        assertEquals(
            "Mali Venus graphics active.",
            MaliVenus.statusText(mali = true, venusActive = true, available = true, toggleOn = true),
        )
        assertEquals(
            "Mali normal graphics active. Venus is off.",
            MaliVenus.statusText(mali = true, venusActive = false, available = true, toggleOn = false),
        )
        assertEquals(
            "Mali normal graphics active. Venus is not bundled.",
            MaliVenus.statusText(mali = true, venusActive = false, available = false, toggleOn = true),
        )
        assertEquals(
            "Mali normal graphics active.",
            MaliVenus.statusText(mali = true, venusActive = false, available = true, toggleOn = true),
        )
    }

    @Test
    fun `probe failure speaks which check failed and falls back to normal`() {
        assertEquals(
            "Mali normal graphics active. Venus probe failed: feature fillModeNonSolid is missing.",
            MaliVenus.statusText(
                mali = true,
                venusActive = false,
                available = true,
                toggleOn = true,
                probeFailure = "feature fillModeNonSolid is missing",
            ),
        )
    }

    @Test
    fun `mali gamescope payload is staged only on an active Venus gamescope session`() {
        assertTrue(MaliVenus.maliGamescopePayload(venusActive = true, gamescopeSession = true))
        // Venus switch off: a Mali phone uses the standard payload, as on main.
        assertFalse(MaliVenus.maliGamescopePayload(venusActive = false, gamescopeSession = true))
        assertFalse(MaliVenus.maliGamescopePayload(venusActive = true, gamescopeSession = false))
        assertFalse(MaliVenus.maliGamescopePayload(venusActive = false, gamescopeSession = false))
    }

    @Test
    fun `mali gamescope session names the payload in speech only on the Venus route`() {
        assertEquals(
            "Mali Venus graphics active. Mali gamescope payload active.",
            MaliVenus.statusText(
                mali = true,
                venusActive = true,
                available = true,
                toggleOn = true,
                maliGamescope = true,
            ),
        )
        assertEquals(
            "Mali normal graphics active. Venus is off.",
            MaliVenus.statusText(
                mali = true,
                venusActive = false,
                available = true,
                toggleOn = false,
                maliGamescope = false,
            ),
        )
        assertNull(MaliVenus.statusText(mali = false, venusActive = false, available = true, toggleOn = true, maliGamescope = true))
    }

    @Test
    fun `venus env skips shm pixmaps on X11 and keeps shm for gamescope`() {
        val dir = File("/data/venus")
        val x11 = VenusComponent.guestEnv(dir, "/data/venus/vtest.sock", gamescope = false)
        assertTrue(x11.contains("MESA_VK_WSI_DEBUG=sw,noshm"))
        assertFalse(x11.contains("MESA_VK_WSI_DEBUG=sw"))
        assertTrue(x11.contains("VK_ICD_FILENAMES=/data/venus/virtio_icd.json"))
        assertTrue(x11.contains("DROIDDECK_MALI_COMPAT=1"))
        assertTrue(x11.contains("VN_DEBUG=vtest"))

        val gamescope = VenusComponent.guestEnv(dir, "/data/venus/vtest.sock", gamescope = true)
        assertTrue(gamescope.contains("MESA_VK_WSI_DEBUG=sw"))
        assertFalse(gamescope.contains("MESA_VK_WSI_DEBUG=sw,noshm"))
    }

    @Test
    fun `gamescope payload variant is separate per GPU`() {
        assertEquals("20261226.1-voxdeck", app.gamenative.display.GamescopePayload.versionFor(mali = false))
        assertEquals("gamescope-gamenative-20261226.1-voxdeck.tzst", app.gamenative.display.GamescopePayload.archiveFor(mali = false))
        assertEquals("20261226.2-mali", app.gamenative.display.GamescopePayload.versionFor(mali = true))
        assertEquals("gamescope-gamenative-20261226.2-mali.tzst", app.gamenative.display.GamescopePayload.archiveFor(mali = true))
    }
}
