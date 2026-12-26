// JNI symbols depend on this package path and class name
// (see app/src/main/cpp/gn-download/rust/src/store_dl/battlenet/ffi.rs).
package app.gamenative.service.download

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import timber.log.Timber

/** Battle.net install callbacks; every method runs on a native worker thread. */
interface NativeBattleNetDownloadListener {
    fun onStatus(text: String)
    fun onCheck(doneBytes: Long, totalBytes: Long, files: Int, filesTotal: Int)
    fun onSizes(pendingBytes: Long, totalBytes: Long)
    fun onProgress(done: Long, total: Long, files: Int, filesTotal: Int)
    fun onLog(line: String)
    fun beforeReplace(): Boolean
    fun onComplete(success: Boolean, cancelled: Boolean, error: String, result: String)
}

/**
 * JVM-side facade over the Rust Battle.net TASC/CASC engine in `libgndownload.so`
 * (`store_dl::battlenet`), ported from DroidDeck's BattleNetNative. [install] blocks until the
 * native run ends, polls the caller's cancel flag meanwhile, and returns the install result.
 */
object NativeBattleNetDownload {
    private const val TAG = "GN_BNET_DL"
    private const val CANCEL_POLL_MS = 200L

    class Outcome(
        val success: Boolean,
        val cancelled: Boolean,
        val error: String,
        val result: JSONObject?,
    )

    @Volatile
    private var available: Boolean? = null

    fun isAvailable(): Boolean {
        available?.let { return it }
        val ok = try {
            GameDownloadNative.ensureLoaded()
            true
        } catch (t: Throwable) {
            Timber.tag(TAG).w("native Battle.net engine unavailable — ${t.javaClass.simpleName}: ${t.message}")
            false
        }
        available = ok
        return ok
    }

    fun call(op: String, request: JSONObject): JSONObject? {
        if (!isAvailable()) return null
        val text = try {
            nativeCall(op, request.toString())
        } catch (t: Throwable) {
            Timber.tag(TAG).w("$op: ${t.javaClass.simpleName}")
            null
        } ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    fun install(
        request: JSONObject,
        listener: NativeBattleNetDownloadListener,
        cancelled: AtomicBoolean,
    ): Outcome {
        if (!isAvailable()) return Outcome(false, false, "The Battle.net download engine is not available", null)
        val done = CountDownLatch(1)
        val holder = arrayOfNulls<Outcome>(1)
        val bridge = object : NativeBattleNetDownloadListener {
            override fun onStatus(text: String) = listener.onStatus(text)
            override fun onCheck(doneBytes: Long, totalBytes: Long, files: Int, filesTotal: Int) =
                listener.onCheck(doneBytes, totalBytes, files, filesTotal)
            override fun onSizes(pendingBytes: Long, totalBytes: Long) = listener.onSizes(pendingBytes, totalBytes)
            override fun onProgress(done: Long, total: Long, files: Int, filesTotal: Int) =
                listener.onProgress(done, total, files, filesTotal)
            override fun onLog(line: String) = listener.onLog(line)
            override fun beforeReplace(): Boolean = listener.beforeReplace()

            override fun onComplete(success: Boolean, cancelled: Boolean, error: String, result: String) {
                val parsed = result.takeIf { it.isNotEmpty() }?.let { runCatching { JSONObject(it) }.getOrNull() }
                holder[0] = Outcome(success, cancelled, error, parsed)
                listener.onComplete(success, cancelled, error, result)
                done.countDown()
            }
        }
        val handle = try {
            nativeInstall(request.toString(), bridge)
        } catch (t: Throwable) {
            return Outcome(false, false, "The Battle.net install could not start: ${t.javaClass.simpleName}", null)
        }
        if (handle == 0L) {
            return holder[0] ?: Outcome(false, false, "The Battle.net install could not start", null)
        }
        var cancelSent = false
        try {
            while (!done.await(CANCEL_POLL_MS, TimeUnit.MILLISECONDS)) {
                if (!cancelSent && cancelled.get()) {
                    nativeCancel(handle)
                    cancelSent = true
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            cancelled.set(true)
            if (!cancelSent) {
                nativeCancel(handle)
                cancelSent = true
            }
            runCatching { done.await(30, TimeUnit.SECONDS) }
        } finally {
            nativeRelease(handle)
        }
        return holder[0] ?: Outcome(false, cancelSent, "The Battle.net install ended without a result", null)
    }

    @JvmStatic
    private external fun nativeCall(op: String, request: String): String?

    @JvmStatic
    private external fun nativeInstall(request: String, listener: NativeBattleNetDownloadListener): Long

    @JvmStatic
    private external fun nativeCancel(handle: Long)

    @JvmStatic
    private external fun nativeRelease(handle: Long)
}
