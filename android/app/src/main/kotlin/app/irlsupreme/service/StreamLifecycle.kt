package app.irlsupreme.service

/** Main-thread ownership of engine callbacks. A new start can overtake a queued stop. */
internal class StreamLifecycle {
    private enum class Phase { IDLE, ACTIVE, ENDING, DESTROYED }
    private var phase = Phase.IDLE
    var generation = 0
        private set
    var startedAtMs = 0L
        private set

    val active get() = phase == Phase.ACTIVE
    val ending get() = phase == Phase.ENDING
    val destroyed get() = phase == Phase.DESTROYED

    fun current(token: Int) = !destroyed && token == generation

    /** Capture on the main thread at startup and check on the main thread at delivery. */
    fun forCurrentStream(action: () -> Unit): Runnable {
        check(active)
        val token = generation
        return Runnable { if (active && current(token)) action() }
    }

    fun begin(atMs: Long): Int {
        check(!active && !destroyed)
        phase = Phase.ACTIVE
        startedAtMs = atMs
        return ++generation
    }

    fun beginEnd(): Int {
        check(active)
        phase = Phase.ENDING
        return ++generation
    }

    fun finishEnd(token: Int): Boolean {
        if (!ending || !current(token)) return false
        phase = Phase.IDLE
        return true
    }

    fun destroy(): Boolean {
        val wasActive = active
        phase = Phase.DESTROYED
        return wasActive
    }
}
