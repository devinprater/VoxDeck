package app.gamenative.accessibility.agm

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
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
    private const val BASS_SHIM_ASSET = "voxdeck/bass-fix/x64/bass.dll"

    fun gamesRootDir(context: Context, collectionDirName: String = "Audiogames"): File {
        // Store games on internal ext4/f2fs storage instead of FUSE /storage/emulated/0
        // to avoid Android 14+ FUSE ENOTCONN (error=107) failures when launching Wine.
        return File(context.filesDir, "VoxDeck/$collectionDirName").apply { mkdirs() }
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

    fun gameInstallDir(
        context: Context,
        recipe: AudiogameRecipe,
        collectionDirName: String = "Audiogames",
    ): File =
        File(gamesRootDir(context, collectionDirName), recipe.id)

    fun isInstalled(
        context: Context,
        recipe: AudiogameRecipe,
        collectionDirName: String = "Audiogames",
    ): Boolean {
        val dir = gameInstallDir(context, recipe, collectionDirName)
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
        collectionDirName: String = "Audiogames",
        cacheDirName: String = "voxdeck-agm",
        onProgress: (status: String) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (recipe.downloads.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("This recipe requires manual game files."))
        }

        val targetDir = gameInstallDir(context, recipe, collectionDirName).apply { mkdirs() }
        val cacheDir = File(context.cacheDir, "$cacheDirName/${recipe.id}").apply { mkdirs() }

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
                        extractSevenZSafely(context, file, targetDir)
                    }
                    lower.endsWith(".exe") || lower.endsWith(".msi") -> {
                        // A few "installers" are really archives upstream Audiogame
                        // Manager unpacks with 7-Zip instead of running (the Bokurano
                        // Daibouken series, Light Battles): their setup window is an
                        // unpacker prompt a blind player cannot use, and the recipe's
                        // own launcher only exists after extraction. Unpack those at
                        // install time; stage the rest for the silent-install runner.
                        val extractRel = sevenZExtractionTarget(recipe)
                        val extracted = extractRel != null && runCatching {
                            onProgress("Extracting ${file.name}")
                            extractSevenZSafely(context, file, File(targetDir, extractRel))
                        }.onFailure { e ->
                            Timber.w(e, "[VoxDeckAGM] 7z extraction failed for %s; staging installer instead", recipe.id)
                        }.isSuccess && resolveLauncherRelativePath(targetDir, recipe) != null
                        if (!extracted) {
                            onProgress("Staging installer ${file.name}")
                            file.copyTo(File(targetDir, file.name), overwrite = true)
                        }
                    }
                    else -> {
                        file.copyTo(File(targetDir, file.name), overwrite = true)
                    }
                }
            }

            // Replace any bundled nvdaControllerClient / Tolk DLLs inside the game directory with VoxDeck's bridge DLLs.
            val patchedSpeechDlls = patchBundledSpeechDlls(context, targetDir)
            if (patchedSpeechDlls > 0) {
                Timber.i(
                    "[VoxDeckAGM] Patched %d bundled speech DLL(s) for %s in %s",
                    patchedSpeechDlls,
                    recipe.id,
                    targetDir.absolutePath,
                )
            }
            // Swap the game's own x64 BASS DLL for VoxDeck's update-retry shim when the recipe opts in.
            applyRecipeAudioFix(context, targetDir, recipe)

            // Record the preferred launcher executable relative path for multi-EXE games.
            resolveAndWriteLauncherHint(targetDir, recipe)

            // Recipe runtimes (winetricks verbs) cannot be applied here:
            // installing them needs a Wine session, which only exists at
            // launch time (see AgmRuntimeInstaller). Say so now, so the
            // first launch's setup time does not read as a hang.
            val runtimePlan = AgmWinetricks.plan(recipe)
            if (runtimePlan.toApply.isNotEmpty()) {
                onProgress(
                    "Finished installing ${recipe.name}. The Windows runtimes it needs (" +
                        runtimePlan.toApply.joinToString(", ") { it.displayName } +
                        ") will be set up the first time you play.",
                )
            } else {
                onProgress("Finished installing ${recipe.name}")
            }
            Result.success(targetDir)
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckAGM] Install failed for %s", recipe.name)
            Result.failure(e)
        }
    }

    /**
     * Some installer recipes are not installers to run at all: upstream Audiogame Manager
     * unpacks them with 7-Zip into the Wine prefix (the Bokurano Daibouken series,
     * Light Battles). The recipe's winetricks tokens are the tokenized shell command,
     * e.g. [install_with_progress, 7z, Extracting, game, files..., x,
     * -o"$WINEPREFIX/drive_c/nyanchangame/bk3", <archive>]. Returns the extraction
     * destination relative to the game folder (the drive_c-relative path), or null when
     * the recipe runs its installer instead.
     */
    internal fun sevenZExtractionTarget(recipe: AudiogameRecipe): String? {
        if (recipe.installType != "installer_exe") return null
        val tokens = recipe.winetricks
        if ("7z" !in tokens) return null
        val oIdx = tokens.indexOfFirst { it.startsWith("-o") && it.contains("\$WINEPREFIX/drive_c/") }
        if (oIdx < 0) return null
        val first = tokens[oIdx].substringAfter("\$WINEPREFIX/drive_c/")
            .removePrefix("\"").removeSuffix("\"")
        val parts = mutableListOf(first)
        for (i in oIdx + 1 until tokens.size) {
            val t = tokens[i]
            // A new switch (e.g. a -p password) or the archive argument ends the path.
            if (t.startsWith("-")) break
            if (t.endsWith(".7z", ignoreCase = true) ||
                t.endsWith(".zip", ignoreCase = true) ||
                t.endsWith(".rar", ignoreCase = true)
            ) break
            parts += t.removeSuffix("\"")
        }
        val rel = parts.joinToString(" ").replace('\\', '/').trim().trimEnd('/')
        if (rel.isEmpty() || rel.startsWith("/")) return null
        if (rel.split('/').any { it == ".." || it.isEmpty() }) return null
        return rel
    }

    internal fun downloadWithFallback(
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
        // HttpURLConnection follows same-protocol redirects on its own but
        // refuses http <-> https hops (it hands back the 301 instead), and
        // several catalog hosts now redirect http to https. Follow those
        // redirects manually, up to a small hop limit.
        var currentUrl = urlStr
        var redirects = 0
        while (true) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "VoxDeck/0.1 (Android)")
            }
            try {
                val code = conn.responseCode
                if (code in REDIRECT_CODES) {
                    val location = conn.getHeaderField("Location")
                    if (location.isNullOrBlank() || redirects >= MAX_DOWNLOAD_REDIRECTS) {
                        throw IllegalStateException("HTTP " + code + " for " + urlStr)
                    }
                    redirects++
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP " + code + " for " + urlStr)
                }
                val total = conn.contentLengthLong
                var readTotal = 0L
                var lastMilestone = -1
                val tmp = File(destination.parentFile, destination.name + ".part")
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
                return
            } finally {
                conn.disconnect()
            }
        }
    }

    private val WINDOWS_ABSOLUTE_PATH = Regex("^[A-Za-z]:")

    /**
     * Extracts [zipFile] into [targetDir]. ZIP entry names can use either '/' or '\\'
     * as the separator (some Windows-built ZIPs use only backslashes). Entries that
     * resolve outside [targetDir] after normalisation are skipped.
     */
    internal fun extractZipSafely(zipFile: File, targetDir: File) {
        val canonicalRoot = targetDir.canonicalFile.toPath()
        targetDir.mkdirs()
        ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                try {
                    val normalizedName = entry.name.replace('\\', '/')
                    val isDirectory = entry.isDirectory || normalizedName.endsWith("/")
                    val relativeName = normalizedName.trimEnd('/')
                    if (relativeName.isEmpty()) continue
                    val relativePath = runCatching { Paths.get(relativeName).normalize() }.getOrNull()
                    if (relativePath == null ||
                        relativePath.isAbsolute ||
                        relativePath.startsWith("..") ||
                        relativePath.toString().isEmpty() ||
                        WINDOWS_ABSOLUTE_PATH.containsMatchIn(relativeName)
                    ) {
                        Timber.w("[VoxDeckAGM] Skipping unsafe zip entry: %s", entry.name)
                        continue
                    }
                    val outFile = canonicalRoot.resolve(relativePath).normalize().toFile()
                    if (!outFile.canonicalFile.toPath().startsWith(canonicalRoot)) {
                        Timber.w("[VoxDeckAGM] Skipping unsafe zip entry: %s", entry.name)
                        continue
                    }
                    if (isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            zis.copyTo(out)
                        }
                    }
                } finally {
                    zis.closeEntry()
                }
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

    /**
     * Extracts a .7z archive into [targetDir], refusing entries that would
     * escape the target directory (zip-slip guard).
     *
     * Many audiogame .7z files are packed with the BCJ2 filter in deep
     * coder cascades that only genuine 7-Zip code can decode: Apache
     * Commons Compress rejects their multi-stream folders, libarchive
     * reports them as damaged, and py7zr caps the filter cascade below
     * what these archives use (all three verified against Bop It Emulator
     * and Tomb Hunter, 2026-11-29). Extraction therefore prefers the
     * bundled 7zz binary (official 7-Zip, cross-compiled for Android; see
     * app/src/main/cpp/voxdeck7zz/README.md), then falls back to
     * libarchive, then to Commons Compress.
     */
    private fun extractSevenZSafely(context: Context, archiveFile: File, targetDir: File) {
        val tool = File(context.applicationInfo.nativeLibraryDir, SEVENZZ_LIB_NAME)
        if (tool.isFile) {
            try {
                extractSevenZWithBundled7zz(tool, archiveFile, targetDir)
                return
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckAGM] bundled 7zz failed for %s; trying libarchive", archiveFile.name)
            }
        }
        try {
            extractSevenZWithLibarchive(archiveFile, targetDir)
        } catch (e: Exception) {
            Timber.w(
                e,
                "[VoxDeckAGM] libarchive 7z extraction failed for %s; retrying with Commons Compress",
                archiveFile.name,
            )
            extractSevenZWithCommonsCompress(archiveFile, targetDir)
        }
    }

    private fun extractSevenZWithBundled7zz(tool: File, archiveFile: File, targetDir: File) {
        val password = sevenZPasswordFor(archiveFile.name)
        val listArgs = mutableListOf(tool.path, "l", "-slt")
        if (password != null) listArgs += "-p" + password
        listArgs += archiveFile.path
        val paths = parseSevenZzListPaths(runSevenZz(listArgs))
        if (paths.isEmpty()) throw IOException("7zz listed no entries in " + archiveFile.name)
        for (entryPath in paths) {
            if (isUnsafeSevenZPath(entryPath)) {
                throw IOException("Unsafe 7z entry path: " + entryPath)
            }
        }
        val extractArgs = mutableListOf(tool.path, "x", "-y", "-aoa", "-o" + targetDir.path)
        if (password != null) extractArgs += "-p" + password
        extractArgs += "--"
        extractArgs += archiveFile.path
        runSevenZz(extractArgs, okExitCodes = setOf(0, 1))
    }

    internal fun runSevenZz(args: List<String>, okExitCodes: Set<Int> = setOf(0)): String {
        val process = ProcessBuilder(args)
            .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            .redirectErrorStream(true)
            .start()
        val output = StringBuilder()
        val reader = Thread {
            process.inputStream.bufferedReader().forEachLine { line ->
                synchronized(output) {
                    if (output.length < 8 * 1024 * 1024) output.appendLine(line)
                }
            }
        }
        reader.start()
        if (!process.waitFor(SEVENZZ_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            throw IOException("7zz timed out")
        }
        reader.join(5000)
        val code = process.exitValue()
        val text = output.toString()
        if (code !in okExitCodes) {
            throw IOException("7zz failed (" + code + "): " + text.trim().takeLast(500))
        }
        return text
    }

    /**
     * Parses the entry paths out of 7zz l -slt output. Item blocks start
     * after the ---------- separator line; each carries a Path = line.
     */
    internal fun parseSevenZzListPaths(listing: String): List<String> {
        val itemsSection = listing.substringAfter("\n----------", "")
        if (itemsSection.isEmpty()) return emptyList()
        return itemsSection.lineSequence()
            .filter { it.startsWith("Path = ") }
            .map { it.removePrefix("Path = ").trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }

    /** True when a 7z entry path would land outside the extraction root. */
    internal fun isUnsafeSevenZPath(path: String): Boolean {
        val normalized = path.replace(0x5C.toChar(), 0x2F.toChar())
        if (normalized.startsWith("/")) return true
        if (normalized.length >= 2 && normalized[1] == 0x3A.toChar()) return true
        return normalized.split(0x2F.toChar()).any { it == ".." }
    }

    private fun extractSevenZWithLibarchive(archiveFile: File, targetDir: File) {
        val canonicalRoot = targetDir.canonicalFile.path + File.separator
        val password = sevenZPasswordFor(archiveFile.name)
        val archive = try {
            Archive.readNew()
        } catch (e: LinkageError) {
            throw IOException("libarchive is not available on this device", e)
        }
        try {
            Archive.setCharset(archive, Charsets.UTF_8.name().toByteArray(Charsets.UTF_8))
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormat7zip(archive)
            if (password != null) {
                Archive.readAddPassphrase(archive, password.toByteArray(Charsets.UTF_8))
            }
            Archive.readOpenFileName(
                archive,
                archiveFile.absolutePath.toByteArray(Charsets.UTF_8),
                1024L * 1024L,
            )
            val buffer = ByteBuffer.allocateDirect(1024 * 1024)
            while (true) {
                val entry = try {
                    Archive.readNextHeader(archive)
                } catch (e: ArchiveException) {
                    if (e.code == Archive.ERRNO_EOF) break else throw e
                }
                if (entry == 0L) break
                val entryName = ArchiveEntry.pathnameUtf8(entry)
                    ?: ArchiveEntry.pathname(entry)?.toString(Charsets.UTF_8)
                    ?: throw IOException("7z archive contains an entry without a path")
                val outFile = File(targetDir, entryName)
                if (!outFile.canonicalFile.path.startsWith(canonicalRoot)) {
                    Timber.w("[VoxDeckAGM] Skipping unsafe 7z entry: %s", entryName)
                    continue
                }
                when (ArchiveEntry.filetype(entry)) {
                    ArchiveEntry.AE_IFDIR -> outFile.mkdirs()
                    ArchiveEntry.AE_IFREG, 0 -> {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                buffer.clear()
                                try {
                                    Archive.readData(archive, buffer)
                                } catch (e: ArchiveException) {
                                    if (e.code == Archive.ERRNO_EOF) break else throw e
                                }
                                val read = buffer.position()
                                if (read <= 0) break
                                buffer.flip()
                                while (buffer.hasRemaining()) {
                                    out.channel.write(buffer)
                                }
                            }
                        }
                    }
                    else -> Timber.w("[VoxDeckAGM] Skipping unsupported 7z entry type: %s", entryName)
                }
            }
        } finally {
            runCatching { Archive.readClose(archive) }
            runCatching { Archive.readFree(archive) }
        }
    }

    private fun extractSevenZWithCommonsCompress(archiveFile: File, targetDir: File) {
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

    private const val MAX_DOWNLOAD_REDIRECTS = 5
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    private const val SEVENZZ_LIB_NAME = "libvoxdeck7zz.so"
    private const val SEVENZZ_TIMEOUT_MINUTES = 15L

    const val LAUNCHER_HINT_FILE = ".voxdeck_launcher"

    /**
     * File names of the recipe's downloadable installers for installer_exe recipes. They are
     * setup programs, not the game, and must never be recorded as the launcher hint.
     */
    internal fun recipeInstallerExeNames(recipe: AudiogameRecipe): Set<String> {
        if (recipe.installType != "installer_exe") return emptySet()
        return recipe.downloads
            .mapIndexed { idx, url -> filenameForUrl(url, "${recipe.id}_$idx.bin") }
            .filter { it.endsWith(".exe", ignoreCase = true) }
            .map { it.lowercase() }
            .toSet()
    }

    internal fun resolveLauncherRelativePath(gameDir: File, recipe: AudiogameRecipe): String? {
        val installerNames = recipeInstallerExeNames(recipe)
        val allExes = gameDir.walkTopDown().maxDepth(4)
            .filter { it.isFile && it.name.endsWith(".exe", ignoreCase = true) }
            .filterNot { it.name.startsWith("unins", ignoreCase = true) }
            .filterNot { it.name.lowercase() in installerNames }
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
     * Refreshes the game folder's launcher hint after an installed game was found. A launcher
     * inside the game folder replaces the hint; an installed game that lives in the Wine prefix
     * (Program Files) removes a stale hint (for example one left pointing at the installer), so
     * auto-detection can never start the setup program again.
     */
    internal fun updateLauncherHintAfterInstall(gameDir: File, recipe: AudiogameRecipe, installed: File?): String? {
        val hint = File(gameDir, LAUNCHER_HINT_FILE)
        val installedInside = installed != null && runCatching {
            installed.canonicalFile.startsWith(gameDir.canonicalFile)
        }.getOrDefault(false)
        val rel = if (installedInside) {
            runCatching {
                gameDir.canonicalFile.toPath()
                    .relativize(installed!!.canonicalFile.toPath())
                    .toString()
                    .replace(File.separatorChar, '/')
            }.getOrNull()
        } else {
            resolveLauncherRelativePath(gameDir, recipe)
        }
        if (rel != null) {
            return runCatching {
                hint.writeText(rel)
                Timber.i("[VoxDeckAGM] Updated launcher hint for %s -> %s", recipe.id, rel)
                rel
            }.getOrNull()
        }
        runCatching { hint.delete() }
        return null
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

    /** Result of one bounded background scan of the Wine prefix for bundled speech DLLs. */
    data class PrefixSpeechPatchResult(
        val dirsVisited: Int,
        val foundDirs: Int,
        val patched: Int,
        val timedOut: Boolean,
        val elapsedMs: Long,
    )

    /** Time and directory budget for a prefix scan. Never used on the launch thread. */
    internal class PrefixScanBudget(
        private val deadlineMs: Long,
        private val nowMs: () -> Long,
        private val maxDirs: Int,
    ) {
        var dirsVisited: Int = 0
            private set
        var timedOut: Boolean = false
            private set

        fun exhausted(): Boolean {
            if (timedOut) return true
            if (dirsVisited >= maxDirs || nowMs() >= deadlineMs) {
                timedOut = true
                return true
            }
            return false
        }

        fun visit() {
            dirsVisited++
        }
    }

    /**
     * Finds bundled speech library folders under a Wine prefix: accessible_output2 packages and
     * TolkLibs folders that mods such as Super Auto Pets Accessibility extract on first launch.
     * Those libraries load nvdaControllerClient/Tolk beside themselves instead of from system32.
     * The Windows and VoxDeck folders are skipped so only application files are considered. When
     * [budget] is supplied the walk stops as soon as its deadline or directory limit is reached.
     */
    internal fun findAccessibleOutput2Dirs(
        driveC: File,
        maxDepth: Int = 6,
        budget: PrefixScanBudget? = null,
    ): List<File> {
        if (budget?.exhausted() == true) return emptyList()
        val topDirs = driveC.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        val skipTop = setOf(
            "windows", "voxdeck", "dosdevices", "programdata",
            "\$recycle.bin", "system volume information",
        )
        val found = mutableListOf<File>()
        fun walk(dir: File, depth: Int): Boolean {
            if (budget?.exhausted() == true) return false
            budget?.visit()
            val children = dir.listFiles() ?: return true
            for (child in children.sortedBy { it.name.lowercase() }) {
                if (budget?.exhausted() == true) return false
                if (!child.isDirectory) continue
                if (child.name.equals("accessible_output2", ignoreCase = true) ||
                    child.name.equals("TolkLibs", ignoreCase = true)
                ) {
                    found.add(child)
                    continue
                }
                if (depth >= maxDepth) continue
                if (runCatching { java.nio.file.Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)) continue
                if (!walk(child, depth + 1)) return false
            }
            return true
        }
        for (top in topDirs) {
            if (budget?.exhausted() == true) break
            if (top.name.lowercase() in skipTop) continue
            if (!walk(top, 0)) break
        }
        return found
    }

    /**
     * Bounded prefix scan for bundled speech DLLs. Call only from a background thread; never from
     * the launch thread. The time budget is checked between every directory and before each
     * patch, and [onStep] logs the start and end of every step.
     */
    internal fun patchBundledSpeechDllsInPrefix(
        context: Context,
        driveC: File,
        timeoutMs: Long = 2_000L,
        maxDirs: Int = 20_000,
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
        onStep: (String) -> Unit = {},
    ): PrefixSpeechPatchResult {
        val started = nowMs()
        val budget = PrefixScanBudget(started + timeoutMs, nowMs, maxDirs)
        onStep("scan start driveC=${driveC.absolutePath} timeoutMs=$timeoutMs maxDirs=$maxDirs")
        val dirs = findAccessibleOutput2Dirs(driveC, budget = budget)
        onStep(
            "scan end elapsed=${nowMs() - started}ms dirs=${budget.dirsVisited} found=${dirs.size} " +
                "timedOut=${budget.timedOut}",
        )
        var patched = 0
        for (dir in dirs) {
            if (budget.exhausted()) break
            val patchStarted = nowMs()
            onStep("patch start dir=${dir.absolutePath}")
            val count = patchBundledSpeechDlls(context, dir, shouldStop = { budget.exhausted() })
            patched += count
            onStep("patch end dir=${dir.absolutePath} patched=$count elapsed=${nowMs() - patchStarted}ms")
        }
        val result = PrefixSpeechPatchResult(
            dirsVisited = budget.dirsVisited,
            foundDirs = dirs.size,
            patched = patched,
            timedOut = budget.timedOut,
            elapsedMs = nowMs() - started,
        )
        onStep(
            "scan done elapsed=${result.elapsedMs}ms dirs=${result.dirsVisited} " +
                "found=${result.foundDirs} patched=${result.patched} timedOut=${result.timedOut}",
        )
        return result
    }

    fun patchBundledSpeechDlls(
        context: Context,
        gameDir: File,
        shouldStop: () -> Boolean = { false },
        throwOnFailure: Boolean = false,
    ): Int {
        var patched = 0
        for (file in gameDir.walkTopDown().maxDepth(6).filter { it.isFile }) {
            if (shouldStop()) break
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
            } ?: continue

            try {
                val bytes = context.assets.open(assetPath).use { it.readBytes() }
                if (file.length() == bytes.size.toLong() &&
                    runCatching { file.readBytes().contentEquals(bytes) }.getOrDefault(false)) {
                    continue
                }
                if (!backup.exists()) {
                    file.copyTo(backup, overwrite = false)
                }
                val temp = File(file.parentFile, ".${file.name}.voxdeck.tmp")
                try {
                    temp.writeBytes(bytes)
                    if (!temp.renameTo(file)) file.writeBytes(bytes)
                } finally {
                    temp.delete()
                }
                patched++
                Timber.i("[VoxDeckAGM] Patched %s with %s", file.absolutePath, assetPath)
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckAGM] Could not patch speech DLL %s", file.absolutePath)
                if (throwOnFailure) {
                    throw IllegalStateException("Could not patch speech DLL ${file.absolutePath}: ${e.message}", e)
                }
            }
        }
        return patched
    }

    /**
     * Writes VoxDeck's speech bridge DLLs into a speech folder that a mod fills at runtime, such as
     * Mods/TolkLibs. Existing stock DLLs are replaced with the original kept beside them as
     * `<name>.voxdeck.orig`. Missing files are written too: SuperAutoAccessibility only extracts
     * an embedded stock DLL when it is absent, so pre-seeding makes it load the bridge instead.
     * Throws if a file cannot be written, so the caller cannot report a silent partial patch.
     */
    internal fun ensureBundledSpeechDlls(
        context: Context,
        speechDir: File,
        is64Bit: Boolean = true,
    ): Int {
        if (!speechDir.isDirectory && !speechDir.mkdirs()) {
            throw IllegalStateException("Could not create speech DLL folder ${speechDir.absolutePath}")
        }
        val archRoot = if (is64Bit) "$SPEECH_ASSET_ROOT/x64" else "$SPEECH_ASSET_ROOT/x86"
        val targets = if (is64Bit) {
            listOf(
                "nvdaControllerClient64.dll" to "$archRoot/nvdaControllerClient64.dll",
                "Tolk.dll" to "$archRoot/Tolk.dll",
            )
        } else {
            listOf(
                "nvdaControllerClient32.dll" to "$archRoot/nvdaControllerClient32.dll",
                "Tolk.dll" to "$archRoot/Tolk.dll",
            )
        }
        var updated = 0
        for ((name, assetPath) in targets) {
            val bytes = context.assets.open(assetPath).use { it.readBytes() }
            val target = File(speechDir, name)
            val matches = target.isFile && target.length() == bytes.size.toLong() &&
                runCatching { target.readBytes().contentEquals(bytes) }.getOrDefault(false)
            if (matches) continue
            val backup = File(speechDir, "${target.name}.voxdeck.orig")
            if (target.isFile && !backup.exists()) {
                target.copyTo(backup, overwrite = false)
            }
            val temp = File(speechDir, ".${target.name}.voxdeck.tmp")
            try {
                temp.writeBytes(bytes)
                if (!temp.renameTo(target)) target.writeBytes(bytes)
            } finally {
                temp.delete()
            }
            if (!target.isFile || target.length() != bytes.size.toLong() ||
                !target.readBytes().contentEquals(bytes)) {
                throw IllegalStateException(
                    "Speech bridge DLL $assetPath was not written to ${target.absolutePath}",
                )
            }
            updated++
            Timber.i("[VoxDeckAGM] Prepared %s with %s", target.absolutePath, assetPath)
        }
        return updated
    }

    /**
     * Applies recipe-flagged audio fixes. For now this is the BASS update retry shim: games that
     * bundle sound_lib call BASS_ChannelUpdate while BASS's automatic update thread is updating the
     * same stream, which fails with error 14 (BASS_ERROR_ALREADY) on PulseAudio.
     */
    fun applyRecipeAudioFix(context: Context, gameDir: File, recipe: AudiogameRecipe): Int {
        if (!recipe.bassUpdateRetry) return 0
        return patchBassUpdateDll(context, gameDir)
    }

    /**
     * Replaces the game's own 64-bit sound_lib `bass.dll` with VoxDeck's small shim and keeps the
     * original beside it as `bass_real.dll`. The shim forwards every BASS export to that original
     * and retries `BASS_ChannelUpdate` on error 14. No BASS code is redistributed.
     */
    fun patchBassUpdateDll(context: Context, gameDir: File): Int {
        if (!gameDir.isDirectory) return 0
        val wrapper = try {
            context.assets.open(BASS_SHIM_ASSET).use { it.readBytes() }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckAGM] Could not read %s", BASS_SHIM_ASSET)
            return 0
        }
        var patched = 0
        for (file in gameDir.walkTopDown().maxDepth(7).filter { it.isFile }) {
            if (!file.name.equals("bass.dll", ignoreCase = true)) continue
            val parent = file.parentFile?.absolutePath?.replace('\\', '/')?.lowercase() ?: continue
            if (!parent.endsWith("/sound_lib/lib/x64")) continue
            if (patchBassUpdateDllFile(file, wrapper)) patched++
        }
        return patched
    }

    internal fun patchBassUpdateDllFile(file: File, wrapper: ByteArray): Boolean {
        if (!file.isFile) return false
        val dir = file.parentFile ?: return false
        return try {
            val current = file.readBytes()
            if (current.contentEquals(wrapper)) return false
            // Only swap the game's 64-bit BASS; leave 32-bit files alone.
            if (isPe64Bit(file) != true) return false
            val real = File(dir, "bass_real.dll")
            if (!real.isFile || !real.readBytes().contentEquals(current)) {
                val realTemp = File(dir, ".bass_real.dll.voxdeck.tmp")
                try {
                    realTemp.writeBytes(current)
                    if (!realTemp.renameTo(real)) real.writeBytes(current)
                } finally {
                    realTemp.delete()
                }
            }
            val temp = File(dir, ".bass.dll.voxdeck.tmp")
            try {
                temp.writeBytes(wrapper)
                if (!temp.renameTo(file)) file.writeBytes(wrapper)
            } finally {
                temp.delete()
            }
            Timber.i("[VoxDeckAGM] Patched %s with %s", file.absolutePath, BASS_SHIM_ASSET)
            true
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckAGM] Could not patch BASS DLL %s", file.absolutePath)
            false
        }
    }
}
