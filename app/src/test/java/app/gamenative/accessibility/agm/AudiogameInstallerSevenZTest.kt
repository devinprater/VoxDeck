package app.gamenative.accessibility.agm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudiogameInstallerSevenZTest {

    private val sampleListing = buildString {
        appendLine("7-Zip (z) 26.06 (arm64) : Copyright (c) 1999-2026 Igor Pavlov")
        appendLine("")
        appendLine("--")
        appendLine("Path = /tmp/BopItEmulator3.1PasswordIsBopIt.7z")
        appendLine("Type = 7z")
        appendLine("Physical Size = 1848573")
        appendLine("")
        appendLine("----------")
        appendLine("Path = bop.exe")
        appendLine("Size = 2000000")
        appendLine("")
        appendLine("Path = data\\sounds\\hit.wav")
        appendLine("Size = 12345")
        appendLine("")
    }

    @Test
    fun parsesOnlyItemPathsFromTechnicalListing() {
        assertEquals(
            listOf("bop.exe", "data\\sounds\\hit.wav"),
            AudiogameInstaller.parseSevenZzListPaths(sampleListing),
        )
    }

    @Test
    fun listingWithoutSeparatorYieldsNoPaths() {
        assertTrue(AudiogameInstaller.parseSevenZzListPaths("Path = x").isEmpty())
    }

    @Test
    fun flagsUnsafeEntryPaths() {
        assertTrue(AudiogameInstaller.isUnsafeSevenZPath("../evil.exe"))
        assertTrue(AudiogameInstaller.isUnsafeSevenZPath("ok/../../evil.exe"))
        assertTrue(AudiogameInstaller.isUnsafeSevenZPath("/abs/path.exe"))
        assertTrue(AudiogameInstaller.isUnsafeSevenZPath("C:\\evil.exe"))
        assertTrue(AudiogameInstaller.isUnsafeSevenZPath("..\\evil.exe"))
        assertFalse(AudiogameInstaller.isUnsafeSevenZPath("game/bop.exe"))
        assertFalse(AudiogameInstaller.isUnsafeSevenZPath("game\\bop.exe"))
        assertFalse(AudiogameInstaller.isUnsafeSevenZPath("bop.exe"))
    }
}
