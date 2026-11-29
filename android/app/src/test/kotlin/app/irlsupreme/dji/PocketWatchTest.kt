package app.irlsupreme.dji

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PocketWatchTest {
    private val t0 = 1_000_000L

    @Test fun `a restarted link isn't restarted again for the old link's gap`() {
        // 2026-11-28 20:12:05: the camera had been gone 17 s (disconnected, last frame 27 s ago) when the new link said
        // streaming; it was restarted on the spot, before it could send a frame. Now it gets its startup grace.
        val streaming = t0
        val disconnected = t0 - 13_000
        assertNull(PocketWatch.restartReason(streaming + 1_000, streaming, idleMs = 28_000, disconnected, stationChangedAtMs = 0))
        assertNull(PocketWatch.restartReason(streaming + 15_000, streaming, idleMs = 42_000, disconnected, stationChangedAtMs = 0))
        assertEquals(
            "no picture 21000 ms after it started",
            PocketWatch.restartReason(streaming + 21_000, streaming, idleMs = 48_000, disconnected, stationChangedAtMs = 0),
        )
    }

    @Test fun `a camera that connected, then ended its stream, is restarted after 3 s`() {
        val streaming = t0
        val ended = t0 + 60_000
        assertNull(PocketWatch.restartReason(ended + 2_000, streaming, idleMs = 2_000, ended, stationChangedAtMs = 0))
        assertEquals("its stream ended", PocketWatch.restartReason(ended + 3_500, streaming, idleMs = 3_500, ended, stationChangedAtMs = 0))
    }

    @Test fun `a picture that stops is restarted after 12 s, or 2,5 s just after the phone's Wi-Fi changed`() {
        val streaming = t0
        val now = t0 + 300_000
        assertNull(PocketWatch.restartReason(now, streaming, idleMs = 5_000, disconnectedSinceMs = 0, stationChangedAtMs = 0))
        assertEquals("no frames for 13000 ms", PocketWatch.restartReason(now, streaming, idleMs = 13_000, disconnectedSinceMs = 0, stationChangedAtMs = 0))
        assertEquals(
            "no frames for 3000 ms after the phone's Wi-Fi changed",
            PocketWatch.restartReason(now, streaming, idleMs = 3_000, disconnectedSinceMs = 0, stationChangedAtMs = now - 1_000),
        )
        // A short hiccup right after the change is left alone, and so is a 3 s gap long after it.
        assertNull(PocketWatch.restartReason(now, streaming, idleMs = 2_000, disconnectedSinceMs = 0, stationChangedAtMs = now - 1_000))
        assertNull(PocketWatch.restartReason(now, streaming, idleMs = 3_000, disconnectedSinceMs = 0, stationChangedAtMs = now - 60_000))
    }

    @Test fun `a Wi-Fi change during a new link's startup doesn't cut its grace short`() {
        val streaming = t0
        assertNull(PocketWatch.restartReason(streaming + 5_000, streaming, idleMs = 30_000, disconnectedSinceMs = 0, stationChangedAtMs = streaming))
    }

    @Test fun `nothing to watch until the link streams`() {
        assertNull(PocketWatch.restartReason(t0, streamingSinceMs = 0, idleMs = 60_000, disconnectedSinceMs = t0 - 30_000, stationChangedAtMs = t0))
    }
}
