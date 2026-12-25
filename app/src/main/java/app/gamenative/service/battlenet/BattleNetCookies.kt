package app.gamenative.service.battlenet

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Expires Battle.net's web cookies, ported from DroidDeck's WebCookies and BattleNetAuth.forget.
 * A sign-in starts from a clean Blizzard web session, so the game-ticket login shows its login
 * form instead of skipping to the account overview. Only Battle.net cookies are touched.
 */
internal object BattleNetCookies {
    private val SIGN_IN_URLS = listOf(
        "https://us.battle.net/login/", "https://eu.battle.net/login/", "https://kr.battle.net/login/",
        "https://account.battle.net/", "https://us.account.battle.net/", "https://eu.account.battle.net/",
        "https://kr.account.battle.net/", "https://oauth.battle.net/", "https://identity.battle.net/",
        "https://battle.net/",
    )
    private val CN_SIGN_IN_URLS = listOf(
        "https://account.battlenet.com.cn/", "https://www.battlenet.com.cn/", "https://battlenet.com.cn/",
    )

    suspend fun clearSessionAwait() = suspendCancellableCoroutine { continuation ->
        clearSession { if (continuation.isActive) continuation.resume(Unit) }
    }

    fun clearSession(done: () -> Unit) {
        runCatching {
            onMain {
                expire(SIGN_IN_URLS, ".battle.net") {
                    runCatching { expire(CN_SIGN_IN_URLS, ".battlenet.com.cn") { done() } }.onFailure { done() }
                }
            }
        }.onFailure { done() }
    }

    /** Clears the game-ticket login's own host session, not the account pages' session. */
    fun clearTicketSession(region: String, done: () -> Unit) {
        val host = BattleNetAuth.host(region)
        runCatching {
            onMain { expire(listOf("https://$host/login/", "https://$host/"), host) { done() } }
        }.onFailure { done() }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else Handler(Looper.getMainLooper()).post(block)
    }

    private fun expire(urls: List<String>, domain: String, done: () -> Unit) {
        val cookies = CookieManager.getInstance()
        val lines = urls.flatMap { url ->
            val uri = Uri.parse(url)
            val host = uri.host
            val names = cookies.getCookie(url).orEmpty().split(';')
                .map { it.substringBefore('=').trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            if (names.isEmpty()) return@flatMap emptyList()
            val segments = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }
            val scopes = (listOf("/") + segments.indices.map { i -> "/" + segments.take(i + 1).joinToString("/") }).distinct()
            val domains = listOfNotNull(domain, host?.takeIf { it.endsWith(domain) }).distinct()
            names.flatMap { name ->
                scopes.flatMap { path ->
                    listOf("$name=; Max-Age=0; Path=$path; Secure") +
                        domains.map { "$name=; Max-Age=0; Path=$path; Secure; Domain=$it" }
                }.map { url to it }
            }
        }
        if (lines.isEmpty()) {
            done()
            return
        }
        var left = lines.size
        for ((url, line) in lines) {
            cookies.setCookie(url, line) {
                if (--left == 0) {
                    cookies.flush()
                    done()
                }
            }
        }
    }
}
