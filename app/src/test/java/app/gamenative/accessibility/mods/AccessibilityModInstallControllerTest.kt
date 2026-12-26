package app.gamenative.accessibility.mods

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.gamenative.data.GameSource
import app.gamenative.data.LibraryItem
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The mod install controller keeps a mod install — and the Hearthstone Access patch download —
 * alive when the user leaves the tab or backgrounds the app, so its state machine is pinned
 * down: one install at a time, the foreground service is started, progress flows into the
 * state, and a failure sticks with its message instead of vanishing with the screen.
 */
@RunWith(RobolectricTestRunner::class)
class AccessibilityModInstallControllerTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val announcements = Collections.synchronizedList(mutableListOf<String>())

    @Before
    fun setUp() {
        AccessibilityModInstallController.resetForTest()
        announcements.clear()
        AccessibilityModInstallController.serviceStarter = {}
        AccessibilityModInstallController.announcer = { announcements += it }
    }

    @After
    fun tearDown() {
        AccessibilityModInstallController.resetForTest()
    }

    private fun recipe(id: String, modName: String) = AccessibilityModRecipe(
        id = id,
        gameName = "Hearthstone",
        steamAppId = 0,
        modName = modName,
        loader = ModLoaderType.PATCH,
        loaderRepo = "",
        loaderAssetPattern = "*.zip",
        extraRepos = emptyList(),
        modRepo = "",
        modAssetPattern = "*.zip",
        wineDllOverrides = "",
        notes = "",
        directUrl = "https://example.invalid/pre_patch.zip",
        patchFolder = "patch",
    )

    private val item = LibraryItem(
        appId = "custom-1",
        name = "Hearthstone",
        gameSource = GameSource.CUSTOM_GAME,
    )

    private fun record(id: String, modName: String) = InstalledModRecord(
        recipeId = id,
        modName = modName,
        versionTag = "community",
        installedAtMs = 1L,
        relativePaths = listOf("Accessibility/a.txt"),
        backupPaths = emptyList(),
    )

    private fun awaitTrue(description: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        fail("Timed out waiting for: $description")
    }

    @Test
    fun secondStartWhileRunningIsIgnored() {
        val invocations = AtomicInteger(0)
        val services = AtomicInteger(0)
        AccessibilityModInstallController.serviceStarter = { services.incrementAndGet() }
        val gate = CompletableDeferred<Result<InstalledModRecord>>()
        AccessibilityModInstallController.installRunner = { _, _, _, _, _ ->
            invocations.incrementAndGet()
            gate.await()
        }

        assertTrue(AccessibilityModInstallController.start(context, recipe("hsa", "Hearthstone Access"), item, File("/tmp/x")))
        assertFalse(AccessibilityModInstallController.start(context, recipe("other", "Other Mod"), item, File("/tmp/y")))

        awaitTrue("runner invoked once") { invocations.get() >= 1 }
        Thread.sleep(250)
        assertEquals(1, invocations.get())
        assertEquals(1, services.get())
        val state = AccessibilityModInstallController.state.value
        assertTrue(state is ModInstallState.Running)
        assertEquals("hsa", (state as ModInstallState.Running).recipeId)
    }

    @Test
    fun successfulInstallPublishesProgressThenSuccess() = runBlocking {
        val services = AtomicInteger(0)
        AccessibilityModInstallController.serviceStarter = { services.incrementAndGet() }
        AccessibilityModInstallController.installRunner = { _, _, _, _, onProgress ->
            onProgress("Downloading the Hearthstone Access patch")
            Result.success(record("hsa", "Hearthstone Access"))
        }

        AccessibilityModInstallController.start(context, recipe("hsa", "Hearthstone Access"), item, File("/tmp/x"))

        val state = withTimeout(10_000) {
            AccessibilityModInstallController.state.first { it is ModInstallState.Succeeded }
        } as ModInstallState.Succeeded
        assertEquals("hsa", state.recipeId)
        assertEquals("community", state.versionTag)
        assertEquals("Installed Hearthstone Access community for Hearthstone.", state.message)
        assertEquals(1, services.get())
        awaitTrue("progress announced") {
            announcements.contains("Downloading the Hearthstone Access patch")
        }
        awaitTrue("success announced") {
            announcements.contains("Installed Hearthstone Access community for Hearthstone.")
        }
    }

    @Test
    fun failedInstallPublishesFailedWithMessage() = runBlocking {
        AccessibilityModInstallController.installRunner = { _, _, _, _, _ ->
            Result.failure(IOException("Software caused connection abort"))
        }

        AccessibilityModInstallController.start(context, recipe("hsa", "Hearthstone Access"), item, File("/tmp/x"))

        val state = withTimeout(10_000) {
            AccessibilityModInstallController.state.first { it is ModInstallState.Failed }
        } as ModInstallState.Failed
        assertEquals("Mod install failed: Software caused connection abort", state.message)
        awaitTrue("failure announced") {
            announcements.contains("Mod install failed: Software caused connection abort")
        }
    }

    @Test
    fun acknowledgeSuccessClearsOnlyTheMatchingSuccess() = runBlocking {
        AccessibilityModInstallController.installRunner = { _, _, _, _, _ ->
            Result.success(record("hsa", "Hearthstone Access"))
        }

        AccessibilityModInstallController.start(context, recipe("hsa", "Hearthstone Access"), item, File("/tmp/x"))
        withTimeout(10_000) {
            AccessibilityModInstallController.state.first { it is ModInstallState.Succeeded }
        }

        AccessibilityModInstallController.acknowledgeSuccess("other")
        assertTrue(AccessibilityModInstallController.state.value is ModInstallState.Succeeded)

        AccessibilityModInstallController.acknowledgeSuccess("hsa")
        assertTrue(AccessibilityModInstallController.state.value is ModInstallState.Idle)
    }

    @Test
    fun failedStateIsNotClearedByAcknowledgeSuccess() = runBlocking {
        AccessibilityModInstallController.installRunner = { _, _, _, _, _ ->
            Result.failure(IOException("boom"))
        }

        AccessibilityModInstallController.start(context, recipe("hsa", "Hearthstone Access"), item, File("/tmp/x"))
        val failed = withTimeout(10_000) {
            AccessibilityModInstallController.state.first { it is ModInstallState.Failed }
        } as ModInstallState.Failed

        AccessibilityModInstallController.acknowledgeSuccess(failed.recipeId)
        assertTrue(AccessibilityModInstallController.state.value is ModInstallState.Failed)
    }
}
