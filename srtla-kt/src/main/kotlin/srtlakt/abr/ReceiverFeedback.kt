// SPDX-License-Identifier: Apache-2.0
package srtlakt.abr

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.math.max

/** A snapshot of cumulative SRT delivery counters. Never count NAKs, resends or duplicate discards. */
data class ReceiverSample(
    val stream: String, val generation: String, val session: Long, val sequence: Long,
    val atMs: Long, val elapsedMs: Long, val received: Long, val lost: Long,
) {
    companion object {
        fun parse(json: String): ReceiverSample? = runCatching {
            val o = Json.parseToJsonElement(json).jsonObject
            fun number(key: String) = o.getValue(key).jsonPrimitive.long
            ReceiverSample(
                o.getValue("stream").jsonPrimitive.content, o.getValue("generation").jsonPrimitive.content,
                number("session"), number("sequence"), number("atMs"), number("elapsedMs"), number("received"), number("lost"),
            )
        }.getOrNull()
    }

    /** Compare timestamps only on their own clock. Include the entire poll round trip in the age. */
    fun bind(expected: String, keeper: String, serverMs: Long, nowMs: Long, roundTripMs: Long, active: Boolean): ReceiverInput? {
        if (expected.isBlank() || stream != expected || keeper.isBlank() || generation != keeper ||
            session <= 0 || sequence <= 0 || atMs <= 0 || elapsedMs <= 0 || received < 0 || lost < 0 ||
            serverMs < atMs || serverMs - atMs >= MAX_AGE_MS || roundTripMs !in 0 until MAX_AGE_MS
        ) return null
        val remaining = MAX_AGE_MS - (serverMs - atMs) - roundTripMs
        return if (remaining > 0) ReceiverInput(this, nowMs + remaining, active) else null
    }
}

private const val MAX_AGE_MS = 3_500L

class ReceiverInput internal constructor(val sample: ReceiverSample, val expiresMs: Long, val active: Boolean)

data class ReceiverDelta(val sequence: Long, val durationMs: Long, val received: Long, val lost: Long) {
    val bad: Boolean get() = lost * 1000.0 / durationMs >= BitrateController.LOSS_MIN_PACKETS &&
        lost.toDouble() / max(1.0, received.toDouble() + lost) >= BitrateController.LOSS_MIN_SHARE
}

/** Read by the controller on its own thread. Repeated polls cannot extend a hold or authorize another cut. */
internal class ReceiverFeedback {
    private var previous: ReceiverInput? = null
    private var bad = 0
    private var cut = false
    var delta: ReceiverDelta? = null
        private set

    enum class Advice { NONE, HOLD, REDUCE }

    fun reset() {
        previous = null
        bad = 0
        cut = false
        delta = null
    }

    fun update(input: ReceiverInput?, nowMs: Long): Advice {
        delta = null
        if (input == null || nowMs >= input.expiresMs) {
            reset()
            return Advice.NONE
        }
        val next = input.sample
        val last = previous
        val old = last?.sample
        if (old == null || next.stream != old.stream || next.generation != old.generation || next.session > old.session) {
            reset()
            previous = input
            return Advice.NONE
        }
        if (next.session < old.session || next.sequence <= old.sequence) {
            if (nowMs >= last.expiresMs) bad = 0
            return if (bad > 0) Advice.HOLD else Advice.NONE
        }
        previous = input
        val duration = next.elapsedMs - old.elapsedMs
        val received = next.received - old.received
        val lost = next.lost - old.lost
        if (duration !in 500..3_500 || next.atMs <= old.atMs || received <= 0 || lost < 0) {
            bad = 0
            cut = false
            return Advice.NONE
        }
        val interval = ReceiverDelta(next.sequence, duration, received, lost)
        delta = interval
        if (!interval.bad) {
            bad = 0
            cut = false
            return Advice.NONE
        }
        bad++
        if (bad >= 2 && !cut) {
            cut = true
            return Advice.REDUCE
        }
        return Advice.HOLD
    }
}
