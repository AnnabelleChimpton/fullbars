package app.irlsupreme.service

import app.irlsupreme.engine.AudioInput
import app.irlsupreme.engine.CameraPhase
import app.irlsupreme.engine.ConnectionPhase
import app.irlsupreme.engine.EngineState
import app.irlsupreme.engine.Scene
import java.util.Locale

/** Transitions on the live timer. Keep only fixed labels and offsets, never media or user content. */
internal class StreamTimeline(private val bonded: Boolean) {
    private val changes = mutableListOf<Pair<Long, String>>()
    private val marks = mutableListOf<Long>()
    private var truncated = false

    @Synchronized
    fun observe(state: EngineState, air: AirReading, now: Long) {
        if (!state.running || state.preview || state.liveSinceMs == 0L) return
        val picture = when {
            state.privacyLocked || state.scene == Scene.PRIVACY -> "Privacy"
            state.scene == Scene.BRB -> "Manual BRB"
            state.scene != Scene.LIVE -> "Selected scene"
            !bonded -> "Direct stream"
            air.mode == AirMode.BACKUP -> "Server backup"
            air.mode == AirMode.WEAK || state.weakSignal -> "Weak signal screen"
            air.mode != AirMode.PROGRAM -> "Picture unconfirmed"
            state.camera != CameraPhase.LIVE -> "Camera unavailable"
            else -> "Camera confirmed"
        }
        val sound = when {
            state.privacyLocked || state.scene == Scene.PRIVACY || state.micMuted -> "muted"
            state.audioInput != AudioInput.OK -> "mic problem"
            !bonded -> "mic on"
            air.phoneAudioAt != null || air.mode == AirMode.PROGRAM && air.audio -> "phone audio advancing"
            else -> "phone audio unconfirmed"
        }
        val link = if (state.connection == ConnectionPhase.LIVE) "connected" else "reconnecting"
        val label = "$picture · $sound · $link"
        if (changes.lastOrNull()?.second == label) return
        if (changes.size >= 500) {
            truncated = true
            return
        }
        changes += maxOf(now - state.liveSinceMs, changes.lastOrNull()?.first ?: 0L) to label
    }

    @Synchronized
    fun mark(state: EngineState, now: Long): Boolean {
        if (!state.running || state.preview || state.liveSinceMs <= 0 || state.privacyLocked ||
            state.scene == Scene.PRIVACY || state.scene == Scene.ENDING || marks.size >= 100
        ) return false
        marks += (now - state.liveSinceMs).coerceAtLeast(0)
        return true
    }

    @Synchronized
    fun recap(): String {
        val entries = changes + marks.mapIndexed { i, at -> at to "Moment ${i + 1}" }
        val lines = entries.sortedBy { it.first }.map { (ms, label) ->
            val t = ms / 1000
            String.format(Locale.US, "%d:%02d:%02d  %s", t / 3600, t / 60 % 60, t % 60, label)
        }
        return (if (truncated) lines + "Later status changes omitted" else lines).joinToString("\n")
    }
}
