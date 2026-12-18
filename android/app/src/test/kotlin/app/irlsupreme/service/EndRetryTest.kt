package app.irlsupreme.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EndRetryTest {
    @Test fun `retries quickly at first, then every 30 s, until the server's hold would be over`() {
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 30_000L), (0..5).map { EndRetry.delayMs(it) })
        // The server holds a dropped stream's slate for up to 10 minutes: the retries outlast it.
        assertTrue(EndRetry.GIVE_UP_AFTER_MS > 10 * 60_000L)
        // The first try is short (the stream is still stopping); the retries have time to spare.
        assertTrue(EndRetry.FIRST_TRY_MS < EndRetry.TIMEOUT_MS)
    }

    @Test fun `a new bonded stream stops the retries`() {
        val epoch = EndRetry.epoch
        assertTrue(EndRetry.sameStream(epoch))
        EndRetry.streamStarted()
        assertFalse(EndRetry.sameStream(epoch))
    }

    @Test fun retriesAreBoundToOneServerAndSession() {
        val u = ServerEnd.Unconfirmed(0, "current", pin = "server")
        assertTrue(u.matches("server", "current"))
        assertFalse(u.matches("other", "current"))
        assertFalse(u.matches("server", "later"))
        assertFalse(u.matches("server", null))
    }

    @Test fun `active retries stop after the budget even if hold is longer`() {
        val u = ServerEnd.Unconfirmed(startMs = 0, stream = "a", endedAtMs = 1_000)
        assertFalse(u.stale(1_000 + 10 * 60_000L))
        assertTrue(u.stale(1_000 + EndRetry.GIVE_UP_AFTER_MS + 1))
    }

    @Test fun `stream names carry their time so the server can order them`() {
        val a = BrbStream.name(1_000_000L, java.util.Random(1))
        val b = BrbStream.name(1_000_001L, java.util.Random(1))
        assertEquals("lfls", a.substringBefore('-'))
        assertEquals(16, a.substringAfter('-').length)
        assertTrue(b.substringBefore('-').toLong(36) > a.substringBefore('-').toLong(36))
        assertFalse(a.substringAfter('-').contains('-'))
    }
}
