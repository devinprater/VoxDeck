package app.gamenative.accessibility.agm

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudiogameCatalogTest {

    @Test
    fun `parses catalog json accurately`() {
        val sample = """
            {
              "source": "https://git.stormux.org/storm/audiogame-manager",
              "count": 2,
              "games": [
                {
                  "id": "swamp",
                  "name": "Swamp",
                  "installType": "zip",
                  "downloads": ["https://www.kaldobsky.com/audiogames/Swamp.zip"],
                  "launcherExe": "c:\\Program Files\\swamp\\Swamp.exe",
                  "silentArgs": "",
                  "winVer": "win10",
                  "wineArch": "win64",
                  "winetricks": ["dx8vb", "quartz", "vb6run"],
                  "usesSapi": true,
                  "usesTolkOrNvda": false,
                  "notes": ""
                },
                {
                  "id": "bg-2048",
                  "name": "BG 2048",
                  "installType": "installer_exe",
                  "downloads": ["https://ipfs.stormux.org/ipfs/QmPNt3c78UBgEMrTH3eJ5eD2mCMdth6jwes1iDKGW24Uj5?filename=BG204832Setup10a.exe"],
                  "launcherExe": "c:\\Program Files (x86)\\Games\\BG2048B\\BG2048.exe",
                  "silentArgs": "/silent",
                  "winVer": "win10",
                  "wineArch": "win64",
                  "winetricks": [],
                  "usesSapi": false,
                  "usesTolkOrNvda": false,
                  "notes": ""
                }
              ]
            }
        """.trimIndent()

        val games = AudiogameCatalog.parseJson(sample)
        assertEquals(2, games.size)
        assertEquals("Swamp", games[0].name)
        assertTrue(games[0].isArchive)
        assertTrue(games[0].usesSapi)
        assertEquals(listOf("dx8vb", "quartz", "vb6run"), games[0].winetricks)
        assertEquals("installer_exe", games[1].installType)
    }

    @Test
    fun `ipfs url expands to multiple fallback gateways`() {
        val url = "https://ipfs.stormux.org/ipfs/QmTestHash?filename=Game.zip"
        val candidates = AudiogameInstaller.candidateUrls(url)
        assertEquals(3, candidates.size)
        assertEquals("https://ipfs.stormux.org/ipfs/QmTestHash?filename=Game.zip", candidates[0])
        assertEquals("https://ipfs.io/ipfs/QmTestHash?filename=Game.zip", candidates[1])
        assertEquals("https://dweb.link/ipfs/QmTestHash?filename=Game.zip", candidates[2])
        assertEquals("Game.zip", AudiogameInstaller.filenameForUrl(url, "fallback.bin"))
    }

    @Test
    fun `detects PE 32-bit vs 64-bit for bundled Tolk DLLs`() {
        val x86Tolk = File("src/main/assets/voxdeck/speech-bridge/x86/Tolk.dll")
        val x64Tolk = File("src/main/assets/voxdeck/speech-bridge/x64/Tolk.dll")
        assertTrue("Expected x86 Tolk.dll at ${x86Tolk.absolutePath}", x86Tolk.isFile)
        assertTrue("Expected x64 Tolk.dll at ${x64Tolk.absolutePath}", x64Tolk.isFile)
        assertFalse(AudiogameInstaller.isPe64Bit(x86Tolk) ?: true)
        assertTrue(AudiogameInstaller.isPe64Bit(x64Tolk) ?: false)
    }

    @Test
    fun `resolves Crazy Party launcher exe despite helper exes`() {
        val tmpDir = kotlin.io.path.createTempDirectory("voxdeck_cp_test").toFile()
        try {
            val sub = File(tmpDir, "Crazy-Party-beta82").apply { mkdirs() }
            File(sub, "Crazy Party.exe").writeText("exe")
            File(sub, "server.exe").writeText("exe")
            File(sub, "save_convertor79.exe").writeText("exe")
            val recipe = AudiogameRecipe(
                id = "crazy-party",
                name = "Crazy Party",
                installType = "zip",
                downloads = listOf("http://example.com/cp.zip"),
                launcherExe = "c:\\Program Files\\Crazy-Party-beta82\\Crazy Party.exe",
                silentArgs = "",
                winVer = "win8",
                wineArch = "win64",
                winetricks = emptyList(),
                usesSapi = false,
                usesTolkOrNvda = true,
                notes = "",
            )
            assertEquals(
                "Crazy-Party-beta82/Crazy Party.exe",
                AudiogameInstaller.resolveLauncherRelativePath(tmpDir, recipe),
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
