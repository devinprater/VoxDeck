package app.gamenative.mali

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

class VenusTraceTest {
    private val file: File = File.createTempFile("venus-trace", ".log")

    @After
    fun tearDown() {
        VenusTrace.stop()
        file.delete()
    }

    @Test
    fun `trace is off until started and appends marker lines when on`() {
        assertFalse(VenusTrace.isEnabled())
        assertFalse(VenusTrace.shouldLog("off", 1, 1))
        VenusTrace.log("ignored")
        assertFalse(file.readText().contains("ignored"))

        VenusTrace.start(file, "session test")
        assertTrue(VenusTrace.isEnabled())
        VenusTrace.log("hello")
        val text = file.readText()
        assertTrue(text.contains("VOXDECK-X: session test"))
        assertTrue(text.contains("VOXDECK-X: hello"))
    }

    @Test
    fun `putImage trace logs first frames with color sample and throttles after`() {
        VenusTrace.start(file, "session test")
        val buffer = ByteBuffer.allocateDirect(64)
        buffer.put(0, 0x7f)
        for (i in 1..4) {
            VenusTrace.putImage(0x1234, 16, 4, 0, 32, 16, 4, true, buffer, 64, 16)
        }
        val text = file.readText()
        assertTrue(text.contains("PutImage drawable=0x1234"))
        assertTrue(text.contains("colorInk="))
        assertTrue(text.contains("frame=1 start"))
        assertTrue(text.contains("frame=3 end"))
        assertFalse(text.contains("frame=4"))
    }

    @Test
    fun `scene summary logs only when it changes`() {
        VenusTrace.start(file, "session test")
        VenusTrace.scene("count=1 [0x10 1280x720@0,0]")
        VenusTrace.scene("count=1 [0x10 1280x720@0,0]")
        VenusTrace.scene("count=0")
        val text = file.readText()
        assertTrue(text.contains("scene count=1"))
        assertTrue(text.contains("scene count=0"))
        assertFalse(text.contains("scene count=1 [0x10 1280x720@0,0]\nVOXDECK-X: scene count=1"))
    }
}
