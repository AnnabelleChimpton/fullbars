package app.irlsupreme.service

import app.irlsupreme.engine.CameraPhase
import app.irlsupreme.engine.ConnectionPhase
import app.irlsupreme.engine.EngineState
import app.irlsupreme.engine.LinkInfo
import app.irlsupreme.engine.Scene
import app.irlsupreme.engine.audio.ActiveInput
import org.junit.Assert.*
import org.junit.Test

class FieldReportTest {
    private val live = EngineState(running = true, liveSinceMs = 1000, connection = ConnectionPhase.LIVE,
        camera = CameraPhase.LIVE, phoneBatteryPct = 80)
    private val program = AirReading(AirMode.PROGRAM, audio = true)
    private val timeline = StreamTimeline(true)
    private fun sample(at: Long, state: EngineState = live, air: AirReading = program) =
        timeline.observe(state, air, 1000 + at, at)
    private fun finish(at: Long): FieldReport {
        timeline.finish(at)
        val report = requireNotNull(timeline.history)
        assertEquals(report, FieldReport.decode(report.encode()))
        return report
    }

    @Test fun twoHourOutingSeparatesChargingAndComparesOnlyEdges() {
        for (second in 0..7200) {
            val route = when {
                second < 300 -> 1
                second < 3000 -> 2
                second < 6400 -> 3
                second < 6900 -> 4
                else -> 5
            }
            sample(second * 1000L, live.copy(
                batteryCharging = second in 1200 until 4800,
                thermalRung = if (second in 0..59 || second in 3000..5999 || second in 6300..6599) 1 else 0,
                droppedFrames = when {
                    second < 600 -> 0L
                    second < 3500 -> 4L
                    second < 6500 -> 70L
                    else -> 81L
                },
                micInput = ActiveInput(route, 1, "private mic name"),
            ), program.copy(queueAgeMs = when (second) {
                90 -> 200L
                4000 -> 9000L
                6500 -> 840L
                else -> 0L
            }))
        }
        val r = finish(7200000)
        assertEquals(WindowStats(60000, 4, 1, 200), r.first)
        assertEquals(WindowStats(300000, 11, 2, 840), r.last)
        assertEquals(3600000L, r.coverage.chargingMs)
        assertEquals(3600000L, r.coverage.batteryMs)
        assertEquals(7200000L, r.coverage.cameraMs)
        assertTrue(r.lines().any { "charging" in it })
        assertEquals(4, r.lines().count { "mic route changed" in it })
        assertFalse(r.encode().contains("private mic"))
    }

    @Test fun evidenceExpiresEvenBetweenSamplesAndCardsOverlapBackup() {
        sample(0, air = program.copy(audioAt = 0, expiresAt = 5000))
        sample(8000, live.copy(scene = Scene.BRB, micMuted = true),
            AirReading(AirMode.WEAK, audio = true, expiresAt = 11000))
        sample(12000, air = AirReading(AirMode.WEAK, audio = true, phoneAudioAt = 12000))
        sample(14000, air = AirReading(AirMode.BACKUP, audio = true))
        val r = finish(16000)
        assertEquals(5000L, r.coverage.cameraMs)
        assertEquals(4000L, r.coverage.cardMs)
        assertEquals(7000L, r.coverage.backupMs)
        assertEquals(4000L, r.coverage.unknownMs)
        assertEquals(6000L, r.coverage.audioUnknownMs)
        assertTrue(r.lines()[2].contains("Server backup"))
        assertTrue(r.lines()[1].contains("Manual BRB · muted · connected · Server backup"))
    }

    @Test fun statusChurnCannotDisplaceMarksOrStopCoverage() {
        sample(0)
        assertEquals(500L, timeline.mark(live, 1500, 500))
        for (i in 1..900) sample(i * 1000L, live.copy(micMuted = i % 2 != 0))
        assertEquals(900000L, timeline.mark(live, 901000, 900000))
        val r = finish(900000)
        assertTrue(r.truncated)
        assertEquals(EVENT_LIMIT, r.events.size)
        assertEquals(900000L, r.events.last().at)
        assertEquals(900000L, r.coverage.cameraMs)
        assertEquals(listOf(500L, 900000L), r.marks)
        assertEquals("0:15:00", momentTime(r.marks.last()))
    }

    @Test fun elapsedClockSurvivesWallTimeJumpsAndIgnoresLateCallbacks() {
        timeline.observe(live, program, 3000, 50000)
        timeline.observe(live.copy(micMuted = true), program, 99999999, 52000)
        timeline.observe(live, program, 500, 51000)
        assertEquals(7000L, timeline.mark(live, 0, 55000))
        val r = finish(56000)
        assertEquals(listOf(2000L, 4000L), r.events.map { it.at })
        assertEquals(8000L, r.durationMs)
        assertEquals(2000L, r.coverage.unknownMs)
        assertNull(timeline.mark(live, 60000))
        timeline.finish(80000)
        assertSame(r, timeline.history)
    }

    @Test fun recoveryMilestonesAreIndependentAndNoSecretsAreStored() {
        val link = LinkInfo("wifi", "secret location", true, 2000, 10)
        val state = live.copy(links = listOf(link), lastError = "secret key", externalCamera = "secret ip")
        val good = program.copy(push = PushState.FLOWING, writeAt = 0, keeper = "secret generation")
        sample(0, state, good)
        sample(1000, state.copy(links = listOf(link.copy(up = false))), AirReading())
        sample(3000, state, AirReading(AirMode.BACKUP))
        sample(5000, state, program.copy(push = PushState.DELAYED))
        sample(8000, state, good.copy(writeAt = 8000))
        sample(10000, state, AirReading(AirMode.ERROR))
        val r = finish(11000)
        assertEquals(listOf(
            "0:00:01 Links down → 0:00:03 links returned → 0:00:03 backup → 0:00:05 program confirmed → 0:00:08 output moving",
            "0:00:10 Output trouble · recovery unconfirmed",
        ), r.incidents())
        assertFalse(r.encode().contains("secret"))
        assertFalse(r.encode().contains("Camera confirmed"))
    }

    @Test fun directStreamDoesNotInventServerEvidenceOrPowerState() {
        val direct = StreamTimeline(false)
        direct.observe(live.copy(phoneBatteryPct = -1), program.copy(queueAgeMs = 25), 1000)
        direct.finish(6000)
        val r = requireNotNull(direct.history)
        assertEquals(Coverage(0, 0, 0, 0, 0, 0, 0), r.coverage)
        assertNull(r.first.peakQueueMs)
        assertTrue(r.incidents().isEmpty())
    }

    @Test fun sparseSamplesClipHeatAndQueueAgeToTheLastTwentyMinutes() {
        sample(0, live.copy(thermalRung = 1), program.copy(queueAgeMs = 9000))
        sample(3 * WINDOW_MS, live.copy(thermalRung = 1), program.copy(queueAgeMs = 30))
        val r = finish(3 * WINDOW_MS)
        assertEquals(WindowStats(WINDOW_MS, 0, 0, 9000), r.first)
        assertEquals(WindowStats(WINDOW_MS, 0, 0, 30), r.last)
    }

    @Test fun noRecoveryFromDisappearingLinkStatsOrStaleOutput() {
        val lost = LinkInfo("wifi", "ssid", false, 0, null)
        sample(0, air = program.copy(push = PushState.FLOWING, writeAt = 0))
        sample(1000, live.copy(links = listOf(lost)), AirReading())
        sample(2000, air = program.copy(push = PushState.UNKNOWN))
        sample(3000, live.copy(links = listOf(lost.copy(up = true))), program.copy(push = PushState.UNKNOWN))
        val incident = finish(4000).incidents().single()
        assertTrue(incident.contains("0:00:02 program confirmed → 0:00:03 links returned"))
        assertTrue(incident.endsWith("recovery unconfirmed"))
    }

    @Test fun markCapacityIsIndependentAndRejectedRequestsHaveNoTimestamp() {
        sample(0)
        repeat(MARK_LIMIT) { assertEquals(it.toLong(), timeline.mark(live, 1000, it.toLong())) }
        assertNull(timeline.mark(live, 3000, 2000))
        sample(3000, live.copy(micMuted = true))
        val r = finish(3000)
        assertEquals(MARK_LIMIT, r.marks.size)
        assertEquals(2, r.events.size)
    }

    @Test fun unknownVersionsAndPartialWritesAreIgnored() {
        assertNull(FieldReport.decode("""{"v":2}"""))
        assertNull(FieldReport.decode("""{"v":1,"coverage":"""))
    }
}
