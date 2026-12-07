package app.gamenative.accessibility.agm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The install controller is what keeps an install alive (and its outcome
 * visible) after the user leaves the catalog tab or backgrounds the app, so
 * its state machine is worth pinning down: one install at a time, progress
 * flows into the state, success registers the game, failure sticks with its
 * message instead of evaporating.
 */
@RunWith(RobolectricTestRunner::class)
class AudiogameInstallControllerTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val announcements = Collections.synchronizedList(mutableListOf<String>())
    private val registered = Collections.synchronizedList(mutableListOf<File>())

    @Before
    fun setUp() {
        AudiogameInstallController.resetForTest()
        announcements.clear()
        registered.clear()
        AudiogameInstallController.serviceStarter = {}
        AudiogameInstallController.announcer = { announcements += it }
        AudiogameInstallController.installedFolderRegistrar = { registered += it }
    }

    @After
    fun tearDown() {
        AudiogameInstallController.resetForTest()
    }

    private fun recipe(id: String, name: String) = AudiogameRecipe(
        id = id,
        name = name,
        installType = "archive",
        downloads = listOf("https://example.invalid/$id.zip"),
        launcherExe = "",
        silentArgs = "",
        winVer = "win10",
        wineArch = "win64",
        winetricks = emptyList(),
        usesSapi = false,
        usesTolkOrNvda = true,
        notes = "",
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
        val gate = CompletableDeferred<Result<File>>()
        AudiogameInstallController.installRunner = { _, _, _, _, _ ->
            invocations.incrementAndGet()
            gate.await()
        }

        AudiogameInstallController.startInstall(context, recipe("first", "First Game"))
        AudiogameInstallController.startInstall(context, recipe("second", "Second Game"))

        awaitTrue("runner invoked once") { invocations.get() >= 1 }
        Thread.sleep(250) // give a wrongful second invocation time to happen
        assertEquals(1, invocations.get())
        val state = AudiogameInstallController.state.value
        assertTrue(state is GameInstallState.Running)
        assertEquals("first", (state as GameInstallState.Running).key.recipeId)
    }

    @Test
    fun successfulInstallPublishesProgressThenSuccessAndRegisters() = runBlocking {
        val dir = File("/tmp/voxdeck-test-install")
        AudiogameInstallController.installRunner = { _, _, _, _, onProgress ->
            onProgress("Downloading Game One, 50 percent")
            Result.success(dir)
        }

        AudiogameInstallController.startInstall(context, recipe("gameone", "Game One"))

        val state = withTimeout(10_000) {
            AudiogameInstallController.state.first { it is GameInstallState.Succeeded }
        } as GameInstallState.Succeeded
        assertEquals(dir.absolutePath, state.installedPath)
        assertEquals(GameInstallKey("Audiogames", "gameone"), state.key)
        assertEquals(listOf(dir), registered.toList())
        awaitTrue("progress announced") {
            announcements.contains("Downloading Game One, 50 percent")
        }
        awaitTrue("success announced") {
            announcements.contains("Game One installed and added to My Library.")
        }
    }

    @Test
    fun failedInstallPublishesFailedWithMessageAndRegistersNothing() = runBlocking {
        AudiogameInstallController.installRunner = { _, _, _, _, _ ->
            Result.failure(IOException("Software caused connection abort"))
        }

        AudiogameInstallController.startInstall(
            context,
            recipe("fireemblem", "Fire Emblem: The Sacred Stones"),
            collectionDirName = "JVPAGames",
            cacheDirName = "voxdeck-jvpa",
        )

        val state = withTimeout(10_000) {
            AudiogameInstallController.state.first { it is GameInstallState.Failed }
        } as GameInstallState.Failed
        assertEquals("Software caused connection abort", state.message)
        assertEquals(GameInstallKey("JVPAGames", "fireemblem"), state.key)
        assertTrue(registered.isEmpty())
        awaitTrue("failure announced") {
            announcements.contains(
                "Failed to install Fire Emblem: The Sacred Stones: Software caused connection abort",
            )
        }
    }

    @Test
    fun acknowledgeSuccessClearsOnlyTheMatchingSuccess() = runBlocking {
        val dir = File("/tmp/voxdeck-test-install-2")
        AudiogameInstallController.installRunner = { _, _, _, _, _ -> Result.success(dir) }

        AudiogameInstallController.startInstall(context, recipe("gametwo", "Game Two"))
        withTimeout(10_000) {
            AudiogameInstallController.state.first { it is GameInstallState.Succeeded }
        }

        // A different collection's key must not consume this success.
        AudiogameInstallController.acknowledgeSuccess(GameInstallKey("JVPAGames", "gametwo"))
        assertTrue(AudiogameInstallController.state.value is GameInstallState.Succeeded)

        AudiogameInstallController.acknowledgeSuccess(GameInstallKey("Audiogames", "gametwo"))
        assertTrue(AudiogameInstallController.state.value is GameInstallState.Idle)
    }

    @Test
    fun failedStateIsNotClearedByAcknowledgeSuccess() = runBlocking {
        AudiogameInstallController.installRunner = { _, _, _, _, _ ->
            Result.failure(IOException("boom"))
        }

        AudiogameInstallController.startInstall(context, recipe("gamethree", "Game Three"))
        val failed = withTimeout(10_000) {
            AudiogameInstallController.state.first { it is GameInstallState.Failed }
        } as GameInstallState.Failed

        // Failures stay on the card until the next install attempt; the
        // success-acknowledgement path must never swallow one.
        AudiogameInstallController.acknowledgeSuccess(failed.key)
        assertTrue(AudiogameInstallController.state.value is GameInstallState.Failed)
    }

    @Test
    fun parseProgressPercentExtractsMilestones() {
        assertEquals(
            25,
            AudiogameInstallController.parseProgressPercent("Downloading X, 25 percent"),
        )
        assertEquals(
            100,
            AudiogameInstallController.parseProgressPercent("Downloading X, 100 percent"),
        )
        assertEquals(
            null,
            AudiogameInstallController.parseProgressPercent("Extracting RetroArch.zip"),
        )
        assertEquals(
            null,
            AudiogameInstallController.parseProgressPercent("Downloading X (1 of 2)"),
        )
        assertEquals(
            null,
            AudiogameInstallController.parseProgressPercent("Starting installation of X"),
        )
    }
}
