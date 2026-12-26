package app.gamenative.service.battlenet

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateMapOf
import app.gamenative.PrefManager
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import app.gamenative.service.download.NativeBattleNetDownload
import app.gamenative.service.download.NativeBattleNetDownloadListener
import app.gamenative.utils.CustomGameScanner
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/** Live state of one Battle.net download, shown by the store screen. */
data class BattleNetJob(
    val uid: String,
    val title: String,
    val status: String = "",
    val doneBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val files: Int = 0,
    val filesTotal: Int = 0,
    val running: Boolean = true,
    val error: String = "",
)

object BattleNetStoreState {
    /** One entry per running or finished download, keyed by title uid. */
    val jobs = mutableStateMapOf<String, BattleNetJob>()

    private val listeners = CopyOnWriteArraySet<(Map<String, BattleNetJob>) -> Unit>()

    internal fun addListener(listener: (Map<String, BattleNetJob>) -> Unit) {
        listeners.add(listener)
    }

    internal fun removeListener(listener: (Map<String, BattleNetJob>) -> Unit) {
        listeners.remove(listener)
    }

    internal fun snapshot(): Map<String, BattleNetJob> = jobs.toMap()

    internal fun notifyChanged() {
        val snapshot = jobs.toMap()
        listeners.forEach { listener -> runCatching { listener(snapshot) } }
    }
}

/**
 * Installs and updates Battle.net games with the native TASC/CASC engine in `libgndownload.so`,
 * ported from DroidDeck's BattleNetDownload/BattleNetInstall. Each game is written into its own
 * folder under `filesDir/VoxDeck/Battle.net/<title>` and added to My Library as a custom game
 * folder, so VoxDeck builds its container and launches it like any other game.
 */
object BattleNetInstall {
    private const val TAG = "BattleNetInstall"
    const val RECORD_FILE = ".voxdeck-battlenet.json"
    private const val BUILD_INFO = ".build.info"

    /** How many full runs (each resuming from the files already on disk) one install may make. */
    internal const val MAX_ATTEMPTS = 20
    private const val RETRY_BASE_MS = 5_000L
    private const val RETRY_MAX_MS = 60_000L

    /** Failures retrying cannot fix: the install stops at once with the message. */
    private val PERMANENT_FAILURES = listOf(
        "Not enough free space",
        "no Windows version",
        "not offered by this build",
        "names no product",
        "names no folder",
        "download engine is not available",
        "no game program",
        "unsafe path",
        "is larger than a storage archive",
        "The game data folder holds archives",
        "The game data an update was adding to is gone",
        "The game data journal",
        "The game data is shorter than its journal",
    )

    /** Network drops and server errors recover on their own; real faults do not. */
    internal fun isRetryable(error: String): Boolean =
        PERMANENT_FAILURES.none { error.contains(it, ignoreCase = true) }

    /** Wait after [failedAttempt] failed runs: 5, 10, 20, 40, then 60 seconds. */
    internal fun retryDelayMs(failedAttempt: Int): Long {
        val shift = (failedAttempt - 1).coerceIn(0, 4)
        return (RETRY_BASE_MS shl shift).coerceAtMost(RETRY_MAX_MS)
    }

    internal val LOCALES = listOf(
        "enUS", "enGB", "esMX", "esES", "ptBR", "ptPT", "frFR", "deDE", "itIT", "ruRU", "jaJP", "koKR", "plPL", "trTR",
        "zhTW", "zhCN", "thTH", "arSA",
    )

    private val main = Handler(Looper.getMainLooper())
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()

    internal fun locale(locale: Locale): String {
        val language = locale.language.lowercase(Locale.ROOT)
        if (language == "zh") {
            val traditional = locale.script.equals("Hant", true) || locale.country.uppercase(Locale.ROOT) in setOf("TW", "HK", "MO")
            return if (traditional) "zhTW" else "zhCN"
        }
        val exact = language + locale.country.uppercase(Locale.ROOT)
        return LOCALES.firstOrNull { it == exact } ?: LOCALES.firstOrNull { it.startsWith(language) } ?: "enUS"
    }

    internal fun country(locale: Locale): Pair<String, String> {
        val two = locale.country.uppercase(Locale.ROOT)
        val three = runCatching { locale.isO3Country.uppercase(Locale.ROOT) }.getOrDefault("")
        return if (two.matches(Regex("[A-Z]{2}")) && three.matches(Regex("[A-Z]{3}"))) three to two else "USA" to "US"
    }

    fun localeTag(context: Context): String = locale(Locale.getDefault())

    fun installRoot(context: Context): File = File(context.applicationContext.filesDir, "VoxDeck/Battle.net")

    fun gameDir(context: Context, title: BattleNetTitle): File = File(installRoot(context), title.name)

    fun recordFile(dir: File): File = File(dir, RECORD_FILE)

    data class Record(
        val uid: String,
        val name: String,
        val code: String,
        val product: String,
        val region: String,
        val locale: String,
        val version: String,
        val buildConfig: String,
        val exe: String,
        val workdir: String,
        val args: List<String>,
        val installedAt: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("uid", uid).put("name", name).put("code", code).put("product", product)
            .put("region", region).put("locale", locale).put("version", version).put("buildConfig", buildConfig)
            .put("exe", exe).put("workdir", workdir).put("args", JSONArray(args)).put("installedAt", installedAt)

        companion object {
            fun fromJson(json: JSONObject): Record? {
                val uid = json.optString("uid")
                val exe = json.optString("exe")
                if (uid.isEmpty() || exe.isEmpty()) return null
                val args = json.optJSONArray("args")
                return Record(
                    uid = uid,
                    name = json.optString("name").ifEmpty { BattleNetTitles.title(uid)?.name ?: uid },
                    code = json.optString("code").ifEmpty { BattleNetTitles.title(uid)?.code.orEmpty() },
                    product = json.optString("product").ifEmpty { BattleNetTitles.title(uid)?.product.orEmpty() },
                    region = json.optString("region").ifEmpty { "us" },
                    locale = json.optString("locale").ifEmpty { "enUS" },
                    version = json.optString("version"),
                    buildConfig = json.optString("buildConfig"),
                    exe = exe,
                    workdir = json.optString("workdir"),
                    args = (0 until (args?.length() ?: 0)).mapNotNull { args?.optString(it)?.takeIf { a -> a.isNotEmpty() } },
                    installedAt = json.optLong("installedAt"),
                )
            }
        }
    }

    fun readRecord(dir: File): Record? {
        val file = recordFile(dir)
        if (!file.isFile) return null
        return runCatching { Record.fromJson(JSONObject(file.readText())) }.getOrNull()
    }

    private fun writeRecord(dir: File, record: Record) {
        dir.mkdirs()
        val tmp = File(dir, "$RECORD_FILE.tmp")
        tmp.writeText(record.toJson().toString(2))
        if (!tmp.renameTo(recordFile(dir))) {
            tmp.delete()
            recordFile(dir).writeText(record.toJson().toString(2))
        }
    }

    /** Installed Battle.net games: their record and folder. */
    fun installedGames(context: Context): List<Pair<Record, File>> {
        val root = installRoot(context)
        if (!root.isDirectory) return emptyList()
        return root.listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { dir ->
            readRecord(dir)?.let { it to dir }
        }.sortedBy { it.first.name }
    }

    fun installed(context: Context, uid: String): Pair<Record, File>? =
        installedGames(context).firstOrNull { it.first.uid == uid }

    fun registerFolder(context: Context, dir: File) {
        val path = dir.absolutePath
        val folders = PrefManager.customGameManualFolders.toMutableSet()
        if (folders.add(path)) PrefManager.customGameManualFolders = folders
        CustomGameScanner.invalidateCache()
    }

    fun unregisterFolder(context: Context, dir: File) {
        val folders = PrefManager.customGameManualFolders.toMutableSet()
        if (folders.remove(dir.absolutePath)) PrefManager.customGameManualFolders = folders
        CustomGameScanner.invalidateCache()
    }

    /** Deletes an installed game's files and removes it from My Library. */
    fun uninstall(context: Context, dir: File): Boolean {
        val app = context.applicationContext
        val ok = runCatching { dir.deleteRecursively() }.getOrDefault(false)
        unregisterFolder(app, dir)
        runCatching { app.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("battlenet-") }.forEach { it.deleteRecursively() } }
        return ok
    }

    private class Launch(val exe: String, val workdir: String, val args: List<String>)

    private fun launchOf(title: BattleNetTitle, layout: JSONObject): Launch {
        val subfolder = layout.optString("subfolder").trim('/')
        val exe = layout.optString("exe").replace('\\', '/').trimStart('/')
        val args = ArrayList<String>()
        layout.optString("sso").takeIf { it.isNotEmpty() }?.let(args::add)
        if (title.code.startsWith("WoW")) args.add("-launcherlogin")
        val own = layout.optJSONArray("args") ?: JSONArray()
        for (i in 0 until own.length()) own.optString(i).takeIf { it.isNotEmpty() && it !in args }?.let(args::add)
        if (title.product == "wow_anniversary") args.add("-initialgamemode=bccfresh")
        args.add("-uid")
        args.add(if (title.product == "wowf") "wowf" else title.uid)
        val rel = if (subfolder.isEmpty()) exe else "$subfolder/$exe"
        return Launch(rel, subfolder, args)
    }

    internal fun argsText(args: List<String>): String = args.joinToString(" ") { arg ->
        if (arg.any { it.isWhitespace() || it == '"' }) "\"" + arg.replace("\"", "\\\"") + "\"" else arg
    }

    private fun setJob(uid: String, transform: (BattleNetJob?) -> BattleNetJob?) {
        main.post {
            val current = BattleNetStoreState.jobs[uid]
            val next = transform(current)
            if (next == null) BattleNetStoreState.jobs.remove(uid) else BattleNetStoreState.jobs[uid] = next
            BattleNetStoreState.notifyChanged()
        }
    }

    /**
     * Starts installing or updating [title]. The work runs in an app-owned thread kept alive by
     * [BattleNetInstallService], so leaving the screen or backgrounding the app does not stop it.
     * A failed run retries with backoff and resumes from the files already downloaded; it gives
     * up only on a real fault or after [MAX_ATTEMPTS] failed runs. Speaks start and completion
     * lines through [VoxDeckSpeechRouter]. [onFinished] runs on the main thread with success and
     * a short message.
     */
    fun start(
        context: Context,
        title: BattleNetTitle,
        onFinished: ((Boolean, String) -> Unit)? = null,
    ): Boolean {
        val app = context.applicationContext
        val product = title.product ?: run {
            VoxDeckSpeechRouter.announce("${title.name} cannot be installed because its product code is unknown.")
            return false
        }
        if (BattleNetStoreState.jobs[title.uid]?.running == true) return false
        val cancel = AtomicBoolean(false)
        cancelFlags[title.uid] = cancel
        setJob(title.uid) { BattleNetJob(uid = title.uid, title = title.name, status = "Starting") }
        VoxDeckSpeechRouter.announce("Installing ${title.name} from Battle.net.")
        // Keep the process and its sockets alive while the user is elsewhere or the screen is off.
        BattleNetInstallService.start(app)
        Thread({
            var message = ""
            var attempts = 0
            try {
                while (true) {
                    attempts++
                    val outcome = runCatching { work(app, title, product, cancel) }.getOrElse { e ->
                        Timber.tag(TAG).w(e, "install of %s failed", title.uid)
                        "FAILED:${e.message ?: e.javaClass.simpleName}"
                    }
                    if (outcome == CANCELLED || cancel.get()) {
                        message = CANCELLED
                        break
                    }
                    if (!outcome.startsWith("FAILED:")) {
                        message = outcome
                        break
                    }
                    val error = outcome.removePrefix("FAILED:")
                    if (attempts >= MAX_ATTEMPTS || !isRetryable(error)) {
                        message = "FAILED:" + if (attempts > 1) "$error (gave up after $attempts attempts)" else error
                        break
                    }
                    val waitMs = retryDelayMs(attempts)
                    setJob(title.uid) { job ->
                        (job ?: BattleNetJob(title.uid, title.name)).copy(
                            running = true,
                            error = error,
                            status = "Network problem. Retrying in ${waitMs / 1000} seconds (attempt ${attempts + 1} of $MAX_ATTEMPTS)",
                        )
                    }
                    if (waitForRetry(waitMs, cancel)) {
                        message = CANCELLED
                        break
                    }
                }
            } finally {
                cancelFlags.remove(title.uid)
            }
            if (message == CANCELLED) {
                setJob(title.uid) { (it ?: BattleNetJob(title.uid, title.name)).copy(running = false, status = "Cancelled") }
                VoxDeckSpeechRouter.announce("${title.name} install cancelled.")
                main.post { onFinished?.invoke(false, "Cancelled") }
            } else if (message.startsWith("FAILED:")) {
                val error = message.removePrefix("FAILED:")
                setJob(title.uid) { (it ?: BattleNetJob(title.uid, title.name)).copy(running = false, error = error, status = "Failed") }
                VoxDeckSpeechRouter.announce("Install of ${title.name} failed. $error")
                main.post { onFinished?.invoke(false, error) }
            } else {
                setJob(title.uid) { (it ?: BattleNetJob(title.uid, title.name)).copy(running = false, error = "", status = message) }
                VoxDeckSpeechRouter.announce("${title.name} is installed and added to My Library.")
                main.post { onFinished?.invoke(true, message) }
            }
        }, "battlenet-install-${title.uid}").start()
        return true
    }

    /** Sleeps [delayMs] in short steps so a cancel stops the wait quickly. */
    private fun waitForRetry(delayMs: Long, cancel: AtomicBoolean): Boolean {
        val until = System.currentTimeMillis() + delayMs
        while (true) {
            if (cancel.get()) return true
            val left = until - System.currentTimeMillis()
            if (left <= 0) return cancel.get()
            try {
                Thread.sleep(minOf(250L, left))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return true
            }
        }
    }

    fun cancel(uid: String) {
        cancelFlags[uid]?.set(true)
    }

    private fun work(app: Context, title: BattleNetTitle, product: String, cancel: AtomicBoolean): String {
        if (!NativeBattleNetDownload.isAvailable()) return "FAILED:The Battle.net download engine is not available."
        val folder = gameDir(app, title)
        val previous = readRecord(folder)
        val region = previous?.region?.takeIf { it in setOf("us", "eu", "kr", "cn") }
            ?: BattleNetAuth.account(app)?.region
            ?: BattleNetAuth.defaultRegion()
        val locale = previous?.locale?.takeIf { it.isNotEmpty() } ?: localeTag(app)
        if (cancel.get()) return CANCELLED
        folder.mkdirs()
        val request = JSONObject()
            .put("product", product)
            .put("uid", title.uid)
            .put("region", region)
            .put("locale", locale)
            .put("keepLocale", previous != null)
            .put("gameDir", folder.absolutePath)
            .put("maxWorkers", 16)
            .put("processWorkers", 2)
            .put("caBundle", "")
            .put("arm64", false)
        Timber.tag(TAG).i("installing %s product=%s region=%s locale=%s keepLocale=%s", title.name, product, region, locale, previous != null)
        val listener = object : NativeBattleNetDownloadListener {
            override fun onStatus(text: String) {
                setJob(title.uid) { (it ?: BattleNetJob(title.uid, title.name)).copy(status = text) }
            }

            override fun onCheck(doneBytes: Long, totalBytes: Long, files: Int, filesTotal: Int) {
                setJob(title.uid) {
                    (it ?: BattleNetJob(title.uid, title.name)).copy(
                        status = if (filesTotal > 0) "Checking files ($files/$filesTotal)" else "Checking files",
                        doneBytes = doneBytes, totalBytes = if (totalBytes > 0) totalBytes else it?.totalBytes ?: 0L,
                        files = files, filesTotal = filesTotal,
                    )
                }
            }

            override fun onSizes(pendingBytes: Long, totalBytes: Long) {
                setJob(title.uid) { (it ?: BattleNetJob(title.uid, title.name)).copy(totalBytes = totalBytes) }
            }

            override fun onProgress(done: Long, total: Long, files: Int, filesTotal: Int) {
                setJob(title.uid) {
                    (it ?: BattleNetJob(title.uid, title.name)).copy(
                        status = if (filesTotal > 0) "Downloading ($files/$filesTotal files)" else "Downloading",
                        doneBytes = done, totalBytes = total, files = files, filesTotal = filesTotal,
                    )
                }
            }

            override fun onLog(line: String) {
                Timber.tag(TAG).d("%s", line)
            }

            override fun beforeReplace(): Boolean = true

            override fun onComplete(success: Boolean, cancelled: Boolean, error: String, result: String) = Unit
        }
        val outcome = NativeBattleNetDownload.install(request, listener, cancel)
        if (outcome.cancelled || cancel.get()) return CANCELLED
        if (!outcome.success) return "FAILED:${outcome.error.ifEmpty { "unknown error" }}"
        val result = outcome.result ?: JSONObject()
        val layout = result.optJSONObject("layout") ?: JSONObject()
        val launch = launchOf(title, layout)
        if (launch.exe.isEmpty()) return "FAILED:Blizzard's build lists no game program."
        val version = result.optString("version")
        val record = Record(
            uid = title.uid,
            name = title.name,
            code = title.code,
            product = product,
            region = region,
            locale = result.optString("locale").ifEmpty { locale },
            version = version,
            buildConfig = result.optString("buildConfig"),
            exe = launch.exe,
            workdir = launch.workdir,
            args = launch.args,
            installedAt = previous?.installedAt?.takeIf { it > 0 } ?: System.currentTimeMillis(),
        )
        writeRecord(folder, record)
        registerFolder(app, folder)
        Timber.tag(TAG).i("%s %s installed into %s", title.name, version, folder.absolutePath)
        return "Installed ${title.name} ${version}".trim()
    }

    private const val CANCELLED = "CANCELLED"
}
