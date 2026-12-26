package app.gamenative.service.battlenet

import android.content.Context
import app.gamenative.Crypto
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import org.json.JSONObject
import timber.log.Timber

/**
 * Battle.net web sign-in, ported from DroidDeck's BattleNetAuth. Blizzard's login page, opened
 * for a game's code, ends on a redirect to `http://localhost:0/?ST=<region>-<hex>-<account>`:
 * the ticket a Blizzard game takes from the Battle.net app to sign in. A game takes only a ticket
 * made for its own code (Hearthstone: `WTCG`), so the ticket is kept per code.
 *
 * The ticket is stored encrypted with [Crypto] in app-private storage and is never logged.
 */
object BattleNetAuth {
    /**
     * Counts account changes (a sign-out, or a sign-in as another account). What was read for one
     * account (its games, its profile) carries the generation it was read under, so it is never
     * kept for the next.
     */
    @Volatile
    var generation: Long = 0L
        private set

    const val HEARTHSTONE_CODE = "WTCG"
    const val CREDENTIALS_FILE = "battlenet_credentials.enc"

    private const val KIND = "web"
    private val REGIONS = setOf("us", "eu", "kr", "cn")
    private val TICKET = Regex("^[A-Z]{2}-[0-9a-fA-F]{32}-[0-9]+$")
    private val EU = setOf(
        "AD", "AL", "AT", "BA", "BE", "BG", "BY", "CH", "CY", "CZ", "DE", "DK", "EE", "ES", "FI", "FO", "FR", "GB", "GI", "GR",
        "HR", "HU", "IE", "IS", "IT", "LI", "LT", "LU", "LV", "MC", "MD", "ME", "MK", "MT", "NL", "NO", "PL", "PT", "RO", "RS", "RU",
        "SE", "SI", "SK", "SM", "UA", "VA", "TR", "IL", "SA", "AE", "QA", "KW", "BH", "OM", "JO", "LB", "EG", "MA", "DZ", "TN", "ZA",
        "NG", "KE",
    )

    // Spoken results and failures: one short plain sentence each.
    const val MESSAGE_SUCCESS = "Signed in to Battle.net."
    const val MESSAGE_CANCELLED = "Battle.net sign-in cancelled."
    const val MESSAGE_NO_TICKET = "Battle.net sign-in failed because the page returned no ticket."
    const val MESSAGE_VERIFICATION = "Battle.net sign-in failed because Blizzard could not verify the login."
    const val MESSAGE_SAVE = "Battle.net sign-in failed because the ticket could not be saved."
    const val MESSAGE_PAGE_LOAD = "Battle.net sign-in failed because the sign-in page could not load."

    /**
     * The game-ticket login's host. Its session is not the account pages' (their login is on
     * `<region>.account.battle.net`), so the sign-in passes both.
     */
    fun host(region: String): String = if (region == "cn") "account.battlenet.com.cn" else "$region.battle.net"

    fun loginUrl(region: String, code: String = HEARTHSTONE_CODE): String {
        val lang = if (region == "cn") "zh" else "en"
        return "https://${host(region)}/login/$lang/?externalChallenge=login&app=${URLEncoder.encode(code, "UTF-8")}"
    }

    internal fun defaultRegion(locale: Locale = Locale.getDefault()): String = when (locale.country.uppercase(Locale.ROOT)) {
        "CN" -> "cn"
        "KR", "TW", "HK", "MO" -> "kr"
        in EU -> "eu"
        else -> "us"
    }

    /** The one endpoint the login ends on: `http://localhost:0/`. */
    private fun endpoint(url: String): URI? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        return uri.takeIf {
            it.scheme.equals("http", ignoreCase = true) &&
                it.host.equals("localhost", ignoreCase = true) &&
                it.port == 0
        }
    }

    fun ticket(url: String): String? {
        val uri = endpoint(url) ?: return null
        return uri.rawQuery.orEmpty().split('&').map { it.split('=', limit = 2) }
            .firstOrNull { it.size == 2 && it[0] == "ST" }?.get(1)?.trim()?.takeIf { TICKET.matches(it) }
    }

    fun isRedirect(url: String): Boolean = endpoint(url) != null

    /** The ticket's region prefix, as a version-service region (`us`, `eu`, `kr`, `cn`). */
    fun regionOf(ticket: String): String = when (val r = ticket.take(2).lowercase(Locale.ROOT)) {
        "us", "eu", "kr", "cn" -> r
        "tw" -> "kr"
        else -> "us"
    }

    /**
     * Blizzard's account page, past its OAuth hops and its login form. A game-ticket login that
     * lands here found a live web session instead of a login form for the game's code.
     */
    fun isAccountPage(url: String?): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val path = uri.path.orEmpty()
        return uri.host == "account.battle.net" &&
            !path.startsWith("/oauth2") &&
            !path.startsWith("/callback") &&
            !path.contains("/login")
    }

    private val BUILD_TAG = Regex(" Build/[^;)]*")

    /**
     * Strips the WebView markers from the default user agent so Blizzard's Google sign-in does
     * not turn the embedded browser away. Null when there is no Chrome token to keep.
     */
    internal fun cleanUserAgent(raw: String?): String? =
        raw?.replace(BUILD_TAG, "")
            ?.replace("; wv)", ")")
            ?.replace(" Version/4.0", "")
            ?.takeIf { "Chrome/" in it }

    private const val FALLBACK_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/127.0.6533.103 Mobile Safari/537.36"

    fun userAgent(raw: String?): String = cleanUserAgent(raw) ?: FALLBACK_USER_AGENT

    data class StoredTicket(val ticket: String, val savedAt: Long)

    data class BattleNetAccount(
        val region: String,
        val accountId: String,
        val battleTag: String,
        val tickets: Map<String, StoredTicket>,
        val email: String = "",
        val country: String = "",
    )

    /**
     * Adds [ticket] for [code] and gives the record written to the credential file. Tickets of
     * another account are dropped; tickets, BattleTag, email and country of the same account stay.
     */
    internal fun withTicket(record: JSONObject?, ticket: String, code: String, savedAt: Long): JSONObject {
        val accountId = ticket.substringAfterLast('-')
        val sameAccount = record?.optString("kind") == KIND && record.optString("account") == accountId
        val oldTickets = if (sameAccount) record?.optJSONObject("tickets")?.toString() else null
        val tickets = if (oldTickets != null) JSONObject(oldTickets) else JSONObject()
        tickets.put(code, JSONObject().put("st", ticket).put("at", savedAt))
        val out = JSONObject()
            .put("kind", KIND)
            .put("region", regionOf(ticket))
            .put("account", accountId)
            .put("battle_tag", if (sameAccount) record?.optString("battle_tag").orEmpty() else "")
            .put("tickets", tickets)
        if (sameAccount) {
            for (key in listOf("email", "country")) {
                record?.optString(key)?.takeIf { it.isNotEmpty() }?.let { out.put(key, it) }
            }
        }
        return out
    }

    internal fun parseAccount(json: JSONObject): BattleNetAccount? {
        if (json.optString("kind") != KIND) return null
        val tickets = HashMap<String, StoredTicket>()
        json.optJSONObject("tickets")?.let { t ->
            for (code in t.keys()) {
                val item = t.optJSONObject(code) ?: continue
                val st = item.optString("st")
                if (TICKET.matches(st)) tickets[code] = StoredTicket(st, item.optLong("at"))
            }
        }
        if (tickets.isEmpty()) return null
        val region = json.optString("region").takeIf { it in REGIONS }
            ?: regionOf(tickets.values.first().ticket)
        return BattleNetAccount(
            region = region,
            accountId = json.optString("account"),
            battleTag = json.optString("battle_tag"),
            tickets = tickets,
            email = json.optString("email"),
            country = json.optString("country"),
        )
    }

    private fun credentialsFile(context: Context) = File(context.applicationContext.filesDir, CREDENTIALS_FILE)

    @Synchronized
    fun account(context: Context): BattleNetAccount? {
        val file = credentialsFile(context)
        if (!file.exists()) return null
        return try {
            parseAccount(JSONObject(String(Crypto.decrypt(file.readBytes()), Charsets.UTF_8)))
        } catch (e: Exception) {
            Timber.w("Battle.net saved sign-in could not be read")
            null
        }
    }

    fun isSignedIn(context: Context, code: String = HEARTHSTONE_CODE): Boolean =
        account(context)?.tickets?.containsKey(code) == true

    /** The ticket a launch writes: the one kept for the game's code, else the newest kept. */
    fun launchTicket(account: BattleNetAccount, code: String = HEARTHSTONE_CODE): String? =
        (account.tickets[code] ?: account.tickets.values.maxByOrNull { it.savedAt })?.ticket

    /**
     * Saves [ticket] for [code] in the encrypted, app-private credential file and reads it back
     * to verify it. Throws [IOException] when the file could not be read, written or verified.
     */
    @Synchronized
    fun saveTicket(
        context: Context,
        ticket: String,
        code: String = HEARTHSTONE_CODE,
        savedAt: Long = System.currentTimeMillis(),
    ): BattleNetAccount {
        require(TICKET.matches(ticket)) { "invalid Battle.net ticket" }
        val app = context.applicationContext
        val file = credentialsFile(context)
        val old = if (file.exists()) {
            val json = try {
                JSONObject(String(Crypto.decrypt(file.readBytes()), Charsets.UTF_8))
            } catch (e: Exception) {
                throw IOException("the saved Battle.net sign-in could not be read")
            }
            json.takeIf { it.optString("kind") == KIND }
        } else {
            null
        }
        val sameAccount = old != null && old.optString("kind") == KIND && old.optString("account") == ticket.substringAfterLast('-')
        val record = withTicket(old, ticket, code, savedAt)
        val bytes = Crypto.encrypt(record.toString().toByteArray(Charsets.UTF_8))
        val tmp = File(app.filesDir, "$CREDENTIALS_FILE.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("the Battle.net sign-in could not be saved")
        }
        val saved = try {
            val back = JSONObject(String(Crypto.decrypt(file.readBytes()), Charsets.UTF_8))
            parseAccount(back)?.takeIf { it.tickets[code]?.ticket == ticket }
        } catch (e: Exception) {
            null
        } ?: throw IOException("the saved Battle.net sign-in could not be verified")
        if (!sameAccount) generation++
        return saved
    }

    /**
     * Keeps what the account page tells: the BattleTag the account shows as, and the email and
     * country the Battle.net app writes into a game's launch options beside its ticket. Ported
     * from DroidDeck's BattleNetAuth.rememberProfile.
     */
    @Synchronized
    fun rememberProfile(context: Context, readUnder: Long, tag: String, email: String, country: String): Boolean {
        if (readUnder != generation) return true
        val app = context.applicationContext
        val file = credentialsFile(context)
        if (!file.exists()) return true
        val (json, readable) = try {
            val parsed = JSONObject(String(Crypto.decrypt(file.readBytes()), Charsets.UTF_8))
            if (parsed.optString("kind") != KIND) return true
            parsed to true
        } catch (e: Exception) {
            null to false
        }
        if (!readable || json == null) return false
        val changed = (tag.isNotEmpty() && json.optString("battle_tag") != tag) ||
            (email.isNotEmpty() && json.optString("email") != email) ||
            (country.isNotEmpty() && json.optString("country") != country)
        if (!changed) return true
        if (tag.isNotEmpty()) json.put("battle_tag", tag)
        if (email.isNotEmpty()) json.put("email", email)
        if (country.isNotEmpty()) json.put("country", country)
        val tmp = File(app.filesDir, "$CREDENTIALS_FILE.tmp")
        return try {
            tmp.writeBytes(Crypto.encrypt(json.toString().toByteArray(Charsets.UTF_8)))
            if (!tmp.renameTo(file)) {
                tmp.delete()
                return false
            }
            val kept = JSONObject(String(Crypto.decrypt(file.readBytes()), Charsets.UTF_8))
            (tag.isEmpty() || kept.optString("battle_tag") == tag) &&
                (email.isEmpty() || kept.optString("email") == email) &&
                (country.isEmpty() || kept.optString("country") == country)
        } catch (e: Exception) {
            tmp.delete()
            false
        }
    }

    /** Signs out: forgets the saved tickets and profile, then clears Battle.net's web cookies. */
    @Synchronized
    fun signOut(context: Context, done: () -> Unit = {}) {
        generation++
        val file = credentialsFile(context)
        runCatching { if (file.exists()) file.delete() }
        runCatching { BattleNetCookies.clearSession(done) }.onFailure { done() }
    }
}
