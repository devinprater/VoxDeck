package app.gamenative.accessibility.speech

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoxDeckSpeechBridgeServerTest {

    @Test
    fun `speak message dispatches text and interrupt flag`() {
        var spokenText: String? = null
        var spokenInterrupt: Boolean? = null

        val ok = VoxDeckSpeechBridgeServer.handleJsonLine(
            line = """{"op":"speak","source":"nvda","token":"abc","interrupt":true,"text":"Welcome to Swamp"}""",
            expectedToken = "abc",
            onSpeak = { text, interrupt ->
                spokenText = text
                spokenInterrupt = interrupt
            },
            onCancel = {},
        )

        assertTrue(ok)
        assertEquals("Welcome to Swamp", spokenText)
        assertEquals(true, spokenInterrupt)
    }

    @Test
    fun `mismatched token is rejected`() {
        var called = false

        val ok = VoxDeckSpeechBridgeServer.handleJsonLine(
            line = """{"op":"speak","token":"wrong","text":"Blocked"}""",
            expectedToken = "expected",
            onSpeak = { _, _ -> called = true },
            onCancel = {},
        )

        assertFalse(ok)
        assertFalse(called)
    }

    @Test
    fun `cancel message triggers cancel callback`() {
        var cancelled = false

        val ok = VoxDeckSpeechBridgeServer.handleJsonLine(
            line = """{"op":"cancel","source":"tolk"}""",
            expectedToken = "",
            onSpeak = { _, _ -> },
            onCancel = { cancelled = true },
        )

        assertTrue(ok)
        assertTrue(cancelled)
    }

    @Test
    fun `empty interrupting speak cancels current speech`() {
        var spoken = false
        var cancelled = false

        val ok = VoxDeckSpeechBridgeServer.handleJsonLine(
            line = """{"op":"speak","source":"tolk","token":"abc","interrupt":true,"text":""}""",
            expectedToken = "abc",
            onSpeak = { _, _ -> spoken = true },
            onCancel = { cancelled = true },
        )

        assertTrue(ok)
        assertTrue(cancelled)
        assertFalse(spoken)
    }

    @Test
    fun `whitespace interrupting speak cancels current speech`() {
        var spoken = false
        var cancelled = false

        VoxDeckSpeechBridgeServer.handleJsonLine(
            line = """{"op":"speak","source":"tolk","interrupt":true,"text":"   "}""",
            expectedToken = "",
            onSpeak = { _, _ -> spoken = true },
            onCancel = { cancelled = true },
        )

        assertTrue(cancelled)
        assertFalse(spoken)
    }

    @Test
    fun `empty non-interrupting speak does not cancel speech`() {
        var spoken = false
        var cancelled = false

        VoxDeckSpeechBridgeServer.handleJsonLine(
            line = """{"op":"speak","source":"tolk","interrupt":false,"text":""}""",
            expectedToken = "",
            onSpeak = { _, _ -> spoken = true },
            onCancel = { cancelled = true },
        )

        assertFalse(cancelled)
        assertFalse(spoken)
    }

    @Test
    fun `empty interrupting ssml cancels current speech`() {
        var spoken = false
        var cancelled = false

        VoxDeckSpeechBridgeServer.handleJsonLine(
            line = """{"op":"ssml","source":"nvda","interrupt":true,"text":"<speak> </speak>"}""",
            expectedToken = "",
            onSpeak = { _, _ -> spoken = true },
            onCancel = { cancelled = true },
        )

        assertTrue(cancelled)
        assertFalse(spoken)
    }

    @Test
    fun `ssml strips markup and decodes entities`() {
        val plain = VoxDeckSpeechBridgeServer.stripSsml(
            """<speak>HP &amp; MP <break time="100ms"/> <b>100</b> &lt;full&gt;</speak>""",
        )
        assertEquals("HP & MP 100 <full>", plain)
    }

    @Test
    fun `control event formats accessible presentation`() {
        val json = JSONObject(
            """{"op":"event","name":"Install","role":"button","states":"focused","pos":2,"count":5}""",
        )
        assertEquals("Install, button, focused, 2 of 5", VoxDeckSpeechBridgeServer.formatControlEvent(json))
    }

    @Test
    fun `sandfly coalescer allows 5-burst immediately then coalesces rapid interrupting swipes`() {
        val coalescer = SandFlySpeechCoalescer(burst = 5, refillMs = 1035L)
        fun u(text: String, interrupt: Boolean = true) =
            SandFlySpeechCoalescer.PendingUtterance(text, interrupt, 1f, 1f, 1f)

        // First 5 utterances speak immediately with zero delay.
        for (i in 1..5) {
            val action = coalescer.submit(u("Item $i"), nowMs = (i * 50).toLong())
            assertTrue("Burst #$i should speak immediately", action is SandFlySpeechCoalescer.Action.SpeakNow)
            assertEquals("Item $i", (action as SandFlySpeechCoalescer.Action.SpeakNow).utterance.text)
        }

        // Rapid swipes 6, 7, 8 are coalesced so only the final landed item ("Item 8") will be spoken.
        val a6 = coalescer.submit(u("Item 6"), nowMs = 300L)
        assertTrue(a6 is SandFlySpeechCoalescer.Action.ScheduleFlush)
        val a7 = coalescer.submit(u("Item 7"), nowMs = 450L)
        assertTrue(a7 is SandFlySpeechCoalescer.Action.ScheduleFlush)
        val a8 = coalescer.submit(u("Item 8"), nowMs = 600L)
        assertTrue(a8 is SandFlySpeechCoalescer.Action.ScheduleFlush)

        // Once the token refills (~1035ms after last speak), flush delivers "Item 8".
        val flushed = coalescer.flushIfReady(nowMs = 1400L)
        assertTrue(flushed is SandFlySpeechCoalescer.Action.SpeakNow)
        assertEquals("Item 8", (flushed as SandFlySpeechCoalescer.Action.SpeakNow).utterance.text)
    }

    @Test
    fun `sandfly coalescer concatenates non-interrupting lines during cooldown`() {
        val coalescer = SandFlySpeechCoalescer(burst = 1, refillMs = 1000L)
        fun u(text: String, interrupt: Boolean) =
            SandFlySpeechCoalescer.PendingUtterance(text, interrupt, 1f, 1f, 1f)

        assertTrue(coalescer.submit(u("First", false), nowMs = 0L) is SandFlySpeechCoalescer.Action.SpeakNow)
        assertTrue(coalescer.submit(u("Line A", false), nowMs = 100L) is SandFlySpeechCoalescer.Action.ScheduleFlush)
        assertTrue(coalescer.submit(u("Line B", false), nowMs = 200L) is SandFlySpeechCoalescer.Action.ScheduleFlush)

        val flushed = coalescer.flushIfReady(nowMs = 1050L)
        assertTrue(flushed is SandFlySpeechCoalescer.Action.SpeakNow)
        assertEquals("Line A. Line B", (flushed as SandFlySpeechCoalescer.Action.SpeakNow).utterance.text)
    }

    @Test
    fun `dispatch queue drops stale utterances on cancel and interrupting speak`() {
        val queue = VoxDeckSpeechDispatchQueue(maxPending = 8)
        queue.enqueue(VoxDeckSpeechDispatchQueue.Command.Speak("Old 1", interrupt = false))
        queue.enqueue(VoxDeckSpeechDispatchQueue.Command.Speak("Old 2", interrupt = false))
        queue.enqueue(VoxDeckSpeechDispatchQueue.Command.Cancel)
        queue.enqueue(VoxDeckSpeechDispatchQueue.Command.Speak("After cancel", interrupt = false))

        assertEquals(VoxDeckSpeechDispatchQueue.Command.Cancel, queue.pollImmediate())
        assertEquals(
            VoxDeckSpeechDispatchQueue.Command.Speak("After cancel", interrupt = false),
            queue.pollImmediate(),
        )
        assertEquals(null, queue.pollImmediate())

        queue.enqueue(VoxDeckSpeechDispatchQueue.Command.Speak("Stale A", interrupt = false))
        queue.enqueue(VoxDeckSpeechDispatchQueue.Command.Speak("Stale B", interrupt = false))
        queue.enqueue(VoxDeckSpeechDispatchQueue.Command.Speak("Fresh", interrupt = true))

        assertEquals(
            VoxDeckSpeechDispatchQueue.Command.Speak("Fresh", interrupt = true),
            queue.pollImmediate(),
        )
        assertEquals(null, queue.pollImmediate())
    }
}
