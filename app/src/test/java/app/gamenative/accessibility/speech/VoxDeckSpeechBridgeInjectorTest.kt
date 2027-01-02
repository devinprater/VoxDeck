package app.gamenative.accessibility.speech

import app.gamenative.accessibility.agm.AudiogameInstaller
import app.gamenative.accessibility.agm.AudiogameSetupRunner
import app.gamenative.accessibility.mods.AccessibilityModInstaller
import app.gamenative.accessibility.mods.AccessibilityModRecipes
import app.gamenative.accessibility.mods.InstalledModRecord
import com.winlator.core.WineRegistryEditor
import com.winlator.core.envvars.EnvVars
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoxDeckSpeechBridgeInjectorTest {

    private val readyBridge = VoxDeckSpeechBridgeInjector.WineAccessBridge(4567, "live-token")
    private val readyDiagnostics = VoxDeckSpeechBridgeServer.BridgeDiagnostics(
        listening = true,
        port = 4567,
        receivedMessages = 2,
        wineAccessMessages = 1,
    )

    @Test
    fun defaultKeepsNvda() {
        val original = "xxNVDAyy".toByteArray(Charsets.UTF_16LE)
        val result = VoxDeckSpeechBridgeInjector.applyTolkSpoof(original.copyOf(), "NVDA")
        assertArrayEquals(original, result)
    }

    @Test
    fun sapiReplacesNvda() {
        val result = VoxDeckSpeechBridgeInjector.applyTolkSpoof("xxNVDAyy".toByteArray(Charsets.UTF_16LE), "SAPI")
        assertArrayEquals("xxSAPIyy".toByteArray(Charsets.UTF_16LE), result)
    }

    private fun prefixWithWineAccess(): File {
        val prefix = Files.createTempDirectory("voxdeck-wine-access").toFile()
        val exe = File(prefix, "drive_c/voxdeck/wine-access/android-wine-access.exe")
        exe.parentFile?.mkdirs()
        exe.writeText("exe")
        return prefix
    }

    private fun EnvVars.speech(): EnvVars = apply {
        put("VOXDECK_SPEECH_PORT", "3458")
        put("VOXDECK_SPEECH_TOKEN", "game-token")
        put("WINEDLLOVERRIDES", "foo=n,b;sapi=n,b")
    }

    @Test
    fun `bundled speech folders including TolkLibs are found outside system folders`() {
        val root = Files.createTempDirectory("voxdeck-ao2-scan").toFile()
        try {
            val driveC = File(root, "drive_c").apply { mkdirs() }
            val gameLib = File(driveC, "Program Files (x86)/City_Of_Division/accessible_output2").apply { mkdirs() }
            val tolkLibs = File(driveC, "Program Files (x86)/Super Auto Pets/Mods/TolkLibs").apply { mkdirs() }
            File(driveC, "windows/accessible_output2").mkdirs()
            File(driveC, "voxdeck/accessible_output2").mkdirs()
            File(driveC, "windows/TolkLibs").mkdirs()
            File(driveC, "voxdeck/TolkLibs").mkdirs()
            val found = AudiogameInstaller.findAccessibleOutput2Dirs(driveC)
            assertEquals(
                listOf(gameLib.canonicalFile, tolkLibs.canonicalFile),
                found.map { it.canonicalFile },
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `bundled speech watcher refreshes the prefix while the session is active`() {
        val prefix = Files.createTempDirectory("voxdeck-ao2-watch").toFile()
        File(prefix, "drive_c").mkdirs()
        try {
            var now = 0L
            var scans = 0
            var spawnName: String? = null
            var background: (() -> Unit)? = null
            VoxDeckSpeechBridgeInjector.watchBundledSpeechDlls(
                context = null,
                winePrefix = prefix,
                sessionActive = { scans < 2 },
                pollMs = 500L,
                initialDelayMs = 0L,
                spawn = { name, body ->
                    spawnName = name
                    background = body
                },
                sleepMs = { now += it },
                nowMs = { now },
                scanOnce = {
                    scans++
                    AudiogameInstaller.PrefixSpeechPatchResult(1, 1, 1, false, 0L)
                },
            )
            assertEquals("voxdeck-bundled-speech", spawnName)
            background!!.invoke()
            assertEquals(2, scans)
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `bundled speech watcher backs off after a timed out scan`() {
        val prefix = Files.createTempDirectory("voxdeck-ao2-watch-timeout").toFile()
        File(prefix, "drive_c").mkdirs()
        try {
            var now = 0L
            var scans = 0
            val sleeps = mutableListOf<Long>()
            var background: (() -> Unit)? = null
            VoxDeckSpeechBridgeInjector.watchBundledSpeechDlls(
                context = null,
                winePrefix = prefix,
                sessionActive = { scans < 2 },
                pollMs = 1_000L,
                initialDelayMs = 0L,
                maxDurationMs = 60_000L,
                spawn = { _, body -> background = body },
                sleepMs = {
                    sleeps.add(it)
                    now += it
                },
                nowMs = { now },
                scanOnce = {
                    scans++
                    AudiogameInstaller.PrefixSpeechPatchResult(1, 1, 0, true, 2_000L)
                },
            )
            background!!.invoke()
            assertEquals(2, scans)
            assertTrue(sleeps.contains(5_000L))
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `sapi registry repairs default values and registers a VoxDeck voice token`() {
        val root = Files.createTempDirectory("voxdeck-sapi-registry").toFile()
        try {
            val prefix = File(root, ".wine").apply { mkdirs() }
            val spVoiceClsid = "{96749377-3391-11D2-9EE3-00C04F797396}"
            val systemReg = File(prefix, "system.reg")
            systemReg.writeText(
                "WINE REGISTRY Version 2\n\n" +
                    "[Software\\\\Classes\\\\CLSID\\\\$spVoiceClsid\\\\InprocServer32]\n" +
                    "@=\"C:\\\\windows\\\\system32\\\\Speech\\\\Common\\\\sapi.dll\"\n" +
                    "\"\"=\"C:\\\\windows\\\\system32\\\\sapi.dll\"\n",
            )

            VoxDeckSpeechBridgeInjector.registerAutoStartAndSapi(prefix, isWin64 = true)

            WineRegistryEditor(systemReg).use { editor ->
                val inprocKey = "Software\\Classes\\CLSID\\$spVoiceClsid\\InprocServer32"
                assertEquals("C:\\windows\\system32\\sapi.dll", editor.getStringValue(inprocKey, null))
                assertNull(
                    "the stale empty-named value must be removed",
                    editor.getStringValue(inprocKey, ""),
                )
                assertEquals("Both", editor.getStringValue(inprocKey, "ThreadingModel"))
                assertEquals("VoxDeck SpVoice", editor.getStringValue("Software\\Classes\\SAPI.SpVoice", null))
                assertEquals(spVoiceClsid, editor.getStringValue("Software\\Classes\\SAPI.SpVoice\\CLSID", null))
                assertEquals(
                    "C:\\windows\\syswow64\\sapi.dll",
                    editor.getStringValue("Software\\Classes\\Wow6432Node\\CLSID\\$spVoiceClsid\\InprocServer32", null),
                )

                val voicesKey = "Software\\Microsoft\\Speech\\Voices"
                val tokenKey = "$voicesKey\\Tokens\\VoxDeck"
                assertEquals("VoxDeck", editor.getStringValue(tokenKey, null))
                assertEquals(spVoiceClsid, editor.getStringValue(tokenKey, "CLSID"))
                assertEquals("409", editor.getStringValue(tokenKey, "Language"))
                assertEquals("409", editor.getStringValue("$tokenKey\\Attributes", "Language"))
                assertEquals(
                    "HKEY_LOCAL_MACHINE\\SOFTWARE\\Microsoft\\Speech\\Voices\\Tokens\\VoxDeck",
                    editor.getStringValue(voicesKey, "DefaultDefaultTokenId"),
                )
                assertEquals("VoxDeck", editor.getStringValue("Software\\Wow6432Node\\Microsoft\\Speech\\Voices\\Tokens\\VoxDeck", null))

                val categoryClsid = "{A910187F-0C7A-45AC-92CC-59EDAFB77B53}"
                val tokenClsid = "{EF411752-3736-4CB4-9C8C-8EF4CCB58EFE}"
                val streamClsid = "{715D9C59-4442-11D2-9605-00C04F8EE628}"
                assertEquals(categoryClsid, editor.getStringValue("Software\\Classes\\SAPI.SpObjectTokenCategory\\CLSID", null))
                assertEquals(tokenClsid, editor.getStringValue("Software\\Classes\\SAPI.SpObjectToken\\CLSID", null))
                assertEquals(streamClsid, editor.getStringValue("Software\\Classes\\SAPI.SpStream\\CLSID", null))
                assertEquals(
                    "C:\\windows\\system32\\sapi.dll",
                    editor.getStringValue("Software\\Classes\\CLSID\\$categoryClsid\\InprocServer32", null),
                )
                assertEquals(
                    "C:\\windows\\syswow64\\sapi.dll",
                    editor.getStringValue("Software\\Classes\\Wow6432Node\\CLSID\\$categoryClsid\\InprocServer32", null),
                )
                assertEquals(
                    "C:\\windows\\syswow64\\sapi.dll",
                    editor.getStringValue("Software\\Classes\\Wow6432Node\\CLSID\\$streamClsid\\InprocServer32", null),
                )
                assertEquals(
                    "Both",
                    editor.getStringValue("Software\\Classes\\CLSID\\$tokenClsid\\InprocServer32", "ThreadingModel"),
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `launch command starts the staged Wine Access exe explicitly`() {
        val prefix = prefixWithWineAccess()
        try {
            assertEquals(
                "wine C:\\voxdeck\\wine-access\\android-wine-access.exe",
                VoxDeckSpeechBridgeInjector.wineAccessLaunchCommand(prefix),
            )
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `launch command is null when Wine Access files are missing`() {
        val emptyPrefix = Files.createTempDirectory("voxdeck-wine-access-missing").toFile()
        try {
            assertNull(VoxDeckSpeechBridgeInjector.wineAccessLaunchCommand(emptyPrefix))
        } finally {
            emptyPrefix.deleteRecursively()
        }
    }

    @Test
    fun `speech environment keeps the game speech variables and SAPI override`() {
        val gameEnv = EnvVars().speech().apply {
            put("PATH", "/wine/bin")
            put("WINEPREFIX", "/prefix")
        }
        assertEquals(
            mapOf(
                "VOXDECK_SPEECH_PORT" to "3458",
                "VOXDECK_SPEECH_TOKEN" to "game-token",
                "WINEDLLOVERRIDES" to "foo=n,b;sapi=n,b",
            ),
            VoxDeckSpeechBridgeInjector.speechEnvironment(gameEnv),
        )
    }

    @Test
    fun `launch environment uses the live bridge port and token`() {
        val launchEnv = VoxDeckSpeechBridgeInjector.buildWineAccessLaunchEnv(
            speechEnv = mapOf(
                "VOXDECK_SPEECH_PORT" to "3458",
                "VOXDECK_SPEECH_TOKEN" to "stale-token",
                "WINEDLLOVERRIDES" to "sapi=n,b",
                VoxDeckSpeechBridgeInjector.WINE_ACCESS_DESKTOP_ENV to "shell",
            ),
            bridge = readyBridge,
        )
        assertEquals("4567", launchEnv["VOXDECK_SPEECH_PORT"])
        assertEquals("live-token", launchEnv["VOXDECK_SPEECH_TOKEN"])
        assertEquals("sapi=n,b", launchEnv["WINEDLLOVERRIDES"])
        assertEquals("shell", launchEnv[VoxDeckSpeechBridgeInjector.WINE_ACCESS_DESKTOP_ENV])
    }

    @Test
    fun `schedule does not spawn when Wine Access files are missing`() {
        val emptyPrefix = Files.createTempDirectory("voxdeck-wine-access-missing").toFile()
        try {
            var spawned = false
            val scheduled = VoxDeckSpeechBridgeInjector.scheduleWineAccessLaunch(
                winePrefix = emptyPrefix,
                sessionActive = { true },
                isWineServerRunning = { true },
                execShell = { _, _ ->
                    spawned = true
                    VoxDeckSpeechBridgeInjector.WineAccessExecResult(0, "")
                },
            )
            assertFalse(scheduled)
            assertFalse(spawned)
        } finally {
            emptyPrefix.deleteRecursively()
        }
    }

    @Test
    fun `schedule returns before the game and passes the speech environment to Wine Access`() {
        val prefix = prefixWithWineAccess()
        try {
            var spawnName: String? = null
            var background: (() -> Unit)? = null
            val executed = mutableListOf<Pair<String, Map<String, String>>>()
            var readyChecks = 0
            val scheduled = VoxDeckSpeechBridgeInjector.scheduleWineAccessLaunch(
                winePrefix = prefix,
                sessionActive = { true },
                isWineServerRunning = { true },
                speechEnv = EnvVars().speech().let(VoxDeckSpeechBridgeInjector::speechEnvironment),
                execShell = { command, env ->
                    executed.add(command to env)
                    VoxDeckSpeechBridgeInjector.WineAccessExecResult(0, "")
                },
                resolveBridge = { readyBridge },
                isBridgeReady = {
                    readyChecks++
                    it == readyBridge.port
                },
                bridgeDiagnostics = { readyDiagnostics },
                spawn = { name, body ->
                    spawnName = name
                    background = body
                },
                sleepMs = {},
                elapsedMs = { 0L },
                settleDelayMs = 0L,
            )

            assertTrue(scheduled)
            assertEquals("wine-access-launch", spawnName)
            assertTrue("launch must not block before the background work runs", executed.isEmpty())

            background!!.invoke()
            assertEquals(1, readyChecks)
            assertEquals(1, executed.size)
            assertEquals(
                "wine C:\\voxdeck\\wine-access\\android-wine-access.exe",
                executed.single().first,
            )
            val env = executed.single().second
            assertEquals("4567", env["VOXDECK_SPEECH_PORT"])
            assertEquals("live-token", env["VOXDECK_SPEECH_TOKEN"])
            assertEquals("foo=n,b;sapi=n,b", env["WINEDLLOVERRIDES"])

            val diagnostic = VoxDeckSpeechBridgeInjector.wineAccessDiagnosticFile(prefix).readText()
            assertTrue(diagnostic.contains("exit_code=0"))
            assertTrue(diagnostic.contains("bridge_ready=true"))
            assertTrue(diagnostic.contains("bridge_wine_access_messages=1"))
            assertFalse("diagnostic must not write the speech token", diagnostic.contains("live-token"))
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `schedule waits until the bridge server is ready before starting Wine Access`() {
        val prefix = prefixWithWineAccess()
        try {
            var now = 0L
            var ready = false
            var launchedAt = -1L
            val started = mutableListOf<String>()
            VoxDeckSpeechBridgeInjector.scheduleWineAccessLaunch(
                winePrefix = prefix,
                sessionActive = { true },
                isWineServerRunning = { true },
                speechEnv = mapOf("VOXDECK_SPEECH_PORT" to "3458"),
                execShell = { command, _ ->
                    launchedAt = now
                    started.add(command)
                    VoxDeckSpeechBridgeInjector.WineAccessExecResult(0, "")
                },
                resolveBridge = { readyBridge },
                isBridgeReady = { ready },
                bridgeDiagnostics = { readyDiagnostics },
                spawn = { _, body -> body() },
                sleepMs = { delay ->
                    now += delay
                    if (now >= 300L) ready = true
                },
                elapsedMs = { now },
                settleDelayMs = 100L,
                bridgeTimeoutMs = 2_000L,
            )
            assertTrue("expected bridge readiness to be awaited", launchedAt >= 300L)
            assertEquals(listOf("wine C:\\voxdeck\\wine-access\\android-wine-access.exe"), started)
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `schedule does not launch when the bridge never becomes ready`() {
        val prefix = prefixWithWineAccess()
        try {
            var now = 0L
            var started = false
            VoxDeckSpeechBridgeInjector.scheduleWineAccessLaunch(
                winePrefix = prefix,
                sessionActive = { true },
                isWineServerRunning = { true },
                execShell = { _, _ ->
                    started = true
                    VoxDeckSpeechBridgeInjector.WineAccessExecResult(0, "")
                },
                resolveBridge = { readyBridge },
                isBridgeReady = { false },
                bridgeDiagnostics = { readyDiagnostics },
                spawn = { _, body -> body() },
                sleepMs = { now += it },
                elapsedMs = { now },
                settleDelayMs = 0L,
                bridgeTimeoutMs = 500L,
            )
            assertFalse("Wine Access must not start without a listening bridge", started)
            val diagnostic = VoxDeckSpeechBridgeInjector.wineAccessDiagnosticFile(prefix).readText()
            assertTrue(diagnostic.contains("status=failed"))
            assertTrue(diagnostic.contains("speech bridge not listening on 127.0.0.1:4567"))
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `diagnostic records a non-zero exit code and error output`() {
        val prefix = prefixWithWineAccess()
        try {
            VoxDeckSpeechBridgeInjector.scheduleWineAccessLaunch(
                winePrefix = prefix,
                sessionActive = { true },
                isWineServerRunning = { true },
                execShell = { _, _ ->
                    VoxDeckSpeechBridgeInjector.WineAccessExecResult(193, "menu DLL load failed")
                },
                resolveBridge = { readyBridge },
                isBridgeReady = { true },
                bridgeDiagnostics = { readyDiagnostics },
                spawn = { _, body -> body() },
                sleepMs = {},
                elapsedMs = { 0L },
                settleDelayMs = 0L,
            )
            val diagnostic = VoxDeckSpeechBridgeInjector.wineAccessDiagnosticFile(prefix).readText()
            assertTrue(diagnostic.contains("status=failed"))
            assertTrue(diagnostic.contains("exit_code=193"))
            assertTrue(diagnostic.contains("output=menu DLL load failed"))
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `schedule waits for the guest Wine server and skips when the session ends`() {
        val prefix = prefixWithWineAccess()
        try {
            var now = 0L
            var polled = 0
            var executed = false
            VoxDeckSpeechBridgeInjector.scheduleWineAccessLaunch(
                winePrefix = prefix,
                sessionActive = { true },
                isWineServerRunning = {
                    polled++
                    false
                },
                execShell = { _, _ ->
                    executed = true
                    VoxDeckSpeechBridgeInjector.WineAccessExecResult(0, "")
                },
                resolveBridge = { readyBridge },
                isBridgeReady = { true },
                bridgeDiagnostics = { readyDiagnostics },
                spawn = { _, body -> body() },
                sleepMs = { now += 100L },
                elapsedMs = { now },
                serverTimeoutMs = 1_000L,
            )
            assertTrue("expected more than one server poll", polled > 1)
            assertFalse(executed)

            var sessionChecks = 0
            VoxDeckSpeechBridgeInjector.scheduleWineAccessLaunch(
                winePrefix = prefix,
                sessionActive = {
                    sessionChecks++
                    false
                },
                isWineServerRunning = { false },
                execShell = { _, _ ->
                    executed = true
                    VoxDeckSpeechBridgeInjector.WineAccessExecResult(0, "")
                },
                resolveBridge = { readyBridge },
                isBridgeReady = { true },
                bridgeDiagnostics = { readyDiagnostics },
                spawn = { _, body -> body() },
                sleepMs = {},
                elapsedMs = { 0L },
                serverTimeoutMs = 10_000L,
            )
            assertTrue("expected a session check", sessionChecks > 0)
            assertFalse(executed)
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `saved off stops Wine Access completely in X11 and Gamescope`() {
        val prefix = prefixWithWineAccess()
        try {
            val enabled = WineAccessGate.isEnabled("false")
            for (display in listOf("X11", "GAMESCOPE")) {
                var listenerRegistered = false
                var executed = false
                val armed = VoxDeckSpeechBridgeInjector.armSessionWineAccess(
                    enabled = enabled,
                    displayServer = display,
                    winePrefix = prefix,
                    speechEnv = emptyMap(),
                    addOnGuestStarted = { listenerRegistered = true },
                    sessionActive = { true },
                    isWineServerRunning = { true },
                    execShell = { _, _ ->
                        executed = true
                        VoxDeckSpeechBridgeInjector.WineAccessExecResult(0, "")
                    },
                    resolveBridge = { readyBridge },
                    isBridgeReady = { true },
                    bridgeDiagnostics = { readyDiagnostics },
                    spawn = { _, body -> body() },
                    sleepMs = {},
                    elapsedMs = { 0L },
                    settleDelayMs = 0L,
                )
                assertFalse("$display must not arm Wine Access when the switch is off", armed)
                assertFalse("$display must not register a launch listener", listenerRegistered)
                assertFalse("$display must not start Wine Access", executed)
            }
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `saved on starts Wine Access for an installer fallback`() {
        val prefix = prefixWithWineAccess()
        try {
            val silent = "/VERYSILENT /SUPPRESSMSGBOXES /NORESTART /SP-"
            assertTrue(AudiogameSetupRunner.shouldFallbackToInteractiveInstall(silent, "", markerExists = true))
            var listener: Runnable? = null
            for (display in listOf("X11", "GAMESCOPE")) {
                val executed = mutableListOf<Pair<String, Map<String, String>>>()
                listener = null
                val armed = VoxDeckSpeechBridgeInjector.armSessionWineAccess(
                    enabled = WineAccessGate.isEnabled("true"),
                    displayServer = display,
                    winePrefix = prefix,
                    speechEnv = EnvVars().speech().let(VoxDeckSpeechBridgeInjector::speechEnvironment),
                    addOnGuestStarted = { listener = it },
                    sessionActive = { true },
                    isWineServerRunning = { true },
                    execShell = { command, env ->
                        executed.add(command to env)
                        VoxDeckSpeechBridgeInjector.WineAccessExecResult(0, "")
                    },
                    resolveBridge = { readyBridge },
                    isBridgeReady = { true },
                    bridgeDiagnostics = { readyDiagnostics },
                    spawn = { _, body -> body() },
                    sleepMs = {},
                    elapsedMs = { 0L },
                    settleDelayMs = 0L,
                )
                assertTrue("$display must arm Wine Access when the switch is on", armed)
                listener!!.run()
                assertEquals(1, executed.size)
                assertEquals(
                    "wine C:\\voxdeck\\wine-access\\android-wine-access.exe",
                    executed.single().first,
                )
                assertEquals("4567", executed.single().second["VOXDECK_SPEECH_PORT"])
                assertEquals("live-token", executed.single().second["VOXDECK_SPEECH_TOKEN"])
                assertEquals("foo=n,b;sapi=n,b", executed.single().second["WINEDLLOVERRIDES"])
            }
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `schedule skips when the Wine server never comes up before timeout`() {
        val prefix = prefixWithWineAccess()
        try {
            var now = 0L
            var executed = false
            VoxDeckSpeechBridgeInjector.scheduleWineAccessLaunch(
                winePrefix = prefix,
                sessionActive = { true },
                isWineServerRunning = { false },
                execShell = { _, _ ->
                    executed = true
                    VoxDeckSpeechBridgeInjector.WineAccessExecResult(0, "")
                },
                resolveBridge = { readyBridge },
                isBridgeReady = { true },
                bridgeDiagnostics = { readyDiagnostics },
                spawn = { _, body -> body() },
                sleepMs = { now += 250_000L },
                elapsedMs = { now },
                serverTimeoutMs = 1_000L,
            )
            assertFalse(executed)
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `base environment gives Gamescope the full X11 socket and keeps Wine debug channels`() {
        val gameEnv = EnvVars().speech().apply { put("WINEDEBUG", "-all,+debugstr") }
        val gamescope = VoxDeckSpeechBridgeInjector.wineAccessBaseEnvironment(
            gameEnv,
            VoxDeckSpeechBridgeInjector.GAMESCOPE_DISPLAY_SERVER,
            "/prefix/imagefs/usr/tmp/.X11-unix/X0",
        )
        assertEquals("/prefix/imagefs/usr/tmp/.X11-unix/X0", gamescope["DISPLAY"])
        assertEquals("shell", gamescope[VoxDeckSpeechBridgeInjector.WINE_ACCESS_DESKTOP_ENV])
        assertEquals("-all,+debugstr", gamescope["WINEDEBUG"])
        assertEquals("3458", gamescope["VOXDECK_SPEECH_PORT"])
        assertEquals("game-token", gamescope["VOXDECK_SPEECH_TOKEN"])
        val x11 = VoxDeckSpeechBridgeInjector.wineAccessBaseEnvironment(
            gameEnv,
            "X11",
            "/prefix/imagefs/usr/tmp/.X11-unix/X0",
        )
        assertEquals(":0", x11["DISPLAY"])
        assertEquals("shell", x11[VoxDeckSpeechBridgeInjector.WINE_ACCESS_DESKTOP_ENV])
        assertEquals("-all,+debugstr", x11["WINEDEBUG"])
    }

    @Test
    fun `guest environment entries add the session Vulkan route without losing helper keys`() {
        val base = mapOf(
            "DISPLAY" to "/prefix/imagefs/usr/tmp/.X11-unix/X0",
            VoxDeckSpeechBridgeInjector.WINE_ACCESS_DESKTOP_ENV to "shell",
        )
        val merged = VoxDeckSpeechBridgeInjector.applyEnvironmentEntries(
            base,
            listOf(
                "VK_ICD_FILENAMES=/files/venus/virtio_icd.json",
                "DD_VENUS=1",
                "DISPLAY=/override/ignored",
            ),
        )
        assertEquals("shell", merged[VoxDeckSpeechBridgeInjector.WINE_ACCESS_DESKTOP_ENV])
        assertEquals("/files/venus/virtio_icd.json", merged["VK_ICD_FILENAMES"])
        assertEquals("1", merged["DD_VENUS"])
        assertEquals("/override/ignored", merged["DISPLAY"])
    }

    @Test
    fun `X11 helper launch carries and logs DISPLAY`() {
        val prefix = prefixWithWineAccess()
        try {
            val gameEnv = EnvVars().speech().apply { put("WINEDEBUG", "-all") }
            val speechEnv = VoxDeckSpeechBridgeInjector.wineAccessBaseEnvironment(gameEnv, "X11")
            var executedEnv: Map<String, String>? = null
            VoxDeckSpeechBridgeInjector.scheduleWineAccessLaunch(
                winePrefix = prefix,
                displayServer = "X11",
                sessionActive = { true },
                isWineServerRunning = { true },
                speechEnv = speechEnv,
                execShell = { _, env ->
                    executedEnv = env
                    VoxDeckSpeechBridgeInjector.WineAccessExecResult(1, "nodrv")
                },
                resolveBridge = { readyBridge },
                isBridgeReady = { true },
                bridgeDiagnostics = { readyDiagnostics },
                spawn = { _, body -> body() },
                sleepMs = {},
                elapsedMs = { 0L },
                settleDelayMs = 0L,
            )
            assertEquals(":0", executedEnv?.get("DISPLAY"))
            assertEquals("shell", executedEnv?.get(VoxDeckSpeechBridgeInjector.WINE_ACCESS_DESKTOP_ENV))
            val diagnostic = VoxDeckSpeechBridgeInjector.wineAccessDiagnosticFile(prefix).readText()
            assertTrue(diagnostic.contains("display_server=X11"))
            assertTrue(diagnostic.contains("DISPLAY=:0"))
            assertTrue(diagnostic.contains("VOXDECK_WINE_DESKTOP=shell"))
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `launch environment enables Wine errors and backtraces without losing game channels`() {
        val withGameChannels = VoxDeckSpeechBridgeInjector.buildWineAccessLaunchEnv(
            speechEnv = mapOf("WINEDEBUG" to "-all,+debugstr"),
            bridge = readyBridge,
        )
        assertEquals("-all,+debugstr,err+all,+seh,+winediag,+loaddll", withGameChannels["WINEDEBUG"])
        val plain = VoxDeckSpeechBridgeInjector.buildWineAccessLaunchEnv(
            speechEnv = emptyMap(),
            bridge = readyBridge,
        )
        assertEquals("-all,err+all,+seh,+winediag,+loaddll", plain["WINEDEBUG"])
    }

    @Test
    fun `diagnostic keeps the full output in files and redacts the speech token`() {
        val prefix = prefixWithWineAccess()
        try {
            val filler = "I replace: rewrite (openat): /a -> /b ".repeat(120)
            val tail = "err:winediag:nodrv_CreateWindow Application tried to create a window, but no driver could be loaded.\n" +
                "Unhandled exception: page fault on read access\n" +
                "Backtrace:\n=>0 0x0000000140001234 in android-wine-access.exe\n"
            val output = filler + "\n" + tail + "token=live-token\n"
            val redacted = output.replace("live-token", "[redacted]")
            VoxDeckSpeechBridgeInjector.scheduleWineAccessLaunch(
                winePrefix = prefix,
                displayServer = VoxDeckSpeechBridgeInjector.GAMESCOPE_DISPLAY_SERVER,
                sessionActive = { true },
                isWineServerRunning = { true },
                execShell = { _, _ -> VoxDeckSpeechBridgeInjector.WineAccessExecResult(1, output) },
                resolveBridge = { readyBridge },
                isBridgeReady = { true },
                bridgeDiagnostics = { readyDiagnostics },
                spawn = { _, body -> body() },
                sleepMs = {},
                elapsedMs = { 0L },
                settleDelayMs = 0L,
            )
            val diagnostic = VoxDeckSpeechBridgeInjector.wineAccessDiagnosticFile(prefix).readText()
            assertTrue(diagnostic.contains("status=failed"))
            assertTrue(diagnostic.contains("display_server=GAMESCOPE"))
            assertTrue(diagnostic.contains("output_length=${redacted.length}"))
            assertTrue("the full output must not be truncated", diagnostic.contains("0x0000000140001234"))
            assertTrue(diagnostic.contains("Backtrace:"))
            assertTrue(diagnostic.contains("output_file=drive_c/voxdeck/wine-access/startup-output.log"))
            assertFalse("diagnostic must not contain the token", diagnostic.contains("live-token"))

            val raw = VoxDeckSpeechBridgeInjector.wineAccessOutputFile(prefix).readText()
            assertTrue(raw.contains(filler))
            assertTrue(raw.contains(tail))
            assertTrue(raw.contains("token=[redacted]"))
            assertFalse("raw output must not contain the token", raw.contains("live-token"))
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `streaming launch flushes wizard and hook lines before the helper exits`() {
        val prefix = prefixWithWineAccess()
        try {
            var seenWhileRunning: String? = null
            var sessionFileWhileRunning: File? = null
            VoxDeckSpeechBridgeInjector.scheduleWineAccessLaunch(
                winePrefix = prefix,
                displayServer = "X11",
                sessionActive = { true },
                isWineServerRunning = { true },
                speechEnv = mapOf(
                    "VOXDECK_SPEECH_PORT" to "3458",
                    VoxDeckSpeechBridgeInjector.WINE_ACCESS_PROGRESS_ENV to "beep",
                ),
                execShell = { _, _ -> error("streaming exec must be used") },
                execShellStreaming = { _, _, onLine ->
                    onLine("wine-access: hook log host=x64 file=C:\\voxdeck\\wine-access\\hooks-x64.log")
                    onLine("wine-access: hooks host=x64 rawfg=0000000000000000 fg=0000000000010056 src=EnumWindows pid=260 attached=1")
                    onLine("wine-access: inno wizard=00000000000200BA")
                    onLine("wine-access: inno page labels=3 text=Welcome to the setup wizard")
                    seenWhileRunning = VoxDeckSpeechBridgeInjector.wineAccessDiagnosticFile(prefix).readText()
                    sessionFileWhileRunning = VoxDeckSpeechBridgeInjector.wineAccessSessionLogFiles(prefix).singleOrNull()
                    VoxDeckSpeechBridgeInjector.WineAccessExecResult(
                        0,
                        "wine-access: inno page labels=3 text=Welcome to the setup wizard\ntoken=live-token\n",
                    )
                },
                resolveBridge = { readyBridge },
                isBridgeReady = { true },
                bridgeDiagnostics = { readyDiagnostics },
                spawn = { _, body -> body() },
                sleepMs = {},
                elapsedMs = { 0L },
                settleDelayMs = 0L,
            )
            val live = seenWhileRunning.orEmpty()
            assertTrue(
                "wizard line must be flushed while the helper runs",
                live.contains("wine-access: inno wizard=00000000000200BA"),
            )
            assertTrue(live.contains("wine-access: inno page labels=3 text=Welcome to the setup wizard"))
            assertTrue(live.contains("attached=1"))
            assertTrue(live.contains("VOXDECK_SPEECH_PROGRESS=beep"))
            assertFalse("live log must not contain the speech token", live.contains("live-token"))

            val sessionFile = sessionFileWhileRunning!!
            assertTrue(sessionFile.name.startsWith("startup-") && sessionFile.name.endsWith(".log"))
            assertTrue(sessionFile.readText().contains("wine-access: inno page labels=3 text=Welcome to the setup wizard"))

            val done = VoxDeckSpeechBridgeInjector.wineAccessDiagnosticFile(prefix).readText()
            assertTrue(done.contains("status=exited"))
            assertTrue(done.contains("exit_code=0"))
            assertTrue(done.contains("bridge_wine_access_messages=1"))
            assertTrue(done.contains("session_log=drive_c/voxdeck/wine-access/${sessionFile.name}"))
            assertFalse(done.contains("live-token"))
            assertEquals(sessionFile.readText(), done)
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `each launch keeps its own session log and startup log shows the latest`() {
        val prefix = prefixWithWineAccess()
        try {
            fun launch(marker: String) {
                VoxDeckSpeechBridgeInjector.scheduleWineAccessLaunch(
                    winePrefix = prefix,
                    sessionActive = { true },
                    isWineServerRunning = { true },
                    execShell = { _, _ -> VoxDeckSpeechBridgeInjector.WineAccessExecResult(0, marker) },
                    execShellStreaming = { _, _, onLine ->
                        onLine(marker)
                        VoxDeckSpeechBridgeInjector.WineAccessExecResult(0, marker)
                    },
                    resolveBridge = { readyBridge },
                    isBridgeReady = { true },
                    bridgeDiagnostics = { readyDiagnostics },
                    spawn = { _, body -> body() },
                    sleepMs = {},
                    elapsedMs = { 0L },
                    settleDelayMs = 0L,
                )
            }
            launch("first session line")
            launch("second session line")
            val sessions = VoxDeckSpeechBridgeInjector.wineAccessSessionLogFiles(prefix)
            assertEquals(2, sessions.size)
            assertTrue(sessions[0].readText().contains("first session line"))
            assertFalse(sessions[0].readText().contains("second session line"))
            assertTrue(sessions[1].readText().contains("second session line"))
            val latest = VoxDeckSpeechBridgeInjector.wineAccessDiagnosticFile(prefix).readText()
            assertTrue(latest.contains("second session line"))
            assertFalse("startup.log must show only the current session", latest.contains("first session line"))
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun `container overrides keep winmm and append sapi once`() {
        val envVars = EnvVars()
        envVars.putAll("WINEDLLOVERRIDES=winmm=n,b")

        VoxDeckSpeechBridgeInjector.ensureSapiOverride(envVars)
        VoxDeckSpeechBridgeInjector.ensureSapiOverride(envVars)

        assertEquals("winmm=n,b;sapi=n,b", envVars.get("WINEDLLOVERRIDES"))
        assertEquals("sapi=n,b", VoxDeckSpeechBridgeInjector.mergeSapiOverride(""))
    }

    @Test
    fun `sapi override is not duplicated when already present`() {
        val envVars = EnvVars()
        envVars.putAll("WINEDLLOVERRIDES=winmm=n,b;sapi=n,b")

        VoxDeckSpeechBridgeInjector.ensureSapiOverride(envVars)

        assertEquals("winmm=n,b;sapi=n,b", envVars.get("WINEDLLOVERRIDES"))
        assertEquals(
            "winmm=n,b;SAPI=native,builtin",
            VoxDeckSpeechBridgeInjector.mergeSapiOverride("winmm=n,b;SAPI=native,builtin"),
        )
    }

    @Test
    fun `sapi override is only added for a game with an installed opt-in recipe`() {
        val gameDir = Files.createTempDirectory("voxdeck-sapi-recipe").toFile()
        try {
            val recipes = AccessibilityModRecipes.parseJson(
                File("src/main/assets/voxdeck/accessibility-mod-recipes.json").readText(),
            )
            val envVars = EnvVars()
            envVars.putAll("WINEDLLOVERRIDES=winmm=n,b")

            assertFalse(
                "No installed recipe must not add sapi",
                VoxDeckSpeechBridgeInjector.applySapiOverrideForRecipe(envVars, recipes, "STEAM_2379780", gameDir),
            )
            assertEquals("winmm=n,b", envVars.get("WINEDLLOVERRIDES"))

            AccessibilityModInstaller.saveManifestEntry(
                gameDir,
                InstalledModRecord(
                    recipeId = "balatro-blindfold",
                    modName = "Blindfold",
                    versionTag = "v1.3.1",
                    installedAtMs = 1L,
                    relativePaths = emptyList(),
                ),
            )
            assertTrue(
                VoxDeckSpeechBridgeInjector.applySapiOverrideForRecipe(envVars, recipes, "STEAM_2379780", gameDir),
            )
            assertTrue(
                VoxDeckSpeechBridgeInjector.applySapiOverrideForRecipe(envVars, recipes, "STEAM_2379780", gameDir),
            )
            assertEquals("winmm=n,b;sapi=n,b", envVars.get("WINEDLLOVERRIDES"))

            val otherGameEnv = EnvVars()
            otherGameEnv.putAll("WINEDLLOVERRIDES=winmm=n,b")
            assertFalse(
                "A different game/container must not add sapi",
                VoxDeckSpeechBridgeInjector.applySapiOverrideForRecipe(otherGameEnv, recipes, "STEAM_1113000", gameDir),
            )
            assertEquals("winmm=n,b", otherGameEnv.get("WINEDLLOVERRIDES"))
        } finally {
            gameDir.deleteRecursively()
        }
    }
}
