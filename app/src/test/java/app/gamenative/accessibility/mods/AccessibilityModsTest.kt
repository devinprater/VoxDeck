package app.gamenative.accessibility.mods

import app.gamenative.data.GameSource
import app.gamenative.data.LibraryItem
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        val lovelyRecipe = recipes.firstOrNull { it.id == "balatro-blindfold" && it.loader == ModLoaderType.LOVELY }
        assertNotNull(lovelyRecipe)
        assertEquals("AppData/Roaming/Balatro/Mods", lovelyRecipe!!.userModsDir)
        assertEquals("Blindfold", lovelyRecipe.modFolder)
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

    private fun sampleLovelyRecipe() = AccessibilityModRecipe(
        id = "balatro-blindfold",
        gameName = "Balatro",
        steamAppId = 2379780,
        modName = "Blindfold",
        loader = ModLoaderType.LOVELY,
        loaderRepo = "ethangreen-dev/lovely-injector",
        loaderAssetPattern = "lovely-*-windows-msvc.zip",
        extraRepos = emptyList(),
        modRepo = "bradjrenshaw/blindfold",
        modAssetPattern = "*.zip",
        wineDllOverrides = "version=n,b",
        notes = "",
        userModsDir = "AppData/Roaming/Balatro/Mods",
        modFolder = "Blindfold",
    )

    @Test
    fun `lovely mods install into the wine user AppData mods root and other loaders stay in the game folder`() {
        val containerRoot = Files.createTempDirectory("voxdeck-lovely-container").toFile()
        val otherContainerRoot = Files.createTempDirectory("voxdeck-lovely-other").toFile()
        try {
            val prefix = File(containerRoot, "xuser-STEAM_2379780/.wine")
            val gameDir = File(prefix, "drive_c/Program Files (x86)/Steam/steamapps/common/Balatro").apply { mkdirs() }
            File(prefix, "drive_c/users/xuser").mkdirs()
            val recipe = sampleLovelyRecipe()

            assertEquals(
                File(prefix, "drive_c/users/xuser/AppData/Roaming/Balatro/Mods").canonicalFile,
                AccessibilityModInstaller.modDestinationDir(recipe, gameDir, prefix).canonicalFile,
            )
            assertEquals(
                File(prefix, "drive_c/users/xuser/AppData/Roaming/Balatro/Mods/Blindfold").canonicalFile,
                AccessibilityModInstaller.lovelyModFolder(recipe, prefix).canonicalFile,
            )
            assertEquals(prefix.canonicalFile, AccessibilityModInstaller.findWinePrefix(gameDir)?.canonicalFile)

            val otherPrefix = File(otherContainerRoot, "xuser-STEAM_1/.wine")
            File(otherPrefix, "drive_c/users/steamuser").mkdirs()
            assertEquals(
                File(otherPrefix, "drive_c/users/steamuser/AppData/Roaming/Balatro/Mods").canonicalFile,
                AccessibilityModInstaller.modDestinationDir(recipe, gameDir, otherPrefix).canonicalFile,
            )

            val melonLoaderRecipe = recipe.copy(loader = ModLoaderType.MELONLOADER)
            assertEquals(
                File(gameDir, "Mods").canonicalFile,
                AccessibilityModInstaller.modDestinationDir(melonLoaderRecipe, gameDir, prefix).canonicalFile,
            )
        } finally {
            containerRoot.deleteRecursively()
            otherContainerRoot.deleteRecursively()
        }
    }

    @Test
    fun `uninstall removes Mods Blindfold and keeps sibling mods`() = runBlocking {
        val root = Files.createTempDirectory("voxdeck-uninstall").toFile()
        try {
            val prefix = File(root, "xuser-STEAM_2379780/.wine")
            val gameDir = File(prefix, "drive_c/Program Files (x86)/Steam/steamapps/common/Balatro").apply { mkdirs() }
            val recipe = sampleLovelyRecipe()
            val modsRoot = File(prefix, "drive_c/users/xuser/AppData/Roaming/Balatro/Mods")
            val appDataModDir = File(modsRoot, "Blindfold")
            File(appDataModDir, "lovely.toml").apply { parentFile.mkdirs(); writeText("manifest") }
            File(appDataModDir, "lib/extra.dll").apply { parentFile.mkdirs(); writeText("extra") }
            val sibling = File(modsRoot, "OtherMod/keep.lua").apply { parentFile.mkdirs(); writeText("keep") }
            File(gameDir, "winmm.dll").writeText("loader")
            val legacyDir = File(gameDir, "Mods/balatro-blindfold")
            File(legacyDir, "Blindfold/lovely.toml").apply { parentFile.mkdirs(); writeText("old") }

            AccessibilityModInstaller.saveManifestEntry(
                gameDir,
                InstalledModRecord(
                    recipeId = recipe.id,
                    modName = recipe.modName,
                    versionTag = "v1",
                    installedAtMs = 1L,
                    relativePaths = listOf("winmm.dll", "Mods/balatro-blindfold/Blindfold/lovely.toml"),
                    prefixPaths = listOf(
                        "drive_c/users/xuser/AppData/Roaming/Balatro/Mods/Blindfold/lovely.toml",
                        "drive_c/users/xuser/AppData/Roaming/Balatro/Mods/Blindfold/lib/extra.dll",
                    ),
                ),
            )

            val result = AccessibilityModInstaller.uninstallRecipe(gameDir, recipe.id, recipe = recipe)
            assertTrue("uninstall failed: ${result.exceptionOrNull()}", result.isSuccess)
            assertFalse(appDataModDir.exists())
            assertTrue(modsRoot.isDirectory)
            assertTrue(sibling.isFile)
            assertFalse(File(gameDir, "winmm.dll").exists())
            assertFalse(legacyDir.exists())
            assertNull(AccessibilityModInstaller.getInstalledRecord(gameDir, recipe.id))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `uninstall succeeds when old paths are already gone and still removes Mods Blindfold`() = runBlocking {
        val root = Files.createTempDirectory("voxdeck-uninstall-old").toFile()
        try {
            val prefix = File(root, "xuser-STEAM_2379780/.wine")
            val gameDir = File(prefix, "drive_c/Program Files (x86)/Steam/steamapps/common/Balatro").apply { mkdirs() }
            val recipe = sampleLovelyRecipe()
            val modsRoot = File(prefix, "drive_c/users/xuser/AppData/Roaming/Balatro/Mods")
            val appDataModDir = File(modsRoot, "Blindfold")
            File(appDataModDir, "lovely.toml").apply { parentFile.mkdirs(); writeText("copied") }
            File(modsRoot, "OtherMod/keep.lua").apply { parentFile.mkdirs(); writeText("keep") }

            AccessibilityModInstaller.saveManifestEntry(
                gameDir,
                InstalledModRecord(
                    recipeId = recipe.id,
                    modName = recipe.modName,
                    versionTag = "v1",
                    installedAtMs = 1L,
                    relativePaths = listOf("winmm.dll", "Mods/balatro-blindfold/Blindfold/lovely.toml"),
                ),
            )

            val result = AccessibilityModInstaller.uninstallRecipe(gameDir, recipe.id, recipe = recipe)
            assertTrue("uninstall failed: ${result.exceptionOrNull()}", result.isSuccess)
            assertFalse(appDataModDir.exists())
            assertTrue(modsRoot.isDirectory)
            assertTrue(File(modsRoot, "OtherMod/keep.lua").isFile)
            assertNull(AccessibilityModInstaller.getInstalledRecord(gameDir, recipe.id))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `legacy lovely install migrates from game folder to Mods Blindfold`() = runBlocking {
        val root = Files.createTempDirectory("voxdeck-migrate").toFile()
        try {
            val prefix = File(root, "xuser-STEAM_2379780/.wine")
            val gameDir = File(prefix, "drive_c/Program Files (x86)/Steam/steamapps/common/Balatro").apply { mkdirs() }
            File(prefix, "drive_c/users/xuser").mkdirs()
            val recipe = sampleLovelyRecipe()
            File(gameDir, "winmm.dll").writeText("loader")
            val legacyDir = File(gameDir, "Mods/balatro-blindfold")
            val legacyPayload = File(legacyDir, "Blindfold")
            File(legacyPayload, "lovely.toml").apply { parentFile.mkdirs(); writeText("manifest") }
            File(legacyPayload, "lib/lib.dll").apply { parentFile.mkdirs(); writeText("lib") }
            AccessibilityModInstaller.saveManifestEntry(
                gameDir,
                InstalledModRecord(
                    recipeId = recipe.id,
                    modName = recipe.modName,
                    versionTag = "v1",
                    installedAtMs = 1L,
                    relativePaths = listOf(
                        "winmm.dll",
                        "Mods/balatro-blindfold/Blindfold/lovely.toml",
                        "Mods/balatro-blindfold/Blindfold/lib/lib.dll",
                    ),
                ),
            )

            val migrated = AccessibilityModInstaller.migrateLegacyLovelyInstall(null, recipe, null, gameDir)
            assertTrue(migrated)
            assertFalse(legacyDir.exists())
            val modsRoot = File(prefix, "drive_c/users/xuser/AppData/Roaming/Balatro/Mods")
            val appDataModDir = File(modsRoot, "Blindfold")
            assertTrue(File(appDataModDir, "lovely.toml").isFile)
            assertTrue(File(appDataModDir, "lib/lib.dll").isFile)
            assertFalse(File(modsRoot, "balatro-blindfold").exists())
            val record = AccessibilityModInstaller.getInstalledRecord(gameDir, recipe.id)!!
            assertEquals(listOf("winmm.dll"), record.relativePaths)
            assertEquals(
                listOf(
                    "drive_c/users/xuser/AppData/Roaming/Balatro/Mods/Blindfold/lib/lib.dll",
                    "drive_c/users/xuser/AppData/Roaming/Balatro/Mods/Blindfold/lovely.toml",
                ),
                record.prefixPaths.sorted(),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `appdata nested lovely install migrates to Mods Blindfold and removes the stale copy`() = runBlocking {
        val root = Files.createTempDirectory("voxdeck-migrate-appdata").toFile()
        try {
            val prefix = File(root, "xuser-STEAM_2379780/.wine")
            val gameDir = File(prefix, "drive_c/Program Files (x86)/Steam/steamapps/common/Balatro").apply { mkdirs() }
            File(prefix, "drive_c/users/xuser").mkdirs()
            val recipe = sampleLovelyRecipe()
            val modsRoot = File(prefix, "drive_c/users/xuser/AppData/Roaming/Balatro/Mods")
            val legacyDir = File(modsRoot, "balatro-blindfold")
            val legacyPayload = File(legacyDir, "Blindfold")
            File(legacyPayload, "lovely.toml").apply { parentFile.mkdirs(); writeText("manifest") }
            File(legacyPayload, "lib/prism.dll").apply { parentFile.mkdirs(); writeText("prism") }
            File(modsRoot, "OtherMod/keep.lua").apply { parentFile.mkdirs(); writeText("keep") }
            AccessibilityModInstaller.saveManifestEntry(
                gameDir,
                InstalledModRecord(
                    recipeId = recipe.id,
                    modName = recipe.modName,
                    versionTag = "v1",
                    installedAtMs = 1L,
                    relativePaths = listOf("winmm.dll"),
                    prefixPaths = listOf(
                        "drive_c/users/xuser/AppData/Roaming/Balatro/Mods/balatro-blindfold/Blindfold/lovely.toml",
                        "drive_c/users/xuser/AppData/Roaming/Balatro/Mods/balatro-blindfold/Blindfold/lib/prism.dll",
                    ),
                ),
            )

            val migrated = AccessibilityModInstaller.migrateLegacyLovelyInstall(null, recipe, null, gameDir)
            assertTrue(migrated)
            assertFalse(legacyDir.exists())
            val appDataModDir = File(modsRoot, "Blindfold")
            assertTrue(File(appDataModDir, "lovely.toml").isFile)
            assertTrue(File(appDataModDir, "lib/prism.dll").isFile)
            assertTrue(File(modsRoot, "OtherMod/keep.lua").isFile)
            val record = AccessibilityModInstaller.getInstalledRecord(gameDir, recipe.id)!!
            assertEquals(listOf("winmm.dll"), record.relativePaths)
            assertEquals(
                listOf(
                    "drive_c/users/xuser/AppData/Roaming/Balatro/Mods/Blindfold/lib/prism.dll",
                    "drive_c/users/xuser/AppData/Roaming/Balatro/Mods/Blindfold/lovely.toml",
                ),
                record.prefixPaths.sorted(),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `migration keeps an existing Mods Blindfold and removes both stale layouts`() = runBlocking {
        val root = Files.createTempDirectory("voxdeck-migrate-both").toFile()
        try {
            val prefix = File(root, "xuser-STEAM_2379780/.wine")
            val gameDir = File(prefix, "drive_c/Program Files (x86)/Steam/steamapps/common/Balatro").apply { mkdirs() }
            val recipe = sampleLovelyRecipe()
            val modsRoot = File(prefix, "drive_c/users/xuser/AppData/Roaming/Balatro/Mods")
            val destination = File(modsRoot, "Blindfold")
            File(destination, "lovely.toml").apply { parentFile.mkdirs(); writeText("current") }
            val gameLegacy = File(gameDir, "Mods/balatro-blindfold")
            File(gameLegacy, "Blindfold/lovely.toml").apply { parentFile.mkdirs(); writeText("game") }
            val appDataLegacy = File(modsRoot, "balatro-blindfold")
            File(appDataLegacy, "Blindfold/lovely.toml").apply { parentFile.mkdirs(); writeText("appdata") }
            AccessibilityModInstaller.saveManifestEntry(
                gameDir,
                InstalledModRecord(
                    recipeId = recipe.id,
                    modName = recipe.modName,
                    versionTag = "v1",
                    installedAtMs = 1L,
                    relativePaths = listOf("Mods/balatro-blindfold/Blindfold/lovely.toml"),
                    prefixPaths = listOf(
                        "drive_c/users/xuser/AppData/Roaming/Balatro/Mods/balatro-blindfold/Blindfold/lovely.toml",
                    ),
                ),
            )

            val migrated = AccessibilityModInstaller.migrateLegacyLovelyInstall(null, recipe, null, gameDir)
            assertTrue(migrated)
            assertFalse(gameLegacy.exists())
            assertFalse(appDataLegacy.exists())
            assertEquals("current", File(destination, "lovely.toml").readText())
            val record = AccessibilityModInstaller.getInstalledRecord(gameDir, recipe.id)!!
            assertTrue(record.relativePaths.isEmpty())
            assertEquals(
                listOf("drive_c/users/xuser/AppData/Roaming/Balatro/Mods/Blindfold/lovely.toml"),
                record.prefixPaths,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `sapi bridge opt-in is false by default and true only for Balatro`() {
        val recipesFile = File("src/main/assets/voxdeck/accessibility-mod-recipes.json")
        val recipes = AccessibilityModRecipes.parseJson(recipesFile.readText())
        val balatro = recipes.firstOrNull { it.id == "balatro-blindfold" }
        assertNotNull(balatro)
        assertTrue(balatro!!.sapiBridge)
        assertTrue(
            "Only Balatro should opt in to the SAPI bridge",
            recipes.filter { it.id != "balatro-blindfold" }.none { it.sapiBridge },
        )

        val defaultRecipe = AccessibilityModRecipes.parseJson(
            """{"recipes":[{"id":"other","gameName":"Other","modRepo":"a/b","modAssetPattern":"*.zip"}]}""",
        ).single()
        assertFalse(defaultRecipe.sapiBridge)
    }

    @Test
    fun `balatro recipe disables wine UIA for Prism without changing other recipes`() {
        val recipesFile = File("src/main/assets/voxdeck/accessibility-mod-recipes.json")
        val recipes = AccessibilityModRecipes.parseJson(recipesFile.readText())
        val balatro = recipes.firstOrNull { it.id == "balatro-blindfold" }
        assertNotNull(balatro)
        assertTrue(
            "Balatro must disable Wine's UIA so Prism does not report a false reader",
            balatro!!.wineDllOverrides.split(';').any { it.trim() == "uiautomationcore=d" },
        )
        assertTrue(
            "Only Balatro should disable uiautomationcore",
            recipes.filter { it.id != "balatro-blindfold" }.none { recipe ->
                recipe.wineDllOverrides.split(';').any {
                    it.substringBefore('=').trim().equals("uiautomationcore", ignoreCase = true)
                }
            },
        )
        assertEquals(
            "version=n,b;uiautomationcore=d",
            AccessibilityModInstaller.mergeDllOverrides("version=n,b", balatro.wineDllOverrides),
        )
    }

    @Test
    fun `fresh blindfold install seeds sapi5 auto voice and preserves existing settings`() {
        val root = java.nio.file.Files.createTempDirectory("voxdeck-blindfold-settings").toFile()
        try {
            val winePrefix = File(root, ".wine")
            assertTrue(AccessibilityModInstaller.seedRecipeSettings("balatro-blindfold", winePrefix))
            val settingsFile = File(
                winePrefix,
                "drive_c/users/xuser/AppData/Roaming/Balatro/blindfold_settings.lua",
            )
            assertTrue("Fresh install must create blindfold_settings.lua", settingsFile.isFile)
            assertEquals(
                "return {[\"speech.voice\"]=\"ebded7ecdc910de6\"}",
                settingsFile.readText(),
            )

            val savedChoice = "return {[\"speech.voice\"]=\"auto\", [\"speech.rate\"]=70}\n"
            settingsFile.writeText(savedChoice)
            assertFalse(AccessibilityModInstaller.seedRecipeSettings("balatro-blindfold", winePrefix))
            assertEquals(
                "Existing saved voice settings must not be overwritten",
                savedChoice,
                settingsFile.readText(),
            )

            val otherPrefix = File(root, "other").apply { mkdirs() }
            assertFalse(AccessibilityModInstaller.seedRecipeSettings("stardew-valley-access", otherPrefix))
            assertFalse(
                File(otherPrefix, "drive_c/users/xuser/AppData/Roaming/Balatro/blindfold_settings.lua").exists(),
            )
        } finally {
            root.deleteRecursively()
        }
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
