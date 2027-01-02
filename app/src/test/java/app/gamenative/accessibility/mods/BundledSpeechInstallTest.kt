package app.gamenative.accessibility.mods

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BundledSpeechInstallTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun asset(path: String) = File("src/main/assets/$path").readBytes()
    private val nvdaBridge by lazy { asset("voxdeck/speech-bridge/x64/nvdaControllerClient64.dll") }
    private val tolkBridge by lazy { asset("voxdeck/speech-bridge/x64/Tolk.dll") }

    private fun recipe(bundledSpeechDirs: List<String>) = AccessibilityModRecipe(
        id = "super-auto-pets-access",
        gameName = "Super Auto Pets",
        steamAppId = 1714040,
        modName = "Super Auto Pets Accessibility",
        loader = ModLoaderType.MELONLOADER,
        loaderRepo = "LavaGang/MelonLoader",
        loaderAssetPattern = "MelonLoader.x64.zip",
        extraRepos = emptyList(),
        modRepo = "GreenBeanGravy/SuperAutoAccessibility",
        modAssetPattern = "SuperAutoAccessibility.dll",
        wineDllOverrides = "",
        notes = "",
        bundledSpeechDirs = bundledSpeechDirs,
    )

    @Test
    fun `recipe install replaces nested TolkLibs nvda client and keeps the stock backup`() {
        val root = Files.createTempDirectory("voxdeck-tolk-libs").toFile()
        try {
            val gameDir = File(root, "Super Auto Pets").apply { mkdirs() }
            val tolkLibs = File(gameDir, "Mods/TolkLibs").apply { mkdirs() }
            val stockNvda = "stock nvda controller".toByteArray()
            val nestedNvda = File(tolkLibs, "nvdaControllerClient64.dll").apply { writeBytes(stockNvda) }

            val patched = AccessibilityModInstaller.patchRecipeSpeechDlls(
                context,
                recipe(listOf("Mods/TolkLibs")),
                gameDir,
            )

            assertTrue("expected nested stock DLL to be replaced", patched >= 1)
            assertArrayEquals(nvdaBridge, nestedNvda.readBytes())
            assertArrayEquals(
                stockNvda,
                File(tolkLibs, "nvdaControllerClient64.dll.voxdeck.orig").readBytes(),
            )
            assertArrayEquals(tolkBridge, File(tolkLibs, "Tolk.dll").readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `recipe install seeds TolkLibs before the mod first runs and is idempotent`() {
        val root = Files.createTempDirectory("voxdeck-tolk-libs-seed").toFile()
        try {
            val gameDir = File(root, "Super Auto Pets").apply { mkdirs() }
            val tolkLibs = File(gameDir, "Mods/TolkLibs")
            val recipe = recipe(listOf("Mods/TolkLibs"))

            assertEquals(2, AccessibilityModInstaller.patchRecipeSpeechDlls(context, recipe, gameDir))
            assertArrayEquals(nvdaBridge, File(tolkLibs, "nvdaControllerClient64.dll").readBytes())
            assertArrayEquals(tolkBridge, File(tolkLibs, "Tolk.dll").readBytes())
            assertFalse(File(tolkLibs, "nvdaControllerClient64.dll.voxdeck.orig").exists())
            assertFalse(File(tolkLibs, "Tolk.dll.voxdeck.orig").exists())

            assertEquals(0, AccessibilityModInstaller.patchRecipeSpeechDlls(context, recipe, gameDir))
            assertArrayEquals(nvdaBridge, File(tolkLibs, "nvdaControllerClient64.dll").readBytes())
            assertArrayEquals(tolkBridge, File(tolkLibs, "Tolk.dll").readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `recipe install rejects a speech folder that escapes the game folder`() {
        val root = Files.createTempDirectory("voxdeck-tolk-libs-escape").toFile()
        try {
            val gameDir = File(root, "Super Auto Pets").apply { mkdirs() }
            assertThrows(IllegalStateException::class.java) {
                AccessibilityModInstaller.patchRecipeSpeechDlls(
                    context,
                    recipe(listOf("../Outside")),
                    gameDir,
                )
            }
            assertFalse(File(root, "Outside").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
