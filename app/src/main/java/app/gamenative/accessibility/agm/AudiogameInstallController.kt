package app.gamenative.accessibility.agm

import android.content.Context
import app.gamenative.PrefManager
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import app.gamenative.service.AudiogameInstallService
import app.gamenative.utils.CustomGameScanner
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/** Identifies one installable game within one of the audiogame collections. */
data class GameInstallKey(
    val collectionDirName: String,
    val recipeId: String,
)

/**
 * Process-wide state of the audiogame install that may be running.
 *
 * The state is owned by [AudiogameInstallController], never by a screen: it
 * stays truthful while the user switches tabs or leaves the app entirely,
 * and a failure stays attached to its game until the next install attempt,
 * instead of the card silently reverting to "Install" (the pre-fix behavior
 * when a backgrounded install died — the failure message lived in tab-local
 * state and vanished with it).
 */
sealed interface GameInstallState {
    val key: GameInstallKey?

    data object Idle : GameInstallState {
        override val key: GameInstallKey? = null
    }

    data class Running(
        override val key: GameInstallKey,
        val gameName: String,
        val status: String,
    ) : GameInstallState

    data class Succeeded(
        override val key: GameInstallKey,
        val gameName: String,
        val installedPath: String,
    ) : GameInstallState

    data class Failed(
        override val key: GameInstallKey,
        val gameName: String,
        val message: String,
    ) : GameInstallState
}

/**
 * Runs Audiogame Manager and JVPA installs outside any screen's lifecycle.
 *
 * Before this controller existed, each catalog tab launched
 * [AudiogameInstaller.install] in its own `rememberCoroutineScope()`. That
 * scope is cancelled the moment the tab leaves composition — switching tabs
 * or backing out of the JVPA submenu killed the install coroutine — and when
 * the app itself was backgrounded, Android tore down the download socket of
 * the (now unprotected) process: on a real phone, a 225 MB RetroArch
 * download died with "Software caused connection abort" seconds after the
 * user switched away to answer a message, and the card silently reverted to
 * "Install" (Galaxy S25+, 2026-12-07).
 *
 * Now the work lives here, in a process-level scope, and
 * [AudiogameInstallService] runs as a dataSync foreground service for the
 * duration so the OS keeps the process and its network alive while the user
 * is elsewhere. The tabs only start installs and observe [state].
 */
object AudiogameInstallController {

    const val AGM_COLLECTION_DIR_NAME = "Audiogames"
    const val AGM_CACHE_DIR_NAME = "voxdeck-agm"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<GameInstallState>(GameInstallState.Idle)
    val state: StateFlow<GameInstallState> = _state.asStateFlow()

    /** Test seam: how an install actually runs. Defaults to the real engine. */
    internal var installRunner: suspend (
        context: Context,
        recipe: AudiogameRecipe,
        collectionDirName: String,
        cacheDirName: String,
        onProgress: (String) -> Unit,
    ) -> Result<File> = { context, recipe, collectionDirName, cacheDirName, onProgress ->
        AudiogameInstaller.install(
            context = context,
            recipe = recipe,
            collectionDirName = collectionDirName,
            cacheDirName = cacheDirName,
            onProgress = onProgress,
        )
    }

    /** Test seam: how the install foreground service is started. */
    internal var serviceStarter: (Context) -> Unit = { context ->
        AudiogameInstallService.start(context)
    }

    /** Test seam: speech announcements (progress and outcomes). */
    internal var announcer: (String) -> Unit = { text ->
        VoxDeckSpeechRouter.announce(text)
    }

    /** Test seam: durable library registration of a finished install. */
    internal var installedFolderRegistrar: (File) -> Unit = { dir ->
        registerInstalledFolder(dir)
    }

    /**
     * Starts installing [recipe] unless an install is already running — the
     * catalogs have always allowed only one install at a time (every card's
     * button disables while one runs), so extra requests are ignored.
     */
    fun startInstall(
        context: Context,
        recipe: AudiogameRecipe,
        collectionDirName: String = AGM_COLLECTION_DIR_NAME,
        cacheDirName: String = AGM_CACHE_DIR_NAME,
    ) {
        val key = GameInstallKey(collectionDirName, recipe.id)
        synchronized(this) {
            if (_state.value is GameInstallState.Running) {
                Timber.i(
                    "[VoxDeckAGM] Ignoring install request for %s; another install is already running",
                    recipe.id,
                )
                return
            }
            _state.value = GameInstallState.Running(
                key,
                recipe.name,
                "Starting installation of ${recipe.name}",
            )
        }
        val appContext = context.applicationContext
        announcer("Starting installation of ${recipe.name}")
        runCatching { serviceStarter(appContext) }
            .onFailure { Timber.w(it, "[VoxDeckAGM] Could not start the install foreground service") }
        scope.launch {
            val result = installRunner(appContext, recipe, collectionDirName, cacheDirName) { progress ->
                _state.value = GameInstallState.Running(key, recipe.name, progress)
                announcer(progress)
            }
            result.onSuccess { dir ->
                // Register the folder durably right here, not when a tab
                // happens to observe the success: the game must land in
                // My Library even if the user never returns to the tab.
                // Mirrors the durable half of LibraryViewModel.addCustomGameFolder
                // (and JvpaInstaller.uninstall's direct PrefManager edits).
                runCatching { installedFolderRegistrar(dir) }
                    .onFailure { Timber.w(it, "[VoxDeckAGM] Could not register installed folder %s", dir) }
                _state.value = GameInstallState.Succeeded(key, recipe.name, dir.absolutePath)
                announcer("${recipe.name} installed and added to My Library.")
            }.onFailure { err ->
                val message = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                Timber.e(err, "[VoxDeckAGM] Install failed for %s", recipe.name)
                _state.value = GameInstallState.Failed(key, recipe.name, message)
                announcer("Failed to install ${recipe.name}: $message")
            }
        }
    }

    /**
     * Clears a [GameInstallState.Succeeded] state once the owning tab has
     * consumed it (fired its library callback, refreshed its list). Failed
     * states are deliberately NOT cleared here: they stay readable on the
     * game's card until the next install attempt replaces them.
     */
    fun acknowledgeSuccess(key: GameInstallKey) {
        synchronized(this) {
            val current = _state.value
            if (current is GameInstallState.Succeeded && current.key == key) {
                _state.value = GameInstallState.Idle
            }
        }
    }

    private fun registerInstalledFolder(dir: File) {
        val path = dir.absolutePath
        val folders = PrefManager.customGameManualFolders.toMutableSet()
        if (folders.add(path)) {
            PrefManager.customGameManualFolders = folders
        }
        CustomGameScanner.invalidateCache()
    }

    private val PERCENT_PATTERN = Regex("""(\d{1,3}) percent""")

    /**
     * Extracts the milestone percent from an installer status string
     * ("Downloading X, 25 percent"), or null when the status carries none
     * (downloads between milestones, extraction, staging).
     */
    internal fun parseProgressPercent(status: String): Int? =
        PERCENT_PATTERN.find(status)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100)

    internal fun resetForTest() {
        synchronized(this) { _state.value = GameInstallState.Idle }
    }
}
