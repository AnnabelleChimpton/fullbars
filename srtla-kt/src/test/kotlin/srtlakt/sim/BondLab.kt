// SPDX-License-Identifier: Apache-2.0
package srtlakt.sim

import srtlakt.SrtlaConfig
import srtlakt.SrtlaCore
import srtlakt.SrtlaEvent
import srtlakt.SrtlaOutput
import srtlakt.SenderStats
import srtlakt.abr.BitrateController
import srtlakt.abr.DelayPreset
import srtlakt.protocol.Bytes
import srtlakt.protocol.Packets
import srtlakt.protocol.Srt
import srtlakt.protocol.Srtla
import java.util.PriorityQueue
import java.util.Random
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * One link as the network treats it, over time. [rateBps] is the bottleneck's rate at a moment (0 = stalled: packets
 * wait in the buffer and leave in a burst when it resumes), [oneWayMs] its base one-way delay each way, [bufferMs] how
 * much queue the bottleneck holds before it drops (a deep cellular buffer is seconds), [lossProb] random loss on the
 * way up, [dead] a blackhole both ways (a flap or a dead zone), [ackLossProb] loss on the way back.
 */
class LinkProfile(
    val name: String,
    val rateBps: (Long) -> Long,
    val oneWayMs: (Long) -> Int,
    val bufferMs: Int = 1_500,
    val lossProb: Double = 0.0,
    val ackLossProb: Double = 0.0,
    val dead: (Long) -> Boolean = { false },
)

/** What a run measured. Times are ms of simulated time. */
class LabResult(
    val name: String,
    /** The controller's target every 250 ms: (time, bps). */
    val targets: List<Pair<Long, Int>>,
    /** Ground-truth capacity at the same instants, media-equivalent ([BondLab.capacityAt]). */
    val capacity: List<Long>,
    /** Seconds (by deadline) in which at least one packet was late or never arrived. */
    val erroredSeconds: Set<Long>,
    val mediaPackets: Int,
    val latePackets: Int,
    val lostPackets: Int,
    /** Data packets (first sends and resends) each link carried. */
    val dataPerLink: IntArray,
    val linkBytes: Long,
    val mediaBytes: Long,
    val actions: Map<String, Int>,
    val events: List<String>,
    val durationMs: Long,
    val warmupMs: Long,
    val latencyMs: Int = 2_000,
) {
    /** Targets after the warm-up. */
    val steady get() = targets.filter { it.first >= warmupMs }

    fun shareAtOrAbove(fraction: Double, ofBps: Long): Double {
        val s = steady
        return if (s.isEmpty()) 0.0 else s.count { it.second >= fraction * ofBps }.toDouble() / s.size
    }

    /** Mean target over capacity (each capped at the ceiling), after the warm-up. */
    fun meanUse(ceiling: Int): Double {
        var num = 0.0; var den = 0.0
        for ((i, t) in targets.withIndex()) {
            if (t.first < warmupMs) continue
            val c = min(capacity[i], ceiling.toLong()).toDouble()
            if (c <= 0) continue
            num += min(t.second.toDouble(), c); den += c
        }
        return if (den == 0.0) 1.0 else num / den
    }

    /**
     * Errored seconds no sender could have avoided: the links together carried less than the target at some point
     * between 3 s before those packets were sent and their deadline (a stall, a link lost). The 3 s cover a collapse's
     * aftermath: the links that are left still carry what was queued on them before the cut, so packets sent just
     * after it can find no link with room to get them there in time.
     */
    fun excusedErrors(latencyMs: Int): Int = erroredSeconds.count { e ->
        val from = e * 1000 - latencyMs - 3_000
        val to = e * 1000 + 999
        targets.indices.any { i -> targets[i].first in from..to && capacity[i] < targets[i].second * 0.9 }
    }

    /** Cuts of more than 10% (from one 250 ms tick to the next) per minute, after the warm-up. */
    fun bigCutsPerMin(): Double {
        var n = 0
        for (i in 1 until targets.size) if (targets[i].first >= warmupMs && targets[i].second < targets[i - 1].second * 0.9) n++
        return n * 60_000.0 / (durationMs - warmupMs).coerceAtLeast(1)
    }

    /** Share of the data packets link [i] carried. */
    fun share(i: Int): Double = dataPerLink[i].toDouble() / dataPerLink.sum().coerceAtLeast(1)

    val overhead: Double get() = linkBytes.toDouble() / mediaBytes.coerceAtLeast(1)

    fun median(): Int = steady.map { it.second }.sorted().let { if (it.isEmpty()) 0 else it[it.size / 2] }

    /** Longest run (ms) with the target below [fraction] of min(capacity, ceiling), after the warm-up. */
    fun longestBelow(fraction: Double, ceiling: Int): Long {
        var longest = 0L; var start = -1L
        for ((i, t) in targets.withIndex()) {
            if (t.first < warmupMs) continue
            val want = fraction * min(capacity[i], ceiling.toLong())
            if (t.second < want) { if (start < 0) start = t.first; longest = max(longest, t.first - start) } else start = -1
        }
        return longest
    }

    fun summary(ceiling: Int): String {
        val total = dataPerLink.sum().coerceAtLeast(1)
        val shares = dataPerLink.joinToString(" ") { "%.0f%%".format(100.0 * it / total) }
        return "%-28s median %5d kbps  use %3.0f%%  >=85%%cap %3.0f%%  longestBelow70%% %5.1f s  errSec %3d (%d avoidable)  late %d lost %d  overhead %.2f  cuts/min %.1f  shares %s".format(
            name, median() / 1000, 100 * meanUse(ceiling), 100 * shareAtOrAbove(0.85, ceiling.toLong()),
            longestBelow(0.7, ceiling) / 1000.0, erroredSeconds.size, erroredSeconds.size - excusedErrors(latencyMs), latePackets, lostPackets,
            linkBytes.toDouble() / mediaBytes.coerceAtLeast(1), bigCutsPerMin(), shares,
        )
    }
}

/**
 * A bonded stream end to end on one fake clock, with the real [SrtlaCore] and [BitrateController] in the loop:
 *
 *  - an encoder that sends at the controller's target, frame by frame (keyframes [keyframeFactor] times a P-frame,
 *    every [gopMs]), optionally undershooting it ([undershoot], a static scene);
 *  - per-link bottlenecks ([LinkProfile]): queueing delay grows with load, a full buffer drops, a stall holds packets
 *    and releases them in a burst;
 *  - srtla_rec: an SRTLA ACK every 10 packets per link (no timer), keepalive echoes, the SRT receiver's cumulative ACK
 *    every 10 ms on every link and NAKs on the last active link, waiting [nakAfterMs] before NAKing a gap (a
 *    reorder-tolerant receiver waits, a stock one doesn't);
 *  - an SRT caller (RootEncoder) that resends what is NAKed unless it would be too late, within a 25% resend budget;
 *  - a deadline: a packet that arrives after its send time + [latencyMs], or never, makes its second an errored one.
 *
 * Everything runs off one event queue, so a run is exact and repeatable for a seed.
 */
class BondLab(
    val name: String,
    private val links: List<LinkProfile>,
    seed: Long,
    val latencyMs: Int = 2_000,
    val minBps: Int = 1_000_000,
    val maxBps: Int = 6_000_000,
    val nakAfterMs: Long = 120,
    val keyframeFactor: Double = 6.0,
    val gopMs: Long = 2_000,
    val undershoot: (Long) -> Double = { 1.0 },
    config: SrtlaConfig = SrtlaConfig(),
) : SrtlaOutput {
    private val rnd = Random(seed)
    var now = 0L
        private set
    private val eventLog = ArrayList<String>()
    val core = SrtlaCore(config.copy(latencyMs = latencyMs), Random(seed)) { e -> eventLog += "%7.1f %s".format(now / 1000.0, describe(e)) }
    val ctl = BitrateController(minBps = minBps, maxBps = maxBps, preset = DelayPreset.forLatency(latencyMs), receiverReorderTolerant = nakAfterMs > 0)

    private class Ev(val at: Long, val order: Long, val run: Runnable)
    private var order = 0L
    private val queue = PriorityQueue<Ev>(4096, compareBy<Ev>({ it.at }, { it.order }))
    private fun at(t: Long, run: Runnable) { queue += Ev(t, order++, run) }

    // --- links ---
    private val busyUntil = DoubleArray(links.size)
    private val lastArrive = LongArray(links.size)
    private val dataPerLink = IntArray(links.size)
    private var linkBytes = 0L

    // --- media ---
    private var nextSeq = 0
    private var sentAt = LongArray(1 shl 16)
    private var arrivedAt = LongArray(1 shl 16)
    private var mediaBytes = 0L
    private val mediaWindow = LongArray(4) // bytes per 250 ms, last 1 s
    private var mediaIdx = 0

    // --- receiver ---
    private val pendingAcks = Array(links.size) { IntArray(10) }
    private val pendingCount = IntArray(links.size)
    private var nextExpected = 0
    private var highest = -1
    private val missingSince = HashMap<Int, Long>()
    private val lastNak = HashMap<Int, Long>()
    private var lastLink = 0
    private var ackNo = 0

    // --- caller resend budget (RootEncoder: 25% of the media rate) ---
    private var resendTokens = 0.0

    private val targets = ArrayList<Pair<Long, Int>>()
    private val capacity = ArrayList<Long>()
    private val actions = HashMap<String, Int>()
    /** Every controller tick in [traceRange] (sim ms), with each link's state: for working out why a run went wrong. */
    var traceRange: LongRange = LongRange.EMPTY
    val trace = ArrayList<String>()
    /** Full controller actions (with reasons) and their tick counts. */
    val reasons = HashMap<String, Int>()

    fun run(durationMs: Long, warmupMs: Long = 20_000): LabResult {
        for (i in links.indices) core.addLink(i, links[i].name)
        tickLoop(0); frameLoop(0); srtAckLoop(0); nakLoop(0); ctlLoop(0)
        while (queue.isNotEmpty() && queue.peek().at <= durationMs) {
            val e = queue.poll(); now = e.at; e.run.run()
        }
        now = durationMs
        return result(durationMs, warmupMs)
    }

    /**
     * Ground truth: what an ideal scheduler could carry at [t], media-equivalent. A link counts when it's alive and a
     * packet could cross it, be NAKed and be resent within the latency (3 one-way trips); 10% goes to SRT overhead.
     */
    fun capacityAt(t: Long): Long {
        var sum = 0L
        for (l in links) if (!l.dead(t) && 3 * l.oneWayMs(t) < latencyMs) sum += l.rateBps(t)
        return (sum / 1.1).toLong()
    }

    private fun tickLoop(t: Long): Unit = at(t) { core.tick(now, this); tickLoop(t + 50) }

    private fun ctlLoop(t: Long): Unit = at(t) {
        if (core.isGroupRegistered) {
            val media = mediaWindow.sum() * 8
            val stats: SenderStats = core.stats(now)
            ctl.update(now, stats, if (media > 0) media else ctl.targetBps.toLong())
            val a = ctl.lastAction.substringBefore(" (").substringBefore(" ")
            actions[a] = (actions[a] ?: 0) + 1
            val why = ctl.lastAction.replace(Regex("[0-9]+"), "#")
            reasons[why] = (reasons[why] ?: 0) + 1
            if (now in traceRange) {
                trace += "%7.2f t=%5d cap=%5d %-40s %s".format(
                    now / 1000.0, ctl.targetBps / 1000, capacityAt(now) / 1000, ctl.lastAction.take(40),
                    stats.links.joinToString("  ") { l ->
                        "${l.label.take(5)}${if (l.usable) "" else "!"} q${l.queueDelayMs} tx${l.txBitsPerSec / 1000} d${l.deliveredBps / 1000}/${l.maxDeliveredBps / 1000} f${l.ownInFlight}/${l.capPackets} r${l.minRttMs}"
                    },
                )
            }
        }
        targets += now to ctl.targetBps
        capacity += capacityAt(now)
        mediaIdx = (mediaIdx + 1) % mediaWindow.size
        mediaWindow[mediaIdx] = 0
        resendTokens = min(resendTokens + ctl.targetBps * 0.25 / 8 * 0.25, 200_000.0)
        ctlLoop(t + 250)
    }

    // --- encoder ---
    private var frameNo = 0L
    private fun frameLoop(i: Long): Unit = at(i * 1000 / 30) {
        if (core.isGroupRegistered) {
            val framesPerGop = (gopMs * 30 / 1000).toInt()
            val gopBits = ctl.targetBps.toDouble() * gopMs / 1000 * undershoot(now)
            val p = gopBits / (framesPerGop - 1 + keyframeFactor)
            val bits = if (frameNo % framesPerGop == 0L) p * keyframeFactor else p
            var packets = ceil(bits / 8 / 1316).toInt().coerceAtLeast(1)
            while (packets-- > 0) mediaSend(nextSeq++)
            frameNo++
        }
        frameLoop(i + 1)
    }

    /** Each packet's sends as decimal digits, one per send: link id + 1 (12 = first on link 0, resent on link 1). */
    private var sends = LongArray(1 shl 16)

    /** Why the packets due in deadline second [second] were late or lost: one line per packet. */
    fun explain(second: Long): List<String> {
        val out = ArrayList<String>()
        for (s in 0 until nextSeq) {
            val deadline = sentAt[s] + latencyMs
            if (deadline / 1000 != second) continue
            val a = arrivedAt[s]
            if (a in 0..deadline) continue
            out += "seq $s sent %.3f %s sends=%d".format(sentAt[s] / 1000.0, if (a < 0) "LOST" else "late by ${a - deadline} ms", sends[s])
        }
        return out
    }

    private fun mediaSend(seq: Int) {
        if (seq >= sentAt.size) { sentAt = sentAt.copyOf(sentAt.size * 2); arrivedAt = arrivedAt.copyOf(arrivedAt.size * 2) }
        if (seq >= sends.size) sends = sends.copyOf(sends.size * 2)
        sentAt[seq] = now
        arrivedAt[seq] = -1
        mediaBytes += 1316
        mediaWindow[mediaIdx] += 1316
        clientSend(seq)
    }

    private fun clientSend(seq: Int) {
        val p = ByteArray(1316).also { Bytes.writeInt(it, 0, seq) }
        core.onClientPacket(p, p.size, now, this)
    }

    // --- uplink: the bottleneck ---
    override fun toLink(linkId: Int, buf: ByteArray, off: Int, len: Int): Boolean {
        val p = buf.copyOfRange(off, off + len)
        val l = links[linkId]
        val dseq = Srt.dataSeq(p, len)
        if (dseq != null) {
            dataPerLink[linkId]++; linkBytes += len
            if (dseq < sends.size) sends[dseq] = sends[dseq] * 10 + linkId + 1
        }
        if (l.dead(now)) return true // it leaves the phone and is lost in the network
        if (l.lossProb > 0 && rnd.nextDouble() < l.lossProb) return true
        var start = max(now.toDouble(), busyUntil[linkId])
        var guard = 0
        while (l.rateBps(start.toLong()) <= 0 && guard++ < 6_000) start += 10.0 // stalled: wait for it to resume
        if (start - now > l.bufferMs) return true // the buffer is full: tail drop
        val depart = start + len * 8 * 1000.0 / l.rateBps(start.toLong())
        busyUntil[linkId] = depart
        val arrive = max(lastArrive[linkId], ceil(depart).toLong() + l.oneWayMs(depart.toLong()))
        lastArrive[linkId] = arrive
        at(arrive) { if (!l.dead(now)) atReceiver(linkId, p) }
        return true
    }

    private fun down(link: Int, p: ByteArray) {
        val l = links[link]
        if (l.dead(now)) return
        if (l.ackLossProb > 0 && rnd.nextDouble() < l.ackLossProb) return
        at(now + l.oneWayMs(now)) { if (!l.dead(now)) core.onLinkPacket(link, p, p.size, now, this) }
    }

    override fun toClient(buf: ByteArray, off: Int, len: Int) {
        val p = buf.copyOfRange(off, off + len)
        if (!Srt.isControl(p, len) || Packets.type(p, len) != Srt.TYPE_NAK) return
        val rtt = 2L * links.indices.filter { !links[it].dead(now) }.minOfOrNull { links[it].oneWayMs(now) }.let { it ?: 100 }
        for (s in Srt.nakSeqs(p, len)) {
            if (s >= nextSeq || s < 0) continue
            if (now - sentAt[s] + rtt / 2 >= latencyMs) continue // RootEncoder: too late to be worth it
            if (resendTokens < 1316) continue
            resendTokens -= 1316
            clientSend(s)
        }
    }

    // --- receiver ---
    private fun atReceiver(link: Int, p: ByteArray) {
        when (Packets.type(p, p.size)) {
            Srtla.TYPE_REG1 -> down(link, Packets.reg2(p.copyOfRange(2, 258).also { for (i in 128 until 256) it[i] = 0x5a }))
            Srtla.TYPE_REG2 -> down(link, Packets.reg3())
            Srtla.TYPE_KEEPALIVE -> down(link, p)
            else -> {
                val seq = Srt.dataSeq(p, p.size) ?: return
                lastLink = link
                val a = pendingAcks[link]
                a[pendingCount[link]++] = seq
                if (pendingCount[link] == 10) { down(link, Packets.srtlaAck(a.copyOf())); pendingCount[link] = 0 }
                onData(seq)
            }
        }
    }

    private fun onData(seq: Int) {
        if (seq < sentAt.size && seq >= 0 && arrivedAt[seq] < 0) arrivedAt[seq] = now
        if (seq < nextExpected) return
        missingSince.remove(seq); lastNak.remove(seq)
        for (s in highest + 1 until seq) missingSince[s] = now
        if (seq > highest) highest = seq
        while (nextExpected <= highest && arrivedAt.getOrElse(nextExpected) { -1 } >= 0) nextExpected++
    }

    private fun srtAckLoop(t: Long): Unit = at(t) {
        if (highest >= 0) {
            val ack = ByteArray(44).also {
                Bytes.writeU16(it, 0, Srt.TYPE_ACK); Bytes.writeInt(it, 4, ackNo++); Bytes.writeInt(it, 16, nextExpected)
            }
            for (l in links.indices) down(l, ack)
        }
        srtAckLoop(t + 10)
    }

    /** NAK gaps older than [nakAfterMs], again every 200 ms; give up on a packet past its deadline (TLPKTDROP). */
    private fun nakLoop(t: Long): Unit = at(t) {
        val it = missingSince.entries.iterator()
        val lost = ArrayList<Int>()
        while (it.hasNext()) {
            val (s, since) = it.next()
            if (now > sentAt[s] + latencyMs) { it.remove(); lastNak.remove(s); continue }
            if (now - since >= nakAfterMs && now - (lastNak[s] ?: Long.MIN_VALUE / 2) >= 200) lost += s
        }
        if (lost.isNotEmpty()) {
            lost.sort()
            for (s in lost) lastNak[s] = now
            for (chunk in lost.chunked(300)) {
                val nak = ByteArray(16 + 4 * chunk.size).also { p ->
                    Bytes.writeU16(p, 0, Srt.TYPE_NAK); chunk.forEachIndexed { i, s -> Bytes.writeInt(p, 16 + 4 * i, s) }
                }
                down(lastLink, nak)
            }
        }
        // Past their deadline the receiver moves on, so the cumulative ACK can't stall on them.
        while (nextExpected <= highest && (arrivedAt[nextExpected] >= 0 || now > sentAt[nextExpected] + latencyMs)) nextExpected++
        nakLoop(t + 20)
    }

    private fun result(durationMs: Long, warmupMs: Long): LabResult {
        val errored = HashSet<Long>()
        var late = 0; var lost = 0; var media = 0
        for (s in 0 until nextSeq) {
            val deadline = sentAt[s] + latencyMs
            if (deadline > durationMs - 1_000 || sentAt[s] < warmupMs) continue
            media++
            val a = arrivedAt[s]
            if (a < 0) { lost++; errored += deadline / 1000 } else if (a > deadline) { late++; errored += deadline / 1000 }
        }
        return LabResult(name, targets, capacity, errored, media, late, lost, dataPerLink, linkBytes, mediaBytes, actions, eventLog, durationMs, warmupMs, latencyMs)
    }

    private fun describe(e: SrtlaEvent): String = when (e) {
        is SrtlaEvent.LinkDown -> "down ${links.getOrNull(e.linkId)?.name} (${e.reason})"
        else -> e.toString()
    }
}
