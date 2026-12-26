package app.gamenative.accessibility.hearthstone

import android.content.Context
import app.gamenative.accessibility.agm.AudiogameInstaller
import app.gamenative.accessibility.mods.AccessibilityModInstaller
import app.gamenative.accessibility.mods.AccessibilityModRecipe
import app.gamenative.accessibility.mods.InstalledModRecord
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber

/**
 * Hearthstone Access, the community screen reader patch for Hearthstone. It is not a loader mod:
 * the community's `pre_patch.zip` holds a `patch` folder (`Accessibility`, `Hearthstone_Data`,
 * `Strings`) whose files copy over the installed game folder. Only the files in that folder are
 * copied; every other game file is left exactly as it is.
 *
 * The community patch is always tried, even when the installed build is not the one the latest
 * release lists: the channel API's version and `Assembly-CSharp.dll` SHA-256 are used only for
 * one short warning line. The patch is refused only for real failures: a missing game folder, a
 * failed download, or a zip with no Hearthstone patch files.
 */
object HearthstoneAccess {
    const val RECIPE_ID = "hearthstone-access"
    const val WARNING_BUILD_NOT_LISTED = "Build not listed for this patch, trying anyway."
    const val RECORD_FILE = ".hearthstone-access.json"
    const val BACKUP_DIR = ".voxdeck_hsa_backup"
    const val STAGE_DIR = ".voxdeck_hsa_stage"
    const val DISABLED_MARKER = ".voxdeck_hsa_disabled"
    const val CHANNELS_URL = "https://hearthstoneaccess.com/api/v1/release-channels"
    const val PATCH_URL = "https://hearthstoneaccess.com/files/pre_patch.zip"
    const val PATCH_DOWNLOAD_ATTEMPTS = 20
    private const val RETRY_BASE_MS = 5_000L
    private const val RETRY_MAX_MS = 60_000L
    private const val ASSEMBLY_REL = "Hearthstone_Data/Managed/Assembly-CSharp.dll"

    data class Release(
        val version: String,
        val accessibilityVersion: Int,
        val assemblySha256: String,
        val url: String,
    )

    data class Build(val version: String, val buildKey: String, val product: String)

    data class PatchRecord(
        val buildKey: String,
        val version: String,
        val accessibilityVersion: Int,
        val patchedAtMs: Long,
        /** SHA-256 of the game's unpatched Assembly-CSharp.dll this patch was made for. */
        val unpatchedSha256: String = "",
        /** Relative path to the SHA-256 of each file the patch wrote, to recognise our own files later. */
        val files: Map<String, String> = emptyMap(),
    )

    data class Applied(
        val added: List<String>,
        val backedUp: List<String>,
        val files: Map<String, String> = emptyMap(),
    )

    /** Reads `.build.info`: the column names from its header, Hearthstone's row by product. */
    fun buildInfo(gameDir: File, product: String = "hsb"): Build? {
        val file = File(gameDir, ".build.info")
        if (!file.isFile) return null
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrNull() ?: return null
        if (lines.size < 2) return null
        val names = lines[0].split('|').map { it.substringBefore('!').trim() }
        val rows = lines.drop(1).filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('|') }
        fun value(row: List<String>, name: String): String = names.indexOf(name).let { if (it >= 0) row.getOrElse(it) { "" }.trim() else "" }
        val row = rows.firstOrNull { value(it, "Product").equals(product, true) }
            ?: rows.firstOrNull { value(it, "Product").equals("hs_beta", true) || value(it, "Product").equals("WTCG", true) }
            ?: return null
        val version = value(row, "Version")
        val key = value(row, "Build Key")
        if (version.isEmpty()) return null
        return Build(version = version, buildKey = key, product = value(row, "Product"))
    }

    fun isHearthstone(gameDir: File): Boolean {
        if (!gameDir.isDirectory) return false
        val info = buildInfo(gameDir)
        if (info != null && info.product.lowercase(Locale.ROOT) in setOf("hsb", "hs_beta", "wtcg")) return true
        return File(gameDir, "Hearthstone.exe").isFile && File(gameDir, "Hearthstone_Data").isDirectory
    }

    fun sha256(file: File): String? {
        if (!file.isFile) return null
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
        }.getOrNull()
    }

    /** Relative path of the installed game's Assembly-CSharp.dll, spelled with the folder names on disk. */
    fun assemblyRel(gameDir: File): String = resolveTarget(gameDir, ASSEMBLY_REL)

    fun assemblySha256(gameDir: File): String? = sha256(File(gameDir, assemblyRel(gameDir)))

    /** Whether the release lists this build: same version and the unpatched DLL's SHA-256. */
    fun matches(release: Release, build: Build, assemblySha256: String?): Boolean =
        release.version == build.version && assemblySha256 != null && release.assemblySha256.equals(assemblySha256, ignoreCase = true)

    /**
     * True when the latest release does not list the installed build: another game version, no
     * readable `.build.info`, or another `Assembly-CSharp.dll` SHA-256 (unless that DLL is this
     * app's own patch of the same build). Used only to speak a warning; it never stops a patch.
     */
    fun buildNotListed(
        release: Release?,
        build: Build?,
        assemblySha256: String?,
        ourPatchOnSameBuild: Boolean,
    ): Boolean {
        if (release == null) return false
        if (build == null) return true
        if (release.version != build.version) return true
        return !ourPatchOnSameBuild && !matches(release, build, assemblySha256)
    }

    fun readRecord(gameDir: File): PatchRecord? {
        val file = File(gameDir, RECORD_FILE)
        if (!file.isFile) return null
        return runCatching {
            val json = JSONObject(file.readText())
            val version = json.optString("version")
            val key = json.optString("buildKey")
            if (version.isEmpty() || key.isEmpty()) {
                null
            } else {
                val filesObj = json.optJSONObject("files")
                val files = LinkedHashMap<String, String>()
                if (filesObj != null) {
                    val keys = filesObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = filesObj.optString(k)
                        if (k.isNotEmpty() && v.isNotEmpty()) files[k] = v
                    }
                }
                PatchRecord(
                    buildKey = key,
                    version = version,
                    accessibilityVersion = json.optInt("accessibilityVersion"),
                    patchedAtMs = json.optLong("patchedAtMs"),
                    unpatchedSha256 = json.optString("unpatchedSha256"),
                    files = files,
                )
            }
        }.getOrNull()
    }

    fun writeRecord(gameDir: File, record: PatchRecord) {
        val filesObj = JSONObject()
        for ((rel, hash) in record.files) filesObj.put(rel, hash)
        val json = JSONObject()
            .put("buildKey", record.buildKey)
            .put("version", record.version)
            .put("accessibilityVersion", record.accessibilityVersion)
            .put("patchedAtMs", record.patchedAtMs)
            .put("unpatchedSha256", record.unpatchedSha256)
            .put("files", filesObj)
        val file = File(gameDir, RECORD_FILE)
        val tmp = File(gameDir, "$RECORD_FILE.tmp")
        tmp.writeText(json.toString(2))
        if (!tmp.renameTo(file)) {
            tmp.delete()
            file.writeText(json.toString(2))
        }
    }

    fun isPatchedForBuild(gameDir: File, build: Build): Boolean {
        val record = readRecord(gameDir) ?: return false
        if (record.version == "unknown" || build.version.isEmpty()) return false
        if (record.version != build.version) return false
        if (record.buildKey == "unknown" || build.buildKey.isEmpty()) return true
        return record.buildKey == build.buildKey
    }

    /** The stable channel's release from the community's channel API. */
    fun fetchStable(): Release {
        val conn = (URL(CHANNELS_URL).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 12_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "VoxDeck/0.1 (Android)")
            setRequestProperty("Accept", "application/json")
        }
        val body = try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("Hearthstone Access channel list returned HTTP $code")
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val root = org.json.JSONArray(body)
        var chosen: JSONObject? = null
        for (i in 0 until root.length()) {
            val channel = root.optJSONObject(i) ?: continue
            if (channel.optString("name") == "stable") {
                chosen = channel.optJSONObject("latest_release")
                break
            }
        }
        val json = chosen ?: throw IllegalStateException("Hearthstone Access lists no stable release")
        val release = Release(
            version = json.optString("hearthstone_version").trim(),
            accessibilityVersion = json.optInt("accessibility_version"),
            assemblySha256 = json.optString("assembly_csharp_sha256").trim(),
            url = json.optString("url").trim(),
        )
        if (release.version.isEmpty() || release.assemblySha256.isEmpty()) {
            throw IllegalStateException("Hearthstone Access's stable release names no Hearthstone build")
        }
        return release
    }

    /** Wait after [failedAttempt] failed download tries: 5, 10, 20, 40, then 60 seconds. */
    internal fun retryDelayMs(failedAttempt: Int): Long {
        val shift = (failedAttempt - 1).coerceIn(0, 4)
        return (RETRY_BASE_MS shl shift).coerceAtMost(RETRY_MAX_MS)
    }

    /**
     * Downloads the community pre-patch zip (the redirect URL always serves the latest stable).
     *
     * The partial download is kept in `pre_patch.zip.part` and continued with an HTTP Range
     * request, so a dropped connection does not start over. With [maxAttempts] above 1 a failed
     * attempt waits [retryDelayMs] before trying again, reporting through [onRetry]; progress is
     * reported through [onProgress]. The caller owns the thread and keeps the process alive
     * (the mod install path runs in the foreground service, the boot hook only makes one try and
     * quietly retries on the next launch).
     */
    fun downloadPatch(
        context: Context,
        url: String = PATCH_URL,
        maxAttempts: Int = 1,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        onRetry: (attempt: Int, delayMs: Long, reason: String) -> Unit = { _, _, _ -> },
    ): File {
        val dir = File(context.applicationContext.cacheDir, "voxdeck-mods/$RECIPE_ID").apply { mkdirs() }
        val dest = File(dir, "pre_patch.zip")
        val tmp = File(dir, "pre_patch.zip.part")
        val attempts = maxAttempts.coerceAtLeast(1)
        var last: Exception? = null
        for (attempt in 1..attempts) {
            try {
                downloadPatchOnce(url, dest, tmp, onProgress)
                return dest
            } catch (e: Exception) {
                last = e
                if (attempt >= attempts) break
                val delay = retryDelayMs(attempt)
                onRetry(attempt, delay, e.message ?: e.javaClass.simpleName)
                try {
                    Thread.sleep(delay)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw ie
                }
            }
        }
        throw last ?: IllegalStateException("Could not download the Hearthstone Access patch")
    }

    private fun downloadPatchOnce(
        url: String,
        dest: File,
        tmp: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        val have = if (tmp.isFile) tmp.length() else 0L
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "VoxDeck/0.1 (Android)")
            if (have > 0) setRequestProperty("Range", "bytes=$have-")
        }
        try {
            val code = conn.responseCode
            if (code == 416 && have > 0) {
                // Nothing left to send for that range: the partial file is not usable, start over.
                tmp.delete()
                throw IllegalStateException("The partial patch download could not be resumed")
            }
            if (code !in 200..299) throw IllegalStateException("HTTP $code downloading the Hearthstone Access patch")
            val append = code == 206 && have > 0
            val length = conn.contentLengthLong
            val total = when {
                length <= 0 -> -1L
                append -> have + length
                else -> length
            }
            var done = if (append) have else 0L
            var lastPercent = -1
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(tmp, append).use { output ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        done += n
                        val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else -1
                        if (pct != lastPercent) {
                            lastPercent = pct
                            onProgress(done, total)
                        }
                    }
                }
            }
            if (!looksLikePatchZip(tmp)) {
                tmp.delete()
                throw IllegalStateException("The downloaded Hearthstone Access patch is not a valid zip")
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) throw IllegalStateException("Could not keep the downloaded Hearthstone Access patch")
        } finally {
            conn.disconnect()
        }
    }

    /** A usable patch zip lists Hearthstone's `Assembly-CSharp.dll`; a damaged download must not be kept. */
    private fun looksLikePatchZip(file: File): Boolean = runCatching {
        ZipFile(file).use { zip ->
            zip.entries().asSequence().any {
                !it.isDirectory && it.name.endsWith("Assembly-CSharp.dll", ignoreCase = true)
            }
        }
    }.getOrDefault(false)

    /**
     * Copies only the files in [patchFolder] (the `patch` folder) of [zipFile] over [gameDir].
     * Every other file in the game folder is untouched. The whole zip is first read into a
     * staging folder and checked to contain Hearthstone's `Assembly-CSharp.dll` patch; nothing in
     * the game folder changes until that succeeds.
     *
     * Backups: a game file that is overwritten is copied to [BACKUP_DIR] first. When [previous]
     * and the previous install's lists are given, a file that still holds the exact content this
     * app patched last time keeps its existing backup (the game's true original), while a file
     * the game replaced with an update is backed up fresh. Files this app added earlier (no
     * backup) stay "added": they are overwritten and never mistaken for game originals.
     */
    fun applyPatch(
        gameDir: File,
        zipFile: File,
        previous: PatchRecord? = null,
        previousAdded: Collection<String> = emptyList(),
        previousBackedUp: Collection<String> = emptyList(),
        patchFolder: String = "patch",
    ): Applied {
        val root = gameDir.canonicalFile
        if (!root.isDirectory) throw IllegalStateException("The Hearthstone game folder was not found. Nothing was patched.")
        val rootPrefix = root.path + File.separator
        val backupRoot = File(root, BACKUP_DIR)
        val stageRoot = File(root, STAGE_DIR)
        if (stageRoot.exists()) stageRoot.deleteRecursively()
        stageRoot.mkdirs()
        try {
            // 1. Read the zip's entry names and decide which belong to the patch folder.
            val entryNames = ZipFile(zipFile).use { zip ->
                zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
            }
            val normalized = entryNames.map { it.replace('\\', '/').trimStart('/') }
            val hasPatchFolder = normalized.any { it.contains('/') && it.substringBefore('/').equals(patchFolder, true) }
            val relOf = HashMap<String, String>()
            for ((index, rawName) in entryNames.withIndex()) {
                val raw = normalized[index]
                if (raw.isEmpty() || raw.split('/').any { it == ".." }) continue
                val first = raw.substringBefore('/')
                val rest = when {
                    raw.contains('/') && first.equals(patchFolder, true) -> raw.substringAfter('/')
                    !hasPatchFolder &&
                        (first.equals("accessibility", true) || first.equals("hearthstone_data", true) || first.equals("strings", true)) -> raw
                    else -> ""
                }
                if (rest.isEmpty() || rest.endsWith("/")) continue
                relOf[rawName] = resolveTarget(gameDir, rest)
            }
            val assemblyRel = assemblyRel(gameDir)
            if (relOf.values.none { it.equals(assemblyRel, ignoreCase = true) }) {
                throw IllegalStateException("The Hearthstone Access patch zip has no Hearthstone patch files.")
            }

            // 2. Stage every patch file and hash it; the game folder is not touched yet.
            val staged = LinkedHashMap<String, File>()
            val hashes = LinkedHashMap<String, String>()
            var counter = 0
            ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    try {
                        if (entry.isDirectory) continue
                        val rel = relOf[entry.name] ?: continue
                        val stage = File(stageRoot, "f${counter++}")
                        val digest = MessageDigest.getInstance("SHA-256")
                        FileOutputStream(stage).use { output ->
                            val buf = ByteArray(1 shl 16)
                            while (true) {
                                val n = zis.read(buf)
                                if (n <= 0) break
                                digest.update(buf, 0, n)
                                output.write(buf, 0, n)
                            }
                        }
                        staged[rel] = stage
                        hashes[rel] = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
                    } finally {
                        zis.closeEntry()
                    }
                }
            }
            if (staged.isEmpty()) throw IllegalStateException("The Hearthstone Access patch zip has no Hearthstone patch files.")

            // 3. Move the staged files into place, backing up game originals as needed.
            val added = LinkedHashSet<String>()
            val backedUp = LinkedHashSet<String>()
            val prevAddedSet = previousAdded.toSet() - previousBackedUp.toSet()
            val oldHashes = previous?.files.orEmpty()
            for ((rel, stage) in staged) {
                val out = File(root, rel)
                if (!out.canonicalFile.path.startsWith(rootPrefix)) continue
                if (!out.isFile) {
                    out.parentFile?.mkdirs()
                    moveIntoPlace(stage, out)
                    added.add(rel)
                    continue
                }
                val currentHash = sha256(out)
                val oldPatched = oldHashes[rel]
                val backup = File(backupRoot, rel)
                val stillOurPatch = currentHash != null && oldPatched != null && currentHash == oldPatched
                val addedByUs = rel in prevAddedSet && (oldPatched == null || stillOurPatch)
                when {
                    // Hearthstone Access added this file before (not a game file): add it again, no backup.
                    addedByUs || (stillOurPatch && !backup.isFile) -> {
                        if (backup.isFile) backup.delete()
                        out.parentFile?.mkdirs()
                        moveIntoPlace(stage, out)
                        added.add(rel)
                    }
                    // Still this app's patched copy of a game file, and the original is in the backup: keep it.
                    stillOurPatch && backup.isFile -> {
                        moveIntoPlace(stage, out)
                        backedUp.add(rel)
                    }
                    // The game's own file (first install, or a file the game update replaced): back it up.
                    else -> {
                        backup.parentFile?.mkdirs()
                        out.copyTo(backup, overwrite = true)
                        moveIntoPlace(stage, out)
                        backedUp.add(rel)
                    }
                }
            }

            // 4. Remove old added files the new patch no longer has (only when still exactly our copy).
            for (rel in prevAddedSet - staged.keys) {
                val oldHash = oldHashes[rel] ?: continue
                val target = File(root, rel)
                if (target.isFile && target.canonicalFile.path.startsWith(rootPrefix) && sha256(target) == oldHash) {
                    target.delete()
                }
                File(backupRoot, rel).delete()
            }

            // 5. Drop backups that the new install no longer uses, then prune empty folders.
            if (backupRoot.isDirectory) {
                backupRoot.walkTopDown().filter { it.isFile }.toList().forEach { file ->
                    val rel = file.relativeTo(backupRoot).path.replace(File.separatorChar, '/')
                    if (rel !in backedUp) file.delete()
                }
                backupRoot.walkBottomUp().filter { it != backupRoot && it.isDirectory }.toList().forEach { dir ->
                    if (dir.listFiles()?.isEmpty() == true) dir.delete()
                }
                if (backupRoot.listFiles()?.isEmpty() == true) backupRoot.delete()
            }
            return Applied(added.toList(), backedUp.toList(), hashes)
        } finally {
            stageRoot.deleteRecursively()
        }
    }

    /** Replaces each path segment with the existing child's spelling when one matches ignoring case. */
    private fun resolveTarget(gameDir: File, rel: String): String {
        val parts = rel.split('/').filter { it.isNotEmpty() }
        val out = ArrayList<String>(parts.size)
        var dir: File? = gameDir
        for ((i, part) in parts.withIndex()) {
            val match = dir?.listFiles()?.firstOrNull { it.name.equals(part, ignoreCase = true) }
            val name = match?.name ?: part
            out.add(name)
            if (i < parts.lastIndex) dir = File(dir ?: gameDir, name)
        }
        return out.joinToString("/")
    }

    private fun moveIntoPlace(stage: File, target: File) {
        if (stage.renameTo(target)) return
        target.delete()
        stage.copyTo(target, overwrite = true)
        stage.delete()
    }

    /**
     * Installs the community patch for an installed Hearthstone, the mod-list path. The patch is
     * always tried: when the latest release does not list the installed build (another version
     * or another `Assembly-CSharp.dll` SHA-256), one short warning line is spoken and the patch
     * is applied anyway. It stops only when the game folder is missing, the patch cannot be
     * downloaded, or the zip has no Hearthstone patch files.
     */
    suspend fun installRecipe(
        context: Context,
        recipe: AccessibilityModRecipe,
        gameDir: File,
        onProgress: (String) -> Unit,
    ): InstalledModRecord = withContext(Dispatchers.IO) {
        if (!gameDir.isDirectory) {
            throw IllegalStateException("The Hearthstone game folder was not found. Install Hearthstone from the Battle.net store first.")
        }
        val build = buildInfo(gameDir)
        val release = runCatching { fetchStable() }.getOrElse { e ->
            Timber.w(e, "[VoxDeckHSA] release list could not be read; trying the community patch anyway")
            null
        }
        val previousPatch = readRecord(gameDir)
        val previousMod = AccessibilityModInstaller.getInstalledRecord(gameDir, recipe.id)
        val assemblyRel = assemblyRel(gameDir)
        val before = assemblySha256(gameDir)
        val previousPatchedDll = previousPatch?.files?.get(assemblyRel)
        val ourPatchOnSameBuild = previousPatch != null &&
            previousPatch.buildKey == build?.buildKey &&
            previousPatch.version == build?.version &&
            previousPatchedDll != null && before == previousPatchedDll
        val warnBuildNotListed = buildNotListed(release, build, before, ourPatchOnSameBuild)
        if (warnBuildNotListed) {
            Timber.w(
                "[VoxDeckHSA] installed Hearthstone %s is not listed by Hearthstone Access %s; trying anyway",
                build?.version, release?.version,
            )
        }
        val downloading = if (release != null) {
            "Downloading Hearthstone Access ${release.version}"
        } else {
            "Downloading the Hearthstone Access patch"
        }
        onProgress(if (warnBuildNotListed) "$WARNING_BUILD_NOT_LISTED $downloading" else downloading)
        val zip = downloadPatch(
            context = context,
            url = recipe.directUrl.ifBlank { PATCH_URL },
            maxAttempts = PATCH_DOWNLOAD_ATTEMPTS,
            onRetry = { attempt, delayMs, reason ->
                onProgress(
                    "Patch download failed: $reason. Retrying in ${delayMs / 1000} seconds " +
                        "(attempt ${attempt + 1} of $PATCH_DOWNLOAD_ATTEMPTS).",
                )
            },
        )
        if (!gameDir.isDirectory) {
            throw IllegalStateException("The Hearthstone game folder was not found. Nothing was patched.")
        }
        onProgress("Copying Hearthstone Access into ${recipe.gameName}")
        val applied = applyPatch(
            gameDir = gameDir,
            zipFile = zip,
            previous = previousPatch,
            previousAdded = previousMod?.relativePaths.orEmpty(),
            previousBackedUp = previousMod?.backupPaths.orEmpty(),
            patchFolder = recipe.patchFolder.ifBlank { "patch" },
        )
        onProgress("Patching speech bridge DLLs")
        AudiogameInstaller.patchBundledSpeechDlls(context, gameDir)
        val versionTag = release?.let { "${it.version}-${it.accessibilityVersion}" } ?: "community"
        writeRecord(
            gameDir,
            PatchRecord(
                buildKey = build?.buildKey?.takeIf { it.isNotBlank() } ?: "unknown",
                version = build?.version?.takeIf { it.isNotBlank() } ?: release?.version?.takeIf { it.isNotBlank() } ?: "unknown",
                accessibilityVersion = release?.accessibilityVersion ?: 0,
                patchedAtMs = System.currentTimeMillis(),
                unpatchedSha256 = release?.assemblySha256.orEmpty(),
                files = applied.files,
            ),
        )
        File(gameDir, DISABLED_MARKER).delete()
        Timber.i(
            "[VoxDeckHSA] installed %s (Accessibility %d) on build %s: %d added, %d backed up",
            release?.version ?: "community", release?.accessibilityVersion ?: 0, build?.version,
            applied.added.size, applied.backedUp.size,
        )
        InstalledModRecord(
            recipeId = recipe.id,
            modName = recipe.modName,
            versionTag = versionTag,
            installedAtMs = System.currentTimeMillis(),
            relativePaths = applied.added,
            backupPaths = applied.backedUp,
        )
    }

    /** Puts backed-up original files back and deletes only the patch's added files. */
    fun restore(gameDir: File, added: List<String>, backedUp: List<String>) {
        val root = gameDir.canonicalFile
        val prefix = root.path + File.separator
        val backupRoot = File(root, BACKUP_DIR)
        val addedSet = added.toSet()
        val backedUpSet = backedUp.toSet()
        for (rel in backedUp) {
            val backup = File(backupRoot, rel)
            val target = File(root, rel)
            if (!target.canonicalFile.path.startsWith(prefix) || !backup.isFile) continue
            target.parentFile?.mkdirs()
            backup.copyTo(target, overwrite = true)
            File(target.path + ".voxdeck.orig").delete()
        }
        for (rel in addedSet - backedUpSet) {
            val target = File(root, rel)
            if (target.canonicalFile.path.startsWith(prefix) && target.isFile) target.delete()
            File(target.path + ".voxdeck.orig").delete()
        }
        backupRoot.deleteRecursively()
        File(root, STAGE_DIR).deleteRecursively()
    }
}
