package app.gamenative.ui.screen.xserver

import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import app.gamenative.data.GameSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import kotlin.concurrent.thread
import timber.log.Timber

/**
 * Speaks the meaningful steps in MelonLoader's [Latest.log] while Super Auto Pets launches.
 *
 * The watcher starts before the guest process and only reads the live log. It ignores the old log
 * content when it starts, handles MelonLoader truncating Latest.log at launch, speaks each
 * recognised step once, ignores debug and mod gameplay lines, and reminds the listener every two
 * quiet minutes while mod files are being generated. Only Super Auto Pets is enabled for now, so
 * other games that use MelonLoader are not affected.
 */
object MelonLoaderLaunchSpeechWatch {
    private const val POLL_MS = 250L
    private const val SUPER_AUTO_PETS_STEAM_ID = 1714040
    private const val QUIET_AFTER_MS = MelonLoaderLogSpeechState.DEFAULT_QUIET_AFTER_MS

    private class WatchSession(val thread: Thread, @Volatile var stopped: Boolean = false)

    @Volatile
    private var session: WatchSession? = null

    internal fun isEnabled(gameSource: GameSource, gameId: Int): Boolean =
        gameSource == GameSource.STEAM && gameId == SUPER_AUTO_PETS_STEAM_ID

    @Synchronized
    fun start(
        gameDir: File,
        speak: (String) -> Unit = { text -> VoxDeckSpeechRouter.speak(text, interrupt = false) },
    ) {
        stopLocked()
        if (!gameDir.isDirectory) return
        val logFile = File(File(gameDir, "MelonLoader"), "Latest.log")
        val tail = MelonLoaderLogTail(logFile)
        val state = MelonLoaderLogSpeechState(QUIET_AFTER_MS)
        lateinit var watch: WatchSession
        val worker = thread(start = false, name = "melonloader-launch-speech", isDaemon = true) {
            while (!watch.stopped && !state.isFinished) {
                try {
                    val now = System.currentTimeMillis()
                    for (line in tail.readLines()) {
                        state.onLine(line, now)?.let { text ->
                            runCatching { speak(text) }
                                .onFailure { Timber.w(it, "MelonLoader speech failed") }
                        }
                    }
                    if (!state.isFinished) {
                        state.tick(now)?.let { text ->
                            runCatching { speak(text) }
                                .onFailure { Timber.w(it, "MelonLoader speech failed") }
                        }
                    }
                } catch (t: Throwable) {
                    Timber.w(t, "MelonLoader log watcher failed")
                }
                if (watch.stopped || state.isFinished) break
                try {
                    Thread.sleep(POLL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        watch = WatchSession(worker)
        session = watch
        worker.start()
    }

    @Synchronized
    fun stop() {
        stopLocked()
    }

    private fun stopLocked() {
        session?.stopped = true
        session = null
    }
}

/**
 * Turns MelonLoader log lines into short spoken steps. Kept free of Android APIs so the speech
 * order, de-duplication and quiet-step timing can be tested directly.
 */
internal class MelonLoaderLogSpeechState(
    private val quietAfterMs: Long = DEFAULT_QUIET_AFTER_MS,
) {
    private val spokenKeys = mutableSetOf<String>()
    private var lastMeaningfulAtMs = 0L
    private var generationStartedAtMs = 0L
    private var lastReminderAtMs = 0L
    private var generationActive = false
    private var finished = false

    internal val isFinished: Boolean
        get() = finished

    /** Returns text to speak for a new meaningful step, or null for noise or a repeated step. */
    internal fun onLine(rawLine: String, nowMs: Long): String? {
        if (finished) return null
        val text = normalize(rawLine)
        if (text.isEmpty()) return null

        val key: String
        val speech: String
        when {
            isFailure(text) -> {
                key = "error"
                speech = "MelonLoader could not load mods. The game may still start."
            }
            text.contains("Support Module Loaded", ignoreCase = true) -> {
                key = "ready"
                speech = "MelonLoader is ready."
            }
            text.contains("No Generation Needed", ignoreCase = true) -> {
                key = "generated"
                speech = "Mod files are up to date."
            }
            text.contains("Assembly Generation Successful", ignoreCase = true) ||
                text.contains("Interop Generation Complete", ignoreCase = true) -> {
                key = "generated"
                speech = "Mod files are ready."
            }
            text.contains("Writing assemblies", ignoreCase = true) ||
                text.contains("Assembly Generation Needed", ignoreCase = true) ||
                text.contains("Generating Interop Assemblies", ignoreCase = true) -> {
                key = "generate"
                speech = "Generating mod files. This can take a while."
            }
            text.contains("Reading dumped assemblies", ignoreCase = true) -> {
                key = "reading"
                speech = "Reading the game code."
            }
            text.contains("Checking GameAssembly", ignoreCase = true) -> {
                key = "check"
                speech = "Checking the game files."
            }
            text.contains("Loading Il2CppAssemblyGenerator", ignoreCase = true) -> {
                key = "generator"
                speech = "MelonLoader is checking the game code."
            }
            text.contains("Contacting RemoteAPI", ignoreCase = true) -> {
                key = "remote"
                speech = "Looking online for the files MelonLoader needs."
            }
            text.startsWith("Downloading Cpp2IL", ignoreCase = true) ||
                text.startsWith("Downloading Unity", ignoreCase = true) -> {
                key = "download"
                speech = "Downloading the files MelonLoader needs."
            }
            text.startsWith("Extracting Cpp2IL", ignoreCase = true) ||
                text.startsWith("Extracting Unity", ignoreCase = true) -> {
                key = "extract"
                speech = "Unpacking the files MelonLoader needs."
            }
            text.contains("Cpp2IL is up to date", ignoreCase = true) ||
                text.contains("Unity Dependencies is up to date", ignoreCase = true) ||
                text.contains("UnityDependencies is up to date", ignoreCase = true) -> {
                key = "up_to_date"
                speech = "The mod tools are up to date."
            }
            text.contains("Loading Mods", ignoreCase = true) -> {
                key = "mods"
                speech = "Loading mods."
            }
            MELON_BANNER.matches(text) -> {
                key = "start"
                speech = "MelonLoader is loading."
            }
            else -> return null
        }

        if (!spokenKeys.add(key)) return null
        lastMeaningfulAtMs = nowMs
        when (key) {
            "generate" -> if (!generationActive) {
                generationActive = true
                generationStartedAtMs = nowMs
                lastReminderAtMs = 0L
            }
            "generated", "mods" -> {
                generationActive = false
                lastReminderAtMs = 0L
            }
            "ready", "error" -> {
                generationActive = false
                finished = true
            }
        }
        return speech
    }

    /** Returns a quiet-step reminder during generation, at most once per quiet interval. */
    internal fun tick(nowMs: Long): String? {
        if (finished || !generationActive) return null
        if (nowMs - lastMeaningfulAtMs < quietAfterMs) return null
        if (lastReminderAtMs != 0L && nowMs - lastReminderAtMs < quietAfterMs) return null
        val minutes = ((nowMs - generationStartedAtMs) / 60_000L).coerceAtLeast(1L)
        lastReminderAtMs = nowMs
        return "Generating mod files is taking a while, $minutes minutes so far."
    }

    private fun isFailure(text: String): Boolean =
        text.contains("No Support Module Loaded!", ignoreCase = true) ||
            text.contains("Failed to Load Il2CppAssemblyGenerator!", ignoreCase = true) ||
            text.contains("Il2CppAssemblyGenerator was Not Found!", ignoreCase = true) ||
            text.contains("Error Generating Interop Assemblies", ignoreCase = true) ||
            text.contains("Cpp2IL Failed", ignoreCase = true) ||
            text.contains("Failed to Generate", ignoreCase = true)

    private fun normalize(rawLine: String): String {
        var text = rawLine.replace(ANSI_ESCAPE, "").trim().removePrefix("\uFEFF")
        if (text.isEmpty()) return ""
        text = TIMESTAMP_PREFIX.replaceFirst(text, "").trimStart()
        while (true) {
            val match = SECTION_PREFIX.find(text) ?: break
            text = text.substring(match.range.last + 1).trimStart()
        }
        return text
    }

    companion object {
        const val DEFAULT_QUIET_AFTER_MS = 2 * 60_000L
        private val ANSI_ESCAPE = Regex("\u001B\\[[0-9;]*[A-Za-z]")
        private val TIMESTAMP_PREFIX = Regex("^\\[\\d{1,2}:\\d{2}:\\d{2}(?:\\.\\d{1,6})?\\]\\s*")
        private val SECTION_PREFIX = Regex("^\\[[^\\]\\r\\n]{1,80}\\]\\s*")
        private val MELON_BANNER = Regex("^(?:Melon|Lemon)Loader v\\d+(?:\\.\\d+)+(?:\\s.*)?$")
    }
}

/**
 * Tails a log file from the current end. It skips content that existed before the watcher
 * started, reads complete lines as they appear, and restarts from the beginning when MelonLoader
 * truncates or replaces Latest.log at launch.
 */
internal class MelonLoaderLogTail(private val file: File) {
    private var offset: Long = if (file.isFile) file.length() else 0L
    private var expectedHead: ByteArray? = if (offset > 0) readHead(file) else null
    private val partial = ByteArrayOutputStream()

    internal fun readLines(): List<String> {
        if (!file.isFile) {
            if (offset != 0L) reset()
            return emptyList()
        }
        val length = file.length()
        if (length < offset) {
            reset()
        } else if (offset > 0) {
            val head = readHead(file)
            val expected = expectedHead
            if (expected != null) {
                val matches = head != null && head.size >= expected.size &&
                    expected.indices.all { head[it] == expected[it] }
                if (!matches) reset()
            }
        }
        if (length <= offset) return emptyList()

        return try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset)
                val buffer = ByteArray(minOf(length - offset, MAX_READ_BYTES).toInt())
                val read = raf.read(buffer)
                if (read <= 0) return emptyList()
                offset += read
                val lines = ArrayList<String>()
                for (i in 0 until read) {
                    val byte = buffer[i]
                    if (byte == '\n'.code.toByte()) {
                        val bytes = partial.toByteArray()
                        val end = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                            bytes.size - 1
                        } else {
                            bytes.size
                        }
                        lines.add(String(bytes, 0, end, Charsets.UTF_8))
                        partial.reset()
                    } else {
                        partial.write(byte.toInt())
                    }
                }
                lines
            }
        } catch (_: java.io.IOException) {
            emptyList()
        }
    }

    private fun reset() {
        offset = 0L
        expectedHead = null
        partial.reset()
    }

    private fun readHead(source: File): ByteArray? = try {
        RandomAccessFile(source, "r").use { raf ->
            val head = ByteArray(minOf(raf.length(), HEAD_BYTES).toInt())
            val read = raf.read(head)
            if (read <= 0) ByteArray(0) else head.copyOf(read)
        }
    } catch (_: java.io.IOException) {
        null
    }

    private companion object {
        const val MAX_READ_BYTES = 262_144L
        const val HEAD_BYTES = 64L
    }
}
