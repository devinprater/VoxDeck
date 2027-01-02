package app.gamenative.accessibility.mods

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.winlator.container.Container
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
class MelonLoaderFexInteropInstallTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val patchedAsset by lazy {
        File("src/main/assets/${AccessibilityModInstaller.FEX_INTEROP_ASSET}").readBytes()
    }

    private fun container(wineVersion: String) = Container("c1").apply {
        this.wineVersion = wineVersion
    }

    private fun gameDir(root: File): File = File(root, "Super Auto Pets").apply { mkdirs() }

    private fun target(gameDir: File): File =
        File(gameDir, AccessibilityModInstaller.FEX_INTEROP_DLL_REL)

    private fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    @Test
    fun `bundled sequential generator asset matches pinned size and sha256`() {
        assertEquals(AccessibilityModInstaller.FEX_INTEROP_SIZE, patchedAsset.size.toLong())
        assertEquals(
            AccessibilityModInstaller.FEX_INTEROP_PATCHED_SHA256,
            sha256Hex(patchedAsset),
        )
        assertTrue(AccessibilityModInstaller.FEX_INTEROP_STOCK_SHA256.length == 64)
    }

    @Test
    fun `fex arm64ec replaces verified stock dll and keeps other containers stock`() {
        val root = Files.createTempDirectory("voxdeck-fex-interop").toFile()
        try {
            val arm64 = gameDir(root)
            val armTarget = target(arm64).apply {
                parentFile.mkdirs()
                writeBytes("stock-dummy".toByteArray())
            }
            val stockHash = sha256Hex(armTarget.readBytes())
            val changed = AccessibilityModInstaller.replaceFexInteropFile(
                target = armTarget,
                assetBytes = patchedAsset,
                acceptedStockSize = armTarget.length(),
                acceptedStockSha256 = stockHash,
            )
            assertTrue(changed)
            assertArrayEquals(patchedAsset, armTarget.readBytes())
            assertFalse(
                AccessibilityModInstaller.replaceFexInteropFile(
                    target = armTarget,
                    assetBytes = patchedAsset,
                    acceptedStockSize = armTarget.length(),
                    acceptedStockSha256 = stockHash,
                ),
            )

            val x86 = gameDir(File(root, "x86").apply { mkdirs() })
            val x86Target = target(x86).apply {
                parentFile.mkdirs()
                writeBytes("stock-kept".toByteArray())
            }
            assertFalse(
                AccessibilityModInstaller.installFexSequentialInterop(
                    context,
                    x86,
                    container("wine-9.2-x86_64"),
                ),
            )
            assertEquals("stock-kept", x86Target.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `arm64ec install path uses bundled asset and rejects unknown stock hash`() {
        val root = Files.createTempDirectory("voxdeck-fex-interop-reject").toFile()
        try {
            val arm64 = gameDir(root)
            val armTarget = target(arm64).apply {
                parentFile.mkdirs()
                writeBytes("unknown-melonloader-version".toByteArray())
            }
            val original = armTarget.readBytes()
            val error = assertThrows(IllegalStateException::class.java) {
                AccessibilityModInstaller.installFexSequentialInterop(
                    context,
                    arm64,
                    container("proton-11.0-2-arm64ec-13"),
                )
            }
            assertTrue(error.message!!.contains("Unexpected MelonLoader Il2CppAssemblyGenerator.dll"))
            assertArrayEquals(original, armTarget.readBytes())

            val missing = gameDir(File(root, "missing").apply { mkdirs() })
            assertThrows(IllegalStateException::class.java) {
                AccessibilityModInstaller.installFexSequentialInterop(
                    context,
                    missing,
                    container("proton-11.0-2-arm64ec-13"),
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `arm64ec install path accepts already patched dll and verifies it`() {
        val root = Files.createTempDirectory("voxdeck-fex-interop-already").toFile()
        try {
            val arm64 = gameDir(root)
            val armTarget = target(arm64).apply {
                parentFile.mkdirs()
                writeBytes(patchedAsset)
            }
            assertFalse(
                AccessibilityModInstaller.installFexSequentialInterop(
                    context,
                    arm64,
                    container("proton-11.0-2-arm64ec-13"),
                ),
            )
            assertArrayEquals(patchedAsset, armTarget.readBytes())
            assertTrue(AccessibilityModInstaller.isFexArm64EcContainer(container("proton-11.0-2-arm64ec-13")))
            assertFalse(AccessibilityModInstaller.isFexArm64EcContainer(container("wine-9.2-x86_64")))
            assertFalse(AccessibilityModInstaller.isFexArm64EcContainer(null))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `replace rejects a tampered bundled asset`() {
        val root = Files.createTempDirectory("voxdeck-fex-interop-asset").toFile()
        try {
            val arm64 = gameDir(root)
            val armTarget = target(arm64).apply {
                parentFile.mkdirs()
                writeBytes("stock".toByteArray())
            }
            val tampered = patchedAsset.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
            val error = assertThrows(IllegalStateException::class.java) {
                AccessibilityModInstaller.replaceFexInteropFile(
                    target = armTarget,
                    assetBytes = tampered,
                    acceptedStockSize = armTarget.length(),
                    acceptedStockSha256 = sha256Hex(armTarget.readBytes()),
                )
            }
            assertTrue(error.message!!.contains("Bundled FEX Il2CppAssemblyGenerator.dll failed verification"))
            assertEquals("stock", armTarget.readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
