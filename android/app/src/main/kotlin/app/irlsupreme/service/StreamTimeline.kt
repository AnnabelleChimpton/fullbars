package app.irlsupreme.service

import app.irlsupreme.engine.ConnectionPhase
import app.irlsupreme.engine.EngineState
import app.irlsupreme.engine.Scene
import java.util.Locale

/** Transitions on the live timer. Keep only fixed labels and offsets, never media or user content. */
internal class StreamTimeline(private val bonded: Boolean) {
    private val changes = mutableListOf<Pair<Long, String>>()
    private val marks = mutableListOf<Long>()
    private var truncated = false
    private val checks = if (bonded) BondedChecks() else null
    val currentCheck get() = checks?.check
    private var ended = false
    @Volatile var report: BondedReport? = null
        private set

    @Synchronized
    fun finish(nowElapsed: Long) {
        if (ended) return
        ended = true
        report = checks?.finish(nowElapsed)
    }

    @Synchronized
    fun observe(state: EngineState, air: AirReading, now: Long, elapsed: Long = now) {
        if (ended || !state.running || state.preview || state.liveSinceMs == 0L) return
        val op = OperatorState(state, air.at(elapsed))
        checks?.observe(op, elapsed)
        val picture = op.picture(bonded)
        val sound = op.sound(bonded)
        val backup = if (bonded && op.air.backup && (op.privacy || state.scene != Scene.LIVE)) "Server backup" else null
        val output = when {
            !bonded -> null
            op.air.mode == AirMode.ERROR -> "Server output error"
            else -> op.air.push.label
        }
        val link = if (state.connection == ConnectionPhase.LIVE) "connected" else "reconnecting"
        val label = listOfNotNull(picture, sound, link, backup, output).joinToString(" · ")
        if (changes.lastOrNull()?.second == label) return
        if (changes.size >= 500) {
            truncated = true
            return
        }
        changes += maxOf(now - state.liveSinceMs, changes.lastOrNull()?.first ?: 0L) to label
    }

    @Synchronized
    fun mark(state: EngineState, now: Long): Boolean {
        if (ended || !state.running || state.preview || state.liveSinceMs <= 0 || state.privacyLocked ||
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
