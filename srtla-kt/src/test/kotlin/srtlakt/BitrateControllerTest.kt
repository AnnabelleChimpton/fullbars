// SPDX-License-Identifier: Apache-2.0
package srtlakt

import srtlakt.abr.BitrateController
import srtlakt.abr.DelayPreset
import srtlakt.abr.ReceiverSample
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BitrateControllerTest {
    private var now = 0L

    /** Two connected links sharing [txBps], both queueing [queueMs]. */
    private fun stats(queueMs: Int, txBps: Long, connected: Boolean = true) = SenderStats(
        groupRegistered = true,
        links = (0..1).map {
            LinkStats(
                id = it, label = "l$it", phase = if (connected) LinkPhase.CONNECTED else LinkPhase.REGISTERING,
                window = 20_000, inFlight = 0, rttMs = 50, lastReceivedAgoMs = 0, txBitsPerSec = txBps / 2,
                packetsSent = 0, naks = 0, minRttMs = 50, queueDelayMs = queueMs,
            )
        },
        totalTxBitsPerSec = txBps,
        droppedNoLink = 0,
    )

    /** Runs [seconds] of 250 ms updates with the given conditions; the links carry [overhead] x the target. */
    private fun run(c: BitrateController, seconds: Double, queueMs: Int, overhead: Double = 1.15) {
        repeat((seconds * 4).toInt()) {
            now += 250
            c.update(now, stats(queueMs, (c.targetBps * overhead).toLong()))
        }
    }

    private fun pressure(sent: Long, overflow: Long, queue: Int, delivery: Long = 3_000_000): SenderStats {
        val sample = stats(queue, 3_400_000)
        return sample.copy(links = sample.links.map {
            it.copy(packetsSent = sent, overCapSent = overflow, ownInFlight = 45, capPackets = 20,
                deliveredBps = delivery / 2)
        })
    }

    @Test
    fun `persistent overflow with rising delay backs off before the normal queue threshold`() {
        val c = controller()
        c.update(0, pressure(0, 0, 0))
        c.update(250, pressure(40, 32, 85))
        assertEquals(3_000_000, c.targetBps, "one keyframe is insufficient")
        c.update(500, pressure(80, 64, 110))
        assertEquals(2_250_000, c.targetBps)
    }

    @Test
    fun `a bandwidth collapse cuts immediately when every path is overloaded`() {
        val c = controller()
        c.update(0, pressure(0, 0, 0))
        c.update(250, pressure(40, 36, 160, 1_400_000))
        assertEquals(1_500_000, c.targetBps)
    }

    @Test
    fun `overflow without queueing and reset counters do not cause a cut`() {
        val c = controller()
        repeat(5) { c.update(it * 250L, pressure(it * 40L, it * 36L, 0)) }
        val before = c.targetBps
        c.update(1250, pressure(1, 1, 120))
        assertEquals(before, c.targetBps)
    }

    @Test
    fun `a clean path probes faster after a capacity cut than a path with residual queueing`() {
        fun recover(queue: Int): Int {
            now = 0
            val c = BitrateController(1_000_000, 8_000_000, startBps = 6_000_000)
            run(c, 1.0, queueMs = 30)
            run(c, 0.25, queueMs = 300)
            run(c, 10.0, queueMs = queue)
            return c.targetBps
        }
        assertTrue(recover(0) > recover(30))
    }

    @Test
    fun `an asymmetric spill cannot hide a collapse on saturated links`() {
        val c = controller()
        c.update(0, pressure(0, 0, 0))
        val sample = pressure(40, 36, 150, 1_400_000)
        val uneven = sample.copy(links = sample.links.map {
            if (it.id == 0) it.copy(overCapSent = 0) else it
        })
        c.update(250, uneven)
        assertEquals(1_500_000, c.targetBps)
    }

    @Test
    fun `a returning link does not restore the old rate into a congested path`() {
        val c = controller()
        warm(c, 2.0)
        bond(c, wifi = false)
        val reduced = c.targetBps
        now += 250
        c.update(now, stats(L(0, 900_000, 700_000, 25), L(1, 900_000, 600_000, 750)))
        assertTrue(c.targetBps <= reduced, c.lastAction)
    }

    @Test
    fun `downlink control packets do not mask an uplink blackout`() {
        val c = controller()
        warm(c, 2.0)
        val before = c.targetBps
        val sample = stats(950, before.toLong())
        val dark = sample.copy(links = sample.links.map {
            it.copy(proven = false, usable = false, proofAgoMs = 1_200, lastReceivedAgoMs = 5)
        })
        c.update(now + 250, dark)
        assertEquals(before, c.targetBps)
        assertEquals("hold (all links silent)", c.lastAction)
    }

    private fun controller() = BitrateController(minBps = 1_000_000, maxBps = 6_000_000, startBps = 3_000_000)

    @Test
    fun `probes upward from the start while queues stay short, reaching full quality in seconds`() {
        val c = controller()
        run(c, 5.0, queueMs = 20)
        assertTrue(c.targetBps in 3_600_000..4_300_000, "~5%/s before any congestion: ${c.targetBps}")
        run(c, 15.0, queueMs = 20)
        assertEquals(6_000_000, c.targetBps)
    }

    @Test
    fun `backs off on queue delay and remembers where the cliff was`() {
        val c = controller()
        run(c, 2.0, queueMs = 20)
        val before = c.targetBps
        run(c, 0.5, queueMs = 400)
        assertEquals((before * 0.75).toInt().toDouble(), c.targetBps.toDouble(), 1.0)
        assertEquals(before, c.knownLimitBps)
    }

    @Test
    fun `without a delivery figure, cuts again within an episode only while the queue keeps growing`() {
        val c = controller()
        run(c, 1.0, queueMs = 20)
        run(c, 0.25, queueMs = 300) // first cut
        val afterFirst = c.targetBps
        run(c, 3.0, queueMs = 250) // draining: high but falling
        assertEquals(afterFirst, c.targetBps, "no cascade while draining")
        run(c, 1.0, queueMs = 600) // getting worse
        assertTrue(c.targetBps < afterFirst, "worsening: cut again")
    }

    @Test
    fun `a resend storm cuts, but overhead alone without queueing does not`() {
        val c = controller()
        run(c, 1.0, queueMs = 20)
        val t = c.targetBps
        run(c, 2.0, queueMs = 30, overhead = 2.5) // overhead spike, no queue: measurement noise
        assertTrue(c.targetBps >= t, "no cut without queueing")
        run(c, 0.5, queueMs = 150, overhead = 2.5) // storm: overhead and queue together
        assertTrue(c.targetBps < t, "storm cut: ${c.targetBps}")
    }

    @Test
    fun `a frozen picture isn't a resend storm`() {
        // A Pocket dropout: the encoder's output falls to ~60% for a second or two while the links still send the
        // usual ~1.1x of the target, with a modest queue. Link bytes / media bytes reads ~1.8, but nothing is resent.
        val c = controller()
        run(c, 1.0, queueMs = 20)
        val t = c.targetBps
        repeat(8) {
            now += 250
            c.update(now, stats(queueMs = 127, txBps = (c.targetBps * 1.1).toLong()), mediaBps = (c.targetBps * 0.6).toLong())
        }
        assertTrue(c.overhead > BitrateController.STORM_OVERHEAD, "the raw ratio does spike: ${c.overhead}")
        assertTrue(c.targetBps >= t, "no cut: ${c.targetBps}")
        // The same frozen picture during a real storm (resends at 2x the target) still cuts.
        repeat(4) {
            now += 250
            c.update(now, stats(queueMs = 150, txBps = c.targetBps * 2L), mediaBps = (c.targetBps * 0.6).toLong())
        }
        assertTrue(c.targetBps < t, "storm cut: ${c.targetBps}")
    }

    @Test
    fun `after a storm it settles under the cliff before probing again`() {
        val c = controller()
        run(c, 1.0, queueMs = 20)
        run(c, 0.25, queueMs = 400, overhead = 2.5)
        val limit = c.knownLimitBps
        run(c, 20.0, queueMs = 20)
        assertTrue(c.targetBps <= limit * 0.88, "settled under ~85% of the cliff: ${c.targetBps} vs $limit")
        run(c, 20.0, queueMs = 20) // past SETTLE_MS: probing resumes
        assertTrue(c.targetBps > limit * 0.88, "probing again: ${c.targetBps}")
    }

    @Test
    fun `after running out of capacity it probes again without sitting out a settle`() {
        // Past a capacity limit the queue rises and the ramp stops by itself; only a storm's cliff is worth avoiding.
        val c = controller()
        run(c, 1.0, queueMs = 20)
        run(c, 0.25, queueMs = 400)
        val limit = c.knownLimitBps
        run(c, 20.0, queueMs = 20)
        assertTrue(c.targetBps > limit * 0.88, "probing again: ${c.targetBps} vs $limit")
    }

    @Test
    fun `a cut at the floor marks no cliff, so the limit never sticks there`() {
        val c = controller()
        run(c, 30.0, queueMs = 900) // down to the floor
        assertEquals(1_000_000, c.targetBps)
        run(c, 20.0, queueMs = 900) // still queueing at the floor: nothing to cut
        assertTrue(c.lastAction.startsWith("hold (at floor"), c.lastAction)
        run(c, 20.0, queueMs = 20)
        assertTrue(c.targetBps > 1_600_000, "climbs straight back, no settle at the floor: ${c.targetBps}")
    }

    @Test
    fun `never ramps while the stream isn't flowing yet`() {
        val c = controller()
        repeat(20) { now += 250; c.update(now, stats(queueMs = 0, txBps = 0)) } // links up, no data yet
        assertEquals(3_000_000, c.targetBps)
        run(c, 2.0, queueMs = 10)
        assertTrue(c.targetBps > 3_000_000, "ramps once data flows")
        assertEquals(2_500_000, BitrateController(minBps = 1_000_000, maxBps = 6_000_000).targetBps, "cold start default")
    }

    @Test
    fun `holds through a tunnel and never leaves its range`() {
        val c = controller()
        run(c, 1.0, queueMs = 20)
        val t = c.targetBps
        repeat(40) { now += 250; c.update(now, stats(queueMs = 0, txBps = 0, connected = false)) }
        assertEquals(t, c.targetBps)
        run(c, 30.0, queueMs = 900)
        assertEquals(1_000_000, c.targetBps)
        val high = BitrateController(minBps = 1_000_000, maxBps = 2_000_000, startBps = 2_000_000, preset = DelayPreset.FAST)
        run(high, 60.0, queueMs = 0)
        assertEquals(2_000_000, high.targetBps)
    }

    @Test
    fun `an outside cap lowers the target to what is sent, never raises it`() {
        val c = controller()
        c.capAt(2_000_000)
        assertEquals(2_000_000, c.targetBps)
        c.capAt(5_000_000)
        assertEquals(2_000_000, c.targetBps, "a higher cap doesn't raise it")
        c.capAt(10)
        assertEquals(1_000_000, c.targetBps, "never under the floor")
        c.capAt(Int.MAX_VALUE)
        assertEquals(1_000_000, c.targetBps, "no cap is a no-op")
    }

    // --- richer link models for the delivery, link-change, silence and loss rules ---

    private data class L(
        val id: Int, val txBps: Long, val deliveredBps: Long = 0, val queueMs: Int = 0, val connected: Boolean = true,
        val agoMs: Long = 0, val naks: Long = 0, val packets: Long = 0, val full: Boolean = true,
    )

    private fun stats(vararg ls: L) = SenderStats(
        groupRegistered = true,
        links = ls.map {
            LinkStats(
                id = it.id, label = "l${it.id}", phase = if (it.connected) LinkPhase.CONNECTED else LinkPhase.DISCONNECTED,
                window = 20_000, inFlight = 0, rttMs = 50, lastReceivedAgoMs = it.agoMs, txBitsPerSec = it.txBps,
                packetsSent = it.packets, naks = it.naks, minRttMs = 50, queueDelayMs = it.queueMs,
                deliveredBps = it.deliveredBps, ownInFlight = if (it.full) 100 else 10, capPackets = 50,
            )
        },
        totalTxBitsPerSec = ls.filter { it.connected }.sumOf { it.txBps },
        droppedNoLink = 0,
    )

    /** Settles [c] at a steady state for [seconds]: two links share 1.15x the target, short queues, full delivery. */
    private fun warm(c: BitrateController, seconds: Double) {
        repeat((seconds * 4).toInt()) {
            now += 250
            val tx = (c.targetBps * 1.15).toLong()
            c.update(now, stats(L(0, tx / 2, tx / 2, 20), L(1, tx / 2, tx / 2, 20)), c.targetBps.toLong())
        }
    }

    @Test
    fun `a delivery collapse with a growing queue is cut to what the bond carries within 1_5 s`() {
        val c = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 5_000_000)
        warm(c, 2.0)
        val start = now
        var q = 250
        var media = c.targetBps.toLong()
        while (now - start < 1_500) {
            now += 250
            q += 150 // the queue keeps growing
            // The bond now delivers 1.8 Mbps of link bytes; the encoder follows the target ~0.5 s late, and the
            // links carry what it sends (plus the usual 15%).
            val tx = (media * 1.15).toLong() / 2
            c.update(now, stats(L(0, tx, 900_000, q), L(1, tx, 900_000, q)), media)
            if (now - start >= 500) media = c.targetBps.toLong()
        }
        assertTrue(c.targetBps <= 2_000_000, "within 1.5 s: ${c.targetBps} (${c.lastAction})")
        assertTrue(c.targetBps >= 1_000_000, "anchored to delivery, not the floor: ${c.targetBps}")
    }

    @Test
    fun `a plateau while delivering less than is asked cuts every half second`() {
        val c = BitrateController(minBps = 500_000, maxBps = 5_000_000, startBps = 5_000_000)
        warm(c, 2.0)
        // The bond falls behind: it delivers 2.7 Mbps of link bytes while the queue builds, still under back-off.
        repeat(4) {
            now += 250
            c.update(now, stats(L(0, 2_875_000, 1_350_000, 150), L(1, 2_875_000, 1_350_000, 150)), 5_000_000)
        }
        val cuts = mutableListOf<Long>()
        var last = c.targetBps
        val start = now
        while (now - start < 2_000) {
            now += 250
            // The queue plateaus at 400 ms; the encoder hasn't followed yet.
            c.update(now, stats(L(0, 2_875_000, 1_350_000, 400), L(1, 2_875_000, 1_350_000, 400)), 5_000_000)
            if (c.targetBps < last) cuts += now - start
            last = c.targetBps
        }
        assertTrue(cuts.size >= 2, "repeated cuts: $cuts")
        assertTrue(cuts.first() <= 250, "the first at once: $cuts")
        cuts.zipWithNext().forEach { (a, b) -> assertTrue(b - a <= 500, "a cut every <= 0.5 s: $cuts") }
        assertTrue(c.targetBps >= 1_500_000, "then held under what the bond delivers: ${c.targetBps}")
    }

    @Test
    fun `holds while draining when the links deliver at least what is asked`() {
        val c = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 4_000_000)
        warm(c, 2.0)
        now += 250
        c.update(now, stats(L(0, 2_300_000, 2_300_000, 300), L(1, 2_300_000, 2_300_000, 300)), c.targetBps.toLong())
        val afterFirst = c.targetBps
        assertTrue(afterFirst < 4_000_000, "first cut")
        repeat(12) {
            now += 250
            // Still queueing, but delivering well over the new target: the cut is working.
            c.update(now, stats(L(0, 2_300_000, 2_300_000, 600 - it * 20), L(1, 2_300_000, 2_300_000, 600 - it * 20)), afterFirst.toLong())
        }
        assertEquals(afterFirst, c.targetBps, c.lastAction)
        assertEquals("hold (draining)", c.lastAction)
    }

    @Test
    fun `an app-limited survivor never pulls the first cut below x0_75`() {
        val c = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 5_000_000)
        // Before the event: link 0 carried most of it; link 1 delivered only 1 Mbps, all it was given.
        repeat(8) {
            now += 250
            c.update(now, stats(L(0, 4_750_000, 4_750_000, 20), L(1, 1_000_000, 1_000_000, 20, full = false)), 5_000_000)
        }
        val before = c.targetBps
        now += 250
        // Link 0 stops delivering (still connected); only the lightly used link's 1 Mbps shows up.
        c.update(now, stats(L(0, 4_750_000, 0, 400), L(1, 1_000_000, 1_000_000, 400, full = true)), before.toLong())
        assertEquals(before * 0.75, c.targetBps.toDouble(), 1.0)
    }

    @Test
    fun `all links silent with a deep queue holds instead of cutting, and leaves the memory alone`() {
        val c = controller()
        warm(c, 2.0)
        val t = c.targetBps
        val limit = c.knownLimitBps
        repeat(12) {
            now += 250
            val ago = 1_100L + it * 250
            c.update(now, stats(L(0, 1_700_000, 0, 900, agoMs = ago), L(1, 1_700_000, 0, 900, agoMs = ago)), t.toLong())
            assertTrue(c.lastAction.startsWith("hold"), "no cut while silent: ${c.lastAction}")
        }
        assertEquals("hold (all links silent)", c.lastAction)
        assertEquals(t, c.targetBps)
        assertEquals(limit, c.knownLimitBps)
    }

    @Test
    fun `a link that carried half the traffic leaving cuts by its share on the same tick`() {
        val c = BitrateController(minBps = 500_000, maxBps = 5_000_000, startBps = 5_000_000)
        warm(c, 2.0)
        val old = c.targetBps
        now += 250
        c.update(now, stats(L(0, 2_875_000, 2_875_000, 20), L(1, 2_875_000, 0, 0, connected = false)), old.toLong())
        assertTrue(c.targetBps <= 2_300_000, "same tick: ${c.targetBps}")
        assertEquals(old, c.knownLimitBps, "an episode starts at the old target")
    }

    @Test
    fun `a link that carried under 10 percent leaving changes nothing`() {
        val c = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 5_000_000)
        repeat(8) {
            now += 250
            c.update(now, stats(L(0, 5_200_000, 5_200_000, 20), L(1, 500_000, 500_000, 20)), 5_000_000)
        }
        val t = c.targetBps
        now += 250
        c.update(now, stats(L(0, 5_200_000, 5_200_000, 20), L(1, 500_000, 0, connected = false)), 5_000_000)
        assertTrue(c.targetBps >= t, "no cut: ${c.targetBps} vs $t")
    }

    @Test
    fun `links back after a gap with none resume at 60 percent of the limit and hold`() {
        val c = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 5_000_000)
        warm(c, 2.0)
        val limit = c.knownLimitBps
        repeat(20) { now += 250; c.update(now, stats(L(0, 0, connected = false), L(1, 0, connected = false))) }
        now += 250
        c.update(now, stats(L(0, 1_000_000, 0, 0), L(1, 1_000_000, 0, 0)), c.targetBps.toLong())
        val resumed = c.targetBps
        assertTrue(resumed <= limit * 0.6 + 1, "resumed at $resumed vs limit $limit")
        assertEquals(limit, c.knownLimitBps, "the limit is kept")
        val start = now
        while (now - start < 1_750) {
            now += 250
            val tx = (c.targetBps * 1.15).toLong()
            c.update(now, stats(L(0, tx / 2, tx / 2, 10), L(1, tx / 2, tx / 2, 10)), c.targetBps.toLong())
            assertEquals(resumed, c.targetBps, "no rise for 2 s (${c.lastAction})")
        }
        // An SRT restart does the same.
        val d = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 5_000_000)
        warm(d, 2.0)
        d.onResume()
        warm(d, 0.25)
        assertTrue(d.targetBps <= d.knownLimitBps * 0.6 + 1, "onResume: ${d.targetBps}")
    }

    @Test
    fun `real loss on the links holds the ramp, NAKs alone don't`() {
        // 5% NAKed but nothing lost (every packet's SRTLA ACK came back): reordering between links, so it ramps.
        val c = BitrateController(minBps = 1_000_000, maxBps = 6_000_000, startBps = 3_000_000)
        var naks = 0L
        var packets = 0L
        repeat(40) {
            now += 250
            packets += 100; naks += 5
            val tx = (c.targetBps * 1.15).toLong()
            c.update(now, stats(L(0, tx, tx, 20, naks = naks, packets = packets)), c.targetBps.toLong())
        }
        assertEquals(0.05, c.nakRate, 0.001)
        assertTrue(c.targetBps > 3_000_000, c.lastAction)
        // 5% really lost on the link (never acknowledged, though later packets were): holds, never cuts.
        val lossy = BitrateController(minBps = 1_000_000, maxBps = 6_000_000, startBps = 3_000_000)
        packets = 0
        var lost = 0L
        repeat(40) {
            now += 250
            packets += 100; lost += 5
            val tx = (lossy.targetBps * 1.15).toLong()
            lossy.update(now, statsLost(tx, packets, lost), lossy.targetBps.toLong())
        }
        assertEquals(3_000_000, lossy.targetBps, lossy.lastAction)
        assertEquals("hold (loss)", lossy.lastAction)
        assertEquals(0.05, lossy.lossRate, 0.001)
    }

    private fun statsLost(tx: Long, packets: Long, lost: Long) = SenderStats(
        groupRegistered = true,
        links = listOf(
            LinkStats(
                id = 0, label = "l0", phase = LinkPhase.CONNECTED, window = 20_000, inFlight = 0, rttMs = 50,
                lastReceivedAgoMs = 0, txBitsPerSec = tx, packetsSent = packets, naks = 0, minRttMs = 50, queueDelayMs = 20,
                deliveredBps = tx, ownInFlight = 100, capPackets = 50, lostPackets = lost,
            ),
        ),
        totalTxBitsPerSec = tx,
        droppedNoLink = 0,
    )

    @Test
    fun `unrecovered loss of 1 percent for 3 s with a short queue cuts`() {
        val c = BitrateController(minBps = 1_000_000, maxBps = 6_000_000, startBps = 5_000_000)
        var packets = 0L
        var t = c.targetBps
        var cut = false
        repeat(14) {
            now += 250
            packets += 150 // 600 packets/s; 6 lost/s = 1%
            if (!cut) t = c.targetBps
            c.update(now, stats(L(0, 5_750_000, 5_750_000, 30, packets = packets)), 5_000_000, unrecoveredLossPerSec = 6.0)
            if (c.targetBps < t) cut = true
        }
        assertTrue(cut, "cut on loss: ${c.lastAction}")
        assertEquals(t * 0.75, c.targetBps.toDouble(), 1.0)
        assertEquals(t, c.knownLimitBps, "marks an episode")
        // Two lost packets a second is under the threshold.
        val d = BitrateController(minBps = 1_000_000, maxBps = 6_000_000, startBps = 5_000_000)
        packets = 0
        repeat(14) {
            now += 250
            packets += 150
            d.update(now, stats(L(0, 5_750_000, 5_750_000, 30, packets = packets)), 5_000_000, unrecoveredLossPerSec = 2.0)
        }
        assertTrue(d.targetBps >= 5_000_000, "no cut: ${d.lastAction}")
    }

    @Test
    fun `a measured start reaches past the capacity within 5 s on clean links`() {
        val c = BitrateController(minBps = 1_000_000, maxBps = 8_000_000)
        c.seed(5_000_000)
        assertEquals(3_750_000, c.targetBps)
        assertEquals(5_000_000, c.knownLimitBps)
        val start = now
        while (now - start < 5_000) {
            now += 250
            val tx = (c.targetBps * 1.15).toLong()
            c.update(now, stats(L(0, tx / 2, tx / 2, 5), L(1, tx / 2, tx / 2, 5)), c.targetBps.toLong())
        }
        assertTrue(c.targetBps >= 5_700_000, "after 5 s: ${c.targetBps}")
        // Without a seed, the old cold start.
        assertEquals(2_500_000, BitrateController(minBps = 1_000_000, maxBps = 8_000_000).targetBps)
        // A seed above the ceiling starts at the ceiling.
        val capped = BitrateController(minBps = 1_000_000, maxBps = 4_000_000).apply { seed(10_000_000) }
        assertEquals(4_000_000, capped.targetBps)
    }

    @Test
    fun `delay presets follow the latency`() {
        assertEquals(DelayPreset.FAST, DelayPreset.forLatency(800))
        assertEquals(DelayPreset.FAST, DelayPreset.forLatency(1_000))
        assertEquals(DelayPreset.BALANCED, DelayPreset.forLatency(2_000))
        assertEquals(DelayPreset.ROCK_SOLID, DelayPreset.forLatency(4_000))
        assertEquals(150, DelayPreset.forLatency(1_000).backOffQueueMs)
        assertEquals(200, DelayPreset.forLatency(2_000).backOffQueueMs)
        assertEquals(500, DelayPreset.forLatency(4_000).backOffQueueMs)
        assertEquals(80, DelayPreset.forLatency(2_000).rampQueueMs)
    }

    @Test
    fun `an emergency queue halves at once`() {
        val c = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 4_000_000)
        warm(c, 2.0)
        val t = c.targetBps
        now += 250
        c.update(now, stats(L(0, 2_300_000, 0, 800), L(1, 2_300_000, 0, 800)), t.toLong())
        assertEquals(t * 0.5, c.targetBps.toDouble(), 1.0)
    }

    /** One tick where both links carry 1.15x [media] and deliver [deliveredBps] between them, queueing [queueMs]. */
    private fun tick(c: BitrateController, queueMs: Int, deliveredBps: Long, media: Long = c.targetBps.toLong()) {
        now += 250
        val tx = (media * 1.15).toLong() / 2
        c.update(now, stats(L(0, tx, deliveredBps / 2, queueMs), L(1, tx, deliveredBps / 2, queueMs)), media)
    }

    @Test
    fun `an emergency queue still growing from the encoder's lag is not halved again while the links carry the target`() {
        val c = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 4_000_000)
        warm(c, 2.0)
        val before = c.targetBps
        tick(c, 800, 2_600_000, media = before.toLong())
        val halved = c.targetBps
        assertEquals(before * 0.5, halved.toDouble(), 1.0)
        // The encoder keeps sending the old rate for half a second, so the queue grows; the links deliver 2.6 Mbps,
        // 2.26 Mbps of media, which carries the new target.
        var q = 800
        repeat(8) {
            q += 60
            tick(c, q, 2_600_000, media = if (it < 2) before.toLong() else halved.toLong())
        }
        assertEquals(halved, c.targetBps, c.lastAction)
        // The same, but the links deliver only 1.6 Mbps (1.39 Mbps of media): that is a real shortfall, cut again.
        val d = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 4_000_000)
        warm(d, 2.0)
        tick(d, 800, 1_600_000)
        val first = d.targetBps
        q = 800
        repeat(4) { q += 60; tick(d, q, 1_600_000) }
        assertTrue(d.targetBps < first, "cut again: ${d.targetBps} (${d.lastAction})")
    }

    @Test
    fun `just under what is asked, cuts again once a second and only while the queue grows`() {
        val c = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 4_000_000)
        warm(c, 2.0)
        tick(c, 300, 4_600_000)
        val first = c.targetBps
        // The links carry 95% of the new target (in media terms): a steady small overload.
        val delivered = (first * 0.95 * 1.15).toLong()
        val cuts = mutableListOf<Long>()
        val start = now
        var q = 300
        var last = c.targetBps
        while (now - start < 1_000) {
            q += 20
            tick(c, q, delivered)
            if (c.targetBps < last) cuts += now - start
            last = c.targetBps
        }
        assertEquals(listOf(1_000L), cuts, "one cut, a second after the first (${c.lastAction})")
        // A flat queue with the same shortfall margin doesn't cut.
        val d = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 4_000_000)
        warm(d, 2.0)
        tick(d, 300, 4_600_000)
        val dFirst = d.targetBps
        repeat(12) { tick(d, 290, (dFirst * 0.95 * 1.15).toLong()) }
        assertEquals(dFirst, d.targetBps, d.lastAction)
    }

    @Test
    fun `a slow drain that outlasts the episode gap is not taken for a new cliff`() {
        val c = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 4_000_000)
        warm(c, 2.0)
        tick(c, 450, 4_600_000)
        val first = c.targetBps
        // The links deliver 5% more than the new target: the queue drains, slowly, for 8 s. A keyframe lifts it now
        // and then.
        var q = 450
        repeat(32) {
            q -= 6
            tick(c, if (it % 8 == 7) q + 120 else q, (first * 1.05 * 1.15).toLong())
            assertEquals(first, c.targetBps, "no cut while draining (${c.lastAction})")
        }
        assertEquals("hold (draining)", c.lastAction)
    }

    @Test
    fun `one link queueing while another has room is the scheduler's problem, not a cut`() {
        val c = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 4_000_000)
        warm(c, 2.0)
        // One link queues deep; the other carries a real share with a short queue. The bond can still take more
        // (the scheduler moves traffic to the light link), so nothing is cut.
        val before = c.targetBps
        repeat(8) {
            now += 250
            c.update(now, stats(L(0, 3_500_000, 1_000_000, 420), L(1, 1_100_000, 600_000, 20, full = false)), c.targetBps.toLong())
        }
        assertTrue(c.targetBps >= before, "no cut: ${c.lastAction}")
        // Both queueing: the bond is full, so it cuts.
        repeat(2) {
            now += 250
            c.update(now, stats(L(0, 3_500_000, 1_000_000, 420), L(1, 1_100_000, 600_000, 300)), c.targetBps.toLong())
        }
        assertTrue(c.targetBps < before, "cut once every link queues: ${c.lastAction}")
    }

    @Test
    fun `a helper far slower than the rest neither cuts nor stops the ramp`() {
        // A 2%-share helper with a 1.5 s queue and every packet NAKed as reordering: the main link is clean.
        val c = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 3_000_000)
        var naks = 0L
        var mainPackets = 0L
        var helperPackets = 0L
        repeat(80) {
            now += 250
            val tx = (c.targetBps * 1.1).toLong()
            mainPackets += tx / 8 / 1316 / 4
            helperPackets += 5
            naks += 5
            c.update(
                now,
                stats(L(0, tx, tx, 15, packets = mainPackets, full = false), L(1, 100_000, 50_000, 1_500, naks = naks, packets = helperPackets)),
                c.targetBps.toLong(),
            )
        }
        assertEquals(6_000_000, c.targetBps, c.lastAction)
    }

    /** Wi-Fi (link 0) carries 60% of 1.15x the target, cellular the rest; [wifi] says whether Wi-Fi is up. */
    private fun bond(c: BitrateController, wifi: Boolean) {
        now += 250
        val tx = (c.targetBps * 1.15).toLong()
        val w = if (wifi) tx * 6 / 10 else 0L
        c.update(
            now,
            stats(L(0, w, w, 20, connected = wifi), L(1, tx - w, tx - w, 20)),
            c.targetBps.toLong(),
        )
    }

    @Test
    fun `a link that comes back soon undoes its cut, so a flapping link doesn't ratchet the target down`() {
        val c = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 4_000_000)
        repeat(8) { bond(c, wifi = true) }
        val first = c.targetBps
        repeat(5) {
            val before = c.targetBps
            val limit = c.knownLimitBps
            bond(c, wifi = false)
            assertTrue(c.targetBps < before * 0.5, "cut on the tick it leaves: ${c.targetBps}")
            repeat(11) { bond(c, wifi = false) } // 3 s away
            bond(c, wifi = true)
            assertTrue(c.lastAction.startsWith("up (link back"), c.lastAction)
            assertTrue(c.targetBps >= minOf(before, (limit * 0.85).toInt()), "restored: ${c.targetBps} vs $before")
            assertEquals(limit, c.knownLimitBps, "no cliff marked")
            repeat(40) { bond(c, wifi = true) } // 10 s up
        }
        assertTrue(c.targetBps >= first, "after five flaps: ${c.targetBps} vs $first at the start")
    }

    @Test
    fun `a link that comes back late keeps the cut, one back soon is undone even after the rest congested`() {
        val late = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 4_000_000)
        repeat(8) { bond(late, wifi = true) }
        bond(late, wifi = false)
        repeat(44) { bond(late, wifi = false) } // 11 s (the survivor ramps meanwhile: it has room in this model)
        val away = late.targetBps
        bond(late, wifi = true)
        assertTrue(!late.lastAction.startsWith("up (link back"), "late return isn't undone: ${late.lastAction}")
        assertTrue(late.targetBps <= away * 1.05, "no jump on its return: ${late.targetBps} vs $away")

        val congested = BitrateController(minBps = 500_000, maxBps = 6_000_000, startBps = 4_000_000)
        repeat(8) { bond(congested, wifi = true) }
        bond(congested, wifi = false)
        repeat(4) { // the survivor can't even carry the reduced target
            now += 250
            val tx = (congested.targetBps * 1.15).toLong()
            congested.update(now, stats(L(0, 0, 0, connected = false), L(1, tx, tx / 2, 500)), congested.targetBps.toLong())
        }
        val after = congested.targetBps
        // The survivor congested because it carried the missing link's traffic (a Wi-Fi stall looks just like this):
        // once the link is back and the queue has drained, the cut is undone.
        bond(congested, wifi = true)
        assertTrue(congested.lastAction.startsWith("up (link back"), congested.lastAction)
        assertTrue(congested.targetBps > after, "restored: ${congested.targetBps} vs $after")
    }

    @Test fun receiverShadowNeverChangesTheLiveTarget() {
        val original = BitrateController(1_000_000, 6_000_000)
        val shadow = BitrateController(1_000_000, 6_000_000)
        val active = BitrateController(1_000_000, 6_000_000)
        var cuts = 0
        var proposals = 0
        repeat(48) { i ->
            val n = i / 4 + 1L
            now += 250
            val s = ReceiverSample("test", "gen", 1, n, n * 1000, n * 1000, n * 500, n * 10)
            val tx = stats(0, (original.targetBps * 1.15).toLong())
            fun report(enabled: Boolean) = s.bind("test", "gen", s.atMs, now, 0, enabled)
            assertEquals(original.update(now, tx), shadow.update(now, tx, receiver = report(false)))
            assertEquals(original.lastAction, shadow.lastAction)
            if (shadow.receiverAction == "reduce") proposals++
            active.update(now, stats(0, (active.targetBps * 1.15).toLong()), receiver = report(true))
            if (active.lastAction == "down (receiver skips)") cuts++
        }
        assertEquals(1, proposals)
        assertEquals(1, cuts)
        assertTrue(active.targetBps < original.targetBps)
        val before = active.targetBps
        run(active, 5.0, 0)
        assertTrue(active.targetBps > before)
    }
}
