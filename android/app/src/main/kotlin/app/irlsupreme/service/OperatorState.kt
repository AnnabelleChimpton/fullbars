package app.irlsupreme.service

import app.irlsupreme.engine.AudioInput
import app.irlsupreme.engine.CameraPhase
import app.irlsupreme.engine.ConnectionPhase
import app.irlsupreme.engine.EngineState
import app.irlsupreme.engine.Scene

/** Picture intent, actual voice routing and transport evidence are independent. */
internal class OperatorState(
    private val state: EngineState,
    val air: AirReading,
    val musicMicOff: Boolean = state.musicMicOff,
) {
    val privacy = state.privacyLocked || state.scene == Scene.PRIVACY
    val micOn = !state.micMuted && !musicMicOff
    val micFault = micOn && state.audioInput != AudioInput.OK
    val cameraLost = state.camera == CameraPhase.LOST || state.activeSource == "none"
    val cameraAvailable = state.camera == CameraPhase.LIVE && !cameraLost
    val camera = cameraAvailable && state.scene == Scene.LIVE && !privacy && !state.weakSignal
    val reconnecting = state.connection == ConnectionPhase.FAILED ||
        state.liveSinceMs != 0L && state.connection != ConnectionPhase.LIVE

    val needsAttention = micFault || air.outputProblem || air.backup || air.monitoringLost || air.audioTrouble && micOn

    fun picture(bonded: Boolean): String = when {
        privacy -> "Privacy"
        state.scene == Scene.BRB -> "Manual BRB"
        state.scene != Scene.LIVE -> "Selected scene"
        !bonded -> "Direct stream"
        air.mode == AirMode.BACKUP -> "Server backup"
        air.mode == AirMode.WEAK || state.weakSignal -> "Weak signal screen"
        air.mode != AirMode.PROGRAM -> "Picture unconfirmed"
        !cameraAvailable -> "Camera unavailable"
        else -> "Camera confirmed"
    }

    fun sound(bonded: Boolean): String = when {
        state.micMuted -> "muted"
        musicMicOff -> "music · mic off"
        micFault -> "mic problem"
        !bonded -> "mic on"
        else -> (if (privacy) "mic on · " else "") +
            if (air.phoneAudio) "phone audio advancing" else "phone audio unconfirmed"
    }
}
