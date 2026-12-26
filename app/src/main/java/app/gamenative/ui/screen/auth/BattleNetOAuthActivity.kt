package app.gamenative.ui.screen.auth

import android.app.Activity
import android.os.Bundle
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.lifecycleScope
import app.gamenative.service.battlenet.BattleNetAuth
import app.gamenative.service.battlenet.BattleNetCookies
import app.gamenative.service.battlenet.BattleNetLoginGate
import app.gamenative.service.battlenet.BattleNetSignInFlow
import app.gamenative.service.battlenet.BattleNetSignInResult
import app.gamenative.theme.ThemeManager
import app.gamenative.ui.component.dialog.AuthWebViewDialog
import app.gamenative.ui.theme.PluviaTheme
import app.gamenative.utils.redactUrlForLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Battle.net sign-in through Blizzard's own login page, ported from DroidDeck's Battle.net
 * Kotlin sign-in and adapted to VoxDeck's EaOAuthActivity / EaLoginGate pattern. The WebView
 * lets the user finish with Google or password, catches the redirect to `http://localhost:0/`
 * that carries the ST ticket, and saves the ticket to app-private encrypted storage.
 */
class BattleNetOAuthActivity : ComponentActivity() {
    private var finished = false
    private var handlingRedirect = false
    private var flow: BattleNetSignInFlow? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val currentFlow = BattleNetSignInFlow()
        flow = currentFlow
        val rawUserAgent = runCatching { WebSettings.getDefaultUserAgent(this) }.getOrNull()
        val userAgent = BattleNetAuth.userAgent(rawUserAgent)

        val client = object : WebViewClient() {
            private fun handleRedirect(url: String?): Boolean {
                if (!currentFlow.isRedirect(url)) return false
                if (finished || handlingRedirect) return true
                handlingRedirect = true
                val ticket = currentFlow.ticketFromRedirect(url.orEmpty())
                if (ticket == null) {
                    Timber.w("Battle.net redirect without a valid ticket: %s", redactUrlForLogging(url))
                    deliver(BattleNetSignInResult.Failure(BattleNetAuth.MESSAGE_NO_TICKET))
                    return true
                }
                lifecycleScope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        runCatching { BattleNetAuth.saveTicket(applicationContext, ticket, currentFlow.code) }.isSuccess
                    }
                    if (saved) {
                        Timber.i("Battle.net ticket saved for code %s", currentFlow.code)
                        deliver(BattleNetSignInResult.Success)
                    } else {
                        Timber.w("Battle.net ticket could not be saved for code %s", currentFlow.code)
                        deliver(BattleNetSignInResult.Failure(BattleNetAuth.MESSAGE_SAVE))
                    }
                }
                return true
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                handleRedirect(request?.url?.toString())

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = handleRedirect(url)

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (handleRedirect(url)) view?.stopLoading()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (handleRedirect(url)) return
                when (val result = currentFlow.onPageFinished(url)) {
                    BattleNetSignInFlow.PageResult.Continue -> Unit
                    is BattleNetSignInFlow.PageResult.Load -> {
                        if (result.clearTicketCookies) {
                            // Blizzard sent the ticket login to the account overview: clear the
                            // ticket login's own cookies and open it once more.
                            BattleNetCookies.clearTicketSession(currentFlow.region) {
                                view?.post { if (!finished) view.loadUrl(result.url) }
                            }
                        } else {
                            view?.post { if (!finished) view.loadUrl(result.url) }
                        }
                    }
                    is BattleNetSignInFlow.PageResult.Failed -> {
                        Timber.w("Battle.net sign-in could not be verified")
                        deliver(BattleNetSignInResult.Failure(result.message))
                    }
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame != true || finished) return
                if (handleRedirect(request.url?.toString())) return
                Timber.w("Battle.net sign-in page failed to load: %s", error?.description)
                deliver(BattleNetSignInResult.Failure(BattleNetAuth.MESSAGE_PAGE_LOAD))
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: android.net.http.SslError?) {
                handler?.cancel()
                if (finished) return
                Timber.w("Battle.net sign-in page failed its SSL check")
                deliver(BattleNetSignInResult.Failure(BattleNetAuth.MESSAGE_PAGE_LOAD))
            }
        }

        setContent {
            PluviaTheme(spec = ThemeManager.activeSpec.collectAsState().value) {
                AuthWebViewDialog(
                    isVisible = true,
                    url = currentFlow.startUrl,
                    onDismissRequest = { deliver(BattleNetSignInResult.Cancelled) },
                    customWebViewClient = client,
                    dialogTitle = "Battle.net sign-in",
                    userAgent = userAgent,
                    supportPopups = true,
                )
            }
        }
    }

    private fun deliver(result: BattleNetSignInResult) {
        if (finished) return
        finished = true
        setResult(if (result is BattleNetSignInResult.Success) Activity.RESULT_OK else Activity.RESULT_CANCELED)
        BattleNetLoginGate.deliver(result)
        finish()
    }

    override fun onDestroy() {
        if (isFinishing && !finished) deliver(BattleNetSignInResult.Cancelled)
        super.onDestroy()
    }
}
