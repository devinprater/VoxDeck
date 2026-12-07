package app.gamenative.accessibility.jvpa

import app.gamenative.accessibility.jvpa.JvpaLauncherAutoStart.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class JvpaLauncherAutoStartTest {

    private val launcher = "Fire_Emblem.exe"
    private val withLauncher = listOf("explorer.exe", "winhandler.exe", "Fire_Emblem.exe")
    private val withRetroArch = withLauncher + "retroarch.exe"

    @Test
    fun `normalizes process names`() {
        assertEquals("fire_emblem", JvpaLauncherAutoStart.normalizeProcessName("Fire_Emblem.exe"))
        assertEquals(
            "retroarch",
            JvpaLauncherAutoStart.normalizeProcessName("A:\\RetroArch\\retroarch.exe"),
        )
        assertEquals("explorer", JvpaLauncherAutoStart.normalizeProcessName("explorer"))
        assertEquals("svchost", JvpaLauncherAutoStart.normalizeProcessName("  svchost.exe "))
    }

    @Test
    fun `retroarch already running means done without pressing`() {
        assertEquals(
            Action.DONE,
            JvpaLauncherAutoStart.decide(withRetroArch, launcher, 0, 5_000, 3_000, null),
        )
    }

    @Test
    fun `waits while the launcher has not appeared`() {
        assertEquals(
            Action.WAIT,
            JvpaLauncherAutoStart.decide(listOf("explorer.exe"), launcher, 0, 10_000, null, null),
        )
    }

    @Test
    fun `gives up when the launcher never appears`() {
        assertEquals(
            Action.GIVE_UP,
            JvpaLauncherAutoStart.decide(
                listOf("explorer.exe"),
                launcher,
                0,
                JvpaLauncherAutoStart.LAUNCHER_APPEAR_TIMEOUT_MS + 1,
                null,
                null,
            ),
        )
    }

    @Test
    fun `waits for the start screen to settle before the first press`() {
        assertEquals(
            Action.WAIT,
            JvpaLauncherAutoStart.decide(withLauncher, launcher, 0, 10_000, 1_000, null),
        )
        assertEquals(
            Action.PRESS_ENTER,
            JvpaLauncherAutoStart.decide(
                withLauncher,
                launcher,
                0,
                10_000,
                JvpaLauncherAutoStart.FIRST_PRESS_SETTLE_MS,
                null,
            ),
        )
    }

    @Test
    fun `waits for retroarch after a press, then retries`() {
        assertEquals(
            Action.WAIT,
            JvpaLauncherAutoStart.decide(withLauncher, launcher, 1, 20_000, 9_000, 5_000),
        )
        assertEquals(
            Action.PRESS_ENTER,
            JvpaLauncherAutoStart.decide(
                withLauncher,
                launcher,
                1,
                30_000,
                19_000,
                JvpaLauncherAutoStart.PRESS_RESULT_WAIT_MS,
            ),
        )
    }

    @Test
    fun `done as soon as retroarch appears after a press`() {
        assertEquals(
            Action.DONE,
            JvpaLauncherAutoStart.decide(withRetroArch, launcher, 1, 20_000, 9_000, 2_000),
        )
    }

    @Test
    fun `gives up after the last attempt's wait expires`() {
        assertEquals(
            Action.WAIT,
            JvpaLauncherAutoStart.decide(
                withLauncher,
                launcher,
                JvpaLauncherAutoStart.MAX_PRESS_ATTEMPTS,
                60_000,
                50_000,
                5_000,
            ),
        )
        assertEquals(
            Action.GIVE_UP,
            JvpaLauncherAutoStart.decide(
                withLauncher,
                launcher,
                JvpaLauncherAutoStart.MAX_PRESS_ATTEMPTS,
                70_000,
                60_000,
                JvpaLauncherAutoStart.PRESS_RESULT_WAIT_MS,
            ),
        )
    }

    @Test
    fun `overall timeout gives up even with attempts left`() {
        assertEquals(
            Action.GIVE_UP,
            JvpaLauncherAutoStart.decide(
                withLauncher,
                launcher,
                1,
                JvpaLauncherAutoStart.OVERALL_TIMEOUT_MS + 1,
                200_000,
                100_000,
            ),
        )
    }
}

class JvpaLauncherMarkerTest {

    private fun installFolder(vararg files: String): java.io.File {
        val root = java.nio.file.Files.createTempDirectory("jvpa-marker").toFile()
        for (rel in files) {
            val f = java.io.File(root, rel)
            f.parentFile?.mkdirs()
            f.writeText("")
        }
        return root
    }

    @Test
    fun `normalizes launcher paths from hint and windows forms`() {
        assertEquals(
            "Fire Emblem The Sacred Stones/Fire_Emblem.exe",
            JvpaLauncherAutoStart.relativeLauncherPath("Fire Emblem The Sacred Stones/Fire_Emblem.exe"),
        )
        assertEquals(
            "Fire Emblem The Sacred Stones/Fire_Emblem.exe",
            JvpaLauncherAutoStart.relativeLauncherPath("A:\\Fire Emblem The Sacred Stones\\Fire_Emblem.exe"),
        )
        assertEquals(
            "Fire_Emblem.exe",
            JvpaLauncherAutoStart.relativeLauncherPath("Fire_Emblem.exe"),
        )
    }

    @Test
    fun `marker beside the launcher exe is detected (real package layout)`() {
        val root = installFolder(
            "Fire Emblem The Sacred Stones/Fire_Emblem.exe",
            "Fire Emblem The Sacred Stones/retroarch_fe.cfg",
            "RetroArch/retroarch.exe",
        )
        assertEquals(
            true,
            JvpaLauncherAutoStart.hasRetroArchMarker(
                root,
                "Fire Emblem The Sacred Stones/Fire_Emblem.exe",
            ),
        )
    }

    @Test
    fun `no marker means no auto-start (PokerStars-style package)`() {
        val root = installFolder(
            "PokerStars/PokerStars.exe",
            "PokerStars/dat/settings.cfg",
        )
        assertEquals(
            false,
            JvpaLauncherAutoStart.hasRetroArchMarker(root, "PokerStars/PokerStars.exe"),
        )
    }

    @Test
    fun `marker in the install root is also accepted`() {
        val root = installFolder(
            "Game.exe",
            "retroarch_game.cfg",
        )
        assertEquals(
            true,
            JvpaLauncherAutoStart.hasRetroArchMarker(root, "Game.exe"),
        )
    }
}
