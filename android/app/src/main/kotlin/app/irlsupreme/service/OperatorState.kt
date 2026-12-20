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

    fun picture(bonded: Boolean): Picture = when {
        privacy -> Picture.PRIVACY
        state.scene == Scene.BRB -> Picture.BRB
        state.scene != Scene.LIVE -> Picture.CARD
        !bonded -> Picture.DIRECT
        air.mode == AirMode.BACKUP -> Picture.BACKUP
        air.mode == AirMode.WEAK || state.weakSignal -> Picture.WEAK
        air.mode != AirMode.PROGRAM -> Picture.UNKNOWN
        !cameraAvailable -> Picture.MISSING
        else -> Picture.CAMERA
    }

    fun sound(bonded: Boolean): Sound = when {
        state.micMuted -> Sound.MUTED
        musicMicOff -> Sound.MUSIC
        micFault -> Sound.FAULT
        !bonded -> Sound.ON
        air.phoneAudio -> Sound.ADVANCING
        else -> Sound.UNKNOWN
    }
}

internal enum class Picture(val label: String) {
    PRIVACY("Privacy"), BRB("Manual BRB"), CARD("Selected scene"), DIRECT("Direct stream"),
    BACKUP("Server backup"), WEAK("Weak signal screen"), UNKNOWN("Picture unconfirmed"),
    MISSING("Camera unavailable"), CAMERA("Camera confirmed"),
}

internal enum class Sound(val label: String) {
    MUTED("muted"), MUSIC("music · mic off"), FAULT("mic problem"), ON("mic on"),
    ADVANCING("phone audio advancing"), UNKNOWN("phone audio unconfirmed"),
}
