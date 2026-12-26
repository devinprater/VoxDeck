package app.gamenative.service.battlenet

import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BattleNetAuthTest {
    private val ticket = "US-0123456789abcdef0123456789abcdef-1234567"

    @Test
    fun `ticket is read from the localhost redirect`() {
        assertEquals(ticket, BattleNetAuth.ticket("http://localhost:0/?ST=$ticket"))
        assertEquals(ticket, BattleNetAuth.ticket("http://localhost:0/?foo=bar&ST=$ticket"))
        assertTrue(BattleNetAuth.isRedirect("http://localhost:0/?ST=$ticket"))
    }

    @Test
    fun `non-redirects and bad tickets give no ticket`() {
        assertNull(BattleNetAuth.ticket("https://us.battle.net/login/en/"))
        assertNull(BattleNetAuth.ticket("http://localhost:1/?ST=$ticket"))
        assertNull(BattleNetAuth.ticket("https://localhost:0/?ST=$ticket"))
        assertNull(BattleNetAuth.ticket("http://localhost:0/?ST=not-a-ticket"))
        assertNull(BattleNetAuth.ticket("http://localhost:0/?ST=US-0123456789abcdef0123456789abcdef"))
        assertNull(BattleNetAuth.ticket("http://localhost:0/?other=1"))
        assertFalse(BattleNetAuth.isRedirect("https://account.battle.net/overview"))
        assertTrue(BattleNetAuth.isRedirect("http://localhost:0/"))
    }

    @Test
    fun `login url uses the region host and game code`() {
        assertEquals(
            "https://us.battle.net/login/en/?externalChallenge=login&app=WTCG",
            BattleNetAuth.loginUrl("us"),
        )
        assertEquals(
            "https://eu.battle.net/login/en/?externalChallenge=login&app=WTCG",
            BattleNetAuth.loginUrl("eu", "WTCG"),
        )
        assertEquals(
            "https://account.battlenet.com.cn/login/zh/?externalChallenge=login&app=WTCG",
            BattleNetAuth.loginUrl("cn", "WTCG"),
        )
        assertEquals("account.battlenet.com.cn", BattleNetAuth.host("cn"))
        assertEquals("kr.battle.net", BattleNetAuth.host("kr"))
    }

    @Test
    fun `default region follows the device locale`() {
        assertEquals("us", BattleNetAuth.defaultRegion(Locale.US))
        assertEquals("eu", BattleNetAuth.defaultRegion(Locale.GERMANY))
        assertEquals("eu", BattleNetAuth.defaultRegion(Locale.UK))
        assertEquals("kr", BattleNetAuth.defaultRegion(Locale.KOREA))
        assertEquals("kr", BattleNetAuth.defaultRegion(Locale.TAIWAN))
        assertEquals("cn", BattleNetAuth.defaultRegion(Locale.CHINA))
        assertEquals("us", BattleNetAuth.defaultRegion(Locale.CANADA))
    }

    @Test
    fun `region comes from the ticket prefix`() {
        assertEquals("us", BattleNetAuth.regionOf("US-0123456789abcdef0123456789abcdef-1"))
        assertEquals("eu", BattleNetAuth.regionOf("EU-0123456789abcdef0123456789abcdef-1"))
        assertEquals("kr", BattleNetAuth.regionOf("KR-0123456789abcdef0123456789abcdef-1"))
        assertEquals("cn", BattleNetAuth.regionOf("CN-0123456789abcdef0123456789abcdef-1"))
        assertEquals("kr", BattleNetAuth.regionOf("TW-0123456789abcdef0123456789abcdef-1"))
        assertEquals("us", BattleNetAuth.regionOf("XX-0123456789abcdef0123456789abcdef-1"))
    }

    @Test
    fun `account page detection matches the Blizzard overview only`() {
        assertTrue(BattleNetAuth.isAccountPage("https://account.battle.net/overview"))
        assertTrue(BattleNetAuth.isAccountPage("https://account.battle.net/"))
        assertFalse(BattleNetAuth.isAccountPage("https://account.battle.net/oauth2/authorization/account-settings"))
        assertFalse(BattleNetAuth.isAccountPage("https://account.battle.net/callback"))
        assertFalse(BattleNetAuth.isAccountPage("https://account.battle.net/login/en/"))
        assertFalse(BattleNetAuth.isAccountPage("https://us.battle.net/login/en/?externalChallenge=login&app=WTCG"))
        assertFalse(BattleNetAuth.isAccountPage(null))
    }

    @Test
    fun `user agent drops the webview markers`() {
        val raw = "Mozilla/5.0 (Linux; Android 16; Pixel 9a Build/BP3A.250905.014; wv) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Version/4.0 Chrome/140.0.7339.207 Mobile Safari/537.36"
        val cleaned = BattleNetAuth.cleanUserAgent(raw)
        val agent = requireNotNull(cleaned)
        assertTrue(agent.contains("Chrome/140.0.7339.207"))
        assertFalse(agent.contains("; wv)"))
        assertFalse(agent.contains("Version/4.0"))
        assertFalse(agent.contains("Build/"))
        assertNull(BattleNetAuth.cleanUserAgent("Mozilla/5.0 AppleWebKit/537.36"))
    }

    @Test
    fun `saving a ticket keeps the same account other tickets and profile`() {
        val old = JSONObject()
            .put("kind", "web")
            .put("region", "us")
            .put("account", "1234567")
            .put("battle_tag", "Landon#1234")
            .put("email", "user@example.com")
            .put("country", "US")
            .put("tickets", JSONObject().put("WoW", JSONObject().put("st", "US-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-1234567").put("at", 1L)))

        val record = BattleNetAuth.withTicket(old, ticket, "WTCG", 2L)

        assertEquals("web", record.getString("kind"))
        assertEquals("us", record.getString("region"))
        assertEquals("1234567", record.getString("account"))
        assertEquals("Landon#1234", record.getString("battle_tag"))
        assertEquals("user@example.com", record.getString("email"))
        assertEquals("US", record.getString("country"))
        val tickets = record.getJSONObject("tickets")
        assertEquals(ticket, tickets.getJSONObject("WTCG").getString("st"))
        assertEquals(2L, tickets.getJSONObject("WTCG").getLong("at"))
        assertEquals("US-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-1234567", tickets.getJSONObject("WoW").getString("st"))
        // The input record is not changed.
        assertFalse(old.getJSONObject("tickets").has("WTCG"))

        val account = BattleNetAuth.parseAccount(record)
        val saved = requireNotNull(account)
        assertEquals("us", saved.region)
        assertEquals("Landon#1234", saved.battleTag)
        assertEquals(ticket, BattleNetAuth.launchTicket(saved, "WTCG"))
        assertEquals(ticket, BattleNetAuth.launchTicket(saved, "OTHER"))
    }

    @Test
    fun `a ticket for another account replaces the old tickets and profile`() {
        val old = JSONObject()
            .put("kind", "web")
            .put("account", "1234567")
            .put("battle_tag", "Landon#1234")
            .put("email", "user@example.com")
            .put("tickets", JSONObject().put("WTCG", JSONObject().put("st", ticket).put("at", 1L)))
        val other = "EU-fedcba9876543210fedcba9876543210-7654321"

        val record = BattleNetAuth.withTicket(old, other, "WTCG", 5L)

        assertEquals("eu", record.getString("region"))
        assertEquals("7654321", record.getString("account"))
        assertEquals("", record.getString("battle_tag"))
        assertFalse(record.has("email"))
        val tickets = record.getJSONObject("tickets")
        assertEquals(1, tickets.length())
        assertEquals(other, tickets.getJSONObject("WTCG").getString("st"))
    }

    @Test
    fun `a malformed stored record has no account`() {
        assertNull(BattleNetAuth.parseAccount(JSONObject().put("kind", "native")))
        assertNull(BattleNetAuth.parseAccount(JSONObject().put("kind", "web").put("tickets", JSONObject())))
        val bad = JSONObject().put("kind", "web")
            .put("tickets", JSONObject().put("WTCG", JSONObject().put("st", "bad")))
        assertNull(BattleNetAuth.parseAccount(bad))
    }
}
