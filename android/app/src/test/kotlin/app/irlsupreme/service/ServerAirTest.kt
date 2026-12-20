package app.irlsupreme.service

import org.junit.Assert.*
import org.junit.Test
import srtlakt.abr.ReceiverSample

class ServerAirTest {
    private val monitor = AirMonitor("current")
    private fun status(
        time: Long, source: String = "live", stream: String = "current", generation: String = "one",
        video: Long = time, audio: Long = time, phone: Long = audio,
    ) = BrbStatus(source, "twitch", null, false, true, stream = "current",
        media = ServerMedia(stream, generation, source, time, video, audio, phone))

    @Test fun receiverRequiresFreshEvidenceFromTheSameLiveKeeper() {
        monitor.observe(status(100_000), 0)
        val report = ReceiverSample("current", "one", 1, 3, 100_500, 3000, 900, 4)
        val reply = status(101_000).copy(receiver = report)
        val live = monitor.observe(reply, 1_000)
        fun input(st: BrbStatus, rtt: Long = 200) = st.receiverInput("current", live, 1_000, rtt, false)
        val valid = requireNotNull(input(reply))
        assertEquals(3800L, valid.expiresMs)
        assertFalse(valid.active)
        assertNull(input(reply, 3000))
        assertNull(input(reply.copy(needKeyframe = true)))
        assertNull(input(reply.copy(stream = "next")))
        assertNull(input(reply.copy(receiver = report.copy(generation = "old"))))
        assertNull(input(reply.copy(receiver = null)))
        assertNull(reply.receiverInput("current", live.at(6000), 6000, 0, true))
    }

    @Test fun weakAudioLeaseIsBoundToTheCurrentProgramAndConnection() {
        val st = status(100000, "weak")
        val weak = st.copy(media = st.media!!.copy(voiceSession = 42))
        assertEquals(0L, st.voiceSessionFor("current"))
        assertEquals(42L, weak.voiceSessionFor("current"))
        assertEquals(42L, weak.copy(needKeyframe = true).voiceSessionFor("current"))
        assertEquals(0L, weak.voiceSessionFor("old"))
        assertEquals(0L, weak.copy(stream = "old").voiceSessionFor("current"))
        assertEquals(0L, weak.copy(state = "slate").voiceSessionFor("current"))
        monitor.observe(weak, 0)
        val next = status(101000, "weak")
        val reconnect = next.copy(media = next.media!!.copy(voiceSession = 43))
        assertEquals(AirMode.RESTORING, monitor.observe(reconnect, 1000).mode)
    }

    @Test fun backupAudioLoopDoesNotRenewPhoneAudio() {
        monitor.observe(status(100_000, "weak", phone = 0), 0)
        val loop = monitor.observe(status(101_000, "weak", phone = 0), 1000)
        assertTrue(loop.audio)
        assertNull(loop.phoneAudioAt)
        val voice = monitor.observe(status(102_000, "weak"), 2000)
        assertEquals(2000L, voice.phoneAudioAt)
        val stale = monitor.observe(status(107_000, "weak", phone = 102_000), 7000)
        assertTrue(stale.audio)
        assertNull(stale.phoneAudioAt)
    }

    @Test fun freshHttpCannotKeepFrozenVideoAlive() {
        assertEquals(AirMode.RESTORING, monitor.observe(status(100_000), 0).mode)
        val live = monitor.observe(status(101_000), 1_000)
        assertTrue(live.audio)
        assertEquals(AirMode.PROGRAM, live.mode)
        assertEquals(AirMode.UNCONFIRMED, live.at(5_000).mode)
        assertEquals(AirMode.UNCONFIRMED, monitor.observe(status(105_000, video = 101_000), 5_000).mode)
    }

    @Test fun replayedResponseAndSlowRequestCannotRenewEvidence() {
        monitor.observe(status(100_000), 0)
        monitor.observe(status(101_000), 1_000)
        val replay = monitor.observe(status(101_000), 5_000)
        assertEquals(AirMode.UNCONFIRMED, replay.mode)
        assertEquals(1_000L, replay.confirmedAt)
        assertEquals(AirMode.UNCONFIRMED, monitor.observe(status(110_000, video = 107_000), 10_000, 1_200).mode)
    }

    @Test fun wrongRouteOldKeeperOrLegacyStatusCannotConfirm() {
        val live = status(100_000)
        for (bad in listOf(null, live.copy(media = null), live.copy(stream = "other"), status(101_000, stream = "old"),
            status(102_000, generation = ""), live.copy(state = "unknown"), live.copy(state = "slate"))) {
            assertEquals(AirMode.UNCONFIRMED, monitor.observe(bad, 10).mode)
        }
        monitor.observe(live, 20)
        assertEquals(AirMode.RESTORING, monitor.observe(status(101_000, generation = "restart"), 1_020).mode)
    }

    @Test fun slateToErrorOrKeyframeWaitDoesNotMeanCameraReturned() {
        monitor.observe(status(100_000, "slate"), 0)
        assertEquals(AirMode.BACKUP, monitor.observe(status(101_000, "slate"), 1_000).mode)
        assertEquals(AirMode.ERROR, monitor.observe(status(102_000).copy(state = "error"), 2_000).mode)
        assertEquals(AirMode.WAITING, monitor.observe(status(103_000).copy(state = "waiting"), 3_000).mode)
        assertEquals(AirMode.RESTORING, monitor.observe(status(104_000).copy(needKeyframe = true), 4_000).mode)
        assertEquals(AirMode.RESTORING, monitor.observe(status(105_000), 5_000).mode)
        assertEquals(AirMode.PROGRAM, monitor.observe(status(106_000), 6_000).mode)
    }

    @Test fun generatedSilenceDoesNotConfirmPhoneAudio() {
        monitor.observe(status(100_000), 0)
        val silent = monitor.observe(status(101_000, phone = 100_000), 1_000)
        assertEquals(AirMode.PROGRAM, silent.mode)
        assertFalse(silent.audio)
        assertTrue(monitor.observe(status(102_000), 2_000).audio)
        assertFalse(monitor.observe(status(106_000, phone = 102_000), 6_000).audio)
    }

    @Test fun oneRecoveryAfterFlappingRequiresAdvancingVideoAndPhoneAudio() {
        val cues = AirCues()
        fun update(t: Long, mode: AirMode, camera: Boolean = true, audio: Long = t) =
            cues.update(AirReading(mode, true, t, audioAt = audio), t, false, camera)
        assertEquals(AirCue.STARTED, update(0, AirMode.PROGRAM))
        assertEquals(AirCue.BACKUP, update(100, AirMode.WEAK))
        assertNull(update(200, AirMode.ERROR))
        assertNull(update(300, AirMode.PROGRAM))
        assertNull(update(400, AirMode.BACKUP))
        assertNull(update(1_000, AirMode.PROGRAM, camera = false))
        assertNull(update(2_000, AirMode.PROGRAM))
        assertNull(update(3_000, AirMode.PROGRAM, audio = 2_000))
        assertEquals(AirCue.RECOVERED, update(4_000, AirMode.PROGRAM))
        assertNull(update(5_000, AirMode.PROGRAM))
    }

    @Test fun initialCueRequiresBothTracksAndOnlyFiresOnce() {
        val cues = AirCues()
        assertNull(cues.update(AirReading(AirMode.RESTORING), 0, false, true))
        assertNull(cues.update(AirReading(AirMode.PROGRAM), 1_000, false, true))
        assertEquals(AirCue.STARTED, cues.update(AirReading(AirMode.PROGRAM, true), 2_000, false, true))
        assertNull(cues.update(AirReading(AirMode.PROGRAM, true), 3_000, false, true))
    }

    @Test fun briefPollFailureIsQuietAndRepeatedLossCuesAreSuppressed() {
        val cues = AirCues()
        cues.update(AirReading(AirMode.PROGRAM, true), 0, false, true)
        assertNull(cues.update(AirReading(), 100, false, true))
        assertEquals(AirCue.MONITOR, cues.update(AirReading(), 4_100, false, true))
        assertNull(cues.update(AirReading(), 6_000, true, true))
        assertNull(cues.update(AirReading(AirMode.BACKUP), 7_000, false, true))
    }
}
