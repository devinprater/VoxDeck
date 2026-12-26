package app.gamenative.mali

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
