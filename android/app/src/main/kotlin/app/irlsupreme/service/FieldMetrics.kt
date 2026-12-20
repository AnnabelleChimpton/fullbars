package app.irlsupreme.service

import app.irlsupreme.engine.EngineState

/** The existing engine samples drive both coverage and the two comparison windows.
 * Keep one cumulative checkpoint per second for the rolling tail, independent of event churn. */
internal class FieldMetrics(private val bonded: Boolean) {
    private data class Point(
        val at: Long, val heat: Long, val limited: Boolean, val drops: Long, val routes: Int, val queue: Long?,
    )
    private val tail = ArrayDeque<Point>()
    private var first = WindowStats(0, 0, 0, null)
    private var previous: Observation? = null
    private var until = 0L
    private var audioUntil = 0L
    private var lastAt = 0L
    private var camera = 0L
    private var cards = 0L
    private var backup = 0L
    private var unknown = 0L
    private var audioUnknown = 0L
    private var charging = 0L
    private var battery = 0L
    private var heat = 0L
    private var lastDrops = 0L
    private var drops = 0L
    private var mic: Pair<Int, Int>? = null
    var routes = 0
        private set

    fun device(state: EngineState) {
        state.micInput?.let {
            val route = it.id to it.type
            if (mic != null && mic != route) routes++
            mic = route
        }
        drops += (state.droppedFrames - lastDrops).coerceAtLeast(0)
        lastDrops = state.droppedFrames
    }

    private fun account(at: Long) {
        val old = previous
        val dt = at - lastAt
        if (old == null) {
            if (bonded) unknown += dt
        } else {
            if (old.power == Power.CHARGING) charging += dt
            if (old.power == Power.BATTERY) battery += dt
            if (old.rung > 0) {
                heat += dt
                first = first.copy(heatMs = first.heatMs + (minOf(at, WINDOW_MS) - lastAt).coerceAtLeast(0))
            }
            if (old.card) cards += dt
            if (bonded) {
                val known = (minOf(until, at) - lastAt).coerceAtLeast(0)
                if (old.picture == Picture.CAMERA) camera += known
                if (old.backup) backup += known
                unknown += if (old.backup || old.mode == AirMode.PROGRAM) dt - known else dt
                if (old.sound == Sound.UNKNOWN) audioUnknown += dt
                if (old.sound == Sound.ADVANCING) audioUnknown += (at - maxOf(lastAt, audioUntil)).coerceAtLeast(0)
            }
        }
        lastAt = at
    }

    fun observe(at: Long, elapsed: Long, observation: Observation, air: AirReading) {
        account(at)
        previous = observation
        fun deadline(time: Long) = if (time == Long.MAX_VALUE) time else at + (time - elapsed).coerceAtLeast(0)
        until = deadline(air.expiresAt)
        val audioTime = air.phoneAudioAt ?: air.audioAt
        audioUntil = minOf(until, audioTime?.let { deadline(it + MEDIA_TTL_MS) } ?: until)
        val queue = if (bonded) air.queueAgeMs else null
        fun peak(a: Long?, b: Long?) = if (a == null) b else if (b == null) a else maxOf(a, b)
        if (at <= WINDOW_MS) first = WindowStats(first.heatMs, drops, routes, peak(first.peakQueueMs, queue))
        val last = tail.lastOrNull()
        if (last != null && last.at / 1000 == at / 1000) {
            tail[tail.lastIndex] = Point(at, heat, observation.rung > 0, drops, routes, peak(last.queue, queue))
        } else tail.addLast(Point(at, heat, observation.rung > 0, drops, routes, queue))
        while (tail.size > 1 && tail[1].at <= at - WINDOW_MS) tail.removeFirst()
    }

    fun report(at: Long, marks: List<Long>, events: List<FieldEvent>, truncated: Boolean): FieldReport {
        account(at)
        val start = at - WINDOW_MS
        val base = tail.lastOrNull { it.at <= start }
        // The window can begin partway through a long unchanged thermal interval.
        val before = if (base == null) 0L else base.heat + if (base.limited) start - base.at else 0L
        val last = if (start <= 0) first else WindowStats(
            heat - before, drops - (base?.drops ?: 0), routes - (base?.routes ?: 0),
            tail.asSequence().filter { it.at >= start }.mapNotNull { it.queue }.maxOrNull(),
        )
        return FieldReport(bonded, at, Coverage(camera, cards, backup, unknown, audioUnknown, charging, battery),
            first, last, marks, events, truncated)
    }
}
