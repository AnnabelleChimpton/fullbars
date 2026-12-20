package app.irlsupreme.service

import app.irlsupreme.engine.AudioInput
import app.irlsupreme.engine.CameraPhase
import app.irlsupreme.engine.ConnectionPhase
import app.irlsupreme.engine.EngineState
import app.irlsupreme.engine.Scene
import app.irlsupreme.ui.live.PillLook
import app.irlsupreme.ui.live.pillModel
import app.irlsupreme.ui.theme.FbHaptics
import app.irlsupreme.ui.theme.HapticPattern
import org.junit.Assert.*
import org.junit.Test

class OperatorStateTest {
    private val live = EngineState(running = true, liveSinceMs = 1000, connection = ConnectionPhase.LIVE, camera = CameraPhase.LIVE)
    private val program = AirReading(AirMode.PROGRAM, true)
    private fun pill(state: EngineState, air: AirReading = program) =
        pillModel(state, state.health, false, true, false, air = air)

    @Test fun privacyTalkOverAndTimelineAgreeEvenWhenTheNetworkFails() {
        val talk = live.copy(scene = Scene.PRIVACY, privacyLocked = true)
        val timeline = StreamTimeline(true)
        timeline.observe(talk, program, 1000)
        timeline.observe(talk, AirReading(), 2000)
        timeline.observe(talk.copy(micMuted = true), program, 3000)
        assertEquals(PillLook.PRIVACY_MIC_ON, pill(talk, AirReading()).look)
        timeline.finish(3000)
        assertEquals(listOf(
            "0:00:00  Privacy · mic on · phone audio advancing · connected",
            "0:00:01  Privacy · mic on · phone audio unconfirmed · connected",
            "0:00:02  Privacy · muted · connected",
        ), timeline.history!!.lines())
        assertNull(timeline.mark(talk, 4000))
    }

    @Test fun silencedAndMissingInputsOverrideEncodedAudioButIntentionalMuteIsQuiet() {
        for (input in listOf(AudioInput.SILENCED, AudioInput.FAILING, AudioInput.UNAVAILABLE)) {
            val broken = live.copy(audioInput = input)
            assertTrue(OperatorState(broken, program).needsAttention)
            assertEquals(PillLook.FAILED, pill(broken).look)
            assertFalse(pill(broken).spoken.contains("Audio flowing"))
            assertFalse(OperatorState(broken.copy(micMuted = true), program).needsAttention)
            val music = broken.copy(scene = Scene.BRB, musicMicOff = true)
            assertFalse(OperatorState(music, program).needsAttention)
            assertEquals("music · mic off", OperatorState(music, program).sound(true).label)
        }
    }

    @Test fun weakAudioFollowsConfirmedPhoneFramesAndLocalCutsWinImmediately() {
        val weak = AirReading(AirMode.WEAK, audio = true, phoneAudioAt = 100)
        assertTrue(pill(live, weak).spoken.contains("Phone audio advancing"))
        assertTrue(pill(live, weak.copy(phoneAudioAt = null)).spoken.contains("Backup audio"))
        assertTrue(pill(live.copy(micMuted = true), weak).spoken.contains("Mic off"))
        assertFalse(pill(live.copy(scene = Scene.BRB), weak).spoken.contains("Phone audio advancing"))
        assertEquals(PillLook.PRIVACY_MIC_ON, pill(live.copy(privacyLocked = true), weak).look)
    }

    @Test fun outputFailureWakesPocketEvenWithHealthyLocalLinks() {
        for (air in listOf(AirReading(AirMode.ERROR), program.copy(push = PushState.DELAYED),
            program.copy(push = PushState.RECONNECTING))) {
            assertTrue(OperatorState(live, air).needsAttention)
            assertEquals(PillLook.FAILED, pill(live, air).look)
        }
        assertFalse(OperatorState(live, AirReading()).needsAttention)
        assertTrue(OperatorState(live, AirReading(monitoringLost = true)).needsAttention)
    }

    @Test fun cameraLostCardCannotConfirmCameraOrTriggerRecovery() {
        val lost = OperatorState(live.copy(activeSource = "none"), program)
        assertFalse(lost.camera)
        assertEquals(PillLook.CAMERA_LOST,
            pillModel(live.copy(activeSource = "none"), live.health, false, true, false, air = program).look)
        assertEquals("Camera unavailable", lost.picture(true).label)
        assertTrue(OperatorState(live.copy(activeSource = "phone"), program).camera)
    }

    @Test fun sustainedMicFaultAndServerAudioLossEachWarnOnce() {
        val mic = AirCues()
        assertNull(mic.update(program, 0, false, true, micFault = true))
        assertEquals(AirCue.MIC, mic.update(program, 1200, false, true, micFault = true))
        assertNull(mic.update(program, 2500, false, true, micFault = true))
        assertNull(mic.update(program, 3000, false, true))
        assertEquals(AirCue.RECOVERED, mic.update(program.copy(confirmedAt = 4700, audioAt = 4700), 5000, false, true))
        val cues = AirCues()
        val silent = program.copy(audio = false)
        assertEquals(AirCue.STARTED, cues.update(program, 0, false, true))
        for (i in 1..4) assertNull(cues.update(silent, i * 2000L, false, true, micOn = false))
        assertNull(cues.update(silent, 10000, false, true))
        assertEquals(AirCue.AUDIO, cues.update(silent, 14000, false, true))
        assertNull(cues.update(silent, 16000, false, true))
        assertTrue(cues.audioTrouble)
    }

    @Test fun fallbackMotorPatternsAreDistinct() {
        val patterns = listOf(HapticPattern.MIC_LOST, HapticPattern.OUTPUT_STALLED, HapticPattern.MONITOR_LOST,
            HapticPattern.WORSE, HapticPattern.RECONNECTING, HapticPattern.RECOVERED)
        assertEquals(patterns.size, patterns.map { FbHaptics.waveform(it).toList() }.distinct().size)
    }
}
