package app.gamenative.service.battlenet

import android.content.Context
import com.winlator.container.Container
import com.winlator.core.WineRegistryEditor
import com.winlator.xenvironment.ImageFs
import java.io.File
import java.util.Locale
import org.json.JSONObject
import timber.log.Timber

/**
 * What a Blizzard game started without the Battle.net app needs: the app's launch options for the
 * game (`HKCU\Software\Blizzard Entertainment\Battle.net\Launch Options\<code>`), every value the
 * app writes there, the protected ones protected for the prefix's Windows user the way Wine's
 * DPAPI protects them. Ported from DroidDeck's BattleNetLaunch.
 */
object BattleNetLaunch {
    /** The entropy the Battle.net app passes to CryptProtectData for its protected launch options. */
    internal val ENTROPY = byteArrayOf(
        0xc8.toByte(), 0x76, 0xf4.toByte(), 0xae.toByte(), 0x4c, 0x95.toByte(), 0x2e, 0xfe.toByte(),
        0xf2.toByte(), 0xfa.toByte(), 0x0f, 0x54, 0x19, 0xc0.toByte(), 0x9c.toByte(), 0x43,
    )
    private const val BASE_KEY = "Software\\Blizzard Entertainment\\Battle.net\\Launch Options"
    private const val APP_CODE = "BNA"

    internal data class Value(val name: String, val type: String, val text: String = "", val data: ByteArray = ByteArray(0))

    internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }

    /**
     * The Windows user name Wine mixes into its DPAPI key: the name of the profile folder in the
     * prefix (DroidDeck's guest reads `drive_c/users` for it; Proton's is "steamuser"). VoxDeck's
     * prefix is [ImageFs.USER] ("xuser"), so copying "steamuser" made blobs the game cannot open.
     */
    internal fun prefixUser(containerDir: File): String {
        val names = runCatching {
            File(containerDir, ".wine/drive_c/users").listFiles()
                ?.filter { it.isDirectory && !it.name.equals("Public", ignoreCase = true) }
                ?.map { it.name }
                .orEmpty()
        }.getOrDefault(emptyList())
        return when {
            ImageFs.USER in names -> ImageFs.USER
            names.isNotEmpty() -> names.sorted().first()
            else -> ImageFs.USER
        }
    }

    /** The launch options, in the order the Battle.net app writes them. */
    internal fun values(ticket: String, email: String, country: String, locale: String, user: String, now: Long): List<Value> {
        fun protect(text: String) = WineDpapi.protect(text.toByteArray(Charsets.UTF_8), ENTROPY, user)
        val accountId = ticket.substringAfterLast('-').trimStart('0').ifEmpty { "0" }
        val state = "{\"account_country\":${JSONObject.quote(country)},\"account_id\":$accountId,\"game_account\":{\"has_game_time\":false," +
            "\"id\":0,\"is_trial\":false,\"name\":\"\",\"region\":\"\"},\"igr_detected\":false,\"ratings_board_min_age\":0,\"timestamp\":$now}"
        val region = BattleNetAuth.regionOf(ticket).uppercase(Locale.ROOT)
        return listOf(
            Value("ACCOUNT", "hex", data = protect(email)),
            Value("ACCOUNT_STATE", "hex", data = protect(state)),
            Value("ACCOUNT_TS", "sz", text = now.toString()),
            Value("CONNECTION_STRING", "sz", text = ""),
            Value("GAME_ACCOUNT", "sz", text = ""),
            Value("LAUNCH_64BIT", "sz", text = "false"),
            Value("LOCALE", "sz", text = locale),
            Value("LOCALE_AUDIO", "sz", text = locale),
            Value("REGION", "sz", text = region),
            Value("WEB_TOKEN", "hex", data = protect(ticket)),
        )
    }

    /**
     * Writes the launch options for [code] into the container's `user.reg` from the signed-in
     * account; clears them when signed out or when no ticket is kept. Returns "ok", "signed-out"
     * or "no-ticket".
     */
    fun write(context: Context, container: Container, code: String, locale: String): String {
        val app = context.applicationContext
        val account = BattleNetAuth.account(app)
        if (account == null) {
            clear(container, code)
            return "signed-out"
        }
        val ticket = BattleNetAuth.launchTicket(account, code)
        if (ticket == null) {
            clear(container, code)
            return "no-ticket"
        }
        val country = account.country.ifEmpty { BattleNetInstall.country(Locale.getDefault()).first }
        val now = System.currentTimeMillis() / 1000
        val user = prefixUser(container.rootDir)
        val values = values(ticket, account.email, country, locale, user, now)
        val key = "$BASE_KEY\\$code"
        val region = values.first { it.name == "REGION" }.text
        WineRegistryEditor(File(container.rootDir, ".wine/user.reg")).use { editor ->
            editor.setCreateKeyIfNotExist(true)
            for (v in values) {
                if (v.type == "hex") editor.setHexValue(key, v.name, v.data) else editor.setStringValue(key, v.name, v.text)
            }
            // The Battle.net app's own key: games read REGION there for their connection string.
            editor.setStringValue("$BASE_KEY\\$APP_CODE", "REGION", region)
        }
        val own = if (code in account.tickets) "its own ticket" else "no ticket of its own yet, the newest kept"
        Timber.i("Battle.net launch options for %s ready (%d values, %s, user=%s)", code, values.size, own, user)
        return "ok"
    }

    /** Removes the game's launch options and the app key's REGION so no token stays in the prefix. */
    fun clear(container: Container, code: String) {
        runCatching {
            WineRegistryEditor(File(container.rootDir, ".wine/user.reg")).use { editor ->
                editor.removeKey("$BASE_KEY\\$code", true)
                editor.removeValue("$BASE_KEY\\$APP_CODE", "REGION")
            }
        }.onFailure { Timber.w(it, "Battle.net launch options could not be cleared") }
    }
}
