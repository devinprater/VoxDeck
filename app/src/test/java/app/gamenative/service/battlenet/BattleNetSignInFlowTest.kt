package app.gamenative.service.battlenet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BattleNetSignInFlowTest {
    private val ticket = "US-0123456789abcdef0123456789abcdef-1234567"

    @Test
    fun `flow opens the Hearthstone ticket login for its region`() {
        val flow = BattleNetSignInFlow(region = "us", code = "WTCG")
        assertEquals("https://us.battle.net/login/en/?externalChallenge=login&app=WTCG", flow.startUrl)
    }

    @Test
    fun `redirect gives the ticket and ordinary pages continue`() {
        val flow = BattleNetSignInFlow(region = "us", code = "WTCG")
        assertTrue(flow.isRedirect("http://localhost:0/?ST=$ticket"))
        assertEquals(ticket, flow.ticketFromRedirect("http://localhost:0/?ST=$ticket"))
        assertFalse(flow.isRedirect("https://us.battle.net/login/en/?externalChallenge=login&app=WTCG"))
        assertNull(flow.ticketFromRedirect("http://localhost:0/?ST=bad"))
    }

    @Test
    fun `account overview retries once then fails with a plain reason`() {
        val flow = BattleNetSignInFlow(region = "us", code = "WTCG")
        assertEquals(
            BattleNetSignInFlow.PageResult.Continue,
            flow.onPageFinished("https://us.battle.net/login/en/?externalChallenge=login&app=WTCG"),
        )
        assertEquals(BattleNetSignInFlow.PageResult.Continue, flow.onPageFinished(null))
        assertEquals(
            BattleNetSignInFlow.PageResult.Retry,
            flow.onPageFinished("https://account.battle.net/overview"),
        )
        assertEquals(
            BattleNetSignInFlow.PageResult.Continue,
            flow.onPageFinished("https://us.battle.net/login/en/?externalChallenge=login&app=WTCG"),
        )
        assertEquals(
            BattleNetSignInFlow.PageResult.Failed(BattleNetAuth.MESSAGE_VERIFICATION),
            flow.onPageFinished("https://account.battle.net/overview"),
        )
    }
}
