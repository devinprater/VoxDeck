package app.gamenative.accessibility.mods

import android.content.Context
import app.gamenative.accessibility.agm.AudiogameInstaller
import app.gamenative.accessibility.hearthstone.HearthstoneAccess
import app.gamenative.data.GameSource
import app.gamenative.data.LibraryItem
import app.gamenative.service.SteamService
import app.gamenative.service.amazon.AmazonService
import app.gamenative.service.epic.EpicService
import app.gamenative.service.gog.GOGService
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.CustomGameScanner
import com.winlator.xenvironment.ImageFs
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

data class GitHubReleaseAsset(
    val tagName: String,
    val assetName: String,
    val downloadUrl: String,
    val sizeBytes: Long,
)

data class InstalledModRecord(
    val recipeId: String,
    val modName: String,
    val versionTag: String,
    val installedAtMs: Long,
    val relativePaths: List<String>,
    /** Files that existed before a patch overwrote them; their originals sit in the backup folder. */
    val backupPaths: List<String> = emptyList(),
    /** Files under the container's Wine prefix, tracked relative to the prefix root. */
    val prefixPaths: List<String> = emptyList(),
)

/**
 * Reusable GitHub Releases mod loader & accessibility mod installer supporting:
 * MelonLoader, BepInEx, Reloaded-II, SMAPI, ModTheSpire, and Lovely Injector.
 *
 * Automatically patches any bundled Tolk/NVDA DLLs with VoxDeck's architecture-matching
 * bridge DLLs, updates container WINEDLLOVERRIDES, and tracks installed files for clean uninstall.
 */
object AccessibilityModInstaller {

    private const val MANIFEST_FILE = ".voxdeck_mods.json"
    private const val BALATRO_BLINDFOLD_RECIPE_ID = "balatro-blindfold"
    internal const val BLINDFOLD_SETTINGS_PATH = "AppData/Roaming/Balatro/blindfold_settings.lua"
    internal const val BLINDFOLD_SETTINGS_SEED = "return {[\"speech.voice\"]=\"ebded7ecdc910de6\"}"

    /**
     * Resolves the game's installed directory on disk across Steam, GOG, Epic, Amazon, and Local games.
     */
    fun resolveGameInstallDir(item: LibraryItem): File? {
        val path = when (item.gameSource) {
            GameSource.STEAM -> runCatching { SteamService.getAppDirPath(item.gameId) }.getOrNull()
            GameSource.GOG -> runCatching { GOGService.getInstallPath(item.appId) }.getOrNull()
            GameSource.EPIC -> runCatching { EpicService.getInstallPath(item.gameId) }.getOrNull()
            GameSource.AMAZON -> runCatching { AmazonService.getInstallPathByAppId(item.gameId) }.getOrNull()
            GameSource.CUSTOM_GAME -> CustomGameScanner.getFolderPathFromAppId(item.appId)
            GameSource.EA, GameSource.UBISOFT -> null
        } ?: return null
        val dir = File(path)
        return if (dir.isDirectory) dir else null
    }

    /**
     * Finds the owned/installed LibraryItem matching a recipe (by Steam AppID first, then normalized title).
     */
    fun findMatchingLibraryItem(
        recipe: AccessibilityModRecipe,
        libraryItems: List<LibraryItem>,
    ): LibraryItem? {
        if (recipe.steamAppId > 0) {
            val steamMatch = libraryItems.firstOrNull {
                it.gameSource == GameSource.STEAM && it.gameId == recipe.steamAppId
            }
            if (steamMatch != null) return steamMatch
        }
        val normRecipe = BlindAccessibleCatalog.normalizeTitle(recipe.gameName)
        return libraryItems.firstOrNull {
            BlindAccessibleCatalog.normalizeTitle(it.name) == normRecipe
        }
    }

    fun getInstalledRecord(gameDir: File, recipeId: String): InstalledModRecord? =
        readManifest(gameDir)[recipeId]

    /**
     * Checks GitHub Releases for the latest available tag of [recipe.modRepo].
     */
    suspend fun checkLatestRelease(recipe: AccessibilityModRecipe): Result<GitHubReleaseAsset> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (recipe.loader == ModLoaderType.PATCH) {
                    val release = runCatching { HearthstoneAccess.fetchStable() }.getOrNull()
                    GitHubReleaseAsset(
                        tagName = release?.let { "${it.version}-${it.accessibilityVersion}" } ?: "latest",
                        assetName = "pre_patch.zip",
                        downloadUrl = recipe.directUrl.ifBlank { HearthstoneAccess.PATCH_URL },
                        sizeBytes = 0L,
                    )
                } else {
                    fetchLatestAsset(recipe.modRepo, recipe.modAssetPattern)
                }
            }
        }

    /**
     * Installs both the required mod loader (MelonLoader / BepInEx / Reloaded-II / SMAPI /
     * ModTheSpire / Lovely) and the accessibility mod itself into [gameDir], patches any
     * bundled Tolk/NVDA DLLs, and writes Wine DLL overrides to the game's container.
     */
    suspend fun installRecipe(
        context: Context,
        recipe: AccessibilityModRecipe,
        libraryItem: LibraryItem,
        gameDir: File,
        onProgress: (String) -> Unit,
    ): Result<InstalledModRecord> = withContext(Dispatchers.IO) {
        if (!gameDir.isDirectory) {
            return@withContext Result.failure(
                IllegalStateException("${recipe.gameName} must be installed before installing ${recipe.modName}."),
            )
        }

        val cacheDir = File(context.cacheDir, "voxdeck-mods/${recipe.id}").apply { mkdirs() }
        val trackedPaths = LinkedHashSet<String>()
        val prefixTrackedPaths = LinkedHashSet<String>()
        val winePrefix = if (recipe.loader == ModLoaderType.LOVELY) {
            resolveWinePrefix(context, libraryItem, gameDir) ?: return@withContext Result.failure(
                IllegalStateException(
                    "Could not find the Wine prefix for ${recipe.gameName}. Launch the game once, then try again.",
                ),
            )
        } else {
            null
        }

        try {
            // Community patch recipes (Hearthstone Access) copy their patch folder over the game;
            // they have no loader and no GitHub release.
            if (recipe.loader == ModLoaderType.PATCH || recipe.directUrl.isNotBlank()) {
                val record = HearthstoneAccess.installRecipe(context, recipe, gameDir, onProgress)
                saveManifestEntry(gameDir, record)
                onProgress("Installed ${recipe.modName} ${record.versionTag} for ${recipe.gameName}")
                return@withContext Result.success(record)
            }

            // 1. Download & stage the mod loader (if specified)
            if (recipe.loaderRepo.isNotBlank()) {
                onProgress("Checking latest ${recipe.loader.label} release")
                val loaderAsset = fetchLatestAsset(recipe.loaderRepo, recipe.loaderAssetPattern)
                val loaderArchive = File(cacheDir, loaderAsset.assetName)
                onProgress("Downloading ${recipe.loader.label} ${loaderAsset.tagName}")
                downloadFile(loaderAsset.downloadUrl, loaderArchive)

                when (recipe.loader) {
                    ModLoaderType.MELONLOADER -> {
                        onProgress("Installing MelonLoader into ${recipe.gameName}")
                        trackedPaths += extractZipTracking(loaderArchive, gameDir, gameDir)
                        File(gameDir, "Mods").mkdirs()
                    }
                    ModLoaderType.BEPINEX -> {
                        onProgress("Installing BepInEx into ${recipe.gameName}")
                        trackedPaths += extractZipTracking(loaderArchive, gameDir, gameDir)
                        File(gameDir, "BepInEx/plugins").mkdirs()
                    }
                    ModLoaderType.RELOADED_II -> {
                        val reloadedDir = File(gameDir, "Reloaded-II").apply { mkdirs() }
                        onProgress("Installing Reloaded-II into ${recipe.gameName}")
                        trackedPaths += extractZipTracking(loaderArchive, reloadedDir, gameDir)
                        File(reloadedDir, "Mods").mkdirs()
                    }
                    ModLoaderType.SMAPI -> {
                        val smapiDir = File(gameDir, "SMAPI-Installer").apply { mkdirs() }
                        onProgress("Staging SMAPI ${loaderAsset.tagName}")
                        trackedPaths += extractZipTracking(loaderArchive, smapiDir, gameDir)
                        File(gameDir, "Mods").mkdirs()
                    }
                    ModLoaderType.MODTHESPIRE -> {
                        onProgress("Installing ModTheSpire into ${recipe.gameName}")
                        trackedPaths += extractZipTracking(loaderArchive, gameDir, gameDir)
                        File(gameDir, "mods").mkdirs()
                    }
                    ModLoaderType.LOVELY -> {
                        onProgress("Installing Lovely Injector into ${recipe.gameName}")
                        trackedPaths += extractZipTracking(loaderArchive, gameDir, gameDir)
                    }
                    ModLoaderType.PATCH -> Unit
                }
            }

            // 2. Download & stage any prerequisite extra repos (e.g., BaseMod for Slay the Spire)
            for (extra in recipe.extraRepos) {
                val extraAsset = fetchLatestAsset(extra.repo, extra.assetPattern)
                val extraFile = File(cacheDir, extraAsset.assetName)
                onProgress("Downloading prerequisite ${extraAsset.assetName}")
                downloadFile(extraAsset.downloadUrl, extraFile)
                val dest = modDestination(recipe, gameDir, winePrefix)
                val staged = stageDownloadedPayload(extraFile, dest.dir, dest.trackRoot)
                if (dest.inWinePrefix) prefixTrackedPaths += staged else trackedPaths += staged
            }

            // 3. Download & extract the accessibility mod itself
            onProgress("Checking latest ${recipe.modName} release")
            val modAsset = fetchLatestAsset(recipe.modRepo, recipe.modAssetPattern)
            val modArchive = File(cacheDir, modAsset.assetName)
            onProgress("Downloading ${recipe.modName} ${modAsset.tagName}")
            downloadFile(modAsset.downloadUrl, modArchive)

            val modDest = modDestination(recipe, gameDir, winePrefix)
            onProgress("Extracting ${recipe.modName}")
            val stagedMod = stageDownloadedPayload(modArchive, modDest.dir, modDest.trackRoot)
            if (modDest.inWinePrefix) prefixTrackedPaths += stagedMod else trackedPaths += stagedMod

            // 4. Patch any bundled nvdaControllerClient32/64.dll or Tolk.dll with VoxDeck's bridge DLLs
            onProgress("Patching speech bridge DLLs")
            AudiogameInstaller.patchBundledSpeechDlls(context, gameDir)

            // 4b. Seed per-recipe Wine AppData defaults only when the user has no saved file yet.
            seedRecipeSettings(context, recipe, libraryItem.appId)

            // 5. Apply Wine DLL overrides (e.g., version=n,b or winhttp=n,b) to the game's container if present
            if (recipe.wineDllOverrides.isNotBlank()) {
                applyContainerDllOverrides(context, libraryItem.appId, recipe.wineDllOverrides)
            }

            if (recipe.loader == ModLoaderType.LOVELY) {
                removeLegacyGameFolderMod(recipe, gameDir)
                winePrefix?.let { removeLegacyAppDataModFolder(recipe, it) }
            }

            val record = InstalledModRecord(
                recipeId = recipe.id,
                modName = recipe.modName,
                versionTag = modAsset.tagName,
                installedAtMs = System.currentTimeMillis(),
                relativePaths = trackedPaths.toList(),
                prefixPaths = prefixTrackedPaths.toList(),
            )
            saveManifestEntry(gameDir, record)
            onProgress("Installed ${recipe.modName} ${modAsset.tagName} for ${recipe.gameName}")
            Result.success(record)
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckMods] Failed to install %s for %s", recipe.modName, recipe.gameName)
            Result.failure(e)
        }
    }

    /**
     * Uninstalls a previously installed accessibility mod by removing tracked files
     * recorded in `.voxdeck_mods.json`.
     */
    suspend fun uninstallRecipe(
        gameDir: File,
        recipeId: String,
        recipe: AccessibilityModRecipe? = null,
        context: Context? = null,
        libraryItem: LibraryItem? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val manifest = readManifest(gameDir).toMutableMap()
            val record = manifest.remove(recipeId)
                ?: return@withContext Result.failure(IllegalStateException("Mod is not recorded as installed."))
            val canonicalRoot = gameDir.canonicalFile.path + File.separator
            var removedCount = 0
            if (record.backupPaths.isNotEmpty()) {
                HearthstoneAccess.restore(gameDir, record.relativePaths, record.backupPaths)
                removedCount = record.backupPaths.size
            }
            for (rel in record.relativePaths) {
                if (rel in record.backupPaths) continue
                val target = File(gameDir, rel)
                if (target.canonicalFile.path.startsWith(canonicalRoot) && target.isFile) {
                    if (target.delete()) removedCount++
                }
            }
            val lovelyRecipe = recipe ?: context?.let { ctx ->
                runCatching { AccessibilityModRecipes.load(ctx).firstOrNull { it.id == recipeId } }.getOrNull()
            }
            val winePrefix = resolveWinePrefix(context, libraryItem, gameDir)
            if (winePrefix != null) {
                val canonicalPrefix = winePrefix.canonicalFile.path + File.separator
                val lovelyModsRoot = if (lovelyRecipe?.loader == ModLoaderType.LOVELY) {
                    runCatching { lovelyModsDir(lovelyRecipe, winePrefix).canonicalFile }.getOrNull()
                } else {
                    null
                }
                for (rel in record.prefixPaths) {
                    val target = File(winePrefix, rel)
                    if (target.canonicalFile.path.startsWith(canonicalPrefix) && target.isFile) {
                        if (target.delete()) removedCount++
                        val parent = target.parentFile
                        if (lovelyModsRoot != null && parent != null) {
                            pruneEmptyDirectories(parent, lovelyModsRoot)
                        }
                    }
                }
                if (lovelyRecipe?.loader == ModLoaderType.LOVELY) {
                    val modDir = runCatching { lovelyModFolder(lovelyRecipe, winePrefix).canonicalFile }.getOrNull()
                    if (modDir != null && modDir.path.startsWith(canonicalPrefix)) {
                        removedCount += deleteTree(modDir)
                    }
                }
            }
            if (lovelyRecipe?.loader == ModLoaderType.LOVELY) {
                val legacyDir = File(gameDir, "Mods/$recipeId")
                val legacy = runCatching { legacyDir.canonicalFile }.getOrNull()
                if (legacy != null && legacy.path.startsWith(canonicalRoot)) {
                    pruneEmptyTree(legacy, gameDir.canonicalFile)
                }
            }
            if (recipeId == HearthstoneAccess.RECIPE_ID) {
                File(gameDir, HearthstoneAccess.RECORD_FILE).delete()
                runCatching { File(gameDir, HearthstoneAccess.DISABLED_MARKER).createNewFile() }
            }
            writeManifest(gameDir, manifest)
            Result.success("Uninstalled ${record.modName} ($removedCount files removed)")
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckMods] Failed to uninstall recipe %s", recipeId)
            Result.failure(e)
        }
    }

    /**
     * Moves a Lovely mod's top-level folder (Mods/<modFolder>) out of both older layouts:
     * the game folder's `Mods/<recipe.id>` and the AppData `Mods/<recipe.id>` folder.
     * The inner mod folder is copied to `Mods/<modFolder>`, stale copies are removed, and the
     * manifest is updated to track the new AppData files.
     */
    suspend fun migrateLegacyLovelyInstall(
        context: Context?,
        recipe: AccessibilityModRecipe,
        libraryItem: LibraryItem?,
        gameDir: File,
    ): Boolean = withContext(Dispatchers.IO) {
        if (recipe.loader != ModLoaderType.LOVELY) return@withContext false
        val record = getInstalledRecord(gameDir, recipe.id) ?: return@withContext false
        val winePrefix = resolveWinePrefix(context, libraryItem, gameDir) ?: return@withContext false
        try {
            val modsDir = lovelyModsDir(recipe, winePrefix)
            val destDir = runCatching { lovelyModFolder(recipe, winePrefix).canonicalFile }
                .getOrElse { lovelyModFolder(recipe, winePrefix) }
            val legacyDirs = listOf(
                File(gameDir, "Mods/${recipe.id}"),
                File(modsDir, recipe.id),
            ).mapNotNull { dir -> runCatching { dir.canonicalFile }.getOrNull() }
                .filter { it.isDirectory }
                .distinctBy { it.path }
            val modFolder = recipe.modFolder.ifBlank { recipe.id }
            val sources = legacyDirs.mapNotNull { dir ->
                val inner = File(dir, modFolder)
                val source = if (inner.isDirectory) inner else dir
                if (source.isDirectory && source.walkTopDown().any { it.isFile }) source else null
            }
            var changed = false
            if (!destDir.exists()) {
                val source = sources.firstOrNull()
                if (source != null) {
                    destDir.parentFile?.mkdirs()
                    if (!source.copyRecursively(destDir, overwrite = true)) return@withContext false
                    changed = true
                    Timber.i("[VoxDeckMods] Migrated Lovely mod folder %s to %s", source, destDir)
                }
            }
            val gameRoot = runCatching { gameDir.canonicalFile }.getOrElse { gameDir.absoluteFile }
            val modsRoot = runCatching { modsDir.canonicalFile }.getOrElse { modsDir.absoluteFile }
            for (dir in legacyDirs) {
                if (dir == destDir || !dir.exists()) continue
                val inGame = dir.path.startsWith(gameRoot.path + File.separator)
                val inAppData = dir.path.startsWith(modsRoot.path + File.separator)
                if (!inGame && !inAppData) continue
                if (dir.deleteRecursively()) {
                    changed = true
                    if (inGame) pruneEmptyDirectories(dir.parentFile ?: gameDir, gameRoot)
                } else {
                    Timber.w("[VoxDeckMods] Could not remove stale Lovely mod folder %s", dir)
                }
            }
            if (destDir.isDirectory) {
                val oldRelativePrefix = "Mods/${recipe.id}"
                val oldPrefixPaths = (legacyDirs + listOf(File(modsDir, recipe.id)))
                    .mapNotNull { prefixRelativePath(winePrefix, it) }
                    .distinct()
                val remainingRelative = record.relativePaths.filterNot {
                    it == oldRelativePrefix || it.startsWith("$oldRelativePrefix/")
                }
                val remainingPrefix = record.prefixPaths.filterNot { path ->
                    oldPrefixPaths.any { old -> path == old || path.startsWith("$old/") }
                }
                val updated = record.copy(
                    relativePaths = remainingRelative,
                    prefixPaths = (remainingPrefix + relativeFiles(winePrefix, destDir)).distinct(),
                )
                if (updated != record) {
                    saveManifestEntry(gameDir, updated)
                    changed = true
                }
            }
            changed
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckMods] Could not migrate Lovely mod folder for %s", recipe.id)
            false
        }
    }

    private data class ModDestination(
        val dir: File,
        val trackRoot: File,
        val inWinePrefix: Boolean,
    )

    private fun modDestination(
        recipe: AccessibilityModRecipe,
        gameDir: File,
        winePrefix: File?,
    ): ModDestination = ModDestination(
        dir = modDestinationDir(recipe, gameDir, winePrefix),
        trackRoot = if (recipe.loader == ModLoaderType.LOVELY) requireNotNull(winePrefix) else gameDir,
        inWinePrefix = recipe.loader == ModLoaderType.LOVELY,
    )

    internal fun modDestinationDir(
        recipe: AccessibilityModRecipe,
        gameDir: File,
        winePrefix: File? = null,
    ): File {
        val dir = when (recipe.loader) {
            ModLoaderType.MELONLOADER -> File(gameDir, "Mods")
            ModLoaderType.BEPINEX -> File(gameDir, "BepInEx/plugins")
            ModLoaderType.RELOADED_II -> File(gameDir, "Reloaded-II/Mods/${recipe.id}")
            ModLoaderType.SMAPI -> File(gameDir, "Mods")
            ModLoaderType.MODTHESPIRE -> File(gameDir, "mods")
            ModLoaderType.LOVELY -> {
                requireNotNull(winePrefix) { "Lovely recipes need a Wine prefix" }
                lovelyModsDir(recipe, winePrefix)
            }
            ModLoaderType.PATCH -> gameDir
        }
        dir.mkdirs()
        return dir
    }

    /** Lovely's mods root (for example AppData/Roaming/Balatro/Mods) for this recipe. */
    internal fun lovelyModsDir(recipe: AccessibilityModRecipe, winePrefix: File): File {
        val relative = recipe.userModsDir
            .ifBlank { "AppData/Roaming/${recipe.gameName}/Mods" }
            .replace('\\', '/')
            .trim('/')
        return File(wineUserHome(winePrefix), relative)
    }

    /** Top-level folder Lovely loads inside [lovelyModsDir], for example Mods/Blindfold. */
    internal fun lovelyModFolder(recipe: AccessibilityModRecipe, winePrefix: File): File {
        val folder = recipe.modFolder
            .replace('\\', '/')
            .trim('/')
            .ifBlank { recipe.id }
        return File(lovelyModsDir(recipe, winePrefix), folder)
    }

    /** Prefers VoxDeck's Wine user, then the first real user folder in the prefix. */
    internal fun wineUserHome(winePrefix: File): File {
        val usersDir = File(winePrefix, "drive_c/users")
        val preferred = File(usersDir, ImageFs.USER)
        if (preferred.isDirectory) return preferred
        val other = usersDir.listFiles()
            ?.filter { it.isDirectory && !it.name.equals("Public", ignoreCase = true) }
            ?.sortedBy { it.name }
            ?.firstOrNull()
        return other ?: preferred
    }

    internal fun findWinePrefix(gameDir: File): File? {
        var current: File? = runCatching { gameDir.canonicalFile }.getOrElse { gameDir.absoluteFile }
        while (current != null) {
            if (current.name == ".wine" && File(current, "drive_c").isDirectory) return current
            current = current.parentFile
        }
        return null
    }

    internal fun resolveWinePrefix(
        context: Context?,
        libraryItem: LibraryItem?,
        gameDir: File,
    ): File? {
        if (context != null && libraryItem != null) {
            runCatching {
                if (ContainerUtils.hasContainer(context, libraryItem.appId)) {
                    val root = ContainerUtils.getContainer(context, libraryItem.appId).rootDir
                    if (root != null) {
                        val prefix = File(root, ".wine")
                        if (prefix.isDirectory) return prefix
                    }
                }
            }
        }
        return findWinePrefix(gameDir)
    }

    private fun removeLegacyAppDataModFolder(recipe: AccessibilityModRecipe, winePrefix: File): Boolean {
        val modsDir = runCatching { lovelyModsDir(recipe, winePrefix).canonicalFile }.getOrNull() ?: return false
        val legacyDir = runCatching { File(modsDir, recipe.id).canonicalFile }.getOrNull() ?: return false
        if (legacyDir.path == modsDir.path || !legacyDir.path.startsWith(modsDir.path + File.separator)) return false
        if (!legacyDir.exists()) return false
        val ok = legacyDir.deleteRecursively()
        if (ok) {
            Timber.i("[VoxDeckMods] Removed stale Lovely mod folder %s", legacyDir)
        } else {
            Timber.w("[VoxDeckMods] Could not fully remove stale Lovely mod folder %s", legacyDir)
        }
        return ok
    }

    private fun prefixRelativePath(prefix: File, file: File): String? = runCatching {
        prefix.canonicalFile.toPath().relativize(file.canonicalFile.toPath())
            .toString().replace('\\', '/')
    }.getOrNull()

    private fun relativeFiles(root: File, dir: File): List<String> {
        if (!dir.isDirectory) return emptyList()
        val rootPath = runCatching { root.canonicalFile.toPath() }.getOrElse { root.toPath() }
        return dir.walkTopDown().filter { it.isFile }.mapNotNull { file ->
            runCatching {
                rootPath.relativize(file.canonicalFile.toPath()).toString().replace('\\', '/')
            }.getOrNull()
        }.toList()
    }

    private fun removeLegacyGameFolderMod(recipe: AccessibilityModRecipe, gameDir: File): Boolean {
        val legacyDir = File(gameDir, "Mods/${recipe.id}")
        if (!legacyDir.exists()) return false
        val root = runCatching { gameDir.canonicalFile }.getOrElse { gameDir.absoluteFile }
        val legacy = runCatching { legacyDir.canonicalFile }.getOrNull() ?: return false
        if (!legacy.path.startsWith(root.path + File.separator)) return false
        val ok = legacy.deleteRecursively()
        if (ok) {
            pruneEmptyDirectories(legacy.parentFile ?: gameDir, root)
            Timber.i("[VoxDeckMods] Removed legacy Lovely mod folder %s", legacy)
        } else {
            Timber.w("[VoxDeckMods] Could not fully remove legacy Lovely mod folder %s", legacy)
        }
        return ok
    }

    private fun deleteTree(dir: File): Int {
        if (!dir.exists()) return 0
        var removed = 0
        dir.walkBottomUp().forEach { file ->
            if (file == dir) return@forEach
            if (file.isFile) {
                if (file.delete()) removed++
            } else if (file.isDirectory) {
                file.delete()
            }
        }
        dir.delete()
        return removed
    }

    private fun pruneEmptyDirectories(dir: File, stopAt: File) {
        var current: File? = runCatching { dir.canonicalFile }.getOrNull()
        val stop = runCatching { stopAt.canonicalFile }.getOrNull() ?: stopAt
        val stopPrefix = stop.path.trimEnd(File.separatorChar) + File.separator
        while (current != null && current.path.startsWith(stopPrefix)) {
            val children = current.listFiles()
            if (children == null || children.isNotEmpty()) break
            if (!current.delete()) break
            current = current.parentFile
        }
    }

    /** Removes empty subdirectories left behind under a stale mod folder, then prunes upward. */
    private fun pruneEmptyTree(dir: File, stopAt: File) {
        if (!dir.isDirectory) return
        dir.walkBottomUp().forEach { entry ->
            if (entry.isDirectory && entry.listFiles().isNullOrEmpty()) {
                entry.delete()
            }
        }
        pruneEmptyDirectories(dir, stopAt)
    }

    private fun stageDownloadedPayload(payload: File, destDir: File, manifestRoot: File): List<String> {
        val lower = payload.name.lowercase()
        return if (lower.endsWith(".zip")) {
            extractZipTracking(payload, destDir, manifestRoot)
        } else {
            destDir.mkdirs()
            val out = File(destDir, payload.name)
            payload.copyTo(out, overwrite = true)
            val rel = manifestRoot.canonicalFile.toPath().relativize(out.canonicalFile.toPath())
                .toString().replace('\\', '/')
            listOf(rel)
        }
    }

    private fun extractZipTracking(zipFile: File, targetDir: File, manifestRoot: File): List<String> {
        targetDir.mkdirs()
        val canonicalTarget = targetDir.canonicalFile.path + File.separator
        val rootPath = manifestRoot.canonicalFile.toPath()
        val extracted = mutableListOf<String>()

        ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalFile.path.startsWith(canonicalTarget)) {
                    Timber.w("[VoxDeckMods] Skipping unsafe zip entry: %s", entry.name)
                    zis.closeEntry()
                    continue
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { out -> zis.copyTo(out) }
                    runCatching {
                        val rel = rootPath.relativize(outFile.canonicalFile.toPath())
                            .toString().replace('\\', '/')
                        extracted.add(rel)
                    }
                }
                zis.closeEntry()
            }
        }
        return extracted
    }

    /**
     * Seeds a recipe's first-run settings into the game's Wine user profile. An existing file is
     * never replaced, so a choice the user saved survives reinstall and update.
     */
    internal fun seedRecipeSettings(recipeId: String, winePrefix: File): Boolean {
        if (recipeId != BALATRO_BLINDFOLD_RECIPE_ID) return false
        val settingsFile = File(winePrefix, "drive_c/users/${com.winlator.xenvironment.ImageFs.USER}/$BLINDFOLD_SETTINGS_PATH")
        if (settingsFile.exists()) return false
        return runCatching {
            settingsFile.parentFile?.mkdirs()
            if (!settingsFile.createNewFile()) return@runCatching false
            settingsFile.writeText(BLINDFOLD_SETTINGS_SEED)
            true
        }.getOrElse { e ->
            Timber.w(e, "[VoxDeckMods] Could not seed %s settings at %s", recipeId, settingsFile.absolutePath)
            false
        }
    }

    private fun seedRecipeSettings(context: Context, recipe: AccessibilityModRecipe, appId: String) {
        if (recipe.id != BALATRO_BLINDFOLD_RECIPE_ID) return
        try {
            // A fresh game install may not have its Wine prefix yet; create or reuse the container
            // so Balatro's settings file lands in the real prefix before the first launch.
            val container = ContainerUtils.getOrCreateContainer(context, appId)
            val seeded = seedRecipeSettings(recipe.id, File(container.rootDir, ".wine"))
            Timber.i(
                "[VoxDeckMods] %s settings seed for %s: %s",
                recipe.id,
                appId,
                if (seeded) "created" else "kept existing settings",
            )
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckMods] Could not seed %s settings for %s", recipe.id, appId)
        }
    }

    private fun applyContainerDllOverrides(context: Context, appId: String, overridesToAdd: String) {
        try {
            if (!ContainerUtils.hasContainer(context, appId)) return
            val container = ContainerUtils.getContainer(context, appId)
            val envVars = com.winlator.core.envvars.EnvVars(container.envVars)
            val existing = envVars.get("WINEDLLOVERRIDES")
            val merged = mergeDllOverrides(existing, overridesToAdd)
            if (merged != existing) {
                envVars.put("WINEDLLOVERRIDES", merged)
                container.envVars = envVars.toString()
                container.saveData()
                Timber.i("[VoxDeckMods] Updated WINEDLLOVERRIDES for %s -> %s", appId, merged)
            }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckMods] Could not update container WINEDLLOVERRIDES for %s", appId)
        }
    }

    internal fun mergeDllOverrides(existing: String, toAdd: String): String {
        val parts = LinkedHashMap<String, String>()
        for (raw in listOf(existing, toAdd)) {
            raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { entry ->
                val key = entry.substringBefore('=').lowercase()
                parts[key] = entry
            }
        }
        return parts.values.joinToString(";")
    }

    internal fun fetchLatestAsset(repo: String, assetPattern: String): GitHubReleaseAsset {
        val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 12_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "VoxDeck/0.1 (Android)")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        val body = try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("GitHub API returned HTTP $code for $repo")
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }

        val json = JSONObject(body)
        val tag = json.optString("tag_name", "latest")
        val assets = json.optJSONArray("assets")
            ?: throw IllegalStateException("No release assets found for $repo ($tag)")

        var fallbackZip: GitHubReleaseAsset? = null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name", "")
            val url = a.optString("browser_download_url", "")
            val size = a.optLong("size", 0L)
            if (name.isBlank() || url.isBlank()) continue
            val candidate = GitHubReleaseAsset(tag, name, url, size)
            if (AccessibilityModRecipes.matchesAssetPattern(name, assetPattern)) {
                return candidate
            }
            if (fallbackZip == null && name.endsWith(".zip", ignoreCase = true)) {
                fallbackZip = candidate
            }
        }
        return fallbackZip
            ?: throw IllegalStateException("No asset matching '$assetPattern' found in $repo ($tag)")
    }

    private fun downloadFile(urlStr: String, dest: File) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 45_000
            setRequestProperty("User-Agent", "VoxDeck/0.1 (Android)")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code downloading $urlStr")
            val tmp = File(dest.parentFile, "${dest.name}.part")
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            if (dest.exists()) dest.delete()
            tmp.renameTo(dest)
        } finally {
            conn.disconnect()
        }
    }

    private fun readManifest(gameDir: File): Map<String, InstalledModRecord> {
        val f = File(gameDir, MANIFEST_FILE)
        if (!f.isFile) return emptyMap()
        return runCatching {
            val root = JSONObject(f.readText())
            val out = LinkedHashMap<String, InstalledModRecord>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val obj = root.optJSONObject(id) ?: continue
                val filesArr = obj.optJSONArray("files")
                val files = mutableListOf<String>()
                if (filesArr != null) {
                    for (i in 0 until filesArr.length()) {
                        files.add(filesArr.optString(i, ""))
                    }
                }
                val backupArr = obj.optJSONArray("backups")
                val backups = mutableListOf<String>()
                if (backupArr != null) {
                    for (i in 0 until backupArr.length()) {
                        backups.add(backupArr.optString(i, ""))
                    }
                }
                val prefixArr = obj.optJSONArray("prefixFiles")
                val prefixFiles = mutableListOf<String>()
                if (prefixArr != null) {
                    for (i in 0 until prefixArr.length()) {
                        prefixFiles.add(prefixArr.optString(i, ""))
                    }
                }
                out[id] = InstalledModRecord(
                    recipeId = id,
                    modName = obj.optString("modName", id),
                    versionTag = obj.optString("versionTag", ""),
                    installedAtMs = obj.optLong("installedAtMs", 0L),
                    relativePaths = files.filter { it.isNotBlank() },
                    backupPaths = backups.filter { it.isNotBlank() },
                    prefixPaths = prefixFiles.filter { it.isNotBlank() },
                )
            }
            out
        }.getOrDefault(emptyMap())
    }

    internal fun saveManifestEntry(gameDir: File, record: InstalledModRecord) {
        val current = readManifest(gameDir).toMutableMap()
        current[record.recipeId] = record
        writeManifest(gameDir, current)
    }

    private fun writeManifest(gameDir: File, entries: Map<String, InstalledModRecord>) {
        val root = JSONObject()
        for ((id, rec) in entries) {
            val filesArr = JSONArray()
            rec.relativePaths.forEach { filesArr.put(it) }
            root.put(
                id,
                JSONObject().apply {
                    put("modName", rec.modName)
                    put("versionTag", rec.versionTag)
                    put("installedAtMs", rec.installedAtMs)
                    put("files", filesArr)
                    val backupArr = JSONArray()
                    rec.backupPaths.forEach { backupArr.put(it) }
                    put("backups", backupArr)
                    val prefixArr = JSONArray()
                    rec.prefixPaths.forEach { prefixArr.put(it) }
                    put("prefixFiles", prefixArr)
                },
            )
        }
        File(gameDir, MANIFEST_FILE).writeText(root.toString(2))
    }
}
