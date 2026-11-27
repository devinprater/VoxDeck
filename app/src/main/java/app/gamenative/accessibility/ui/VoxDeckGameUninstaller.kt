package app.gamenative.accessibility.ui

import android.content.Context
import app.gamenative.PluviaApp
import app.gamenative.PrefManager
import app.gamenative.accessibility.agm.AudiogameInstaller
import app.gamenative.accessibility.agm.AudiogameRecipe
import app.gamenative.data.GameSource
import app.gamenative.data.LibraryItem
import app.gamenative.events.AndroidEvent
import app.gamenative.service.DownloadService
import app.gamenative.service.SteamService
import app.gamenative.service.amazon.AmazonService
import app.gamenative.service.epic.EpicService
import app.gamenative.service.gog.GOGService
import app.gamenative.service.store.StoreGames
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.CustomGameScanner
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Unified uninstaller for every game source in VoxDeck:
 * Audiogame Manager, Local/Custom folders, Steam, GOG, Epic, Amazon, EA, and Ubisoft.
 */
object VoxDeckGameUninstaller {

    /**
     * Returns true when VoxDeck owns the underlying game directory on disk (such as
     * Audiogame Manager installs or app-managed CustomGames) and will delete those files.
     */
    fun deletesGameFilesOnDisk(context: Context, item: LibraryItem): Boolean {
        if (item.gameSource != GameSource.CUSTOM_GAME) return true
        val folderPath = CustomGameScanner.getFolderPathFromAppId(item.appId) ?: return false
        return AudiogameInstaller.isAudiogameFolder(context, folderPath) ||
            CustomGameScanner.isManagedFolder(folderPath)
    }

    /**
     * Uninstalls any game shown in VoxDeck's library across all supported sources.
     */
    suspend fun uninstall(
        context: Context,
        item: LibraryItem,
    ): Result<String> = withContext(Dispatchers.IO) {
        val displayName = item.name.ifBlank { item.appId }
        try {
            when (item.gameSource) {
                GameSource.CUSTOM_GAME -> {
                    val folderPath = CustomGameScanner.getFolderPathFromAppId(item.appId)
                    withContext(Dispatchers.Main) {
                        ContainerUtils.deleteContainer(context, item.appId)
                    }
                    if (folderPath != null) {
                        val isManaged = AudiogameInstaller.isAudiogameFolder(context, folderPath) ||
                            CustomGameScanner.isManagedFolder(folderPath)
                        if (isManaged) {
                            val dir = File(folderPath)
                            dir.deleteRecursively()
                            File(context.cacheDir, "voxdeck-agm/${dir.name}").deleteRecursively()
                        }
                        val manualFolders = PrefManager.customGameManualFolders.toMutableSet()
                        manualFolders.remove(folderPath)
                        PrefManager.customGameManualFolders = manualFolders
                    }
                    CustomGameScanner.invalidateCache()
                    Result.success("Uninstalled $displayName")
                }

                GameSource.STEAM -> {
                    val gameId = item.gameId
                    val deleted = SteamService.deleteApp(gameId)
                    DownloadService.invalidateCache()
                    withContext(Dispatchers.Main) {
                        ContainerUtils.deleteContainer(context, item.appId)
                        if (deleted) {
                            PluviaApp.events.emit(
                                AndroidEvent.LibraryInstallStatusChanged(gameId, GameSource.STEAM),
                            )
                        }
                    }
                    if (deleted) {
                        Result.success("Uninstalled $displayName")
                    } else {
                        Result.failure(IllegalStateException("Steam could not uninstall $displayName"))
                    }
                }

                GameSource.GOG -> {
                    val result = GOGService.deleteGame(context, item)
                    DownloadService.invalidateCache()
                    if (result.isSuccess) {
                        Result.success("Uninstalled $displayName")
                    } else {
                        Result.failure(
                            result.exceptionOrNull()
                                ?: IllegalStateException("GOG could not uninstall $displayName"),
                        )
                    }
                }

                GameSource.EPIC -> {
                    val result = EpicService.deleteGame(context, item.gameId)
                    DownloadService.invalidateCache()
                    if (result.isSuccess) {
                        withContext(Dispatchers.Main) {
                            PluviaApp.events.emit(
                                AndroidEvent.LibraryInstallStatusChanged(item.gameId, GameSource.EPIC),
                            )
                        }
                        Result.success("Uninstalled $displayName")
                    } else {
                        Result.failure(
                            result.exceptionOrNull()
                                ?: IllegalStateException("Epic Games could not uninstall $displayName"),
                        )
                    }
                }

                GameSource.AMAZON -> {
                    val productId = runCatching {
                        AmazonService.getAmazonGameByAppId(item.gameId)?.productId
                    }.getOrNull() ?: GameSource.idPart(item.appId)
                    val result = AmazonService.deleteGame(context, productId)
                    DownloadService.invalidateCache()
                    if (result.isSuccess) {
                        withContext(Dispatchers.Main) {
                            PluviaApp.events.emitJava(
                                AndroidEvent.LibraryInstallStatusChanged(item.gameId, GameSource.AMAZON),
                            )
                        }
                        Result.success("Uninstalled $displayName")
                    } else {
                        Result.failure(
                            result.exceptionOrNull()
                                ?: IllegalStateException("Amazon Games could not uninstall $displayName"),
                        )
                    }
                }

                GameSource.EA, GameSource.UBISOFT -> {
                    val result = StoreGames.uninstall(context, item.gameId)
                    DownloadService.invalidateCache()
                    withContext(Dispatchers.Main) {
                        ContainerUtils.deleteContainer(context, item.appId)
                    }
                    if (result.isSuccess) {
                        Result.success("Uninstalled $displayName")
                    } else {
                        Result.failure(
                            result.exceptionOrNull()
                                ?: IllegalStateException("Could not uninstall $displayName"),
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckUninstall] Failed to uninstall %s (%s)", displayName, item.appId)
            Result.failure(e)
        }
    }

    /**
     * Uninstalls an Audiogame Manager title directly from the Audiogame Manager tab:
     * deletes its Wine container, removes its files and download cache, and unregisters
     * its folder from My Library.
     */
    suspend fun uninstallAudiogame(
        context: Context,
        recipe: AudiogameRecipe,
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val installDir = AudiogameInstaller.gameInstallDir(context, recipe)
            val candidateDirs = buildList {
                add(installDir)
                context.getExternalFilesDir(null)?.let { ext ->
                    add(File(ext, "VoxDeck/Audiogames/${recipe.id}"))
                }
            }

            val manualFolders = PrefManager.customGameManualFolders.toMutableSet()
            var manualChanged = false

            for (dir in candidateDirs) {
                val path = dir.absolutePath
                val appId = runCatching {
                    CustomGameScanner.createLibraryItemFromFolder(path)?.appId
                }.getOrNull()
                if (appId != null) {
                    withContext(Dispatchers.Main) {
                        ContainerUtils.deleteContainer(context, appId)
                    }
                }
                if (dir.exists()) {
                    dir.deleteRecursively()
                }
                if (manualFolders.remove(path)) {
                    manualChanged = true
                }
            }

            File(context.cacheDir, "voxdeck-agm/${recipe.id}").deleteRecursively()

            if (manualChanged) {
                PrefManager.customGameManualFolders = manualFolders
            }
            CustomGameScanner.invalidateCache()
            Result.success("Uninstalled ${recipe.name}")
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckUninstall] Failed to uninstall audiogame %s", recipe.name)
            Result.failure(e)
        }
    }
}
