package app.gamenative.accessibility.lgm

import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import timber.log.Timber

/**
 * Lightweight localhost Speech Dispatcher (SSIP) server for native Linux games
 * linked against libspeechd or Python speechd.
 *
 * Exports SPEECHD_ADDRESS=inet_socket:127.0.0.1:<activePort> so unmodified
 * Linux binaries calling spd_say / spd_cancel / spd_stop speak directly through
 * VoxDeckSpeechRouter (SandFly, BackTalk, or Android TTS).
 */
object VoxDeckSsipServer {

    const val DEFAULT_PORT = 6560
    private val running = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Volatile
    var activePort: Int = DEFAULT_PORT
        private set

    fun speechdAddress(): String = "inet_socket:127.0.0.1:$activePort"

    @Synchronized
    fun start(): Int {
        if (running.get() && serverSocket != null && serverSocket?.isClosed == false) {
            return activePort
        }
        val loopback = InetAddress.getByName("127.0.0.1")
        val socket = try {
            ServerSocket(DEFAULT_PORT, 16, loopback)
        } catch (_: Exception) {
            ServerSocket(0, 16, loopback)
        }
        serverSocket = socket
        activePort = socket.localPort
        running.set(true)

        val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "voxdeck-ssip").apply { isDaemon = true }
        }
        executor = pool
        pool.execute { acceptLoop(socket, pool) }
        Timber.i("[VoxDeckSSIP] Listening on %s", speechdAddress())
        return activePort
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
    }

    private fun acceptLoop(server: ServerSocket, pool: ExecutorService) {
        while (running.get() && !server.isClosed) {
            try {
                val client = server.accept()
                pool.execute { handleClient(client) }
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.tcpNoDelay = true
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8))
                processSession(
                    reader = reader,
                    writer = writer,
                    onSpeak = { text, interrupt ->
                        VoxDeckSpeechRouter.speak(text, interrupt = interrupt)
                    },
                    onCancel = {
                        VoxDeckSpeechRouter.stop()
                    },
                )
            } catch (_: Exception) {
                // Normal client disconnect.
            }
        }
    }

    /**
     * Pure SSIP protocol state machine (unit-testable without sockets).
     */
    internal fun processSession(
        reader: BufferedReader,
        writer: BufferedWriter,
        onSpeak: (text: String, interrupt: Boolean) -> Unit,
        onCancel: () -> Unit,
    ) {
        var nextMsgId = 1
        var interruptMode = false

        fun reply(line: String) {
            writer.write(line)
            writer.write("\r\n")
            writer.flush()
        }

        while (true) {
            val rawLine = reader.readLine() ?: break
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val upper = line.uppercase()

            when {
                upper == "SPEAK" -> {
                    reply("230 OK RECEIVING DATA")
                    val body = StringBuilder()
                    while (true) {
                        val dataLine = reader.readLine() ?: break
                        if (dataLine == ".") break
                        val unstuffed = if (dataLine.startsWith("..")) dataLine.substring(1) else dataLine
                        if (body.isNotEmpty()) body.append('\n')
                        body.append(unstuffed)
                    }
                    val spoken = body.toString().trim()
                    val msgId = nextMsgId++
                    reply("225-$msgId")
                    reply("225 OK MESSAGE QUEUED")
                    if (spoken.isNotEmpty()) {
                        onSpeak(spoken, interruptMode)
                    }
                }

                upper.startsWith("CHAR ") -> {
                    val ch = line.substring(5).trim()
                    reply("200 OK CHAR SENT")
                    if (ch.isNotEmpty()) onSpeak(ch, true)
                }

                upper.startsWith("KEY ") -> {
                    val key = line.substring(4).trim()
                    reply("200 OK KEY SENT")
                    if (key.isNotEmpty()) onSpeak(key, true)
                }

                upper.startsWith("CANCEL") || upper.startsWith("STOP") -> {
                    onCancel()
                    reply("200 OK CANCELED")
                }

                upper.startsWith("SET SELF PRIORITY ") -> {
                    val prio = upper.substringAfter("SET SELF PRIORITY ").trim()
                    interruptMode = prio == "IMPORTANT" || prio == "MESSAGE"
                    reply("202 OK PRIORITY SET")
                }

                upper.startsWith("SET ") -> {
                    reply("200 OK SETTING ACCEPTED")
                }

                upper.startsWith("LIST OUTPUT_MODULES") -> {
                    reply("250-voxdeck")
                    reply("250 OK MODULE LIST SENT")
                }

                upper.startsWith("LIST SYNTHESIS_VOICES") -> {
                    reply("249-voxdeck\ten\tnone")
                    reply("249 OK VOICE LIST SENT")
                }

                upper == "QUIT" -> {
                    reply("231 HAPPY HACKING")
                    break
                }

                else -> {
                    reply("200 OK")
                }
            }
        }
    }
}
