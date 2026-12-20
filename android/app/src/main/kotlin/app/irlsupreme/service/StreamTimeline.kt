package app.irlsupreme.service

import app.irlsupreme.engine.ConnectionPhase
import app.irlsupreme.engine.EngineState
import app.irlsupreme.engine.Scene

internal class StreamTimeline(private val bonded: Boolean) {
    private val changes = ArrayDeque<FieldEvent>()
    private val marks = mutableListOf<Long>()
    private val metrics = FieldMetrics(bonded)
    private var truncated = false
    private val checks = if (bonded) BondedChecks() else null
    val currentCheck get() = checks?.check
    private var origin: Long? = null
    private var latest = 0L
    private var ended = false
    @Volatile var history: FieldReport? = null
        private set
    @Volatile var report: BondedReport? = null
        private set

    // Anchor once to the live timer. Subsequent wall clock changes cannot move a mark.
    private fun offset(state: EngineState, now: Long, elapsed: Long): Long {
        val start = origin ?: (elapsed - (now - state.liveSinceMs).coerceAtLeast(0)).also { origin = it }
        return (elapsed - start).coerceAtLeast(0)
    }

    @Synchronized
    fun finish(nowElapsed: Long) {
        if (ended) return
        ended = true
        report = checks?.finish(nowElapsed)
        origin?.let {
            history = metrics.report(maxOf(latest, nowElapsed - it), marks.toList(), changes.toList(), truncated)
        }
    }

    @Synchronized
    fun observe(state: EngineState, air: AirReading, now: Long, elapsed: Long = now) {
        if (ended || !state.running || state.preview || state.liveSinceMs == 0L) return
        val at = offset(state, now, elapsed)
        if (at < latest) return
        latest = at
        val op = OperatorState(state, if (bonded) air.at(elapsed) else AirReading())
        checks?.observe(op, elapsed)
        metrics.device(state)
        val observation = Observation(
            op.picture(bonded), op.sound(bonded), state.connection == ConnectionPhase.LIVE,
            if (bonded && state.links.isNotEmpty()) state.links.count { it.up } else -1,
            op.air.mode, op.air.push,
            when {
                state.phoneBatteryPct !in 0..100 -> Power.UNKNOWN
                state.batteryCharging -> Power.CHARGING
                else -> Power.BATTERY
            }, state.thermalRung, metrics.routes,
        )
        metrics.observe(at, elapsed, observation, op.air)
        if (changes.lastOrNull()?.state == observation) return
        if (changes.size >= EVENT_LIMIT) {
            truncated = true
            changes.removeFirst()
        }
        changes.addLast(FieldEvent(at, observation))
    }

    @Synchronized
    fun mark(state: EngineState, now: Long, elapsed: Long = now): Long? {
        if (ended || !state.running || state.preview || state.liveSinceMs <= 0 || state.privacyLocked ||
            state.scene == Scene.PRIVACY || state.scene == Scene.ENDING || marks.size >= MARK_LIMIT
        ) return null
        val at = offset(state, now, elapsed)
        marks += at
        return at
    }
}
