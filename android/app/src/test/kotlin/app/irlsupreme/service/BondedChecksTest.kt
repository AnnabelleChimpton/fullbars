package app.irlsupreme.service

import app.irlsupreme.engine.CameraPhase
import app.irlsupreme.engine.ConnectionPhase
import app.irlsupreme.engine.EngineState
import org.junit.Assert.*
import org.junit.Test

class BondedChecksTest {
    private val live = EngineState(running = true, liveSinceMs = 1000, connection = ConnectionPhase.LIVE, camera = CameraPhase.LIVE)
    private val monitor = AirMonitor("current")
    private fun status(
        t: Long, write: Long = t, generation: Long = 1, state: String = "flowing", overflows: Long = 0,
    ) = BrbStatus("live", "twitch", null, true, true, stream = "current", slateMatches = true,
        media = ServerMedia("current", "one", "live", t, t, t, t,
            PrimaryProgress(state, generation, write, 0, overflows, 0, false)))

    private fun sample(t: Long) = monitor.observe(status(100000 + t), t)

    @Test fun alternatingMissingPollsAndRestoringDoNotSuppressLossCue() {
        val cues = AirCues()
        val events = (0..21).mapNotNull { i ->
            val t = i * 2000L
            val air = if (i < 2 || i % 2 == 1) sample(t) else monitor.observe(null, t)
            cues.update(air, t, false, true)
        }
        assertEquals(listOf(AirCue.STARTED, AirCue.MONITOR), events)
        assertTrue(cues.monitoringLost)
        assertNull(cues.update(sample(44000), 44000, false, true))
        assertEquals(AirCue.RECOVERED, cues.update(sample(46000), 46000, false, true))
        assertFalse(cues.monitoringLost)
    }

    @Test fun queueAgeIsOnlyTakenFromTheMatchingPrimary() {
        sample(0)
        val response = status(101000)
        val media = requireNotNull(response.media)
        val delayed = response.copy(media = media.copy(primary = media.primary!!.copy(queueAgeMs = 2345)))
        assertEquals(2345L, monitor.observe(delayed, 1000).queueAgeMs)
        assertNull(monitor.observe(delayed.copy(stream = "other"), 1000).queueAgeMs)
        assertNull(monitor.observe(delayed.copy(outputKind = "record"), 1000).queueAgeMs)
    }

    @Test fun oneMissedPollDoesNotBuzz() {
        val cues = AirCues()
        val events = (0..5).mapNotNull { i ->
            val t = i * 2000L
            cues.update(if (i == 2) monitor.observe(null, t) else sample(t), t, false, true)
        }
        assertEquals(listOf(AirCue.STARTED), events)
    }

    @Test fun advancingInputCannotHideOverflowStaleWritesOrRestart() {
        sample(0)
        val healthy = sample(1000)
        assertEquals(PushState.FLOWING, healthy.push)
        assertEquals(PushState.DELAYED, monitor.observe(status(102000, overflows = 1), 2000).push)
        assertEquals(PushState.RECONNECTING, monitor.observe(status(103000, state = "reconnecting"), 3000).push)
        assertEquals(PushState.SYNCING, monitor.observe(status(104000, generation = 2), 4000).push)
        val frozen = monitor.observe(status(105000, write = 104000, generation = 2), 5000)
        assertEquals(PushState.SYNCING, frozen.push)
        assertEquals(PushState.FLOWING, monitor.observe(status(106000, generation = 2), 6000).push)
        assertEquals(PushState.UNKNOWN, monitor.observe(status(110000, write = 106000, generation = 2), 10000).push)
    }

    @Test fun recoveryNeedsANewPipeWriteInAdditionToAudioAndVideo() {
        val cues = AirCues()
        sample(0)
        assertEquals(AirCue.STARTED, cues.update(sample(1000), 1000, false, true))
        val delay = monitor.observe(status(102000, state = "delayed"), 2000)
        assertEquals(AirCue.OUTPUT, cues.update(delay, 2000, false, true))
        assertNull(cues.update(sample(3000), 3000, false, true))
        assertNull(cues.update(sample(4000), 4000, false, true))
        assertNull(cues.update(monitor.observe(status(105000, write = 104000), 5000), 5000, false, true))
        assertEquals(AirCue.RECOVERED, cues.update(sample(6000), 6000, false, true))
    }

    @Test fun sustainedScopedTestEvidenceIsRequiredForHandoff() {
        val checks = BondedChecks()
        for (i in 0..3) {
            val now = 2000L * i
            checks.observe(OperatorState(live, sample(now)), now)
            if (i < 3) assertNotEquals(TestCheck.READY, checks.check)
        }
        assertEquals(TestCheck.READY, checks.check)
        assertEquals(TestCheck.NO_MEDIA, checks.finish(11000).check)
        val air = sample(8000)
        for ((bad, reason) in listOf(
            air.copy(slateMatches = false) to TestCheck.SLATE,
            air.copy(testOutput = false) to TestCheck.DESTINATION,
            air.copy(push = PushState.UNKNOWN) to TestCheck.UNKNOWN,
            air.copy(audio = false, phoneAudioAt = null) to TestCheck.AUDIO,
            air.copy(pushGeneration = 2) to TestCheck.SHORT,
        )) {
            checks.observe(OperatorState(live, bad), 8000)
            assertEquals(reason, checks.check)
        }
        checks.observe(OperatorState(live.copy(micMuted = true), air), 8000)
        assertEquals(TestCheck.MIC, checks.check)
    }

    @Test fun legacyAndNonPushServersStillConfirmInputOnly() {
        sample(0)
        val st = status(101000)
        val older = st.copy(media = st.media!!.copy(primary = null))
        val air = monitor.observe(older, 1000)
        assertEquals(AirMode.PROGRAM, air.mode)
        assertEquals(PushState.UNKNOWN, air.push)
        val cues = AirCues()
        for (i in 1..8) {
            val next = status(101000 + 2000L * i)
            val now = 1000 + 2000L * i
            val legacy = monitor.observe(next.copy(media = next.media!!.copy(primary = null)), now)
            assertNull(cues.update(legacy, now, false, true))
            assertFalse(cues.monitoringLost)
        }
        val fresh = status(119000)
        for (kind in listOf("obs", "record")) {
            val local = monitor.observe(fresh.copy(outputKind = kind), 19000)
            assertEquals(PushState.NONE, local.push)
            assertFalse(local.testOutput)
        }
    }

    @Test fun backupDurationStopsAtExpiryAndEndingCannotRewriteTheReport() {
        val timeline = StreamTimeline(true)
        timeline.observe(live, AirReading(AirMode.BACKUP, true, expiresAt = 4000), 1000)
        timeline.observe(live, AirReading(), 9000)
        timeline.finish(10000)
        timeline.observe(live, AirReading(AirMode.ERROR), 11000)
        assertEquals(3000L, timeline.report?.backupMs)
        assertEquals(TestCheck.BACKUP, timeline.report?.check)
        assertFalse(timeline.report!!.outputTrouble)
        assertNull(timeline.mark(live, 12000))
    }
}
