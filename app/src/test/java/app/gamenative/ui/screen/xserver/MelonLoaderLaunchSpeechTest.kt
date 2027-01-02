package app.gamenative.ui.screen.xserver

import app.gamenative.data.GameSource
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MelonLoaderLaunchSpeechTest {

    @Test
    fun speaksEachMeaningfulStepOnceAndIgnoresDebugAndGameplayLines() {
        val state = MelonLoaderLogSpeechState()
        val spoken = mutableListOf<String>()
        fun line(text: String) {
            state.onLine(text, 0L)?.let(spoken::add)
        }

        line("[12:00:00.000] MelonLoader v0.7.5 Open-Beta")
        line("[12:00:00.001] MelonLoader v0.7.5 Open-Beta")
        line("[12:00:00.010] [MelonLoader.Bootstrap] Using UnityPlayer: 'C:\\Game\\UnityPlayer.dll'")
        line("[12:00:00.020] [SuperAutoAccessibility] Shop has 3 pets")
        line("[12:00:01.000] Loading Il2CppAssemblyGenerator...")
        line("[12:00:01.020] [Il2CppAssemblyGenerator] Contacting RemoteAPI...")
        line("[12:00:01.030] [Il2CppAssemblyGenerator] Using Cpp2IL Version: 2026.12.24")
        line("[12:00:01.040] [Il2CppAssemblyGenerator] Using Unity Dependencies Version = 6000.3.28")
        line("[12:00:01.050] [Il2CppAssemblyGenerator] Cpp2IL is up to date.")
        line("[12:00:01.060] [Il2CppAssemblyGenerator] UnityDependencies is up to date.")
        line("[12:00:01.070] Checking GameAssembly...")
        line("[12:00:02.000] Writing assemblies...")
        line("[12:00:02.001] Writing assemblies...")
        line("[12:00:05.000] Support Module Loaded: C:\\Game\\MelonLoader\\SupportModules\\Il2Cpp.dll")
        line("[12:00:05.100] [SuperAutoAccessibility] Menu opened")
        line("[12:00:05.200] Support Module Loaded: C:\\Game\\MelonLoader\\SupportModules\\Il2Cpp.dll")
        assertNull(state.tick(600_000L))

        assertEquals(
            listOf(
                "MelonLoader is loading.",
                "MelonLoader is checking the game code.",
                "Looking online for the files MelonLoader needs.",
                "The mod tools are up to date.",
                "Checking the game files.",
                "Generating mod files. This can take a while.",
                "MelonLoader is ready.",
            ),
            spoken,
        )
        assertTrue(state.isFinished)
    }

    @Test
    fun mapsStandardGenerationStepsAndDeduplicatesTheGenerationStage() {
        val state = MelonLoaderLogSpeechState()
        val spoken = mutableListOf<String>()
        fun line(text: String) = state.onLine(text, 0L)?.let(spoken::add)

        line("[12:00:00.000] Loading Il2CppAssemblyGenerator...")
        line("[12:00:01.000] Assembly Generation Needed")
        line("[12:00:30.000] Reading dumped assemblies...")
        line("[12:00:40.000] Generating Interop Assemblies...")
        line("[12:01:30.000] Interop Generation Complete")
        line("[12:01:31.000] Assembly Generation Successful")
        line("[12:01:32.000] Loading Mods...")
        line("[12:01:33.000] 1 Mod loaded.")
        line("[12:01:34.000] Support Module Loaded: C:\\Game\\MelonLoader\\SupportModules\\Il2Cpp.dll")

        assertEquals(
            listOf(
                "MelonLoader is checking the game code.",
                "Generating mod files. This can take a while.",
                "Reading the game code.",
                "Mod files are ready.",
                "Loading mods.",
                "MelonLoader is ready.",
            ),
            spoken,
        )
    }

    @Test
    fun quietGenerationRemindsAtTwoMinutesThenFourWithoutRepeatingConstantly() {
        val state = MelonLoaderLogSpeechState()
        val start = 1_000L
        state.onLine("MelonLoader v0.7.5 Open-Beta", start)
        assertEquals(
            "Generating mod files. This can take a while.",
            state.onLine("Writing assemblies...", start + 1_000L),
        )
        val generateAt = start + 1_000L

        assertNull(state.tick(generateAt + 119_999L))
        assertEquals(
            "Generating mod files is taking a while, 2 minutes so far.",
            state.tick(generateAt + 120_000L),
        )
        assertNull(state.tick(generateAt + 180_000L))
        assertNull(state.tick(generateAt + 239_999L))
        assertEquals(
            "Generating mod files is taking a while, 4 minutes so far.",
            state.tick(generateAt + 240_000L),
        )
        assertNull(state.tick(generateAt + 250_000L))

        assertEquals("MelonLoader is ready.", state.onLine("Support Module Loaded: Il2Cpp.dll", generateAt + 300_000L))
        assertNull(state.tick(generateAt + 900_000L))
    }

    @Test
    fun quietReminderOnlyRunsDuringGeneration() {
        val state = MelonLoaderLogSpeechState()
        state.onLine("MelonLoader v0.7.5 Open-Beta", 0L)
        state.onLine("Checking GameAssembly...", 1_000L)
        assertNull(state.tick(600_000L))

        state.onLine("Writing assemblies...", 600_000L)
        assertEquals(
            "Generating mod files is taking a while, 2 minutes so far.",
            state.tick(720_000L),
        )
    }

    @Test
    fun newMeaningfulStepDuringGenerationResetsTheQuietTimer() {
        val state = MelonLoaderLogSpeechState()
        state.onLine("Writing assemblies...", 0L)
        assertEquals("Reading the game code.", state.onLine("Reading dumped assemblies...", 60_000L))
        assertNull(state.tick(180_000L - 1L))
        assertEquals(
            "Generating mod files is taking a while, 3 minutes so far.",
            state.tick(180_000L),
        )
    }

    @Test
    fun failureIsSpokenOnceAndStopsTheWatcher() {
        val state = MelonLoaderLogSpeechState()
        assertEquals(
            "MelonLoader could not load mods. The game may still start.",
            state.onLine("[ERROR] No Support Module Loaded!", 0L),
        )
        assertTrue(state.isFinished)
        assertNull(state.onLine("Support Module Loaded: Il2Cpp.dll", 1_000L))
        assertNull(state.tick(600_000L))
    }

    @Test
    fun generationFailureStopsQuietReminders() {
        val state = MelonLoaderLogSpeechState()
        state.onLine("Writing assemblies...", 0L)
        assertEquals(
            "MelonLoader could not load mods. The game may still start.",
            state.onLine("[ERROR] Error Generating Interop Assemblies", 1_000L),
        )
        assertNull(state.tick(600_000L))
    }

    @Test
    fun logTailSkipsOldContentReadsNewLinesAndHandlesPartialAndTruncation() {
        val dir = Files.createTempDirectory("melonloader-tail").toFile()
        try {
            val file = File(dir, "Latest.log")
            file.writeText("[00:00:00.000] Old launch line\n")
            val oldLength = file.length()
            val tail = MelonLoaderLogTail(file)
            assertTrue(tail.readLines().isEmpty())

            file.appendText("[12:00:00.000] MelonLoader v0.7.5\n[12:00:01.000] Loading Il2Cpp")
            assertEquals(listOf("[12:00:00.000] MelonLoader v0.7.5"), tail.readLines())
            file.appendText("AssemblyGenerator...\n")
            assertEquals(listOf("[12:00:01.000] Loading Il2CppAssemblyGenerator..."), tail.readLines())

            val newLog = "[12:01:00.000] Support Module Loaded: Il2Cpp.dll\n" +
                "x".repeat(oldLength.toInt() + 20) + "\n"
            file.writeText(newLog)
            assertEquals(
                listOf("[12:01:00.000] Support Module Loaded: Il2Cpp.dll", "x".repeat(oldLength.toInt() + 20)),
                tail.readLines(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun logTailWaitsForFileCreationAndResetsWhenFileDisappears() {
        val dir = Files.createTempDirectory("melonloader-tail-new").toFile()
        try {
            val file = File(dir, "Latest.log")
            val tail = MelonLoaderLogTail(file)
            assertTrue(tail.readLines().isEmpty())
            file.writeText("[12:00:00.000] MelonLoader v0.7.5\n")
            assertEquals(listOf("[12:00:00.000] MelonLoader v0.7.5"), tail.readLines())
            file.delete()
            assertTrue(tail.readLines().isEmpty())
            file.writeText("[12:00:02.000] Checking GameAssembly...\n")
            assertEquals(listOf("[12:00:02.000] Checking GameAssembly..."), tail.readLines())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun watcherIsEnabledOnlyForSuperAutoPetsOnSteam() {
        assertTrue(MelonLoaderLaunchSpeechWatch.isEnabled(GameSource.STEAM, 1714040))
        assertFalse(MelonLoaderLaunchSpeechWatch.isEnabled(GameSource.STEAM, 413150))
        assertFalse(MelonLoaderLaunchSpeechWatch.isEnabled(GameSource.GOG, 1714040))
    }
}
