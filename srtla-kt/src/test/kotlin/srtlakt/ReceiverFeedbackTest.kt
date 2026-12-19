// SPDX-License-Identifier: Apache-2.0
package srtlakt

import srtlakt.abr.ReceiverFeedback
import srtlakt.abr.ReceiverFeedback.Advice
import srtlakt.abr.ReceiverSample
import kotlin.test.*

class ReceiverFeedbackTest {
    private val policy = ReceiverFeedback()
    private fun sample(n: Long) = ReceiverSample("current", "keeper", 1, n, 100_000 + n * 1_000, n * 1_000, 500 * n, 6 * n)
    private fun update(s: ReceiverSample, now: Long = s.elapsedMs) =
        policy.update(s.bind("current", "keeper", s.atMs, now, 0, true), now)

    @Test fun staleWrongOrIncompleteEvidenceIsIgnored() {
        val s = sample(1)
        assertNull(ReceiverSample.parse("{}"))
        assertNull(s.bind("old", "keeper", s.atMs, 0, 0, true))
        assertNull(s.bind("current", "old", s.atMs, 0, 0, true))
        assertNull(s.bind("current", "keeper", s.atMs - 1, 0, 0, true))
        assertNull(s.bind("current", "keeper", s.atMs + 2_500, 0, 1_000, true))
    }

    @Test fun repeatedAndReorderedPollsCannotMultiplyLoss() {
        assertEquals(Advice.NONE, update(sample(1)))
        assertEquals(Advice.HOLD, update(sample(3)))
        assertEquals(12L, policy.delta?.lost)
        assertEquals(2_000L, policy.delta?.durationMs)
        assertEquals(Advice.HOLD, update(sample(3), 3_500))
        assertNull(policy.delta)
        assertEquals(Advice.HOLD, update(sample(2), 3_600))
        assertEquals(Advice.REDUCE, update(sample(4)))
        for (i in 5L..10) assertEquals(Advice.HOLD, update(sample(i)))
        assertEquals(Advice.NONE, update(sample(11).copy(lost = 60)))
    }

    @Test fun gapsCounterResetsAndReconnectsNeedNewEvidence() {
        update(sample(1))
        update(sample(2))
        assertEquals(Advice.NONE, update(sample(3).copy(session = 2)))
        assertEquals(Advice.NONE, update(sample(4))) // late session 1
        assertEquals(Advice.HOLD, update(sample(5).copy(session = 2)))
        assertEquals(Advice.NONE, update(sample(6).copy(session = 2, lost = 0)))
        assertEquals(Advice.NONE, update(sample(10).copy(session = 2)))
        assertEquals(Advice.NONE, policy.update(null, 11_000))
        assertEquals(Advice.NONE, update(sample(12)))
    }

    @Test fun timingAndUniqueShareBothMatter() {
        update(sample(1))
        assertEquals(Advice.NONE, update(sample(3).copy(lost = 11))) // five skips over two seconds
        assertEquals(Advice.NONE, update(sample(4).copy(received = 10_000)))
        assertEquals(Advice.NONE, update(sample(5).copy(received = 10_000))) // no progress
    }
}
