package app.gamenative.service.battlenet

/**
 * State of one Battle.net sign-in, ported from DroidDeck's BattleNetLogin / BattleNetTicketLogin.
 * It first opens Blizzard's account pages so the account session exists (the library reads them),
 * then opens the game-ticket login for [code] once the account page shows, catches the localhost
 * redirect that carries the ST ticket, and retries once if Blizzard sends the ticket login back
 * to the account overview instead of a login form.
 */
class BattleNetSignInFlow(
    val region: String = BattleNetAuth.defaultRegion(),
    val code: String = BattleNetAuth.HEARTHSTONE_CODE,
) {
    sealed interface PageResult {
        data object Continue : PageResult
        /** Load [url] in the same WebView; clear the ticket host's cookies first when asked. */
        data class Load(val url: String, val clearTicketCookies: Boolean = false) : PageResult
        data class Failed(val message: String) : PageResult
    }

    /** The account pages: signing in here gives the library its session. */
    val startUrl: String get() = BattleNetLibrary.START

    /** The game-ticket login, opened once the account page shows. */
    val ticketUrl: String = BattleNetAuth.loginUrl(region, code)

    private var handedOff = false
    private var retried = false

    fun isRedirect(url: String?): Boolean = url != null && BattleNetAuth.isRedirect(url)

    fun ticketFromRedirect(url: String): String? = BattleNetAuth.ticket(url)

    /**
     * Called when a page finishes loading. Before the hand-off, the bare account root counts as
     * signed in only after the page moves itself on to the overview, so any account page hands off
     * to the ticket login. After it, an account overview answer means a live session answered
     * instead of a login form for the game's code: one retry with the ticket host's cookies
     * cleared, then the sign-in failed.
     */
    fun onPageFinished(url: String?): PageResult {
        if (!handedOff) {
            if (!BattleNetLibrary.onAccountPage(url, root = true)) return PageResult.Continue
            handedOff = true
            return PageResult.Load(ticketUrl)
        }
        if (!BattleNetLibrary.onAccountPage(url, root = true)) return PageResult.Continue
        if (!retried) {
            retried = true
            return PageResult.Load(ticketUrl, clearTicketCookies = true)
        }
        return PageResult.Failed(BattleNetAuth.MESSAGE_VERIFICATION)
    }
}
