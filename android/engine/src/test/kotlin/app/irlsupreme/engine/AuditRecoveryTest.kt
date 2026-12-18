package app.irlsupreme.engine

import app.irlsupreme.engine.audio.AudioRecovery
import app.irlsupreme.engine.video.CardBarrier
import app.irlsupreme.engine.video.Slates
import org.junit.Assert.*
import org.junit.Test

class AuditRecoveryTest {
    @Test fun manualMuteSurvivesPrivacyAndModeratorReturn() {
        for (manual in listOf(true, false)) {
            val mute = SceneMute()
            mute.manual(manual)
            assertTrue(mute.enter(Scene.PRIVACY))
            assertTrue(mute.enter(Scene.BRB))
            assertEquals(manual, mute.enter(Scene.LIVE))
            assertTrue(mute.enter(Scene.PRIVACY))
            assertEquals(manual, mute.enter(Scene.LIVE))
        }
    }

    @Test fun neverOpenOnCameraOrBlendOrFailedSwap() {
        val gate = CardBarrier(Slates.Card.STARTING_SOON)
        gate.rendered(null, false, true)
        gate.rendered(Slates.Card.BRB, false, true)
        gate.rendered(gate.card, true, true)
        gate.rendered(gate.card, false, false)
        assertFalse(gate.await(1))
        gate.rendered(gate.card, false, true)
        assertTrue(gate.await(1))
    }

    @Test fun stalledReadTimesOutAndReplacementCanDeliverPartialChunks() {
        var now = 0L
        fun read(block: (Int, Int) -> Int) = AudioRecovery.readFully(8, { true }, { now }, { now += 5_000_000L }, block)
        assertEquals(0, read { _, _ -> 0 })
        assertEquals(250_000_000L, now)
        assertEquals(-6, read { _, _ -> -6 })
        assertEquals(8, read { offset, left ->
            assertEquals(8, offset + left)
            minOf(left, 2)
        })
        assertEquals(0, AudioRecovery.readFully(8, { false }, { now }, {}, { _, _ -> error("stopped") }))
    }

    @Test fun stalledMicAndEncoderHaveSeparateDeadlines() {
        assertFalse(AudioRecovery.readStalled(21_000_000))
        assertTrue(AudioRecovery.readStalled(250_000_000))
        assertFalse(AudioRecovery.encoderStalled(250_000_000))
        assertTrue(AudioRecovery.encoderStalled(2_000_000_000))
        assertEquals(listOf(125L, 250L, 500L, 4000L), listOf(0, 1, 2, 500).map(AudioRecovery::backoffMs))
    }
}
