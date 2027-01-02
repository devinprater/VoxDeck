package app.gamenative.accessibility.mods

import app.gamenative.data.GameSource
import app.gamenative.data.LibraryItem
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
    fun `super auto pets recipe uses MelonLoader, SAPI bridge, and keeps UIA available`() {
        val recipesFile = File("src/main/assets/voxdeck/accessibility-mod-recipes.json")
        val recipes = AccessibilityModRecipes.parseJson(recipesFile.readText())
        val recipe = recipes.firstOrNull { it.id == "super-auto-pets-access" }
        assertNotNull(recipe)
        recipe!!
        assertEquals("Super Auto Pets", recipe.gameName)
        assertEquals(1714040, recipe.steamAppId)
        assertEquals("Super Auto Pets Accessibility", recipe.modName)
        assertEquals(ModLoaderType.MELONLOADER, recipe.loader)
        assertEquals("LavaGang/MelonLoader", recipe.loaderRepo)
        assertEquals("MelonLoader.x64.zip", recipe.loaderAssetPattern)
        assertEquals("GreenBeanGravy/SuperAutoAccessibility", recipe.modRepo)
        assertEquals("SuperAutoAccessibility.dll", recipe.modAssetPattern)
        assertEquals(listOf("Mods/TolkLibs"), recipe.bundledSpeechDirs)
        assertTrue(recipe.fexSequentialInterop)
        assertTrue(recipe.notes.contains("FEX/ARM64EC"))
        assertTrue(AccessibilityModRecipes.matchesAssetPattern("SuperAutoAccessibility.dll", recipe.modAssetPattern))
        assertFalse(AccessibilityModRecipes.matchesAssetPattern("SAPAccess.Installer.exe", recipe.modAssetPattern))
        assertTrue(recipe.sapiBridge)
        val overrides = recipe.wineDllOverrides.split(';').map { it.trim() }
        assertTrue(overrides.contains("version=n,b"))
        assertTrue("MelonLoader 0.7.4+ ships winhttp.dll as its proxy", overrides.contains("winhttp=n,b"))
        assertFalse(
            "tabtip is disabled for every container at launch, not by this recipe",
            overrides.any { it.contains("tabtip", ignoreCase = true) },
        )
        assertFalse("tabtip is disabled for every container at launch", recipe.notes.contains("tabtip", ignoreCase = true))
        assertFalse(
            "Super Auto Pets needs Wine's UIA for UnityA11y",
            overrides.any { it.substringBefore('=').trim().equals("uiautomationcore", ignoreCase = true) },
        )
        assertTrue(recipe.notes.contains("Il2CppAssemblies"))
        val runtime = recipe.dotnetRuntime
        assertNotNull(runtime)
        assertEquals("6.0.36", runtime!!.version)
        assertEquals(
            "https://builds.dotnet.microsoft.com/dotnet/Runtime/6.0.36/dotnet-runtime-6.0.36-win-x64.zip",
            runtime.url,
        )
        assertEquals("c077ccc342c5571ceb7a3c06d1dfbc99b989ed5a6e0f3a0b0b450531c1259615", runtime.sha256)
        assertEquals(64, runtime.sha256.length)

        val wineIcu = recipe.wineIcu
        assertNotNull(wineIcu)
        assertEquals("6.8.2", wineIcu!!.version)
        assertEquals(
            "https://raw.githubusercontent.com/ValveSoftware/Proton/4e21446d57c7db2c092aa6198720b6e6e264eeee/icu/icu-6.8.2-x86_64.tar.xz",
            wineIcu.url,
        )
        assertEquals("5fc3a5cf3af42d96f11c59db3033401ebd9488a2807175dd1931c873ca9a3387", wineIcu.sha256)
        assertEquals(64, wineIcu.sha256.length)

        val cpp2il = recipe.cpp2il
        assertNotNull(cpp2il)
        assertEquals("2022.1.0-pre-release.21", cpp2il!!.dumperVersion)
        assertEquals(
            "https://nightly.link/SamboyCoding/Cpp2IL/actions/runs/51661816589/Cpp2IL-net9-win-x64.zip",
            cpp2il.url,
        )
        assertEquals("280460f5f499405a524cae98c69f08cb7e9e919642ce0ef9699dcb7fde4cffcc", cpp2il.sha256)
        assertEquals(
            "https://github.com/SamboyCoding/Cpp2IL/releases/download/2022.1.0-pre-release.21/Cpp2IL.Plugin.StrippedCodeRegSupport.dll",
            cpp2il.pluginUrl,
        )
        assertEquals("2cc4f8c66541f18b4daed5410149ee7859c3190454d30bda5ccd0895d2989ee6", cpp2il.pluginSha256)

        val root = Files.createTempDirectory("voxdeck-sap-recipe").toFile()
        try {
            val gameDir = File(root, "Super Auto Pets").apply { mkdirs() }
            assertEquals(
                File(gameDir, "Mods").canonicalFile,
                AccessibilityModInstaller.modDestinationDir(recipe, gameDir).canonicalFile,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `pinned dotnet runtime verifies sha256 and seeds MelonLoader Dependencies dotnet`() {
        val root = Files.createTempDirectory("voxdeck-sap-dotnet").toFile()
        try {
            val gameDir = File(root, "Super Auto Pets").apply { mkdirs() }
            val zip = File(root, "dotnet-runtime-6.0.36-win-x64.zip")
            ZipOutputStream(zip.outputStream()).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray())
                    zos.closeEntry()
                }
                put("dotnet.exe", "host")
                put("host/fxr/6.0.36/hostfxr.dll", "fxr")
                put("shared/Microsoft.NETCore.App/6.0.36/System.Private.CoreLib.dll", "corelib")
            }
            val sha256 = MessageDigest.getInstance("SHA-256")
                .digest(zip.readBytes())
                .joinToString("") { "%02x".format(it) }
            val runtime = PinnedDotnetRuntime(
                version = "6.0.36",
                url = "https://builds.dotnet.microsoft.com/dotnet/Runtime/6.0.36/dotnet-runtime-6.0.36-win-x64.zip",
                sha256 = sha256,
            )
            assertEquals(
                File(gameDir, "MelonLoader/Dependencies/dotnet").canonicalFile,
                AccessibilityModInstaller.dotnetRuntimeDestination(gameDir).canonicalFile,
            )

            val tracked = AccessibilityModInstaller.installPinnedDotnetRuntime(runtime, gameDir, zip)
            val dotnetDir = File(gameDir, "MelonLoader/Dependencies/dotnet")
            assertTrue(File(dotnetDir, "host/fxr/6.0.36/hostfxr.dll").isFile)
            assertTrue(
                File(dotnetDir, "shared/Microsoft.NETCore.App/6.0.36/System.Private.CoreLib.dll").isFile,
            )
            assertTrue(tracked.contains("MelonLoader/Dependencies/dotnet/dotnet.exe"))
            assertTrue(tracked.contains("MelonLoader/Dependencies/dotnet/host/fxr/6.0.36/hostfxr.dll"))
            assertTrue(
                tracked.contains(
                    "MelonLoader/Dependencies/dotnet/shared/Microsoft.NETCore.App/6.0.36/System.Private.CoreLib.dll",
                ),
            )

            val otherGame = File(root, "Other").apply { mkdirs() }
            assertThrows(IllegalStateException::class.java) {
                AccessibilityModInstaller.installPinnedDotnetRuntime(
                    runtime.copy(sha256 = "0".repeat(64)),
                    otherGame,
                    zip,
                )
            }
            assertFalse(File(otherGame, "MelonLoader/Dependencies/dotnet").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `pinned wine icu verifies sha256 and seeds the prefix system32 folder`() {
        val root = Files.createTempDirectory("voxdeck-sap-icu").toFile()
        try {
            val prefix = File(root, "xuser-STEAM_1714040/.wine").apply { mkdirs() }
            val archive = File(root, "icu-6.8.2-x86_64.tar.xz")
            writeTarXz(
                archive,
                linkedMapOf(
                    "icudt68.dll" to "icudata".toByteArray(),
                    "icuin68.dll" to "icui18n".toByteArray(),
                    "icuuc68.dll" to "icuuc".toByteArray(),
                ),
            )
            val icu = PinnedWineIcu(
                version = "6.8.2",
                url = "https://example.invalid/icu-6.8.2-x86_64.tar.xz",
                sha256 = sha256Hex(archive.readBytes()),
            )
            assertEquals(
                File(prefix, "drive_c/windows/system32").canonicalFile,
                AccessibilityModInstaller.wineSystem32Dir(prefix).canonicalFile,
            )

            val tracked = AccessibilityModInstaller.installPinnedWineIcu(icu, prefix, archive)
            val system32 = File(prefix, "drive_c/windows/system32")
            assertEquals("icudata", File(system32, "icudt68.dll").readText())
            assertEquals("icui18n", File(system32, "icuin68.dll").readText())
            assertEquals("icuuc", File(system32, "icuuc68.dll").readText())
            assertEquals(
                listOf(
                    "drive_c/windows/system32/icudt68.dll",
                    "drive_c/windows/system32/icuin68.dll",
                    "drive_c/windows/system32/icuuc68.dll",
                ),
                tracked,
            )

            val otherPrefix = File(root, "other/.wine").apply { mkdirs() }
            assertThrows(IllegalStateException::class.java) {
                AccessibilityModInstaller.installPinnedWineIcu(
                    icu.copy(sha256 = "0".repeat(64)),
                    otherPrefix,
                    archive,
                )
            }
            assertFalse(File(otherPrefix, "drive_c/windows/system32/icuuc68.dll").exists())

            val incompleteArchive = File(root, "incomplete.tar.xz")
            writeTarXz(incompleteArchive, linkedMapOf("icuuc68.dll" to "only".toByteArray()))
            assertThrows(IllegalStateException::class.java) {
                AccessibilityModInstaller.installPinnedWineIcu(
                    icu.copy(sha256 = sha256Hex(incompleteArchive.readBytes())),
                    otherPrefix,
                    incompleteArchive,
                )
            }
            assertFalse(File(otherPrefix, "drive_c/windows/system32/icuuc68.dll").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `pinned cpp2il verifies hashes and seeds exe plugin and config`() {
        val root = Files.createTempDirectory("voxdeck-sap-cpp2il").toFile()
        try {
            val gameDir = File(root, "Super Auto Pets").apply { mkdirs() }
            val zip = File(root, "cpp2il.zip")
            ZipOutputStream(zip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("Cpp2IL.exe"))
                zos.write("new-cpp2il".toByteArray())
                zos.closeEntry()
            }
            val plugin = File(root, "Cpp2IL.Plugin.StrippedCodeRegSupport.dll").apply {
                writeText("scrs-plugin")
            }
            val dumper = PinnedCpp2Il(
                dumperVersion = "2022.1.0-pre-release.21",
                url = "https://example.invalid/cpp2il.zip",
                sha256 = sha256Hex(zip.readBytes()),
                pluginUrl = "https://example.invalid/scrs.dll",
                pluginSha256 = sha256Hex(plugin.readBytes()),
            )
            val genDir = File(gameDir, "MelonLoader/Dependencies/Il2CppAssemblyGenerator")
            assertEquals(genDir.canonicalFile, AccessibilityModInstaller.cpp2ilGeneratorDir(gameDir).canonicalFile)
            assertEquals(File(genDir, "Config.cfg").canonicalFile, AccessibilityModInstaller.cpp2ilConfigFile(gameDir).canonicalFile)

            val tracked = AccessibilityModInstaller.installPinnedCpp2Il(dumper, gameDir, zip, plugin)
            val cpp2ilDir = File(genDir, "Cpp2IL")
            assertEquals("new-cpp2il", File(cpp2ilDir, "Cpp2IL.exe").readText())
            assertEquals("scrs-plugin", File(cpp2ilDir, "Plugins/Cpp2IL.Plugin.StrippedCodeRegSupport.dll").readText())
            val config = File(genDir, "Config.cfg").readText()
            assertTrue(config.contains("DumperVersion = \"2022.1.0-pre-release.21\""))
            assertTrue(config.contains("DumperSCRSVersion = \"2022.1.0-pre-release.21\""))
            assertTrue(config.contains("UnityVersion = \"0.0.0.0\""))
            assertTrue(tracked.contains("MelonLoader/Dependencies/Il2CppAssemblyGenerator/Cpp2IL/Cpp2IL.exe"))
            assertTrue(
                tracked.contains(
                    "MelonLoader/Dependencies/Il2CppAssemblyGenerator/Cpp2IL/Plugins/Cpp2IL.Plugin.StrippedCodeRegSupport.dll",
                ),
            )
            assertTrue(tracked.contains("MelonLoader/Dependencies/Il2CppAssemblyGenerator/Config.cfg"))

            val otherGame = File(root, "Other").apply { mkdirs() }
            assertThrows(IllegalStateException::class.java) {
                AccessibilityModInstaller.installPinnedCpp2Il(
                    dumper.copy(sha256 = "0".repeat(64)),
                    otherGame,
                    zip,
                    plugin,
                )
            }
            assertFalse(File(otherGame, "MelonLoader/Dependencies/Il2CppAssemblyGenerator/Cpp2IL/Cpp2IL.exe").exists())

            val badPluginGame = File(root, "BadPlugin").apply { mkdirs() }
            assertThrows(IllegalStateException::class.java) {
                AccessibilityModInstaller.installPinnedCpp2Il(
                    dumper.copy(pluginSha256 = "1".repeat(64)),
                    badPluginGame,
                    zip,
                    plugin,
                )
            }
            assertFalse(File(badPluginGame, "MelonLoader").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `pinned cpp2il keeps existing config values and normalizes dumper versions`() {
        val root = Files.createTempDirectory("voxdeck-sap-cpp2il-config").toFile()
        try {
            val gameDir = File(root, "Super Auto Pets").apply { mkdirs() }
            val genDir = File(gameDir, "MelonLoader/Dependencies/Il2CppAssemblyGenerator").apply { mkdirs() }
            val configFile = File(genDir, "Config.cfg")
            configFile.writeText(
                """
                [Il2CppAssemblyGenerator]
                GameAssemblyHash = "abc123"
                UnityVersion = "6000.3.28"
                "DumperVersion" = "2022.1.0-pre-release.20"
                DumperSCRSVersion = "0.0.0.0"
                OldFiles = ["Old.dll"]
                """.trimIndent(),
            )
            val zip = File(root, "cpp2il.zip")
            ZipOutputStream(zip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("Cpp2IL.exe"))
                zos.write("exe".toByteArray())
                zos.closeEntry()
            }
            val plugin = File(root, "plugin.dll").apply { writeText("plugin") }
            val dumper = PinnedCpp2Il(
                dumperVersion = "2022.1.0-pre-release.21",
                url = "https://example.invalid/cpp2il.zip",
                sha256 = sha256Hex(zip.readBytes()),
                pluginUrl = "https://example.invalid/scrs.dll",
                pluginSha256 = sha256Hex(plugin.readBytes()),
            )

            AccessibilityModInstaller.installPinnedCpp2Il(dumper, gameDir, zip, plugin)
            val updated = configFile.readText()
            assertTrue(updated.contains("GameAssemblyHash = \"abc123\""))
            assertTrue(updated.contains("UnityVersion = \"6000.3.28\""))
            assertTrue(updated.contains("OldFiles = [\"Old.dll\"]"))
            assertTrue(updated.contains("DumperVersion = \"2022.1.0-pre-release.21\""))
            assertTrue(updated.contains("DumperSCRSVersion = \"2022.1.0-pre-release.21\""))
            assertFalse(updated.contains("2022.1.0-pre-release.20"))
            assertFalse(updated.contains("0.0.0.0"))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun writeTarXz(file: File, entries: Map<String, ByteArray>) {
        XZCompressorOutputStream(file.outputStream()).use { xz ->
            TarArchiveOutputStream(xz).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
                for ((name, bytes) in entries) {
                    val entry = TarArchiveEntry(name).apply { size = bytes.size.toLong() }
                    tar.putArchiveEntry(entry)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `sapi bridge opt-in is false by default and enabled only for Tolk recipes`() {
        val recipesFile = File("src/main/assets/voxdeck/accessibility-mod-recipes.json")
        val recipes = AccessibilityModRecipes.parseJson(recipesFile.readText())
        val balatro = recipes.firstOrNull { it.id == "balatro-blindfold" }
        val superAutoPets = recipes.firstOrNull { it.id == "super-auto-pets-access" }
        assertNotNull(balatro)
        assertNotNull(superAutoPets)
        assertTrue(balatro!!.sapiBridge)
        assertTrue(superAutoPets!!.sapiBridge)
        assertEquals(
            "Only Tolk recipes should opt in to the SAPI bridge",
            setOf("balatro-blindfold", "super-auto-pets-access"),
            recipes.filter { it.sapiBridge }.map { it.id }.toSet(),
        )

        val defaultRecipe = AccessibilityModRecipes.parseJson(
            """{"recipes":[{"id":"other","gameName":"Other","modRepo":"a/b","modAssetPattern":"*.zip"}]}""",
        ).single()
        assertFalse(defaultRecipe.sapiBridge)
        assertFalse(defaultRecipe.fexSequentialInterop)
        assertTrue(defaultRecipe.bundledSpeechDirs.isEmpty())
        assertNull(defaultRecipe.wineIcu)
        assertNull(defaultRecipe.cpp2il)
    }

    @Test
    fun `parses optional bundled speech dirs with normalized separators`() {
        val recipes = AccessibilityModRecipes.parseJson(
            """{"recipes":[{"id":"tolk","gameName":"Tolk","modRepo":"a/b",
             "bundledSpeechDirs":["Mods\\TolkLibs"," /Mods/Other/ "]}]}""",
        ).single()
        assertEquals(listOf("Mods/TolkLibs", "Mods/Other"), recipes.bundledSpeechDirs)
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
