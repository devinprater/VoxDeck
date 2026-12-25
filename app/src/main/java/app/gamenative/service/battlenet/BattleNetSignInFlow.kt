package app.gamenative.service.battlenet

/**
 * State of one Battle.net game-ticket sign-in, ported from DroidDeck's BattleNetTicketLogin.
 * It opens Blizzard's login page for [code], catches the localhost redirect that carries the
 * ST ticket, and retries once if Blizzard sends the page back to the account overview instead
 * of showing a login form.
 */
class BattleNetSignInFlow(
    val region: String = BattleNetAuth.defaultRegion(),
    val code: String = BattleNetAuth.HEARTHSTONE_CODE,
) {
    sealed interface PageResult {
        data object Continue : PageResult
        data object Retry : PageResult
        data class Failed(val message: String) : PageResult
    }

    val startUrl: String = BattleNetAuth.loginUrl(region, code)
    private var retried = false

    fun isRedirect(url: String?): Boolean = url != null && BattleNetAuth.isRedirect(url)

    fun ticketFromRedirect(url: String): String? = BattleNetAuth.ticket(url)

    /**
     * Called when a page finishes loading. The account overview on the first try means a live web
     * session answered instead of the ticket login: [PageResult.Retry] asks for its cookies to be
     * cleared and the login opened once more. On the second try the login failed.
     */
    fun onPageFinished(url: String?): PageResult {
        if (!BattleNetAuth.isAccountPage(url)) return PageResult.Continue
        if (!retried) {
            retried = true
            return PageResult.Retry
        }
        return PageResult.Failed(BattleNetAuth.MESSAGE_VERIFICATION)
    }
}
