package app.irlsupreme.service

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal const val WINDOW_MS = 20 * 60_000L
internal const val EVENT_LIMIT = 500
internal const val MARK_LIMIT = 100

internal fun momentTime(ms: Long): String {
    val t = ms / 1000
    return String.format(Locale.ROOT, "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60)
}

internal enum class Power { UNKNOWN, BATTERY, CHARGING }

internal data class Observation(
    val picture: Picture, val sound: Sound, val connected: Boolean, val links: Int,
    val mode: AirMode, val push: PushState, val power: Power, val rung: Int, val routeChanges: Int,
) {
    val card get() = picture == Picture.PRIVACY || picture == Picture.BRB || picture == Picture.CARD
    val backup get() = mode == AirMode.BACKUP || mode == AirMode.WEAK

    fun label(): String {
        val voice = if (picture == Picture.PRIVACY && (sound == Sound.ADVANCING || sound == Sound.UNKNOWN)) {
            "mic on · " + sound.label
        } else sound.label
        return listOfNotNull(
            picture.label, voice, if (connected) "connected" else "reconnecting",
            when (links) {
                -1 -> null
                1 -> "1 link up"
                else -> "$links links up"
            },
            if (backup && picture != Picture.BACKUP) "Server backup" else null,
            if (mode == AirMode.ERROR) "Server output error" else push.label,
            when (power) {
                Power.CHARGING -> "charging"
                Power.BATTERY -> "on battery"
                Power.UNKNOWN -> null
            },
            if (rung > 0) "heat limit $rung" else null,
        ).joinToString(" · ")
    }
}

internal data class FieldEvent(val at: Long, val state: Observation)

internal data class WindowStats(val heatMs: Long, val drops: Long, val routes: Int, val peakQueueMs: Long?)
internal data class Coverage(
    val cameraMs: Long, val cardMs: Long, val backupMs: Long, val unknownMs: Long,
    val audioUnknownMs: Long, val chargingMs: Long, val batteryMs: Long,
)

/** Fixed schema only. No device names, stream IDs, arbitrary log lines or captured content. */
internal data class FieldReport(
    val bonded: Boolean, val durationMs: Long, val coverage: Coverage,
    val first: WindowStats, val last: WindowStats, val marks: List<Long>,
    val events: List<FieldEvent>, val truncated: Boolean,
) {
    fun lines(): List<String> = events.mapIndexed { i, event ->
        val changed = i > 0 && event.state.routeChanges > events[i - 1].state.routeChanges
        momentTime(event.at) + "  " + event.state.label() + if (changed) " · mic route changed" else ""
    }

    /** Keep recovery milestones independent. A connection can return long before server output. */
    fun incidents(): List<String> {
        if (!bonded) return emptyList()
        val result = mutableListOf<String>()
        val steps = mutableListOf<String>()
        var previous: Observation? = null
        var seenPush = false
        var lostLinks = false
        for ((at, state) in events) {
            val time = momentTime(at)
            val old = previous
            previous = state
            seenPush = seenPush || state.push == PushState.FLOWING || state.push == PushState.DELAYED ||
                state.push == PushState.RECONNECTING
            val returned = lostLinks && state.links > 0
            if (state.links >= 0) lostLinks = state.links == 0
            val problem = when {
                lostLinks -> "Links down"
                !state.connected -> "Phone reconnecting"
                state.backup -> "Server backup"
                state.mode == AirMode.ERROR || state.push == PushState.DELAYED || state.push == PushState.RECONNECTING -> "Output trouble"
                state.mode != AirMode.PROGRAM && old?.mode == AirMode.PROGRAM -> "Monitoring unconfirmed"
                state.push != PushState.FLOWING && old?.push == PushState.FLOWING -> "Output unconfirmed"
                else -> null
            }
            if (steps.isEmpty()) {
                if (problem != null) steps += "$time $problem"
                continue
            }
            if (returned) steps += "$time links returned"
            else if (old?.connected == false && state.connected) steps += "$time phone reconnected"
            if (state.backup && old?.backup != true) steps += "$time backup"
            if (state.mode == AirMode.PROGRAM && old?.mode != AirMode.PROGRAM) steps += "$time program confirmed"
            if (!lostLinks && state.connected && state.mode == AirMode.PROGRAM &&
                (state.push == PushState.FLOWING || !seenPush && state.push != PushState.SYNCING)
            ) {
                if (state.push == PushState.FLOWING) steps += "$time output moving"
                if (state.push == PushState.UNKNOWN) steps += "output unconfirmed"
                result += steps.joinToString(" → ")
                steps.clear()
            }
        }
        if (steps.isNotEmpty()) result += steps.joinToString(" → ") + " · recovery unconfirmed"
        return result
    }

    fun encode(): String {
        fun WindowStats.array() = JSONArray(listOf(heatMs, drops, routes, peakQueueMs ?: -1L))
        val rows = JSONArray()
        for ((at, state) in events) with(state) {
            rows.put(JSONArray(listOf(at, picture.name, sound.name, connected, links, mode.name, push.name, power.name, rung, routeChanges)))
        }
        return JSONObject().put("v", 1).put("bonded", bonded).put("ms", durationMs)
            .put("coverage", with(coverage) { JSONArray(listOf(cameraMs, cardMs, backupMs, unknownMs, audioUnknownMs, chargingMs, batteryMs)) })
            .put("first", first.array()).put("last", last.array()).put("marks", JSONArray(marks))
            .put("events", rows).put("truncated", truncated).toString()
    }

    companion object {
        fun decode(raw: String): FieldReport? = runCatching {
            val obj = JSONObject(raw)
            require(obj.getInt("v") == 1)
            fun window(key: String) = obj.getJSONArray(key).run {
                WindowStats(getLong(0), getLong(1), getInt(2), getLong(3).takeIf { it >= 0 })
            }
            val totals = obj.getJSONArray("coverage").run {
                Coverage(getLong(0), getLong(1), getLong(2), getLong(3), getLong(4), getLong(5), getLong(6))
            }
            val marks = obj.getJSONArray("marks")
            val rows = obj.getJSONArray("events")
            require(marks.length() <= MARK_LIMIT && rows.length() <= EVENT_LIMIT)
            FieldReport(obj.getBoolean("bonded"), obj.getLong("ms"), totals, window("first"), window("last"),
                List(marks.length()) { marks.getLong(it) },
                List(rows.length()) { i ->
                    val r = rows.getJSONArray(i)
                    FieldEvent(r.getLong(0), Observation(
                        Picture.valueOf(r.getString(1)), Sound.valueOf(r.getString(2)), r.getBoolean(3), r.getInt(4),
                        AirMode.valueOf(r.getString(5)), PushState.valueOf(r.getString(6)), Power.valueOf(r.getString(7)),
                        r.getInt(8), r.getInt(9),
                    ))
                }, obj.getBoolean("truncated"))
        }.getOrNull()
    }
}
