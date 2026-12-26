package app.gamenative.accessibility.mods

import android.content.Context
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import app.gamenative.data.LibraryItem
import app.gamenative.service.AccessibilityModInstallService
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/** Process-wide state of the accessibility mod install that may be running. */
sealed interface ModInstallState {
    data object Idle : ModInstallState

    data class Running(
        val recipeId: String,
        val modName: String,
        val gameName: String,
        val status: String,
    ) : ModInstallState

    data class Succeeded(
        val recipeId: String,
        val modName: String,
        val gameName: String,
        val versionTag: String,
        val message: String,
    ) : ModInstallState

    data class Failed(
        val recipeId: String,
        val modName: String,
        val gameName: String,
        val message: String,
    ) : ModInstallState
}

/**
 * Runs accessibility mod installs — including the Hearthstone Access patch download — outside
 * any screen's lifecycle, the same way [app.gamenative.accessibility.agm.AudiogameInstallController]
 * does for audiogame installs.
 *
 * Before this controller, the Mods tab launched [AccessibilityModInstaller.installRecipe] in its
 * own `rememberCoroutineScope()`. That scope is cancelled as soon as the tab leaves composition
 * (switching tabs, or backing out of the app), and with no foreground service Android freezes
 * the backgrounded process and drops the download socket. Now the work lives here in a
 * process-level scope and [AccessibilityModInstallService] keeps the process in the foreground
 * until the install finishes, fails, or is given up.
 */
object AccessibilityModInstallController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<ModInstallState>(ModInstallState.Idle)
    val state: StateFlow<ModInstallState> = _state.asStateFlow()

    /** Test seam: how an install actually runs. */
    internal var installRunner: suspend (
        context: Context,
        recipe: AccessibilityModRecipe,
        libraryItem: LibraryItem,
        gameDir: File,
        onProgress: (String) -> Unit,
    ) -> Result<InstalledModRecord> = { context, recipe, item, dir, onProgress ->
        AccessibilityModInstaller.installRecipe(context, recipe, item, dir, onProgress)
    }

    /** Test seam: how the install foreground service is started. */
    internal var serviceStarter: (Context) -> Unit = { context ->
        AccessibilityModInstallService.start(context)
    }

    /** Test seam: speech announcements (progress and outcomes). */
    internal var announcer: (String) -> Unit = { text ->
        VoxDeckSpeechRouter.announce(text)
    }

    /**
     * Starts installing [recipe] for [libraryItem] into [gameDir]. Only one mod install runs at a
     * time, like the tabs have always allowed. Returns false when another install is running.
     */
    fun start(
        context: Context,
        recipe: AccessibilityModRecipe,
        libraryItem: LibraryItem,
        gameDir: File,
    ): Boolean {
        synchronized(this) {
            if (_state.value is ModInstallState.Running) {
                Timber.i(
                    "[VoxDeckMods] Ignoring install request for %s; another mod install is already running",
                    recipe.id,
                )
                return false
            }
            _state.value = ModInstallState.Running(
                recipeId = recipe.id,
                modName = recipe.modName,
                gameName = recipe.gameName,
                status = "Installing ${recipe.modName} for ${recipe.gameName}...",
            )
        }
        val appContext = context.applicationContext
        announcer("Installing ${recipe.modName} for ${recipe.gameName}.")
        runCatching { serviceStarter(appContext) }
            .onFailure { Timber.w(it, "[VoxDeckMods] Could not start the mod install foreground service") }
        scope.launch {
            val result = runCatching {
                installRunner(appContext, recipe, libraryItem, gameDir) { progress ->
                    _state.value = ModInstallState.Running(
                        recipeId = recipe.id,
                        modName = recipe.modName,
                        gameName = recipe.gameName,
                        status = progress,
                    )
                    announcer(progress)
                }
            }.getOrElse { Result.failure(it) }
            result.onSuccess { record ->
                val message = "Installed ${record.modName} ${record.versionTag} for ${recipe.gameName}."
                _state.value = ModInstallState.Succeeded(
                    recipeId = recipe.id,
                    modName = record.modName,
                    gameName = recipe.gameName,
                    versionTag = record.versionTag,
                    message = message,
                )
                announcer(message)
            }.onFailure { err ->
                val reason = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                val message = "Mod install failed: $reason"
                Timber.e(err, "[VoxDeckMods] Install failed for %s", recipe.modName)
                _state.value = ModInstallState.Failed(
                    recipeId = recipe.id,
                    modName = recipe.modName,
                    gameName = recipe.gameName,
                    message = message,
                )
                announcer(message)
            }
        }
        return true
    }

    /**
     * Clears a [ModInstallState.Succeeded] state once the owning tab has consumed it (refreshed
     * its list). Failed states stay readable on the card until the next install attempt.
     */
    fun acknowledgeSuccess(recipeId: String) {
        synchronized(this) {
            val current = _state.value
            if (current is ModInstallState.Succeeded && current.recipeId == recipeId) {
                _state.value = ModInstallState.Idle
            }
        }
    }

    internal fun resetForTest() {
        synchronized(this) { _state.value = ModInstallState.Idle }
    }
}
