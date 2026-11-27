package app.gamenative.accessibility.lgm

import android.content.Context
import app.gamenative.accessibility.speech.VoxDeckSpeechBridgeServer
import java.io.File
import timber.log.Timber

/**
 * Stages VoxDeck's Linux speech-dispatcher / spd-say / espeak-ng / Python speechd
 * shims onto internal executable storage and produces environment variables so
 * Linux games and scripts route speech directly to VoxDeck's Android speech router.
 */
object VoxDeckLinuxSpeechShim {

    private const val ASSET_ROOT = "voxdeck/linux-speech"

    data class StagedShim(
        val rootDir: File,
        val binDir: File,
        val pythonDir: File,
    )

    fun shimRootDir(context: Context): File =
        File(context.filesDir, "VoxDeck/LinuxSpeechShim").apply { mkdirs() }

    /**
     * Stages native ARM64 spd-say, espeak, espeak-ng, and the drop-in Python speechd
     * package into internal storage (and optionally into imagefs/usr/local/bin).
     */
    fun stage(context: Context): StagedShim {
        val root = shimRootDir(context)
        val binDir = File(root, "bin").apply { mkdirs() }
        val pythonSpeechdDir = File(root, "python/speechd").apply { mkdirs() }

        val spdSayBin = File(binDir, "spd-say")
        val copiedNative = copyAsset(context, "$ASSET_ROOT/bin/spd-say", spdSayBin)
        if (!copiedNative) {
            writeFallbackShellShim(spdSayBin)
        }
        spdSayBin.setExecutable(true, false)

        // Provide espeak and espeak-ng shims backed by the same bridge binary/script.
        for (alias in listOf("espeak", "espeak-ng")) {
            val target = File(binDir, alias)
            if (copiedNative) {
                copyAsset(context, "$ASSET_ROOT/bin/spd-say", target)
            } else {
                writeFallbackShellShim(target)
            }
            target.setExecutable(true, false)
        }

        val pyInit = File(pythonSpeechdDir, "__init__.py")
        if (!copyAsset(context, "$ASSET_ROOT/python/speechd/__init__.py", pyInit)) {
            writeMinimalPythonSpeechd(pyInit)
        }

        // Also mirror into imagefs/usr/local/bin if present so container tools pick it up.
        val imageFsBin = File(context.filesDir, "imagefs/usr/local/bin")
        if (imageFsBin.parentFile?.isDirectory == true) {
            runCatching {
                imageFsBin.mkdirs()
                spdSayBin.copyTo(File(imageFsBin, "spd-say"), overwrite = true).setExecutable(true, false)
                File(binDir, "espeak-ng").copyTo(File(imageFsBin, "espeak-ng"), overwrite = true).setExecutable(true, false)
            }
        }

        return StagedShim(
            rootDir = root,
            binDir = binDir,
            pythonDir = File(root, "python"),
        )
    }

    /**
     * Builds environment variables wiring a Linux child process into both:
     *  - VoxDeckSpeechBridgeServer (JSON-lines on 127.0.0.1:3458) for spd-say/espeak/Python speechd
     *  - VoxDeckSsipServer (SSIP protocol on 127.0.0.1:6560) for native libspeechd clients
     */
    fun buildEnvironment(
        staged: StagedShim,
        baseEnv: Map<String, String> = System.getenv(),
        bridgePort: Int = VoxDeckSpeechBridgeServer.activePort,
        bridgeToken: String = VoxDeckSpeechBridgeServer.sessionToken,
        ssipAddress: String = VoxDeckSsipServer.speechdAddress(),
        extraLibDir: File? = null,
    ): Map<String, String> {
        val env = LinkedHashMap<String, String>(baseEnv)
        val existingPath = env["PATH"].orEmpty()
        env["PATH"] = if (existingPath.isBlank()) {
            staged.binDir.absolutePath
        } else {
            "${staged.binDir.absolutePath}:$existingPath"
        }

        val existingPyPath = env["PYTHONPATH"].orEmpty()
        env["PYTHONPATH"] = if (existingPyPath.isBlank()) {
            staged.pythonDir.absolutePath
        } else {
            "${staged.pythonDir.absolutePath}:$existingPyPath"
        }

        env["VOXDECK_SPEECH_PORT"] = bridgePort.toString()
        if (bridgeToken.isNotEmpty()) {
            env["VOXDECK_SPEECH_TOKEN"] = bridgeToken
        }
        env["SPEECHD_ADDRESS"] = ssipAddress

        if (extraLibDir != null && extraLibDir.isDirectory) {
            val existingLd = env["LD_LIBRARY_PATH"].orEmpty()
            env["LD_LIBRARY_PATH"] = if (existingLd.isBlank()) {
                extraLibDir.absolutePath
            } else {
                "${extraLibDir.absolutePath}:$existingLd"
            }
        }
        return env
    }

    private fun copyAsset(context: Context, assetPath: String, destination: File): Boolean {
        return try {
            destination.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                destination.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            true
        } catch (e: Exception) {
            Timber.d(e, "[VoxDeckLinuxSpeech] Asset %s not bundled, using fallback", assetPath)
            false
        }
    }

    internal fun writeFallbackShellShim(target: File) {
        target.parentFile?.mkdirs()
        target.writeText(
            """
            #!/system/bin/sh
            PORT="${'$'}{VOXDECK_SPEECH_PORT:-3458}"
            TOKEN="${'$'}{VOXDECK_SPEECH_TOKEN:-}"
            TEXT="$*"
            if command -v nc >/dev/null 2>&1; then
              printf '{"type":"speak","text":"%s","interrupt":true,"token":"%s"}\n' "${'$'}TEXT" "${'$'}TOKEN" | nc 127.0.0.1 "${'$'}PORT" 2>/dev/null || true
            fi
            """.trimIndent() + "\n",
        )
    }

    internal fun writeMinimalPythonSpeechd(target: File) {
        target.parentFile?.mkdirs()
        target.writeText(
            """
            import json, os, socket
            class Priority:
                IMPORTANT = "important"
                MESSAGE = "message"
                TEXT = "text"
            class SSIPClient:
                def __init__(self, name="game", **kwargs):
                    self._port = int(os.environ.get("VOXDECK_SPEECH_PORT", "3458"))
                    self._token = os.environ.get("VOXDECK_SPEECH_TOKEN", "")
                def _send(self, obj):
                    if self._token: obj["token"] = self._token
                    try:
                        with socket.create_connection(("127.0.0.1", self._port), timeout=1.5) as s:
                            s.sendall((json.dumps(obj) + "\n").encode("utf-8"))
                    except OSError:
                        pass
                def speak(self, text, **kwargs):
                    if text: self._send({"type": "speak", "text": str(text), "interrupt": False})
                def cancel(self, *args): self._send({"type": "cancel"})
                def stop(self, *args): self._send({"type": "cancel"})
                def close(self): pass
            Speaker = SSIPClient
            """.trimIndent() + "\n",
        )
    }
}
