package app.irlsupreme.engine

import java.nio.ByteBuffer
import java.util.zip.CRC32

/** One AAC data_stream_element per permitted frame. No grant carries over to the next frame.
 * The paired keeper removes this element before muxing. See server/stay-live/voice.go. */
internal class WeakAudio {
    companion object {
        fun eligible(scene: Scene?, locked: Boolean, muted: Boolean, input: AudioInput?, musicMicOff: Boolean) =
            scene == Scene.LIVE && !locked && !muted && input == AudioInput.OK && !musicMicOff
    }

    @Volatile private var session = 0L
    @Volatile private var until = 0L
    @Volatile private var after = 0L
    val enabled get() = session > 0

    fun renew(id: Long, nowUs: Long) {
        if (id != session || nowUs >= until) cut(nowUs)
        until = nowUs + 6_000_000
        session = id
    }

    // Discard encoder history on either edge, including a rapid mute/unmute.
    fun cut(nowUs: Long) { after = nowUs + 150_000 }

    fun tag(frame: ByteBuffer, ptsUs: Long, nowUs: Long, eligible: Boolean): ByteBuffer? {
        val id = session
        if (!eligible || id <= 0 || nowUs >= until || ptsUs <= after ||
            nowUs - ptsUs !in 0..500_000L || frame.remaining() !in 1..8158
        ) return null
        val out = ByteBuffer.allocate(frame.remaining() + 26)
        // ID_DSE, tag 0, byte aligned, 24 bytes. CRC covers metadata and the original AAC payload.
        out.put(0x81.toByte()).put(24).putInt(0x46425631).putLong(id).putLong(ptsUs)
        val crc = CRC32()
        crc.update(out.array(), 2, 20)
        crc.update(frame.duplicate())
        out.putInt(crc.value.toInt()).put(frame.duplicate())
        out.flip()
        return out
    }
}
