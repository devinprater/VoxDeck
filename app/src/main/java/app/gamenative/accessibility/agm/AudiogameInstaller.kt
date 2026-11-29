package app.gamenative.accessibility.agm

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import timber.log.Timber

/**
 * Downloads, extracts, and prepares Stormux Audiogame Manager recipes on Android,
 * automatically injecting VoxDeck's Windows PE speech bridge DLLs beside any
 * bundled nvdaControllerClient or Tolk DLLs and registering the game folder.
 */
object AudiogameInstaller {

    private val IPFS_FALLBACK_GATEWAYS = listOf(
        "https://ipfs.stormux.org",
        "https://ipfs.io",
        "https://dweb.link",
    )

    private const val SPEECH_ASSET_ROOT = "voxdeck/speech-bridge"

    fun gamesRootDir(context: Context): File {
        // Store games on internal ext4/f2fs storage instead of FUSE /storage/emulated/0
        // to avoid Android 14+ FUSE ENOTCONN (error=107) failures when launching Wine.
        return File(context.filesDir, "VoxDeck/Audiogames").apply { mkdirs() }
    }

    fun isAudiogameFolder(context: Context, folderPath: String): Boolean {
        val internalRoot = gamesRootDir(context).absolutePath.trimEnd('/') + "/"
        if (folderPath.startsWith(internalRoot)) return true
        val legacyExt = context.getExternalFilesDir(null)?.let {
            File(it, "VoxDeck/Audiogames").absolutePath.trimEnd('/') + "/"
        }
        return legacyExt != null && folderPath.startsWith(legacyExt)
    }

    /**
     * Migrates or cleans up any legacy Audiogame Manager installations stored under
     * `/storage/emulated/.../Android/data/<pkg>/files/VoxDeck/Audiogames/` so Wine
     * never touches Android's MediaProvider FUSE daemon (which can abort on Android 14+).
     */
    suspend fun cleanupLegacyExternalInstallations(context: Context) = withContext(Dispatchers.IO) {
        try {
            val legacyRoot = context.getExternalFilesDir(null)?.let { File(it, "VoxDeck/Audiogames") }
            val internalRoot = gamesRootDir(context)
            val currentManual = app.gamenative.PrefManager.customGameManualFolders.toMutableSet()
            var changed = false

            val legacyEntries = currentManual.filter { path ->
                path.contains("/storage/emulated/") && path.contains("/VoxDeck/Audiogames/")
            }

            for (legacyPath in legacyEntries) {
                val legacyDir = File(legacyPath)
                val folderName = legacyDir.name
                val internalDir = File(internalRoot, folderName)

                // Copy over if internal copy doesn't exist yet and legacy files are still readable.
                if (legacyDir.isDirectory && !internalDir.exists()) {
                    runCatching {
                        legacyDir.copyRecursively(internalDir, overwrite = true)
                    }.onFailure { e ->
                        Timber.w(e, "[VoxDeckAGM] Could not copy legacy folder %s", legacyPath)
                    }
                }

                // Delete any container bound to the legacy FUSE folder's appId.
                runCatching {
                    val legacyItem = app.gamenative.utils.CustomGameScanner.createLibraryItemFromFolder(legacyPath)
                    if (legacyItem != null) {
                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                            app.gamenative.utils.ContainerUtils.deleteContainer(context, legacyItem.appId)
                        }
                    }
                }

                currentManual.remove(legacyPath)
                if (internalDir.isDirectory) {
                    currentManual.add(internalDir.absolutePath)
                }
                changed = true

                runCatching { legacyDir.deleteRecursively() }
                Timber.i("[VoxDeckAGM] Removed legacy FUSE entry %s -> %s", legacyPath, internalDir.absolutePath)
            }

            if (legacyRoot != null && legacyRoot.isDirectory) {
                runCatching { legacyRoot.deleteRecursively() }
            }

            if (changed) {
                app.gamenative.PrefManager.customGameManualFolders = currentManual
                app.gamenative.utils.CustomGameScanner.invalidateCache()
            }

            // Repair any previously installed Tolk.dll where x86 was copied over an x64 original.
            if (internalRoot.isDirectory) {
                internalRoot.listFiles { f -> f.isDirectory }?.forEach { gameDir ->
                    patchBundledSpeechDlls(context, gameDir)
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckAGM] Legacy external cleanup failed")
        }
    }

    fun gameInstallDir(context: Context, recipe: AudiogameRecipe): File =
        File(gamesRootDir(context), recipe.id)

    fun isInstalled(context: Context, recipe: AudiogameRecipe): Boolean {
        val dir = gameInstallDir(context, recipe)
        if (!dir.isDirectory) return false
        return dir.walkTopDown().maxDepth(4).any { it.isFile && it.name.endsWith(".exe", ignoreCase = true) }
    }

    /**
     * Expands an IPFS URL into prioritized candidate gateway URLs so downloads
     * succeed even if one gateway is slow or temporarily offline.
     */
    internal fun candidateUrls(originalUrl: String): List<String> {
        val ipfsIdx = originalUrl.indexOf("/ipfs/")
        if (ipfsIdx < 0) return listOf(originalUrl)
        val suffix = originalUrl.substring(ipfsIdx)
        val list = mutableListOf(originalUrl)
        for (gw in IPFS_FALLBACK_GATEWAYS) {
            val candidate = gw + suffix
            if (candidate !in list) list.add(candidate)
        }
        return list
    }

    internal fun filenameForUrl(url: String, fallback: String): String {
        // IPFS gateways name the payload with either ?filename= or ?file=
        // (the Stormux ipfs.sh map uses ?file= for a few games, e.g. Bloodshed).
        for (param in listOf("filename=", "file=")) {
            val fnIdx = url.indexOf(param)
            if (fnIdx >= 0) {
                val raw = url.substring(fnIdx + param.length).substringBefore('&').trim()
                if (raw.isNotEmpty()) return sanitizeFilename(raw)
            }
        }
        val pathPart = url.substringBefore('?').substringAfterLast('/').trim()
        return if (pathPart.isNotEmpty()) sanitizeFilename(pathPart) else fallback
    }

    private fun sanitizeFilename(raw: String): String =
        raw.replace("%20", " ").replace(Regex("[\\\\/:*?\"<>|]"), "_")

    suspend fun install(
        context: Context,
        recipe: AudiogameRecipe,
        onProgress: (status: String) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (recipe.downloads.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("This recipe requires manual game files."))
        }

        val targetDir = gameInstallDir(context, recipe).apply { mkdirs() }
        val cacheDir = File(context.cacheDir, "voxdeck-agm/${recipe.id}").apply { mkdirs() }

        try {
            val downloadedFiles = mutableListOf<File>()
            recipe.downloads.forEachIndexed { idx, url ->
                val name = filenameForUrl(url, "${recipe.id}_$idx.bin")
                // Skip audiogame-manager's Linux nvdaControllerClient downloads — VoxDeck bundles its own native bridge DLLs.
                if (name.equals("nvdaControllerClient32.dll", ignoreCase = true) ||
                    name.equals("nvdaControllerClient64.dll", ignoreCase = true) ||
                    name.equals("Tolk.dll", ignoreCase = true)
                ) {
                    return@forEachIndexed
                }
                val destFile = File(cacheDir, name)
                onProgress("Downloading ${recipe.name} (${idx + 1} of ${recipe.downloads.size})")
                downloadWithFallback(url, destFile) { pct ->
                    if (pct % 25 == 0) {
                        onProgress("Downloading ${recipe.name}, $pct percent")
                    }
                }
                downloadedFiles.add(destFile)
            }

            if (downloadedFiles.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("No downloadable game archive found."))
            }

            for (file in downloadedFiles) {
                val lower = file.name.lowercase()
                when {
                    lower.endsWith(".zip") -> {
                        onProgress("Extracting ${file.name}")
                        extractZipSafely(file, targetDir)
                    }
                    lower.endsWith(".7z") -> {
                        onProgress("Extracting ${file.name}")
                        extractSevenZSafely(file, targetDir)
                    }
                    lower.endsWith(".exe") || lower.endsWith(".msi") -> {
                        onProgress("Staging installer ${file.name}")
                        file.copyTo(File(targetDir, file.name), overwrite = true)
                    }
                    else -> {
                        file.copyTo(File(targetDir, file.name), overwrite = true)
                    }
                }
            }

            // Replace any bundled nvdaControllerClient / Tolk DLLs inside the game directory with VoxDeck's bridge DLLs.
            patchBundledSpeechDlls(context, targetDir)

            // Record the preferred launcher executable relative path for multi-EXE games.
            resolveAndWriteLauncherHint(targetDir, recipe)

            onProgress("Finished installing ${recipe.name}")
            Result.success(targetDir)
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckAGM] Install failed for %s", recipe.name)
            Result.failure(e)
        }
    }

    private fun downloadWithFallback(
        originalUrl: String,
        destination: File,
        onPercent: (Int) -> Unit,
    ) {
        var lastError: Exception? = null
        for (candidate in candidateUrls(originalUrl)) {
            try {
                downloadSingle(candidate, destination, onPercent)
                return
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckAGM] Download failed from %s", candidate)
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("Download failed for $originalUrl")
    }

    private fun downloadSingle(
        urlStr: String,
        destination: File,
        onPercent: (Int) -> Unit,
    ) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "VoxDeck/0.1 (Android)")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code for $urlStr")
            }
            val total = conn.contentLengthLong
            var readTotal = 0L
            var lastMilestone = -1
            val tmp = File(destination.parentFile, "${destination.name}.part")
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(16_384)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        readTotal += n
                        if (total > 0) {
                            val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                            val milestone = (pct / 25) * 25
                            if (milestone > lastMilestone && milestone in 25..100) {
                                lastMilestone = milestone
                                onPercent(milestone)
                            }
                        }
                    }
                }
            }
            if (destination.exists()) destination.delete()
            tmp.renameTo(destination)
        } finally {
            conn.disconnect()
        }
    }

    private fun extractZipSafely(zipFile: File, targetDir: File) {
        val canonicalRoot = targetDir.canonicalFile.path + File.separator
        ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalFile.path.startsWith(canonicalRoot)) {
                    Timber.w("[VoxDeckAGM] Skipping unsafe zip entry: %s", entry.name)
                    continue
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { out ->
                        zis.copyTo(out)
                    }
                }
                zis.closeEntry()
            }
        }
    }

    /**
     * Some AGM 7z archives are password-protected, with the password encoded
     * in the archive's own filename - the audiogame-manager convention, e.g.
     * "th_freeware_password_is_tombhunter.7z" or
     * "BopItEmulator3.1PasswordIsBopIt.7z". Returns null when the filename
     * carries no password.
     */
    internal fun sevenZPasswordFor(fileName: String): String? {
        val m = Regex("(?i)password(?:_|\\s)?is(?:_|\\s)?([A-Za-z0-9]+)").find(fileName) ?: return null
        return m.groupValues[1]
    }

    private fun extractSevenZSafely(archiveFile: File, targetDir: File) {
        val canonicalRoot = targetDir.canonicalFile.path + File.separator
        val password = sevenZPasswordFor(archiveFile.name)
        val sevenZ = if (password != null) {
            SevenZFile(archiveFile, password.toCharArray())
        } else {
            SevenZFile(archiveFile)
        }
        sevenZ.use { sevenZ ->
            while (true) {
                val entry = sevenZ.nextEntry ?: break
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalFile.path.startsWith(canonicalRoot)) {
                    Timber.w("[VoxDeckAGM] Skipping unsafe 7z entry: %s", entry.name)
                    continue
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { out ->
                        val buf = ByteArray(16_384)
                        var remaining = entry.size
                        while (remaining > 0) {
                            val n = sevenZ.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                }
            }
        }
    }

    const val LAUNCHER_HINT_FILE = ".voxdeck_launcher"

    internal fun resolveLauncherRelativePath(gameDir: File, recipe: AudiogameRecipe): String? {
        val allExes = gameDir.walkTopDown().maxDepth(4)
            .filter { it.isFile && it.name.endsWith(".exe", ignoreCase = true) }
            .filterNot { it.name.startsWith("unins", ignoreCase = true) }
            .toList()
        if (allExes.isEmpty()) return null

        val rootPath = gameDir.canonicalFile.toPath()
        fun relOf(file: File): String =
            rootPath.relativize(file.canonicalFile.toPath()).toString().replace('\\', '/')

        // 1. Exact filename match against recipe.launcherExe (e.g. "Crazy Party.exe").
        val recipeExeName = recipe.launcherExe
            .replace('\\', '/')
            .substringAfterLast('/')
            .trim()
        if (recipeExeName.endsWith(".exe", ignoreCase = true)) {
            val exact = allExes.firstOrNull { it.name.equals(recipeExeName, ignoreCase = true) }
            if (exact != null) return relOf(exact)
        }

        // 2. Match normalized recipe name/id against executable base name.
        fun norm(s: String): String = s.lowercase().replace(Regex("[^a-z0-9]"), "")
        val targetNames = setOf(norm(recipe.name), norm(recipe.id)).filter { it.isNotEmpty() }
        val nameMatch = allExes.firstOrNull { norm(it.nameWithoutExtension) in targetNames }
        if (nameMatch != null) return relOf(nameMatch)

        // 3. Single non-helper executable.
        val nonHelpers = allExes.filterNot { isHelperExecutableName(it.name) }
        if (nonHelpers.size == 1) return relOf(nonHelpers.first())
        if (allExes.size == 1) return relOf(allExes.first())
        return null
    }

    internal fun isHelperExecutableName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("unins") ||
            lower == "server.exe" ||
            lower.contains("convert") ||
            lower.startsWith("upnpc") ||
            lower.contains("crash") ||
            lower.contains("updater") ||
            lower.contains("vcredist") ||
            lower.contains("dxsetup") ||
            lower.startsWith("redist")
    }

    private fun resolveAndWriteLauncherHint(gameDir: File, recipe: AudiogameRecipe) {
        val rel = resolveLauncherRelativePath(gameDir, recipe) ?: return
        try {
            File(gameDir, LAUNCHER_HINT_FILE).writeText(rel)
            Timber.i("[VoxDeckAGM] Recorded launcher hint for %s -> %s", recipe.id, rel)
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckAGM] Could not write launcher hint in %s", gameDir.absolutePath)
        }
    }

    /**
     * Inspects a Windows PE file header to determine whether it is 64-bit (AMD64 / ARM64)
     * or 32-bit (x86). Returns null if the file is not a readable PE image.
     */
    internal fun isPe64Bit(file: File): Boolean? {
        if (!file.isFile || file.length() < 64) return null
        return try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                if (raf.read() != 'M'.code || raf.read() != 'Z'.code) return null
                raf.seek(0x3C)
                val b0 = raf.read()
                val b1 = raf.read()
                val b2 = raf.read()
                val b3 = raf.read()
                if (b0 < 0 || b1 < 0 || b2 < 0 || b3 < 0) return null
                val peOffset = (b0 and 0xFF) or
                    ((b1 and 0xFF) shl 8) or
                    ((b2 and 0xFF) shl 16) or
                    ((b3 and 0xFF) shl 24)
                if (peOffset <= 0 || peOffset + 6L > raf.length()) return null
                raf.seek(peOffset.toLong())
                if (raf.read() != 'P'.code || raf.read() != 'E'.code || raf.read() != 0 || raf.read() != 0) {
                    return null
                }
                val m0 = raf.read()
                val m1 = raf.read()
                if (m0 < 0 || m1 < 0) return null
                val machine = (m0 and 0xFF) or ((m1 and 0xFF) shl 8)
                when (machine) {
                    0x8664, 0xAA64 -> true
                    0x014C -> false
                    else -> null
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckAGM] Could not inspect PE arch for %s", file.absolutePath)
            null
        }
    }

    fun patchBundledSpeechDlls(context: Context, gameDir: File) {
        gameDir.walkTopDown().maxDepth(6).filter { it.isFile }.forEach { file ->
            val lower = file.name.lowercase()
            val backup = File(file.parentFile, "${file.name}.voxdeck.orig")
            val assetPath = when (lower) {
                "nvdacontrollerclient32.dll" -> "$SPEECH_ASSET_ROOT/x86/nvdaControllerClient32.dll"
                "nvdacontrollerclient64.dll" -> "$SPEECH_ASSET_ROOT/x64/nvdaControllerClient64.dll"
                "tolk.dll" -> {
                    val archProbeFile = if (backup.isFile) backup else file
                    val is64 = isPe64Bit(archProbeFile) ?: false
                    if (is64) "$SPEECH_ASSET_ROOT/x64/Tolk.dll" else "$SPEECH_ASSET_ROOT/x86/Tolk.dll"
                }
                else -> null
            } ?: return@forEach

            try {
                if (!backup.exists()) {
                    file.copyTo(backup, overwrite = false)
                }
                context.assets.open(assetPath).use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
                Timber.i("[VoxDeckAGM] Patched %s with %s", file.absolutePath, assetPath)
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckAGM] Could not patch speech DLL %s", file.absolutePath)
            }
        }
    }
}
