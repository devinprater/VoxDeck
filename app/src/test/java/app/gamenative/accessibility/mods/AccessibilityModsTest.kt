package app.gamenative.accessibility.mods

import app.gamenative.data.GameSource
import app.gamenative.data.LibraryItem
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityModsTest {

    @Test
    fun `parses bundled blind-accessible seed catalog`() {
        val seedFile = File("src/main/assets/voxdeck/blind-accessible-seed.json")
        assertTrue("Expected seed at ${seedFile.absolutePath}", seedFile.isFile)
        val games = BlindAccessibleCatalog.parseCatalogJson(seedFile.readText())
        assertTrue("Expected >= 200 blind-accessible games, got ${games.size}", games.size >= 200)
        val steamCount = games.count { it.steamAppId != null }
        assertTrue("Expected >= 150 Steam AppIDs, got $steamCount", steamCount >= 150)
    }

    @Test
    fun `parses bundled accessibility mod recipes json`() {
        val recipesFile = File("src/main/assets/voxdeck/accessibility-mod-recipes.json")
        assertTrue("Expected recipes at ${recipesFile.absolutePath}", recipesFile.isFile)
        val recipes = AccessibilityModRecipes.parseJson(recipesFile.readText())
        assertTrue("Expected >= 10 flagship recipes, got ${recipes.size}", recipes.size >= 10)
        assertNotNull(recipes.firstOrNull { it.id == "ff6-pixel-remaster-sr" && it.loader == ModLoaderType.MELONLOADER })
        assertNotNull(recipes.firstOrNull { it.id == "persona-4-golden-access" && it.loader == ModLoaderType.RELOADED_II })
        assertNotNull(recipes.firstOrNull { it.id == "slay-the-spire-say-the-spire" && it.loader == ModLoaderType.MODTHESPIRE })
        assertNotNull(recipes.firstOrNull { it.id == "stardew-valley-access" && it.loader == ModLoaderType.SMAPI })
        assertNotNull(recipes.firstOrNull { it.id == "balatro-blindfold" && it.loader == ModLoaderType.LOVELY })
    }

    @Test
    fun `parses blind-accessible-games-list readme markdown accurately`() {
        val sample = """
            ## Games
            - [Balatro](https://store.steampowered.com/app/2379780/Balatro/), PC, with [the Blindfold mod](https://github.com/bradjrenshaw/blindfold/)) - fully accessible
            - [1428: Shadows Over Silesia](https://store.steampowered.com/app/1228500/1428_Shadows_over_Silesia/), PC) - fully accessible w/audio description
            ## Accidentally accessible games
            - [Final Fantasy XVI](https://store.steampowered.com/app/2515020/FINAL_FANTASY_XVI/), PC) - mostly accessible
            # iOS Games
            - [iOS Only Game](https://example.com/ios) - should be skipped
        """.trimIndent()

        val parsed = BlindAccessibleCatalog.parseReadmeMarkdown(sample)
        assertEquals(3, parsed.size)
        assertEquals("Balatro", parsed[0].name)
        assertEquals(2379780, parsed[0].steamAppId)
        assertEquals("bradjrenshaw/blindfold", parsed[0].githubRepo)
        assertEquals("Fully accessible", parsed[0].accessibilityLevel)
        assertTrue(parsed[0].requiresMod)

        assertEquals("1428: Shadows Over Silesia", parsed[1].name)
        assertFalse(parsed[1].requiresMod)

        assertEquals("accidental", parsed[2].section)
        assertEquals(2515020, parsed[2].steamAppId)
    }

    @Test
    fun `parses blindgaming net changes rss feed`() {
        val sampleRss = """
            <?xml version="1.0" encoding="utf-8"?>
            <rss version="2.0"><channel>
            <item>
              <title>Arcana v0.7.0 released for Persona 3 Reload</title>
              <link>https://github.com/ChipsAhoiMcCoy/arcana/releases/tag/v0.7.0</link>
              <guid isPermaLink="false">mod-project/arcana/v0.7.0</guid>
              <pubDate>Fri, 27 Nov 2026 10:16:36 +0000</pubDate>
            </item>
            <item>
              <title>Cyberpunk 2077 on Steam dropped to ${'$'}17.99</title>
              <link>https://store.steampowered.com/app/1091500/Cyberpunk_2077/</link>
              <guid isPermaLink="false">price-27-steam</guid>
              <pubDate>Fri, 27 Nov 2026 01:01:17 +0000</pubDate>
            </item>
            </channel></rss>
        """.trimIndent()

        val items = BlindAccessibleCatalog.parseChangesRss(sampleRss)
        assertEquals(2, items.size)
        assertEquals("Mod release", items[0].category)
        assertEquals("Price drop", items[1].category)
    }

    @Test
    fun `glob asset matching and dll override merging work reliably`() {
        assertTrue(AccessibilityModRecipes.matchesAssetPattern("MelonLoader.x64.zip", "MelonLoader.x64.zip"))
        assertTrue(AccessibilityModRecipes.matchesAssetPattern("Persona.4.Golden.Access.v2.2.6.zip", "Persona.4.Golden.Access*.zip"))
        assertFalse(AccessibilityModRecipes.matchesAssetPattern("P4G.Access.Installer.exe", "Persona.4.Golden.Access*.zip"))
        assertTrue(AccessibilityModRecipes.matchesAssetPattern("SMAPI-4.5.2-installer.zip", "SMAPI-*-installer.zip"))

        assertEquals(
            "sapi=n,b;version=n,b",
            AccessibilityModInstaller.mergeDllOverrides("sapi=n,b", "version=n,b"),
        )
        assertEquals(
            "sapi=n,b;version=n,b",
            AccessibilityModInstaller.mergeDllOverrides("sapi=n,b;version=n,b", "version=n,b"),
        )
    }

    @Test
    fun `matches steam library item by appId and non-steam item by normalized title`() {
        val catalog = listOf(
            BlindAccessibleGame(
                name = "Persona 4 Golden",
                steamAppId = 1113000,
                section = "games",
                accessibilityLevel = "Fully accessible",
                storeUrl = "",
                modName = "Persona 4 Golden Access",
                modUrl = "https://github.com/AquaRose7/Persona-4-Golden-Access",
                githubRepo = "AquaRose7/Persona-4-Golden-Access",
                notes = "",
            ),
        )

        val steamItem = LibraryItem(appId = "STEAM_1113000", name = "P4G", gameSource = GameSource.STEAM)
        val gogItem = LibraryItem(appId = "GOG_999", name = "Persona 4: Golden", gameSource = GameSource.GOG)

        assertNotNull(BlindAccessibleCatalog.matchLibraryItem(steamItem, catalog))
        assertNotNull(BlindAccessibleCatalog.matchLibraryItem(gogItem, catalog))
    }
}
