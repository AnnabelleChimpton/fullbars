package app.irlsupreme.service

import srtlakt.abr.ReceiverInput

/** Times of successful keeper writes, on the same clock as serverMs. Phone audio excludes server filler. */
data class ServerMedia(
    val stream: String, val generation: String, val source: String,
    val serverMs: Long, val videoMs: Long, val audioMs: Long, val phoneAudioMs: Long,
    val primary: PrimaryProgress? = null,
    val voiceSession: Long = 0,
)

data class PrimaryProgress(
    val state: String, val generation: Long, val writtenMs: Long, val queueAgeMs: Long,
    val overflows: Long, val restarts: Long, val waitingKeyframe: Boolean,
)

internal enum class PushState(val label: String?) {
    NONE(null), UNKNOWN("Output unconfirmed"), SYNCING("Waiting for output"),
    DELAYED("Output delayed"), RECONNECTING("Output reconnecting"), FLOWING("Output moving"),
}

internal enum class AirMode { UNCONFIRMED, WAITING, BACKUP, WEAK, RESTORING, PROGRAM, ERROR }
internal enum class AirCue { STARTED, BACKUP, LOST, MONITOR, MIC, AUDIO, OUTPUT, RECOVERED }

internal data class AirReading(
    val mode: AirMode = AirMode.UNCONFIRMED,
    val audio: Boolean = false,
    val confirmedAt: Long? = null,
    val expiresAt: Long = Long.MAX_VALUE,
    val audioAt: Long? = null,
    val phoneAudioAt: Long? = null,
    val push: PushState = PushState.NONE,
    val monitoringLost: Boolean = false,
    val audioTrouble: Boolean = false,
    val writeAt: Long? = null,
    val testOutput: Boolean = false,
    val slateMatches: Boolean? = null,
    val keeper: String? = null,
    val pushGeneration: Long? = null,
    val overflows: Long = 0,
    val restarts: Long = 0,
    val queueAgeMs: Long? = null,
) {
    val backup: Boolean get() = mode == AirMode.BACKUP || mode == AirMode.WEAK
    val outputProblem: Boolean get() = mode == AirMode.ERROR || push == PushState.DELAYED || push == PushState.RECONNECTING
    val phoneAudio: Boolean get() = phoneAudioAt != null || mode == AirMode.PROGRAM && audio

    fun at(now: Long): AirReading {
        if (push == PushState.FLOWING && (writeAt == null || now - writeAt >= MEDIA_TTL_MS)) {
            return copy(push = PushState.UNKNOWN, writeAt = null).at(now)
        }
        return when {
            now >= expiresAt -> AirReading(confirmedAt = confirmedAt)
            audioAt != null && now - audioAt >= MEDIA_TTL_MS -> copy(audio = false, phoneAudioAt = null)
            phoneAudioAt != null && now - phoneAudioAt >= MEDIA_TTL_MS -> copy(phoneAudioAt = null)
            else -> this
        }
    }
}

/** Keep a valid session across the first Weak poll and the wait for the
 * recovery keyframe. Neither state is evidence that the microphone is on. */
internal fun BrbStatus.voiceSessionFor(expected: String): Long {
    val m = media ?: return 0
    if (expected.isBlank() || stream != expected || m.stream != expected || m.generation.isBlank() ||
        state != m.source || (state != "live" && state != "weak")
    ) return 0
    return m.voiceSession.takeIf { it > 0 } ?: 0
}

/** One serial poller per stream. Never compare the server wall clock with the handset clock. */
internal class AirMonitor(private val stream: String) {
    private var previous: ServerMedia? = null
    private var verified = false
    private var audioVerified = false
    private var lastVideo: Long? = null
    private var lastAudio: Long? = null
    private var lastPhoneAudio: Long? = null
    private var lastConfirmed: Long? = null
    private var lastWrite: Long? = null
    private var writeVerified = false

    fun observe(status: BrbStatus?, now: Long, requestMs: Long = 0): AirReading {
        val m = status?.media
        if (m == null || stream.isBlank() || status.stream != stream || m.stream != stream ||
            m.generation.isBlank() || m.serverMs <= 0
        ) return interrupt(AirMode.UNCONFIRMED)
        val old = previous?.takeIf { it.generation == m.generation && it.source == m.source && it.voiceSession == m.voiceSession }
        val reading = observeMedia(status, m, old, now, requestMs)
        if (reading.mode == AirMode.UNCONFIRMED) return reading
        val p = m.primary
        val prior = old?.primary?.takeIf { it.generation == p?.generation }
        if (prior == null || prior.state != "flowing") {
            lastWrite = null
            writeVerified = false
        }
        val push = when {
            status.outputKind !in setOf("twitch", "rtmp", "srt") -> PushState.NONE
            p == null -> PushState.UNKNOWN
            p.state == "reconnecting" -> PushState.RECONNECTING
            p.state == "delayed" || p.queueAgeMs >= 2000 ||
                prior != null && p.overflows > prior.overflows -> PushState.DELAYED
            p.waitingKeyframe || p.state == "syncing" -> PushState.SYNCING
            p.state != "flowing" || p.generation <= 0 || p.writtenMs <= 0 ||
                p.writtenMs > m.serverMs || m.serverMs - p.writtenMs + requestMs >= MEDIA_TTL_MS ||
                prior != null && p.writtenMs < prior.writtenMs -> PushState.UNKNOWN
            else -> {
                if (prior == null || p.writtenMs > prior.writtenMs) lastWrite = now - (m.serverMs - p.writtenMs) - requestMs
                if (prior?.state == "flowing" && p.writtenMs > prior.writtenMs) writeVerified = true
                if (writeVerified) PushState.FLOWING else PushState.SYNCING
            }
        }
        if (push != PushState.FLOWING) writeVerified = false
        return reading.copy(
            push = push, writeAt = lastWrite.takeIf { push == PushState.FLOWING },
            testOutput = status.outputTest && status.outputKind == "twitch",
            slateMatches = status.slateMatches?.takeIf { status.slateRejected == null },
            queueAgeMs = p?.queueAgeMs?.takeIf { it >= 0 && push != PushState.NONE },
            keeper = m.generation, pushGeneration = p?.generation, overflows = p?.overflows ?: 0, restarts = p?.restarts ?: 0,
        ).at(now)
    }

    private fun observeMedia(status: BrbStatus, m: ServerMedia, old: ServerMedia?, now: Long, requestMs: Long): AirReading {
        if (status.state == "error") return interrupt(AirMode.ERROR)
        if (status.state == "waiting") return interrupt(AirMode.WAITING)
        if (status.needKeyframe) return interrupt(AirMode.RESTORING)
        if (m.source != status.state || m.source !in setOf("live", "slate", "weak")) return interrupt(AirMode.UNCONFIRMED)

        if (old == null) {
            verified = false
            audioVerified = false
            lastVideo = null
            lastAudio = null
            lastPhoneAudio = null
        }
        // Never refresh the local deadline just because HTTP replayed the same snapshot.
        fun observedAt(stamp: Long): Long? {
            if (stamp <= 0 || stamp > m.serverMs || m.serverMs - stamp >= MEDIA_TTL_MS) return null
            return now - (m.serverMs - stamp) - requestMs
        }
        val video = observedAt(m.videoMs) ?: return interrupt(AirMode.UNCONFIRMED)
        if (old != null && (m.videoMs < old.videoMs || m.serverMs < old.serverMs)) return interrupt(AirMode.UNCONFIRMED)
        if (old == null || m.videoMs > old.videoMs) lastVideo = video
        val seen = lastVideo ?: return interrupt(AirMode.UNCONFIRMED)
        if (now - seen >= MEDIA_TTL_MS) return interrupt(AirMode.UNCONFIRMED)
        if (old != null && m.phoneAudioMs != old.phoneAudioMs) {
            lastPhoneAudio = if (m.phoneAudioMs > old.phoneAudioMs) observedAt(m.phoneAudioMs) else null
        }
        val audioMs = if (m.source == "live") m.phoneAudioMs else m.audioMs
        val oldAudio = if (m.source == "live") old?.phoneAudioMs else old?.audioMs
        if (oldAudio == null || audioMs != oldAudio) lastAudio = observedAt(audioMs)
        if (oldAudio != null && audioMs > oldAudio) audioVerified = true
        if (oldAudio != null && audioMs < oldAudio) audioVerified = false
        val audio = audioVerified && lastAudio?.let { now - it < MEDIA_TTL_MS } == true
        if (old != null && m.videoMs > old.videoMs) verified = true
        previous = m
        if (!verified) return AirReading(AirMode.RESTORING, confirmedAt = lastConfirmed, expiresAt = seen + MEDIA_TTL_MS)
        lastConfirmed = seen
        val mode = when (m.source) {
            "slate" -> AirMode.BACKUP
            "weak" -> AirMode.WEAK
            else -> AirMode.PROGRAM
        }
        return AirReading(mode, audio, seen, seen + MEDIA_TTL_MS, lastAudio, lastPhoneAudio).at(now)
    }

    private fun interrupt(mode: AirMode): AirReading {
        previous = null
        verified = false
        return AirReading(mode, confirmedAt = lastConfirmed)
    }
}

internal const val MEDIA_TTL_MS = 4_000L

/** A backup, a frozen keeper and a phone disconnect can all describe one incident. */
internal class AirCues {
    private var incident = false
    private var goodSince: Long? = null
    private var missingSince: Long? = null
    private var micSince: Long? = null
    private var micWarned = false
    private var sawPrimary = false
    private var started = false
    var audioTrouble = false
        private set
    var monitoringLost = false
        private set

    fun update(
        reading: AirReading, now: Long, reconnecting: Boolean, camera: Boolean,
        micFault: Boolean = false, micOn: Boolean = true,
    ): AirCue? {
        // A successful HTTP reply in RESTORING isn't evidence of recovery.
        val monitored = reading.mode == AirMode.PROGRAM || reading.backup || reading.outputProblem
        val audioLost = reading.mode == AirMode.PROGRAM && !reading.phoneAudio && micOn
        val outputPending = reading.push == PushState.SYNCING || reading.push == PushState.UNKNOWN
        // Older servers never sent primary telemetry. Keep output unconfirmed without
        // announcing a monitoring interruption for a capability we never had.
        if (reading.pushGeneration != null) sawPrimary = true
        val missingOutput = outputPending && sawPrimary && !reading.backup && !reading.outputProblem
        if (monitored && !audioLost && !missingOutput) missingSince = null
        else if (missingSince == null) missingSince = now
        val prolonged = missingSince?.let { now - it >= MEDIA_TTL_MS } == true
        audioTrouble = audioLost && prolonged
        monitoringLost = prolonged && !audioLost && (started || missingSince?.let { now - it >= 10_000 } == true)
        val good = reading.mode == AirMode.PROGRAM && reading.phoneAudio && !reconnecting &&
            !reading.outputProblem && !outputPending && !micFault
        if (!good || !camera || micWarned && !micOn) goodSince = null
        if (micFault) {
            val since = micSince ?: now.also { micSince = it }
            if (!micWarned && now - since >= 1000) {
                micWarned = true
                return AirCue.MIC
            }
        } else micSince = null
        if (!incident) {
            val fault = when {
                reading.outputProblem -> AirCue.OUTPUT
                reading.backup -> AirCue.BACKUP
                reconnecting -> AirCue.LOST
                audioTrouble && !micFault -> AirCue.AUDIO
                monitoringLost -> AirCue.MONITOR
                else -> null
            }
            if (fault != null) {
                incident = true
                return fault
            }
        }
        if (good && !started) {
            started = true
            if (!incident && !micWarned) return AirCue.STARTED
        }
        if ((incident || micWarned) && good && camera && (!micWarned || micOn)) {
            val since = goodSince ?: now.also { goodSince = it }
            if (now - since >= 1_000 &&
                reading.confirmedAt != null && reading.confirmedAt > since &&
                reading.audioAt != null && reading.audioAt > since &&
                (reading.push == PushState.NONE || reading.writeAt?.let { it > since } == true)
            ) {
                incident = false
                micWarned = false
                return AirCue.RECOVERED
            }
        }
        return null
    }
}

/** A server can still be serving the old stream while the next route is configured. */
internal fun BrbStatus.receiverInput(
    expected: String, reading: AirReading, nowMs: Long, roundTripMs: Long, active: Boolean,
): ReceiverInput? {
    val m = media ?: return null
    if (stream != expected || m.stream != expected || state != m.source || needKeyframe) return null
    if (reading.mode != AirMode.PROGRAM && reading.mode != AirMode.WEAK) return null
    return receiver?.bind(expected, m.generation, m.serverMs, nowMs, roundTripMs, active)
}
