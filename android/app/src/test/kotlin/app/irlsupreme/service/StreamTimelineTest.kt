package app.irlsupreme.service

import app.irlsupreme.engine.CameraPhase
import app.irlsupreme.engine.ConnectionPhase
import app.irlsupreme.engine.EngineState
import app.irlsupreme.engine.Scene
import org.junit.Assert.*
import org.junit.Test

class StreamTimelineTest {
    private val timeline = StreamTimeline(true)
    private val live = EngineState(running = true, liveSinceMs = 1000, camera = CameraPhase.LIVE, connection = ConnectionPhase.LIVE)
    private val program = AirReading(AirMode.PROGRAM, true)

    @Test fun separatesLinkReturnFromCameraAndAudioConfirmation() {
        timeline.observe(live, program, 1000)
        timeline.observe(live, program, 2000)
        timeline.observe(live.copy(connection = ConnectionPhase.IDLE), AirReading(AirMode.BACKUP, true), 3000)
        timeline.observe(live, AirReading(), 6000)
        timeline.observe(live, program, 8000)
        timeline.finish(8000)
        val lines = timeline.history!!.lines()
        assertEquals(4, lines.size)
        assertEquals("0:00:02  Server backup · phone audio unconfirmed · reconnecting", lines[1])
        assertEquals("0:00:05  Picture unconfirmed · phone audio unconfirmed · connected", lines[2])
        assertEquals("0:00:07  Camera confirmed · phone audio advancing · connected", lines[3])
    }

    @Test fun timestampsOnlyWhileLiveAndOutsidePrivacy() {
        val locked = live.copy(privacyLocked = true, micMuted = true)
        timeline.observe(live.copy(scene = Scene.BRB), program, 1000)
        timeline.observe(locked, program, 5000)
        assertEquals(2000L, timeline.mark(live, 3000))
        for (state in listOf(locked, live.copy(scene = Scene.PRIVACY), live.copy(preview = true),
            live.copy(running = false), live.copy(liveSinceMs = 0), live.copy(scene = Scene.ENDING))) {
            assertNull(timeline.mark(state, 5000))
        }
        timeline.finish(5000)
        val lines = timeline.history!!.lines()
        assertTrue(lines.first().contains("Manual BRB"))
        assertEquals(listOf(2000L), timeline.history!!.marks)
        assertEquals("0:00:04  Privacy · muted · connected", lines.last())
    }
}
