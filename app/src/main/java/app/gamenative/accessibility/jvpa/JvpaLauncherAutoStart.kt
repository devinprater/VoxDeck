package app.gamenative.accessibility.jvpa

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import app.gamenative.accessibility.agm.AudiogameInstaller
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import app.gamenative.utils.CustomGameScanner
import app.gamenative.utils.WineProcessSnapshotHelper
import com.winlator.xserver.XKeycode
import com.winlator.xserver.XServer
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Why this exists: every JVPA RetroArch package starts through a small launcher
 * (e.g. Fire_Emblem.exe, an AutoHotkey program) that shows a start screen and
 * waits for Enter before it starts RetroArch. On a Windows PC a screen reader
 * reads that screen and the player presses Enter. Under Wine there is no
 * screen reader inside the guest and the launcher calls no speech API, so the
 * game sat silent forever: running, but never actually started. (Verified on
 * hardware 2026-12-07: the launcher waited indefinitely; a single Enter
 * started RetroArch and the accessibility scripts began speaking at once.)
 *
 * VoxDeck therefore presses Enter for the player once the launcher is up,
 * watches for RetroArch to appear, and retries a couple of times before
 * giving up quietly. Detection is deliberately narrow: the game folder must
 * be a JVPA install and carry the JVPA RetroArch marker (a retroarch_*.cfg
 * config), so Audiogame Manager titles and non-RetroArch JVPA games (e.g.
 * PokerStars) are untouched. The marker ships inside the game's own
 * subfolder, beside the launcher exe — NOT in the install root — which is
 * where [detect] looks for it (the install root and sibling subfolders are
 * accepted too, for layout robustness).
 */
object JvpaLauncherAutoStart {

    const val TAG = "JvpaAutoStart"

    /** Normalized process name of the emulator every JVPA RetroArch package runs. */
    const val RETROARCH_PROCESS = "retroarch"

    const val MAX_PRESS_ATTEMPTS = 3
    const val LAUNCHER_APPEAR_TIMEOUT_MS = 90_000L
    const val FIRST_PRESS_SETTLE_MS = 2_500L
    const val PRESS_RESULT_WAIT_MS = 15_000L
    const val OVERALL_TIMEOUT_MS = 240_000L
    const val POLL_INTERVAL_MS = 1_500L

    data class Target(
        val gameName: String,
        val launcherExeName: String,
    )

    enum class Action { WAIT, PRESS_ENTER, DONE, GIVE_UP }

    /** "Fire_Emblem.exe" or "A:\\dir\\retroarch.exe" -> "fire_emblem" / "retroarch". */
    fun normalizeProcessName(raw: String): String {
        val base = raw.trim().trim('"').substringAfterLast('\\').substringAfterLast('/')
        val lower = base.lowercase()
        return if (lower.endsWith(".exe")) lower.removeSuffix(".exe") else lower
    }

    /**
     * Pure launch-state machine. [processNames] are the guest's current process
     * names (any case, with or without ".exe"); [launcherSeenForMs] is how long
     * the launcher process has been present (null = not seen yet);
     * [msSinceLastPress] is null before the first press.
     *
     * Safety properties: DONE is returned the moment RetroArch is present, and
     * that check runs first, so no press can be issued into a running game.
     * PRESS_ENTER is only reachable while the named launcher process itself is
     * present, at most [MAX_PRESS_ATTEMPTS] times, spaced by
     * [PRESS_RESULT_WAIT_MS].
     */
    fun decide(
        processNames: Collection<String>,
        launcherExeName: String,
        attempts: Int,
        elapsedMs: Long,
        launcherSeenForMs: Long?,
        msSinceLastPress: Long?,
    ): Action {
        val normalized = processNames.mapTo(HashSet()) { normalizeProcessName(it) }
        if (RETROARCH_PROCESS in normalized) return Action.DONE
        if (elapsedMs > OVERALL_TIMEOUT_MS) return Action.GIVE_UP
        if (normalizeProcessName(launcherExeName) !in normalized) {
            return if (elapsedMs > LAUNCHER_APPEAR_TIMEOUT_MS) Action.GIVE_UP else Action.WAIT
        }
        if (attempts >= MAX_PRESS_ATTEMPTS) {
            return if ((msSinceLastPress ?: 0L) >= PRESS_RESULT_WAIT_MS) Action.GIVE_UP else Action.WAIT
        }
        if (attempts == 0) {
            return if ((launcherSeenForMs ?: 0L) >= FIRST_PRESS_SETTLE_MS) {
                Action.PRESS_ENTER
            } else {
                Action.WAIT
            }
        }
        return if ((msSinceLastPress ?: 0L) >= PRESS_RESULT_WAIT_MS) {
            Action.PRESS_ENTER
        } else {
            Action.WAIT
        }
    }

    /**
     * Normalizes a launcher path from the install hint (relative, forward
     * slashes: "Fire Emblem The Sacred Stones/Fire_Emblem.exe") or from a
     * container executable path (Windows-style: "A:\\dir\\Fire_Emblem.exe")
     * into a relative path with forward slashes and no drive letter.
     */
    fun relativeLauncherPath(raw: String): String {
        var path = raw.trim().trim('"').replace('\\', '/')
        if (path.length >= 2 && path[1] == ':') path = path.substring(2)
        return path.trimStart('/')
    }

    /** True when [dir] directly contains a JVPA RetroArch config (retroarch_*.cfg). */
    fun dirContainsRetroArchMarker(dir: File): Boolean =
        dir.listFiles()?.any {
            it.isFile &&
                it.name.lowercase().startsWith("retroarch_") &&
                it.name.lowercase().endsWith(".cfg")
        } == true

    /**
     * True when the JVPA RetroArch marker is present anywhere it legitimately
     * ships: beside the launcher exe (the real package layout), in the
     * install root, or in any immediate subfolder of the install root.
     */
    fun hasRetroArchMarker(installFolder: File, launcherRelPath: String): Boolean {
        val parentRel = launcherRelPath.substringBeforeLast('/', "")
        val candidates = mutableListOf<File>()
        if (parentRel.isNotEmpty()) candidates += File(installFolder, parentRel)
        candidates += installFolder
        installFolder.listFiles()
            ?.filter { it.isDirectory }
            ?.forEach { candidates += it }
        return candidates.any { dirContainsRetroArchMarker(it) }
    }

    /**
     * Returns the auto-start target when this session is a JVPA RetroArch game,
     * or null for anything else. Does file IO — call off the main thread.
     */
    fun detect(context: Context, appId: String, executablePath: String): Target? {
        val folderPath = CustomGameScanner.getFolderPathFromAppId(appId) ?: return null
        if (!JvpaInstaller.isJvpaGameFolder(context, folderPath)) return null
        val folder = File(folderPath)
        val hintRel = runCatching {
            File(folder, AudiogameInstaller.LAUNCHER_HINT_FILE).readText().trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        val launcherRel = relativeLauncherPath(hintRel ?: executablePath)
        val exeName = launcherRel.substringAfterLast('/').trim()
        if (exeName.isEmpty()) return null
        if (!hasRetroArchMarker(folder, launcherRel)) return null
        val displayName = runCatching {
            JvpaCatalog.load(context).firstOrNull { it.id == folder.name }?.name
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: folder.name
        return Target(gameName = displayName, launcherExeName = exeName)
    }
}

/**
 * Session effect: when the launched game is a JVPA RetroArch title, press
 * Enter into the guest once its launcher's start screen is up, retrying until
 * RetroArch appears. A no-op for every other game.
 */
@Composable
fun JvpaLauncherAutoStartEffect(
    appId: String,
    executablePath: String,
    xServerProvider: () -> XServer?,
) {
    val context = LocalContext.current
    LaunchedEffect(appId, executablePath) {
        val target = withContext(Dispatchers.IO) {
            runCatching { JvpaLauncherAutoStart.detect(context, appId, executablePath) }
                .getOrNull()
        } ?: return@LaunchedEffect
        Timber.tag(JvpaLauncherAutoStart.TAG)
            .i("Watching JVPA launcher %s for %s", target.launcherExeName, target.gameName)

        val startedAt = SystemClock.elapsedRealtime()
        var attempts = 0
        var launcherFirstSeenAt: Long? = null
        var lastPressAt: Long? = null
        while (true) {
            ensureActive()
            val names = withContext(Dispatchers.IO) {
                WineProcessSnapshotHelper.readFromProc().map { it.name }
            }
            val now = SystemClock.elapsedRealtime()
            val launcherNorm = JvpaLauncherAutoStart.normalizeProcessName(target.launcherExeName)
            if (launcherFirstSeenAt == null &&
                names.any { JvpaLauncherAutoStart.normalizeProcessName(it) == launcherNorm }
            ) {
                launcherFirstSeenAt = now
            }
            when (
                JvpaLauncherAutoStart.decide(
                    processNames = names,
                    launcherExeName = target.launcherExeName,
                    attempts = attempts,
                    elapsedMs = now - startedAt,
                    launcherSeenForMs = launcherFirstSeenAt?.let { now - it },
                    msSinceLastPress = lastPressAt?.let { now - it },
                )
            ) {
                JvpaLauncherAutoStart.Action.DONE -> {
                    Timber.tag(JvpaLauncherAutoStart.TAG)
                        .i("RetroArch is running for %s; auto-start complete", target.gameName)
                    return@LaunchedEffect
                }
                JvpaLauncherAutoStart.Action.GIVE_UP -> {
                    Timber.tag(JvpaLauncherAutoStart.TAG)
                        .w(
                            "Auto-start gave up for %s after %d attempt(s)",
                            target.gameName,
                            attempts,
                        )
                    return@LaunchedEffect
                }
                JvpaLauncherAutoStart.Action.PRESS_ENTER -> {
                    val xServer = xServerProvider()
                    if (xServer != null) {
                        xServer.injectKeyPress(XKeycode.KEY_ENTER)
                        delay(120)
                        xServer.injectKeyRelease(XKeycode.KEY_ENTER)
                        attempts++
                        lastPressAt = SystemClock.elapsedRealtime()
                        Timber.tag(JvpaLauncherAutoStart.TAG)
                            .i(
                                "Pressed Enter for JVPA launcher %s (attempt %d)",
                                target.launcherExeName,
                                attempts,
                            )
                        if (attempts == 1) {
                            VoxDeckSpeechRouter.announce("Starting ${target.gameName}")
                        }
                    }
                    delay(JvpaLauncherAutoStart.POLL_INTERVAL_MS)
                }
                JvpaLauncherAutoStart.Action.WAIT ->
                    delay(JvpaLauncherAutoStart.POLL_INTERVAL_MS)
            }
        }
    }
}
