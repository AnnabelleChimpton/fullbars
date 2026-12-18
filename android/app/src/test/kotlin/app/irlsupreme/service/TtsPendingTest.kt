package app.irlsupreme.service

import org.junit.Assert.*
import org.junit.Test

class TtsPendingTest {
    @Test fun endingRefundsWaitingAndDequeuedRequestsExactlyOnce() {
        val ledger = RedemptionLedger()
        ledger.open()
        val persisted = mutableListOf<RewardDecision>()
        for (id in listOf("spoken", "synthesizing", "queued")) assertTrue(ledger.accept(id, "reward") { persisted.add(it) })
        assertFalse(ledger.accept("queued", "reward") {})
        assertTrue(ledger.finish("spoken", true)!!.spoken)
        assertEquals(persisted.drop(1), ledger.close())
        assertNull(ledger.finish("synthesizing", true))
        assertTrue(ledger.close().isEmpty())
        assertFalse(ledger.accept("late", "reward") {})
    }

    @Test fun noChannelPointsBeforePublicConnection() {
        assertFalse(rewardAllowed(true, false, 20))
        assertFalse(rewardAllowed(false, true, 20))
        assertFalse(rewardAllowed(false, false, 0))
        assertTrue(rewardAllowed(false, false, 20))
    }
}
