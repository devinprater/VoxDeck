package app.gamenative.accessibility.speech

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import timber.log.Timber

/**
 * Non-blocking, interrupt-aware queue between the TCP socket reader thread and
 * synchronous Android speech Binder IPC (SandFly/BackTalk/Android TTS).
 *
 * When a `Cancel` or `Speak(interrupt = true)` arrives while an earlier speech IPC
 * is in flight, any stale pending utterances are dropped immediately so rapid
 * keyboard navigation never builds up a backlog.
 */
internal class VoxDeckSpeechDispatchQueue(
    private val maxPending: Int = 64,
) {
    sealed class Command {
        data object Cancel : Command()
        data class Speak(
            val text: String,
            val interrupt: Boolean,
            val hasRateOrVol: Boolean = false,
            val rate: Float = 1.0f,
            val volume: Float = 1.0f,
        ) : Command()
    }

    private val lock = Object()
    private val pending = ArrayDeque<Command>()
    private var closed = false

    fun enqueue(command: Command) {
        synchronized(lock) {
            if (closed) return
            when (command) {
                is Command.Cancel -> {
                    pending.clear()
                    pending.addLast(command)
                }
                is Command.Speak -> {
                    if (command.interrupt) {
                        pending.clear()
                    } else {
                        while (pending.size >= maxPending) {
                            pending.removeFirst()
                        }
                    }
                    pending.addLast(command)
                }
            }
            lock.notifyAll()
        }
    }

    fun takeNext(): Command? {
        synchronized(lock) {
            while (pending.isEmpty() && !closed) {
                try {
                    lock.wait()
                } catch (_: InterruptedException) {
                    return null
                }
            }
            return if (pending.isEmpty()) null else pending.removeFirst()
        }
    }

    fun pollImmediate(): Command? {
        synchronized(lock) {
            return if (pending.isEmpty()) null else pending.removeFirst()
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            pending.clear()
            lock.notifyAll()
        }
    }
}

/**
 * Localhost-only TCP JSON-lines speech bridge server (127.0.0.1:3458 by default).
 *
 * Receives speech, cancellation, braille, and accessible control events from:
 *  - Windows PE nvdaControllerClient32/64.dll and Tolk.dll
 *  - Future android-wine-access.exe (Phase 2) and SAPI 5 bridge (Phase 3)
 *  - Future Linux speech-dispatcher shim (Phase 5)
 */
object VoxDeckSpeechBridgeServer {

    const val DEFAULT_PORT = 3458
    private const val MAX_LINE_BYTES = 131_072
    private val XML_TAG_REGEX = Regex("<[^>]+>")

    private val running = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Volatile
    private var dispatchQueue: VoxDeckSpeechDispatchQueue? = null

    @Volatile
    var activePort: Int = DEFAULT_PORT
        private set

    @Volatile
    var sessionToken: String = ""
        private set

    @Synchronized
    fun start(): Int {
        if (running.get() && serverSocket != null && serverSocket?.isClosed == false) {
            return activePort
        }

        sessionToken = generateToken()
        val loopback = InetAddress.getByName("127.0.0.1")
        val socket = try {
            ServerSocket(DEFAULT_PORT, 32, loopback)
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckBridge] Port %d busy, binding ephemeral localhost port", DEFAULT_PORT)
            ServerSocket(0, 32, loopback)
        }
        serverSocket = socket
        activePort = socket.localPort
        running.set(true)

        val queue = VoxDeckSpeechDispatchQueue()
        dispatchQueue = queue

        val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "voxdeck-speech-bridge").apply { isDaemon = true }
        }
        executor = pool
        pool.execute { dispatchLoop(queue) }
        pool.execute { acceptLoop(socket, pool) }
        Timber.i("[VoxDeckBridge] Listening on 127.0.0.1:%d", activePort)
        return activePort
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        dispatchQueue?.close()
        dispatchQueue = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
        Timber.i("[VoxDeckBridge] Stopped")
    }

    private fun dispatchLoop(queue: VoxDeckSpeechDispatchQueue) {
        Thread.currentThread().name = "voxdeck-speech-dispatch"
        while (running.get()) {
            val cmd = queue.takeNext() ?: break
            try {
                when (cmd) {
                    is VoxDeckSpeechDispatchQueue.Command.Cancel -> VoxDeckSpeechRouter.stop()
                    is VoxDeckSpeechDispatchQueue.Command.Speak -> {
                        if (cmd.hasRateOrVol) {
                            VoxDeckSpeechRouter.speak(
                                text = cmd.text,
                                interrupt = cmd.interrupt,
                                rate = cmd.rate,
                                volume = cmd.volume,
                            )
                        } else {
                            VoxDeckSpeechRouter.speak(cmd.text, interrupt = cmd.interrupt)
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckBridge] Speech dispatch error")
            }
        }
    }

    private fun acceptLoop(server: ServerSocket, pool: ExecutorService) {
        while (running.get() && !server.isClosed) {
            try {
                val client = server.accept()
                pool.execute { handleClient(client) }
            } catch (e: Exception) {
                if (running.get()) {
                    Timber.w(e, "[VoxDeckBridge] Accept error")
                }
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            try {
                sock.tcpNoDelay = true
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                while (running.get()) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank() || line.length > MAX_LINE_BYTES) continue
                    val queue = dispatchQueue
                    if (queue != null) {
                        handleJsonLine(
                            line = line,
                            onSpeak = { text, interrupt ->
                                queue.enqueue(VoxDeckSpeechDispatchQueue.Command.Speak(text, interrupt))
                            },
                            onSpeakWithParams = { text, interrupt, rate, volume ->
                                queue.enqueue(
                                    VoxDeckSpeechDispatchQueue.Command.Speak(
                                        text = text,
                                        interrupt = interrupt,
                                        hasRateOrVol = true,
                                        rate = rate,
                                        volume = volume,
                                    ),
                                )
                            },
                            onCancel = {
                                queue.enqueue(VoxDeckSpeechDispatchQueue.Command.Cancel)
                            },
                        )
                    } else {
                        handleJsonLine(line)
                    }
                }
            } catch (_: Exception) {
                // Normal client disconnect when game exits.
            }
        }
    }

    internal fun handleJsonLine(
        line: String,
        expectedToken: String = sessionToken,
        onSpeak: (text: String, interrupt: Boolean) -> Unit = { t, i -> VoxDeckSpeechRouter.speak(t, interrupt = i) },
        onSpeakWithParams: ((text: String, interrupt: Boolean, rate: Float, volume: Float) -> Unit)? = null,
        onCancel: () -> Unit = { VoxDeckSpeechRouter.stop() },
    ): Boolean {
        val json = try {
            JSONObject(line)
        } catch (e: Exception) {
            Timber.d(e, "[VoxDeckBridge] Ignoring malformed JSON line")
            return false
        }

        if (expectedToken.isNotEmpty()) {
            val provided = json.optString("token", "")
            if (provided.isNotEmpty() && provided != expectedToken) {
                Timber.w("[VoxDeckBridge] Rejected message with mismatched session token")
                return false
            }
        }

        val hasRateOrVol = json.has("rate") || json.has("volume")
        val rate = json.optDouble("rate", 1.0).toFloat()
        val volume = json.optDouble("volume", VoxDeckSpeechRouter.speechVolume.toDouble()).toFloat()

        fun dispatchSpeak(text: String, interrupt: Boolean) {
            if (hasRateOrVol && onSpeakWithParams != null) {
                onSpeakWithParams(text, interrupt, rate, volume)
            } else if (hasRateOrVol) {
                VoxDeckSpeechRouter.speak(text = text, interrupt = interrupt, rate = rate, volume = volume)
            } else {
                onSpeak(text, interrupt)
            }
        }

        when (json.optString("op", "")) {
            "speak" -> {
                val text = json.optString("text", "")
                val interrupt = json.optBoolean("interrupt", false)
                if (text.isNotBlank()) {
                    dispatchSpeak(text, interrupt)
                } else if (interrupt) {
                    // Tolk's silence call is Output("", true) (Hearthstone Access uses it on every key
                    // press). A blank interrupting speak must stop the current utterance.
                    onCancel()
                }
                return true
            }
            "ssml" -> {
                val raw = json.optString("text", "")
                val plain = stripSsml(raw)
                val interrupt = json.optBoolean("interrupt", false)
                if (plain.isNotBlank()) {
                    dispatchSpeak(plain, interrupt)
                } else if (interrupt) {
                    onCancel()
                }
                return true
            }
            "cancel" -> {
                onCancel()
                return true
            }
            "braille" -> {
                // Reserved for future SandFly braille API forwarding; do not interrupt speech.
                return true
            }
            "event" -> {
                val formatted = formatControlEvent(json)
                if (formatted.isNotBlank()) {
                    onSpeak(formatted, true)
                }
                return true
            }
            else -> return false
        }
    }

    internal fun stripSsml(ssml: String): String {
        return ssml.replace(XML_TAG_REGEX, " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    internal fun formatControlEvent(json: JSONObject): String {
        val name = json.optString("name", "").trim()
        val role = json.optString("role", "").trim()
        val value = json.optString("value", "").trim()
        val states = json.optString("states", "").trim()
        val desc = json.optString("description", "").trim()
        val pos = json.optInt("pos", 0)
        val count = json.optInt("count", 0)

        val parts = mutableListOf<String>()
        if (name.isNotEmpty()) parts.add(name)
        if (value.isNotEmpty() && value != name) parts.add(value)
        if (role.isNotEmpty()) parts.add(role)
        if (states.isNotEmpty()) parts.add(states)
        if (desc.isNotEmpty() && desc != states) parts.add(desc)
        if (pos > 0 && count > 0) parts.add("$pos of $count")
        return parts.joinToString(", ")
    }

    private fun generateToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
