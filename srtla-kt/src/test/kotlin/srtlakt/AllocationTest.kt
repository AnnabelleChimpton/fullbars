// SPDX-License-Identifier: Apache-2.0
package srtlakt

import srtlakt.protocol.Bytes
import srtlakt.protocol.Packets
import srtlakt.protocol.Srt
import srtlakt.protocol.Srtla
import java.lang.management.ManagementFactory
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The per-packet paths allocate nothing in steady state: hundreds of packets a second per link on the sender thread
 * used to box every sequence number and allocate log entries (garbage the phone's collector then had to chase).
 */
class AllocationTest {
    private object Sink : SrtlaOutput {
        override fun toLink(linkId: Int, buf: ByteArray, off: Int, len: Int) = true
        override fun toClient(buf: ByteArray, off: Int, len: Int) = Unit
    }

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Test
    fun `data packets, SRTLA ACKs and echoed SRT ACKs allocate nothing per packet`() {
        measurePackets(keepLinksAlive = true)
    }

    @Test
    fun `discarding media after all links lose proof allocates nothing per packet`() {
        measurePackets(keepLinksAlive = false)
    }

    private fun measurePackets(keepLinksAlive: Boolean) {
        val core = SrtlaCore(SrtlaConfig(), Random(1))
        var now = 1_000L
        repeat(3) { core.addLink(it, "l$it") }
        // Deliver the response after tick returns, once the sender has recorded its REG1.
        val registration = object : SrtlaOutput by Sink {
            var path = -1
            lateinit var reply: ByteArray
            override fun toLink(linkId: Int, buf: ByteArray, off: Int, len: Int): Boolean {
                if (Packets.type(buf, len) == Srtla.TYPE_REG1) {
                    path = linkId
                    reply = Packets.reg2(buf.copyOfRange(off + 2, off + len))
                }
                return true
            }
        }
        core.tick(now, registration)
        core.onLinkPacket(registration.path, registration.reply, registration.reply.size, now, Sink)
        repeat(3) { core.onLinkPacket(it, Packets.reg3(), 2, now, Sink) }
        assertEquals(3, core.stats(now).provenLinks)
        if (!keepLinksAlive) now += 60_000

        val data = ByteArray(1316)
        val echo = Packets.keepalive(now)
        val srtlaAck = Packets.srtlaAck(IntArray(10))
        val srtAck = ByteArray(44).also { Bytes.writeU16(it, 0, Srt.TYPE_ACK) }
        var seq = 0
        var ackNo = 0
        fun step(n: Int) {
            for (i in 0 until n) {
                // Synthetic ACK batches rotate across links, so they don't reliably prove the sending path.
                if (keepLinksAlive && seq % 1000 == 0) {
                    Bytes.writeLong(echo, 2, now - 10)
                    for (l in 0 until 3) core.onLinkPacket(l, echo, echo.size, now, Sink)
                }
                Bytes.writeInt(data, 0, seq)
                core.onClientPacket(data, data.size, now, Sink)
                seq++
                if (seq % 10 == 0) {
                    for (k in 0 until 10) Bytes.writeInt(srtlaAck, 4 + 4 * k, seq - 30 + k) // a batch, a link RTT late
                    core.onLinkPacket(seq / 10 % 3, srtlaAck, srtlaAck.size, now, Sink)
                    Bytes.writeInt(srtAck, 4, ++ackNo)
                    Bytes.writeInt(srtAck, 16, seq - 40)
                    for (l in 0 until 3) core.onLinkPacket(l, srtAck, srtAck.size, now, Sink) // echoed on every link
                }
                if (seq % 2 == 0) now++
            }
        }
        step(200_000) // warm up: JIT, logs and dedup at their working size
        val start = core.stats(now)
        val before = threads.currentThreadAllocatedBytes
        step(100_000)
        val allocated = threads.currentThreadAllocatedBytes - before
        val end = core.stats(now)
        if (keepLinksAlive) {
            assertEquals(100_000L, end.packetsSent - start.packetsSent)
        } else {
            assertEquals(100_000L, end.droppedLate - start.droppedLate)
        }
        assertTrue(allocated < 100_000, "allocated $allocated bytes for 100000 packets")
    }
}
