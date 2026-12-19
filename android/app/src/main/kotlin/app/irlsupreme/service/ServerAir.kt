package app.irlsupreme.service

import srtlakt.abr.ReceiverInput

/** Times of successful keeper writes, on the same clock as serverMs. Phone audio excludes server filler. */
data class ServerMedia(
    val stream: String, val generation: String, val source: String,
    val serverMs: Long, val videoMs: Long, val audioMs: Long, val phoneAudioMs: Long,
)

internal enum class AirMode { UNCONFIRMED, WAITING, BACKUP, WEAK, RESTORING, PROGRAM, ERROR }
internal enum class AirCue { STARTED, BACKUP, LOST, RECOVERED }

internal data class AirReading(
    val mode: AirMode = AirMode.UNCONFIRMED,
    val audio: Boolean = false,
    val confirmedAt: Long? = null,
    val expiresAt: Long = Long.MAX_VALUE,
    val audioAt: Long? = null,
    val phoneAudioAt: Long? = null,
) {
    fun at(now: Long) = when {
        now >= expiresAt -> AirReading(confirmedAt = confirmedAt)
        audioAt != null && now - audioAt >= MEDIA_TTL_MS -> copy(audio = false, phoneAudioAt = null)
        phoneAudioAt != null && now - phoneAudioAt >= MEDIA_TTL_MS -> copy(phoneAudioAt = null)
        else -> this
    }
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

    fun observe(status: BrbStatus?, now: Long, requestMs: Long = 0): AirReading {
        val m = status?.media
        if (m == null || stream.isBlank() || status.stream != stream || m.stream != stream ||
            m.generation.isBlank() || m.serverMs <= 0
        ) return interrupt(AirMode.UNCONFIRMED)
        if (status.state == "error") return interrupt(AirMode.ERROR)
        if (status.state == "waiting") return interrupt(AirMode.WAITING)
        if (status.needKeyframe) return interrupt(AirMode.RESTORING)
        if (m.source != status.state || m.source !in setOf("live", "slate", "weak")) return interrupt(AirMode.UNCONFIRMED)

        val old = previous?.takeIf { it.generation == m.generation && it.source == m.source }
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

private const val MEDIA_TTL_MS = 4_000L

/** A backup, a frozen keeper and a phone disconnect can all describe one incident. */
internal class AirCues {
    private var incident = false
    private var goodSince: Long? = null
    private var unknownSince: Long? = null
    private var started = false

    fun update(reading: AirReading, now: Long, reconnecting: Boolean, camera: Boolean): AirCue? {
        val good = reading.mode == AirMode.PROGRAM && reading.audio && !reconnecting
        if (good && !started) {
            started = true
            if (!incident) return AirCue.STARTED
        }
        if (!good || !camera) goodSince = null
        if (reading.mode == AirMode.UNCONFIRMED) {
            if (unknownSince == null) unknownSince = now
        } else unknownSince = null
        val backup = reading.mode == AirMode.BACKUP || reading.mode == AirMode.WEAK
        val lost = reconnecting || reading.mode == AirMode.ERROR ||
            started && unknownSince?.let { now - it >= 4_000 } == true
        if (!incident && (backup || lost)) {
            incident = true
            return if (backup) AirCue.BACKUP else AirCue.LOST
        }
        if (incident && good && camera) {
            val since = goodSince ?: now.also { goodSince = it }
            if (now - since >= 1_000 &&
                reading.confirmedAt != null && reading.confirmedAt > since &&
                reading.audioAt != null && reading.audioAt > since
            ) {
                incident = false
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
