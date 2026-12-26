package app.gamenative.accessibility.hearthstone

import android.content.Context
import app.gamenative.accessibility.agm.AudiogameInstaller
import app.gamenative.accessibility.mods.AccessibilityModInstaller
import app.gamenative.accessibility.mods.InstalledModRecord
import app.gamenative.utils.ContainerUtils
import com.winlator.container.Container
import java.io.File
import timber.log.Timber

/**
 * Runs before a Hearthstone container starts. Hearthstone Access is installed for a specific game
 * build; a Hearthstone update replaces the patched files, so this hook compares the installed
 * build (`.build.info`: Version and Build Key) with the last patched build record:
 *
 *  - same build: do nothing, stay silent;
 *  - other build: always try the community patch. When the latest release does not list the
 *    build, one short warning line is spoken and the patch is copied anyway. Download the
 *    community patch, copy its files over the game folder, run the speech DLL swap, save the new
 *    record, and return one short line to speak;
 *  - a failed download or a failed copy touches nothing and returns null, so the next launch
 *    tries again.
 *
 * Only runs while Hearthstone Access is installed as a mod: an unpatched Hearthstone is left to
 * the Accessibility Mods list, and after an uninstall its disabled marker keeps the hook off.
 */
object HearthstoneAccessBootHook {
    fun prepareLaunch(context: Context, container: Container): String? = try {
        prepare(context.applicationContext, container)
    } catch (e: Exception) {
        Timber.w(e, "[VoxDeckHSA] boot hook failed")
        null
    }

    private fun prepare(app: Context, container: Container): String? {
        val gameDir = ContainerUtils.getADrivePath(container.drives)?.let(::File) ?: return null
        if (!HearthstoneAccess.isHearthstone(gameDir)) return null
        if (File(gameDir, HearthstoneAccess.DISABLED_MARKER).exists()) return null
        val installedMod = AccessibilityModInstaller.getInstalledRecord(gameDir, HearthstoneAccess.RECIPE_ID)
        val lastRecord = HearthstoneAccess.readRecord(gameDir)
        if (installedMod == null && lastRecord == null) return null
        val build = HearthstoneAccess.buildInfo(gameDir) ?: run {
            Timber.i("[VoxDeckHSA] Hearthstone .build.info not found; not patching this launch")
            return null
        }
        if (HearthstoneAccess.isPatchedForBuild(gameDir, build)) return null

        val release = runCatching { HearthstoneAccess.fetchStable() }.getOrElse { e ->
            Timber.i("[VoxDeckHSA] release list could not be read (%s); trying the community patch anyway", e.javaClass.simpleName)
            null
        }
        val before = HearthstoneAccess.assemblySha256(gameDir)
        val previousPatchedDll = lastRecord?.files?.get(HearthstoneAccess.assemblyRel(gameDir))
        val ourPatchOnSameBuild = lastRecord != null &&
            lastRecord.buildKey == build.buildKey &&
            lastRecord.version == build.version &&
            previousPatchedDll != null && before == previousPatchedDll
        val warnBuildNotListed = HearthstoneAccess.buildNotListed(release, build, before, ourPatchOnSameBuild)
        if (warnBuildNotListed) {
            Timber.w(
                "[VoxDeckHSA] Hearthstone %s is not listed by Hearthstone Access %s; trying the patch anyway",
                build.version, release?.version,
            )
        }
        val zip = runCatching { HearthstoneAccess.downloadPatch(app, HearthstoneAccess.PATCH_URL) }.getOrElse { e ->
            Timber.i("[VoxDeckHSA] patch download failed (%s); retrying next launch", e.javaClass.simpleName)
            return null
        }
        val applied = runCatching {
            HearthstoneAccess.applyPatch(
                gameDir = gameDir,
                zipFile = zip,
                previous = lastRecord,
                previousAdded = installedMod?.relativePaths.orEmpty(),
                previousBackedUp = installedMod?.backupPaths.orEmpty(),
            ).also {
                AudiogameInstaller.patchBundledSpeechDlls(app, gameDir)
            }
        }.getOrElse { e ->
            Timber.w(e, "[VoxDeckHSA] patch copy failed; retrying next launch")
            return null
        }
        HearthstoneAccess.writeRecord(
            gameDir,
            HearthstoneAccess.PatchRecord(
                buildKey = build.buildKey.ifBlank { "unknown" },
                version = build.version,
                accessibilityVersion = release?.accessibilityVersion ?: 0,
                patchedAtMs = System.currentTimeMillis(),
                unpatchedSha256 = release?.assemblySha256.orEmpty(),
                files = applied.files,
            ),
        )
        AccessibilityModInstaller.saveManifestEntry(
            gameDir,
            InstalledModRecord(
                recipeId = HearthstoneAccess.RECIPE_ID,
                modName = installedMod?.modName ?: "Hearthstone Access",
                versionTag = release?.let { "${it.version}-${it.accessibilityVersion}" } ?: "community",
                installedAtMs = System.currentTimeMillis(),
                relativePaths = applied.added,
                backupPaths = applied.backedUp,
            ),
        )
        Timber.i(
            "[VoxDeckHSA] re-patched Hearthstone %s (Accessibility %d): %d added, %d backed up",
            build.version, release?.accessibilityVersion ?: 0, applied.added.size, applied.backedUp.size,
        )
        val updated = "Hearthstone Access updated for Hearthstone ${build.version}."
        return if (warnBuildNotListed) "${HearthstoneAccess.WARNING_BUILD_NOT_LISTED} $updated" else updated
    }
}
