package app.gamenative.display

import android.content.Context
import app.gamenative.service.SteamService
import app.gamenative.utils.AssetUtils
import com.winlator.core.TarCompressorUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * Versioned gamescope payload (gamescope, XWayland, scaling clients), fetched on the first gamescope launch.
 *
 * Two payloads are kept:
 *  - non-Mali GPUs keep GameNative's published payload ([ARCHIVE], downloaded and unchanged);
 *  - Mali GPUs stage the patched bionic payload ([MALI_ARCHIVE]) shipped in the APK assets,
 *    rebuilt from GameNative's gamescope source with the DroidDeck WSI/Mali patches applied
 *    (see tools/gamescope/PATCHES.md).
 * The payload directory is shared, so the install stamp records which payload is staged and
 * [ensure] replaces a payload that belongs to the other variant.
 */
object GamescopePayload {
    const val VERSION = "20261121.1"
    const val ARCHIVE = "gamescope-gamenative-$VERSION.tzst"
    const val MALI_VERSION = "20261226.1-mali"
    const val MALI_ARCHIVE = "gamescope-gamenative-$MALI_VERSION.tzst"
    private const val STAMP = ".payload.version"

    fun directory(filesDir: File): File = GamescopeSettings.gamescopeDir(filesDir)

    fun versionFor(mali: Boolean): String = if (mali) MALI_VERSION else VERSION

    fun archiveFor(mali: Boolean): String = if (mali) MALI_ARCHIVE else ARCHIVE

    fun isReady(filesDir: File, mali: Boolean = false): Boolean {
        val dir = directory(filesDir)
        return File(dir, "bin").isDirectory &&
            runCatching { File(dir, STAMP).readText().trim() }.getOrNull() == versionFor(mali)
    }

    suspend fun ensure(
        context: Context,
        mali: Boolean = false,
        onProgress: (Float) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        val filesDir = context.filesDir
        if (isReady(filesDir, mali)) return@withContext directory(filesDir)
        val archiveName = archiveFor(mali)
        val archive = File(filesDir, archiveName)
        if (!archive.isFile || archive.length() == 0L) {
            archive.delete()
            // A payload shipped inside the APK wins over the download: it is the
            // build that was exercised with this app, and it needs no network.
            // The Mali payload is only shipped in the APK; the non-Mali payload falls
            // back to the published archive when no asset is present.
            if (copyFromAssets(context, archive, archiveName)) {
                onProgress(1.0f)
            } else if (mali) {
                archive.delete()
                error("Mali gamescope payload $archiveName is missing from the APK")
            } else {
                try {
                    SteamService.fetchFileWithFallback(ARCHIVE, archive, context, onProgress)
                } catch (e: Exception) {
                    archive.delete()
                    throw e
                }
            }
        }
        install(archive, filesDir, mali)
    }

    /** Whether this APK carries [archiveName], and if so, copy it out to [dest]. */
    private fun copyFromAssets(context: Context, dest: File, archiveName: String): Boolean {
        val assets = context.assets
        val present = runCatching { assets.open(archiveName).close() }.isSuccess
        if (!present) return false
        return runCatching {
            assets.open(archiveName).use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
        }
            .onFailure {
                Timber.w(it, "Failed to copy $archiveName from assets")
                dest.delete()
            }
            .isSuccess
    }

    @Synchronized
    internal fun install(archive: File, filesDir: File, mali: Boolean = false): File {
        val target = directory(filesDir)
        val version = versionFor(mali)
        if (isReady(filesDir, mali)) return target
        val tempDir = File(target.parentFile, "${target.name}.tmp")
        AssetUtils.deleteTree(tempDir)
        tempDir.mkdirs()
        if (!TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, archive, tempDir)) {
            AssetUtils.deleteTree(tempDir)
            archive.delete()
            error("Failed to extract ${archive.name}")
        }
        File(tempDir, STAMP).writeText(version)
        AssetUtils.deleteTree(target)
        if (!tempDir.renameTo(target)) {
            AssetUtils.deleteTree(tempDir)
            error("Failed to promote ${archive.name}")
        }
        archive.delete()
        Timber.i("Gamescope payload $version ready at ${target.absolutePath}")
        return target
    }
}
