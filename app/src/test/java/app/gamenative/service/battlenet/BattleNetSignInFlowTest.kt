package app.gamenative.service.battlenet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BattleNetSignInFlowTest {
    private val ticket = "US-0123456789abcdef0123456789abcdef-1234567"
    private val ticketLogin = "https://us.battle.net/login/en/?externalChallenge=login&app=WTCG"

    @Test
    fun `flow starts on the account pages and hands off to the Hearthstone ticket login`() {
        val flow = BattleNetSignInFlow(region = "us", code = "WTCG")
        assertEquals(BattleNetLibrary.START, flow.startUrl)
        assertEquals(ticketLogin, flow.ticketUrl)
        assertEquals(
            BattleNetSignInFlow.PageResult.Continue,
            flow.onPageFinished("https://account.battle.net/oauth2/authorization/account-settings"),
        )
        assertEquals(
            BattleNetSignInFlow.PageResult.Continue,
            flow.onPageFinished("https://account.battle.net/login/en/"),
        )
        assertEquals(
            BattleNetSignInFlow.PageResult.Load(ticketLogin),
            flow.onPageFinished("https://account.battle.net/overview"),
        )
        // After the hand-off, ordinary ticket-login pages just continue.
        assertEquals(BattleNetSignInFlow.PageResult.Continue, flow.onPageFinished(ticketLogin))
    }

    @Test
    fun `ticket login sent back to the account overview retries once then fails`() {
        val flow = BattleNetSignInFlow(region = "us", code = "WTCG")
        assertEquals(
            BattleNetSignInFlow.PageResult.Load(ticketLogin),
            flow.onPageFinished("https://account.battle.net/overview"),
        )
        assertEquals(
            BattleNetSignInFlow.PageResult.Load(ticketLogin, clearTicketCookies = true),
            flow.onPageFinished("https://account.battle.net/overview"),
        )
        assertEquals(
            BattleNetSignInFlow.PageResult.Failed(BattleNetAuth.MESSAGE_VERIFICATION),
            flow.onPageFinished("https://account.battle.net/overview"),
        )
    }

    @Test
    fun `redirect gives the ticket and ordinary pages continue`() {
        val flow = BattleNetSignInFlow(region = "us", code = "WTCG")
        assertTrue(flow.isRedirect("http://localhost:0/?ST=$ticket"))
        assertEquals(ticket, flow.ticketFromRedirect("http://localhost:0/?ST=$ticket"))
        assertFalse(flow.isRedirect(ticketLogin))
        assertNull(flow.ticketFromRedirect("http://localhost:0/?ST=bad"))
    }
}
