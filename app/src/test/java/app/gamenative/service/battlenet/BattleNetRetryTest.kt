package app.gamenative.service.battlenet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The retry policy that keeps a Battle.net download going when the network really drops. */
@RunWith(RobolectricTestRunner::class)
class BattleNetRetryTest {

    @Test
    fun `network failures retry and real faults do not`() {
        assertTrue(BattleNetInstall.isRetryable("The game data did not download: timed out"))
        assertTrue(BattleNetInstall.isRetryable("The download indexes could not be fetched: connection reset"))
        assertTrue(BattleNetInstall.isRetryable("Blizzard's servers did not answer (timed out)"))
        assertFalse(BattleNetInstall.isRetryable("Not enough free space: need 30.0 GB, only 10.0 GB free"))
        assertFalse(BattleNetInstall.isRetryable("Blizzard has no Windows version of this game"))
        assertFalse(BattleNetInstall.isRetryable("The installed language enUS is not offered by this build"))
    }

    @Test
    fun `retry backoff grows and caps at one minute`() {
        assertEquals(5_000L, BattleNetInstall.retryDelayMs(1))
        assertEquals(10_000L, BattleNetInstall.retryDelayMs(2))
        assertEquals(20_000L, BattleNetInstall.retryDelayMs(3))
        assertEquals(40_000L, BattleNetInstall.retryDelayMs(4))
        assertEquals(60_000L, BattleNetInstall.retryDelayMs(5))
        assertEquals(60_000L, BattleNetInstall.retryDelayMs(19))
    }
}
