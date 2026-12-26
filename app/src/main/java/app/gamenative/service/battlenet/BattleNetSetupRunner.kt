package app.gamenative.service.battlenet

import android.content.Context
import app.gamenative.utils.ContainerUtils
import com.winlator.container.Container
import java.io.File
import timber.log.Timber

/**
 * Prepares a Battle.net game's container just before it launches (called from the CUSTOM_GAME
 * branch of PluviaMain). A game installed from the Battle.net store carries a
 * `.voxdeck-battlenet.json` sidecar in its folder: this points the container at the game program
 * and its arguments (including `-uid` and the shared `-launcherlogin` for WoW), saves the
 * container, and writes the Battle.net launch options (ticket, account, region, locale) into the
 * prefix's `user.reg` so the game starts signed in without the Battle.net app. Ported from
 * DroidDeck's BattleNetSetupRunner.
 */
object BattleNetSetupRunner {
    fun prepareLaunch(context: Context, container: Container): Boolean = try {
        prepare(context.applicationContext, container)
    } catch (e: Exception) {
        Timber.w(e, "Battle.net launch setup failed for container %s", container.id)
        false
    }

    private fun prepare(app: Context, container: Container): Boolean {
        val dir = ContainerUtils.getADrivePath(container.drives)?.let(::File) ?: return false
        val record = BattleNetInstall.readRecord(dir) ?: return false
        val exe = record.exe.replace('/', '\\')
        val args = BattleNetInstall.argsText(record.args)
        var changed = false
        if (container.executablePath != exe) {
            container.executablePath = exe
            changed = true
        }
        if (container.execArgs != args) {
            container.execArgs = args
            changed = true
        }
        if (changed) container.saveData()
        val written = runCatching { BattleNetLaunch.write(app, container, record.code, record.locale) }
            .getOrElse { e ->
                Timber.w(e, "Battle.net launch options not written for %s", record.code)
                "error"
            }
        Timber.i("Battle.net launch ready for %s (%s): exe=%s, options=%s", record.name, record.uid, record.exe, written)
        return true
    }
}
