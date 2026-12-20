package app.irlsupreme.engine

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class WeakAudioTest {
    @Test fun pairedFrameMatchesKeeperVectorAndLeavesCodecBufferAlone() {
        val gate = WeakAudio()
        val frame = ByteBuffer.wrap("!abc".toByteArray()).apply { position(1) }
        assertNull(gate.tag(frame, 1234567, 1250000, true))
        gate.renew(42, 1000000)
        val data = requireNotNull(gate.tag(frame, 1234567, 1250000, true))
        assertEquals("811846425631000000000000002a000000000012d687a89d3358616263",
            data.array().joinToString("") { "%02x".format(it) })
        assertEquals(1, frame.position())
    }

    @Test fun onlyUnmutedLiveProgramCanSupplyWeakAudio() {
        for (scene in Scene.entries) {
            assertEquals(scene == Scene.LIVE, WeakAudio.eligible(scene, false, false, AudioInput.OK, false))
        }
        assertFalse(WeakAudio.eligible(Scene.LIVE, true, false, AudioInput.OK, false))
        assertFalse(WeakAudio.eligible(Scene.LIVE, false, true, AudioInput.OK, false))
        assertFalse(WeakAudio.eligible(Scene.LIVE, false, false, AudioInput.OK, true))
        for (input in AudioInput.entries) {
            assertEquals(input == AudioInput.OK, WeakAudio.eligible(Scene.LIVE, false, false, input, false))
        }
    }

    @Test fun cutsExpireHistoryAndRevocationIsImmediate() {
        val gate = WeakAudio()
        val frame = ByteBuffer.wrap(byteArrayOf(1, 2, 3))
        gate.renew(1, 0)
        assertNull(gate.tag(frame, 250000, 300000, false))
        gate.cut(300000)
        assertNull(gate.tag(frame, 290000, 310000, true))
        gate.renew(1, 320000)
        assertNull(gate.tag(frame, 330000, 340000, true))
        assertNotNull(gate.tag(frame, 500000, 510000, true))
        gate.renew(2, 520000)
        assertNull(gate.tag(frame, 500000, 530000, true))
        assertNull(gate.tag(frame, 700000, 1300000, true))
        assertNull(gate.tag(frame, 8000000, 8000000, true))
        gate.renew(2, 8100000)
        assertNotNull(gate.tag(frame, 8400000, 8500000, true))
        gate.renew(0, 8600000)
        assertNull(gate.tag(frame, 9000000, 9000000, true))
    }
}
