package app.gamenative.mali

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MaliAutoRouteTest {
    @Test
    fun `auto venus owns the route on a Mali GPU that does not stall it`() {
        assertEquals(MaliAutoRoute.VENUS, MaliAutoRoute.initialOwnership(normalOn = true, normalExplicit = false, venusOn = true, venusExplicit = false))
        assertTrue(MaliAutoRoute.venusStandsIn(available = true, hostVulkanOk = true, venusOn = true, venusExplicit = false, gpuName = "Mali-G715"))
        assertTrue(MaliAutoRoute.venusStandsIn(available = true, hostVulkanOk = true, venusOn = true, venusExplicit = false, gpuName = "Immortalis-G925"))
    }

    @Test
    fun `venus does not stand in when unavailable or the host Vulkan is too old`() {
        assertFalse(MaliAutoRoute.venusStandsIn(available = false, hostVulkanOk = true, venusOn = true, venusExplicit = false, gpuName = "Mali-G715"))
        assertFalse(MaliAutoRoute.venusStandsIn(available = true, hostVulkanOk = false, venusOn = true, venusExplicit = false, gpuName = "Mali-G715"))
    }

    @Test
    fun `explicit toggle wins over the GPU auto rule`() {
        assertFalse(MaliAutoRoute.venusStandsIn(available = true, hostVulkanOk = true, venusOn = false, venusExplicit = true, gpuName = "Mali-G715"))
        assertTrue(MaliAutoRoute.venusStandsIn(available = true, hostVulkanOk = true, venusOn = true, venusExplicit = true, gpuName = "Mali-G2-Ultra"))
    }

    @Test
    fun `g2-ultra stalls auto venus but not an explicit choice`() {
        assertTrue(MaliAutoRoute.venusStallsOn("mali-g2-ultra mc12"))
        assertFalse(MaliAutoRoute.venusStallsOn("Mali-G715"))
        assertFalse(MaliAutoRoute.venusStandsIn(available = true, hostVulkanOk = true, venusOn = true, venusExplicit = false, gpuName = "Mali-G2-Ultra"))
    }

    @Test
    fun `fallback keeps auto normal or venus ownership`() {
        assertEquals(MaliAutoRoute.VENUS, MaliAutoRoute.fallbackOwnership(venusAvailable = true, normalOn = true, normalExplicit = false, venusOn = true, venusExplicit = false))
        assertEquals(MaliAutoRoute.NORMAL, MaliAutoRoute.fallbackOwnership(venusAvailable = false, normalOn = true, normalExplicit = false, venusOn = true, venusExplicit = false))
        assertEquals(MaliAutoRoute.NORMAL, MaliAutoRoute.fallbackOwnership(venusAvailable = false, normalOn = false, normalExplicit = false, venusOn = true, venusExplicit = false))
        assertEquals(MaliAutoRoute.NONE, MaliAutoRoute.fallbackOwnership(venusAvailable = false, normalOn = true, normalExplicit = true, venusOn = true, venusExplicit = true))
        assertEquals(MaliAutoRoute.NONE, MaliAutoRoute.fallbackOwnership(venusAvailable = true, normalOn = true, normalExplicit = true, venusOn = true, venusExplicit = true))
    }

    @Test
    fun `stored user choice and session end follow the ported rules`() {
        assertTrue(MaliAutoRoute.userChoice(keyStored = true, owner = MaliAutoRoute.VENUS, route = MaliAutoRoute.NORMAL))
        assertFalse(MaliAutoRoute.userChoice(keyStored = false, owner = MaliAutoRoute.VENUS, route = MaliAutoRoute.NORMAL))
        assertTrue(MaliAutoRoute.shouldEnd(ownsRoute = MaliAutoRoute.VENUS, mali = true, installedPair = true))
        assertFalse(MaliAutoRoute.shouldEnd(ownsRoute = MaliAutoRoute.NONE, mali = true, installedPair = true))
        assertFalse(MaliAutoRoute.shouldEnd(ownsRoute = MaliAutoRoute.VENUS, mali = false, installedPair = true))
    }
}
