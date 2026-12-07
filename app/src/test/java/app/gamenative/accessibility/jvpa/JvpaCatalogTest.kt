package app.gamenative.accessibility.jvpa

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JvpaCatalogTest {

    @Test
    fun `parses catalog json accurately`() {
        val sample = """
            {
              "source": "https://jeuxvideopouraveugles.fr/partage/JVPAGames/",
              "count": 1,
              "games": [
                {
                  "id": "sor1",
                  "name": "Streets of Rage",
                  "installType": "zip",
                  "downloads": [
                    "https://jeuxvideopouraveugles.fr/partage/JVPAGames/jeux/street%20of%20rage.zip",
                    "https://jeuxvideopouraveugles.fr/partage/JVPAGames/emulateurs/RetroArch.zip"
                  ],
                  "launcherExe": "street of rage/Street_of_rage.exe",
                  "silentArgs": "",
                  "winVer": "win10",
                  "wineArch": "win64",
                  "winetricks": [],
                  "usesSapi": false,
                  "usesTolkOrNvda": true,
                  "notes": "Ships without ROMs."
                }
              ]
            }
        """.trimIndent()

        val games = JvpaCatalog.parseJson(sample)
        assertEquals(1, games.size)
        assertEquals("Streets of Rage", games[0].name)
        assertTrue(games[0].isArchive)
        assertTrue(games[0].usesTolkOrNvda)
        assertEquals(2, games[0].downloads.size)
        assertEquals("street of rage/Street_of_rage.exe", games[0].launcherExe)
    }

    @Test
    fun `bundled jvpa catalog matches live catalogue game paquets`() {
        // The bundled asset was generated from the live JVPA catalogue at
        // https://jeuxvideopouraveugles.fr/partage/JVPAGames/ on 2026-12-06,
        // which listed 8 "jeu" paquets (the 2 "dependance" emulators and the
        // "application" paquets are not games and are excluded).
        val asset = File("src/main/assets/voxdeck/jvpa-catalog.json")
        assertTrue("Expected bundled JVPA catalog at ${asset.absolutePath}", asset.isFile)

        val games = JvpaCatalog.parseJson(asset.readText(Charsets.UTF_8))
        assertEquals(8, games.size)
        assertEquals(
            setOf(
                "sor1",
                "sor2",
                "brucelee",
                "fireemblem",
                "pokemon",
                "sf2turbo",
                "ffcollection",
                "dragonball",
            ),
            games.map { it.id }.toSet(),
        )
        for (game in games) {
            assertTrue("${game.id} must have downloads", game.downloads.isNotEmpty())
            assertTrue("${game.id} must have a launcher", game.launcherExe.isNotBlank())
            assertTrue(
                "${game.id} launcher must be an exe path",
                game.launcherExe.endsWith(".exe", ignoreCase = true),
            )
            assertEquals("${game.id} must be a zip install", "zip", game.installType)
            // Every game zip is followed by its declared emulator dependency
            // (RetroArch for every current JVPA game paquet).
            assertTrue(
                "${game.id} must bundle the RetroArch dependency zip",
                game.downloads.any { it.endsWith("emulateurs/RetroArch.zip") },
            )
            for (url in game.downloads) {
                assertTrue(
                    "${game.id} download must be an absolute JVPA URL: $url",
                    url.startsWith("https://jeuxvideopouraveugles.fr/partage/JVPAGames/"),
                )
            }
        }
    }
}
