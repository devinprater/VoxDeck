package app.gamenative.accessibility.speech

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class VoxDeckSpeechBridgeInjectorTest {

    @Test
    fun defaultKeepsNvda() {
        val original = "xxNVDAyy".toByteArray(Charsets.UTF_16LE)
        val result = VoxDeckSpeechBridgeInjector.applyTolkSpoof(original.copyOf(), "NVDA")
        assertArrayEquals(original, result)
    }

    @Test
    fun sapiReplacesNvda() {
        val result = VoxDeckSpeechBridgeInjector.applyTolkSpoof("xxNVDAyy".toByteArray(Charsets.UTF_16LE), "SAPI")
        assertArrayEquals("xxSAPIyy".toByteArray(Charsets.UTF_16LE), result)
    }
}
