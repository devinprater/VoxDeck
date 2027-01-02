package app.gamenative.accessibility.mods

import android.content.Context
import app.gamenative.accessibility.agm.AgmWinetricks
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
import com.winlator.container.Container
import com.winlator.xenvironment.ImageFs
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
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

    internal const val FEX_INTEROP_ASSET =
        "voxdeck/melonloader/fex-sequential/Il2CppAssemblyGenerator.dll"
    internal const val FEX_INTEROP_DLL_REL =
        "MelonLoader/Dependencies/Il2CppAssemblyGenerator/Il2CppAssemblyGenerator.dll"
    internal const val FEX_INTEROP_SIZE = 49152L
    internal const val FEX_INTEROP_STOCK_SHA256 =
        "6ae4d6519c1496db4d2108042f9c8d2265f5ff2cd3408a3e692b01303f56366b"
    internal const val FEX_INTEROP_PATCHED_SHA256 =
        "9652c951d1a4a659fd96ce0d37987927618fb8d9120205c7591f765d77c8c73c"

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
        val winePrefix = if (recipe.loader == ModLoaderType.LOVELY || recipe.wineIcu != null) {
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

            // 1b. Seed a pinned portable .NET runtime when the loader needs one (MelonLoader hostfxr).
            recipe.dotnetRuntime?.let { runtime ->
                onProgress("Installing .NET ${runtime.version} runtime")
                val runtimeZip = File(cacheDir, "dotnet-runtime-${runtime.version}-win-x64.zip")
                if (!isPinnedFileVerified(runtimeZip, runtime.sha256)) {
                    downloadFile(runtime.url, runtimeZip)
                }
                trackedPaths += installPinnedDotnetRuntime(runtime, gameDir, runtimeZip)
            }

            // 1c. Seed pinned ICU DLLs into the Wine prefix (Wine's icu.dll forwards to icuuc68/icuin68).
            recipe.wineIcu?.let { icu ->
                onProgress("Installing ICU ${icu.version} DLLs into the Wine prefix")
                val icuArchive = File(cacheDir, "icu-${icu.version}-x86_64.tar.xz")
                if (!isPinnedFileVerified(icuArchive, icu.sha256)) {
                    downloadFile(icu.url, icuArchive)
                }
                prefixTrackedPaths += installPinnedWineIcu(icu, requireNotNull(winePrefix), icuArchive)
            }

            // 1d. Pre-seed a pinned Cpp2IL build so MelonLoader skips its old release download.
            recipe.cpp2il?.let { dumper ->
                onProgress("Installing pinned Cpp2IL ${dumper.dumperVersion} dumper")
                val dumperZip = File(cacheDir, "cpp2il-${dumper.dumperVersion}-win-x64.zip")
                if (!isPinnedFileVerified(dumperZip, dumper.sha256)) {
                    downloadFile(dumper.url, dumperZip)
                }
                val pluginDll = File(cacheDir, "Cpp2IL.Plugin.StrippedCodeRegSupport.dll")
                if (!isPinnedFileVerified(pluginDll, dumper.pluginSha256)) {
                    downloadFile(dumper.pluginUrl, pluginDll)
                }
                trackedPaths += installPinnedCpp2Il(dumper, gameDir, dumperZip, pluginDll)
            }

            // 1e. On FEX/ARM64EC, replace MelonLoader's Il2CppAssemblyGenerator.dll with our
            // source-built sequential-write copy so Il2CppInterop's Pass90 does not start a burst
            // of Wine worker threads in Parallel.ForEach. Other containers keep the stock file.
            if (recipe.fexSequentialInterop) {
                val container = if (ContainerUtils.hasContainer(context, libraryItem.appId)) {
                    runCatching { ContainerUtils.getContainer(context, libraryItem.appId) }.getOrNull()
                } else {
                    null
                }
                if (installFexSequentialInterop(context, gameDir, container)) {
                    trackedPaths += FEX_INTEROP_DLL_REL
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

            // 4. Patch any bundled nvdaControllerClient32/64.dll or Tolk.dll with VoxDeck's bridge DLLs,
            // including speech folders such as Mods/TolkLibs that the mod fills on first launch.
            onProgress("Patching speech bridge DLLs")
            val patchedSpeechDlls = patchRecipeSpeechDlls(context, recipe, gameDir)
            Timber.i(
                "[VoxDeckMods] Prepared %d speech bridge DLL(s) for %s in %s",
                patchedSpeechDlls, recipe.id, gameDir.absolutePath,
            )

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
     * Replaces bundled speech DLLs in the game folder and prepares speech DLL folders that the
     * mod fills at runtime (for example Super Auto Pets' Mods/TolkLibs). Existing originals stay
     * beside the bridge as `.voxdeck.orig`. Throws on any failure so a mod install cannot report
     * success while a stock speech DLL remains.
     */
    internal fun patchRecipeSpeechDlls(
        context: Context,
        recipe: AccessibilityModRecipe,
        gameDir: File,
    ): Int {
        var patched = AudiogameInstaller.patchBundledSpeechDlls(
            context = context,
            gameDir = gameDir,
            throwOnFailure = true,
        )
        val root = runCatching { gameDir.canonicalFile }.getOrElse { gameDir.absoluteFile }
        for (relative in recipe.bundledSpeechDirs) {
            val dir = runCatching { File(root, relative).canonicalFile }.getOrElse { File(root, relative).absoluteFile }
            if (dir == root || !dir.path.startsWith(root.path + File.separator)) {
                throw IllegalStateException("Speech DLL folder escapes the game folder: $relative")
            }
            patched += AudiogameInstaller.ensureBundledSpeechDlls(context, dir)
        }
        return patched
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

    internal fun dotnetRuntimeDestination(gameDir: File): File =
        File(gameDir, "MelonLoader/Dependencies/dotnet")

    internal fun isPinnedFileVerified(file: File, expectedSha256: String): Boolean =
        file.isFile && expectedSha256.isNotBlank() &&
            AgmWinetricks.sha256Hex(file).equals(expectedSha256.trim(), ignoreCase = true)

    /**
     * Verifies a downloaded portable .NET runtime against its pinned SHA-256 and extracts it
     * into MelonLoader/Dependencies/dotnet, where MelonLoader 0.7.5 searches for hostfxr.dll.
     */
    internal fun installPinnedDotnetRuntime(
        runtime: PinnedDotnetRuntime,
        gameDir: File,
        runtimeZip: File,
    ): List<String> {
        if (!isPinnedFileVerified(runtimeZip, runtime.sha256)) {
            throw IllegalStateException(
                ".NET ${runtime.version} runtime download did not match its pinned SHA-256",
            )
        }
        val dest = dotnetRuntimeDestination(gameDir)
        val extracted = extractZipTracking(runtimeZip, dest, gameDir)
        val hasHostFxr = dest.walkTopDown().any {
            it.isFile && it.name.equals("hostfxr.dll", ignoreCase = true)
        }
        if (!hasHostFxr) {
            throw IllegalStateException(".NET ${runtime.version} runtime package has no hostfxr.dll")
        }
        return extracted
    }

    internal fun wineSystem32Dir(winePrefix: File): File =
        File(winePrefix, "drive_c/windows/system32")

    /**
     * Verifies a downloaded ICU 6.8.2 x86_64 tarball against its pinned SHA-256 and copies
     * icuuc68.dll, icuin68.dll and icudt68.dll into the Wine prefix's system32 folder, where
     * Wine's icu.dll forwarders look for them.
     */
    internal fun installPinnedWineIcu(
        icu: PinnedWineIcu,
        winePrefix: File,
        icuArchive: File,
    ): List<String> {
        if (!isPinnedFileVerified(icuArchive, icu.sha256)) {
            throw IllegalStateException(
                "ICU ${icu.version} DLL download did not match its pinned SHA-256",
            )
        }
        val required = listOf("icudt68.dll", "icuin68.dll", "icuuc68.dll")
        val stage = File(icuArchive.parentFile, ".icu-stage-${System.nanoTime()}").apply { mkdirs() }
        try {
            val found = HashSet<String>()
            XZCompressorInputStream(BufferedInputStream(icuArchive.inputStream())).use { xz ->
                TarArchiveInputStream(xz).use { tar ->
                    var entry = tar.nextEntry
                    while (entry != null) {
                        val name = entry.name.removePrefix("./")
                        if (entry.isFile && required.contains(name)) {
                            FileOutputStream(File(stage, name)).use { out -> tar.copyTo(out) }
                            found.add(name)
                        }
                        entry = tar.nextEntry
                    }
                }
            }
            val missing = required.filterNot { found.contains(it) }
            if (missing.isNotEmpty()) {
                throw IllegalStateException("ICU ${icu.version} archive is missing ${missing.joinToString()}")
            }
            val destDir = wineSystem32Dir(winePrefix)
            destDir.mkdirs()
            val rootPath = winePrefix.canonicalFile.toPath()
            return required.map { name ->
                File(stage, name).copyTo(File(destDir, name), overwrite = true)
                rootPath.relativize(File(destDir, name).canonicalFile.toPath())
                    .toString().replace('\\', '/')
            }
        } finally {
            stage.deleteRecursively()
        }
    }

    internal fun cpp2ilGeneratorDir(gameDir: File): File =
        File(gameDir, "MelonLoader/Dependencies/Il2CppAssemblyGenerator")

    internal fun cpp2ilConfigFile(gameDir: File): File =
        File(cpp2ilGeneratorDir(gameDir), "Config.cfg")

    /**
     * Verifies a pinned Cpp2IL build and plugin, extracts Cpp2IL.exe into MelonLoader's
     * Il2CppAssemblyGenerator folder, adds the StrippedCodeRegSupport plugin, and writes a
     * matching Config.cfg so MelonLoader 0.7.5 treats Cpp2IL as already up to date.
     */
    internal fun installPinnedCpp2Il(
        dumper: PinnedCpp2Il,
        gameDir: File,
        dumperZip: File,
        pluginDll: File,
    ): List<String> {
        if (!isPinnedFileVerified(dumperZip, dumper.sha256)) {
            throw IllegalStateException(
                "Cpp2IL ${dumper.dumperVersion} download did not match its pinned SHA-256",
            )
        }
        if (!isPinnedFileVerified(pluginDll, dumper.pluginSha256)) {
            throw IllegalStateException(
                "Cpp2IL StrippedCodeRegSupport plugin did not match its pinned SHA-256",
            )
        }
        val genDir = cpp2ilGeneratorDir(gameDir)
        val cpp2ilDir = File(genDir, "Cpp2IL")
        val tracked = LinkedHashSet<String>()
        tracked += extractZipTracking(dumperZip, cpp2ilDir, gameDir)
        if (!File(cpp2ilDir, "Cpp2IL.exe").isFile) {
            throw IllegalStateException("Cpp2IL ${dumper.dumperVersion} package has no Cpp2IL.exe")
        }
        val pluginDest = File(cpp2ilDir, "Plugins/Cpp2IL.Plugin.StrippedCodeRegSupport.dll")
        pluginDest.parentFile?.mkdirs()
        pluginDll.copyTo(pluginDest, overwrite = true)
        tracked += manifestRelativePath(gameDir, pluginDest)
        val configFile = cpp2ilConfigFile(gameDir)
        configFile.parentFile?.mkdirs()
        val existingConfig = if (configFile.isFile) configFile.readText() else null
        configFile.writeText(cpp2ilConfigText(existingConfig, dumper.dumperVersion))
        tracked += manifestRelativePath(gameDir, configFile)
        return tracked.toList()
    }

    internal fun isFexArm64EcContainer(container: Container?): Boolean =
        container?.wineVersion?.contains("arm64ec", ignoreCase = true) == true

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * On FEX/ARM64EC containers, replaces MelonLoader 0.7.5's Il2CppAssemblyGenerator.dll with
     * VoxDeck's source-built copy that sets GeneratorOptions.Parallel=false so Pass90 writes
     * generated interop assemblies sequentially instead of using Parallel.ForEach. Other
     * containers keep MelonLoader's stock DLL. Verifies size and SHA-256 before and after copy.
     */
    internal fun installFexSequentialInterop(
        context: Context,
        gameDir: File,
        container: Container?,
    ): Boolean {
        if (!isFexArm64EcContainer(container)) return false
        val assetBytes = context.assets.open(FEX_INTEROP_ASSET).use { it.readBytes() }
        return replaceFexInteropFile(
            target = File(gameDir, FEX_INTEROP_DLL_REL),
            assetBytes = assetBytes,
        )
    }

    internal fun replaceFexInteropFile(
        target: File,
        assetBytes: ByteArray,
        expectedAssetSize: Long = FEX_INTEROP_SIZE,
        expectedAssetSha256: String = FEX_INTEROP_PATCHED_SHA256,
        acceptedStockSize: Long = FEX_INTEROP_SIZE,
        acceptedStockSha256: String = FEX_INTEROP_STOCK_SHA256,
    ): Boolean {
        val assetHash = sha256Hex(assetBytes)
        if (assetBytes.size.toLong() != expectedAssetSize ||
            !assetHash.equals(expectedAssetSha256, ignoreCase = true)
        ) {
            throw IllegalStateException(
                "Bundled FEX Il2CppAssemblyGenerator.dll failed verification " +
                    "(${assetBytes.size} bytes, sha256=$assetHash)",
            )
        }
        if (!target.isFile) {
            throw IllegalStateException(
                "MelonLoader's Il2CppAssemblyGenerator.dll is missing at ${target.absolutePath}",
            )
        }
        val currentBytes = target.readBytes()
        val currentHash = sha256Hex(currentBytes)
        if (currentBytes.size.toLong() == expectedAssetSize &&
            currentHash.equals(expectedAssetSha256, ignoreCase = true)
        ) {
            Timber.i(
                "[VoxDeckMods] FEX sequential Il2CppAssemblyGenerator.dll already installed at %s (%d bytes, sha256=%s)",
                target.absolutePath, currentBytes.size, currentHash,
            )
            return false
        }
        if (currentBytes.size.toLong() != acceptedStockSize ||
            !currentHash.equals(acceptedStockSha256, ignoreCase = true)
        ) {
            throw IllegalStateException(
                "Unexpected MelonLoader Il2CppAssemblyGenerator.dll at ${target.absolutePath} " +
                    "(${currentBytes.size} bytes, sha256=$currentHash); expected MelonLoader 0.7.5 stock " +
                    "or the VoxDeck FEX patch",
            )
        }
        val temp = File(target.parentFile, ".Il2CppAssemblyGenerator.dll.voxdeck.tmp")
        try {
            temp.writeBytes(assetBytes)
            if (!temp.renameTo(target)) target.writeBytes(assetBytes)
        } finally {
            temp.delete()
        }
        val installedBytes = target.readBytes()
        val installedHash = sha256Hex(installedBytes)
        if (installedBytes.size.toLong() != expectedAssetSize ||
            !installedHash.equals(expectedAssetSha256, ignoreCase = true)
        ) {
            throw IllegalStateException(
                "FEX Il2CppAssemblyGenerator.dll verification failed after copy " +
                    "(${installedBytes.size} bytes, sha256=$installedHash)",
            )
        }
        Timber.i(
            "[VoxDeckMods] Installed FEX sequential Il2CppAssemblyGenerator.dll at %s (%d bytes, sha256=%s)",
            target.absolutePath, installedBytes.size, installedHash,
        )
        return true
    }

    private fun cpp2ilConfigText(existing: String?, dumperVersion: String): String {
        if (existing != null) {
            val dumperLine = Regex("""(?m)^[ \t]*"?DumperVersion"?[ \t]*=.*$""")
            val scrsLine = Regex("""(?m)^[ \t]*"?DumperSCRSVersion"?[ \t]*=.*$""")
            if (dumperLine.containsMatchIn(existing) && scrsLine.containsMatchIn(existing)) {
                return existing
                    .replace(dumperLine, "DumperVersion = \"$dumperVersion\"")
                    .replace(scrsLine, "DumperSCRSVersion = \"$dumperVersion\"")
            }
        }
        return buildString {
            appendLine("[Il2CppAssemblyGenerator]")
            appendLine("GameAssemblyHash = \"\"")
            appendLine("DeobfuscationRegex = \"\"")
            appendLine("UnityVersion = \"0.0.0.0\"")
            appendLine("DumperVersion = \"$dumperVersion\"")
            appendLine("DumperSCRSVersion = \"$dumperVersion\"")
            appendLine("OldFiles = []")
        }
    }

    private fun manifestRelativePath(manifestRoot: File, file: File): String =
        manifestRoot.canonicalFile.toPath().relativize(file.canonicalFile.toPath())
            .toString().replace('\\', '/')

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
