// SPDX-License-Identifier: Apache-2.0
package srtlakt.abr

import srtlakt.LinkPhase
import srtlakt.LinkStats
import srtlakt.SenderStats
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The app's "Delay" setting: how much queueing the stream tolerates before backing off, paired with the SRT
 * latency it runs with. More latency buys more room for queues and retransmissions.
 */
enum class DelayPreset(val srtLatencyMs: Int, val backOffQueueMs: Int, val rampQueueMs: Int) {
    FAST(srtLatencyMs = 1_000, backOffQueueMs = 150, rampQueueMs = 60),
    BALANCED(srtLatencyMs = 2_000, backOffQueueMs = 200, rampQueueMs = 80),
    ROCK_SOLID(srtLatencyMs = 4_000, backOffQueueMs = 500, rampQueueMs = 200),
    ;

    companion object {
        /**
         * The preset for the SRT latency the stream really runs with, so the thresholds always match it: up to 1.5 s
         * is [FAST], up to 3 s [BALANCED], anything longer [ROCK_SOLID].
         */
        fun forLatency(latencyMs: Int): DelayPreset = when {
            latencyMs <= 1_500 -> FAST
            latencyMs <= 3_000 -> BALANCED
            else -> ROCK_SOLID
        }
    }
}

/**
 * Delay-based bitrate control for a bonded stream. Pure and clock-free: call [update] every ~250 ms with
 * the sender's stats and the media bitrate actually produced, and feed [targetBps] to the encoder.
 *
 * Signals (seen by the sender before anything is lost):
 *  - queue delay: how far each link's send->ack delay sits above its own minimum. The bond is congested only when
 *    even its least-queued link (of those carrying the stream) queues: one link stalling or bloating is the
 *    scheduler's problem, which moves traffic off it, not a reason to lower the bitrate. Cellular buffers are deep,
 *    so loss arrives seconds too late; delay rises first;
 *  - overhead: bytes on the links / media bytes. Normally ~1.1-1.25 (SRT headers, ordinary resends). Across links
 *    with different delays, packets arrive reordered and the SRT receiver asks for resends of packets that weren't
 *    lost; past a point that feeds itself (a retransmission spiral), and overhead jumps to 1.6-2.5x at once, with queueing;
 *  - delivery: what the links' receivers confirmed per second. Once every link is full, that is what the bond can
 *    carry, so a collapse is cut to it directly instead of in x0.75 steps a second apart;
 *  - link changes: a link that leaves takes its share of the traffic with it, so the target drops by that share at
 *    once instead of waiting for the queue to show it. If it comes back within [LINK_RETURN_MS] with no congestion
 *    in between (a flapping Wi-Fi), the cut is undone;
 *  - silence: when no link has heard anything for a while (a tunnel), ACKs are overdue because nothing gets through,
 *    not because of congestion; the controller holds rather than cutting on it.
 * NAKs can mean reordering even on a tolerant receiver. Only final delivery skips from a scoped receiver
 * report can drive the receiver policy. Keyframes can overflow the
 * caps briefly. Sustained overflow with queueing across the bond warns of congestion before the usual delay threshold.
 *
 * Policy, AIMD with memory:
 *  - congested -> x[DECREASE_FACTOR], and the level where the episode started becomes [knownLimitBps]. Within the
 *    episode, with delivery measured since the congestion began: cut again every [DESCENT_INTERVAL_MS] while the
 *    links deliver well under what is asked of them, to min(x0.75, what they deliver less a margin); just under it,
 *    once a second while the queue grows; at or over it, the queue is draining and the cut is working, so hold, even
 *    past [EPISODE_GAP_MS]. A queue past a third of the SRT latency is an emergency: x0.5, and again on the faster
 *    beat while it grows, unless the links already carry the current target;
 *  - clear (queue < preset.rampQueueMs) for [HOLD_AFTER_DECREASE_MS] -> ramp fast up to 85% of the known limit; above
 *    that, probe slowly, and only once [SETTLE_MS] have passed since the last episode began (each probe past the cliff
 *    risks a storm). Before any congestion, probing is faster ([RAMP_STARTUP_PER_S]) so good links reach full
 *    quality in seconds rather than a minute;
 *  - otherwise hold.
 */
class BitrateController(
    val minBps: Int,
    val maxBps: Int,
    startBps: Int = min(maxBps, max(minBps, DEFAULT_START_BPS)),
    val preset: DelayPreset = DelayPreset.BALANCED,
) {
    var targetBps: Int = startBps.coerceIn(minBps, maxBps)
        private set
    /**
     * Bitrate at which the bond last congested; ramping slows down near it. Until the first congestion it sits just
     * above the start, so the controller probes upward gently instead of racing into a cliff it hasn't found yet.
     */
    var knownLimitBps: Int = (startBps.coerceIn(minBps, maxBps) * START_LIMIT_FACTOR).roundToInt()
        private set
    /**
     * An outside cap (the phone's heat): pulls the target down to what's really sent, so the next congestion cut starts
     * from there rather than from an uncapped number above it that the encoder never reaches. Never raises anything.
     */
    fun capAt(capBps: Int) {
        val c = capBps.coerceIn(minBps, maxBps)
        if (targetBps > c) targetBps = c
    }

    /**
     * Cold start from a measurement: [capacityBps] is what the links showed they carry before going live (their
     * aggregate delivery rate over a few seconds). Starts at 75% of it and remembers it as the known limit, so the
     * ramp is fast up to there. Call before the first [update]; zero or less is ignored.
     */
    fun seed(capacityBps: Long) {
        if (capacityBps <= 0) return
        targetBps = min(maxBps.toLong(), (capacityBps * SEED_START_SHARE).toLong()).toInt().coerceIn(minBps, maxBps)
        knownLimitBps = capacityBps.coerceIn(minBps.toLong(), Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * The SRT session restarted (the output went down and came back): the links' delay and delivery figures start
     * from scratch. The next [update] resumes at no more than 60% of the known limit and holds a while before ramping.
     */
    fun onResume() { resumePending = true }

    /** Why the last change happened, for logs and the stats line. */
    var lastAction: String = "start"
        private set
    /** Link bytes per media byte, smoothed. */
    var overhead: Double = 1.0
        private set
    /**
     * Link bytes per byte the encoder is asked for (or produces, if more), smoothed: the storm test's ratio. When the
     * picture freezes (an external camera's dropout) the encoder's output falls for a second or two while the links
     * still send what was queued, so link bytes / media bytes jumps without a single resend. Against what's asked,
     * that reads as ordinary; a real storm's resends push it past [STORM_OVERHEAD] either way.
     */
    private var stormOverhead: Double = 1.0
    /** The bond's congestion signal at the last [update]: the least-queued usable link's queue, ms. */
    var saturationQueueMs: Int = 0
        private set
    /** What the usable links delivered over the last ~0.5 s at the last [update], in media terms (bits/s). */
    var deliveredMediaBps: Long = 0
        private set
    /** NAKed packets per packet sent over the last ~2 s (0 before there are enough packets to tell). */
    var nakRate: Double = 0.0
        private set
    /**
     * Packets the network really lost (never acknowledged on their link, though later ones were) per packet sent over
     * the last ~2 s, on the links carrying the stream.
     */
    var lossRate: Double = 0.0
        private set

    private var lastUpdateMs = Long.MIN_VALUE
    private var lastDecreaseMs = Long.MIN_VALUE
    private var queueAtLastCut = 0
    private var episodeStartMs = Long.MIN_VALUE
    /** Where the last episode began; probing well past it means the cliff has moved. */
    private var episodeLimitBps = 0
    /**
     * The last episode was a resend storm below capacity (overhead high, links not full). Only a storm's cliff is
     * worth sitting under for [SETTLE_MS]: past a capacity limit the queue rises and the ramp stops on its own.
     */
    private var episodeStorm = false
    /** How long after this episode began to sit under its cliff before probing past it again. */
    private var episodeSettleMs = 0L
    /** Capacity episodes in a row at about the same level, each within [REPEAT_WINDOW_MS] of the one before. */
    private var repeatHits = 0
    private var congestedSinceMs = Long.MIN_VALUE
    private var silentSinceMs = Long.MIN_VALUE
    private var silenceEndedMs = Long.MIN_VALUE
    private var noLinksSinceMs = Long.MIN_VALUE
    private var resumePending = false

    // Delivery over the last second (the link stats update it every 500 ms; ticks are ~250 ms).
    private val deliveredRing = LongArray(DELIVERED_TICKS)
    private val deliveredAtMs = LongArray(DELIVERED_TICKS)
    private val fullRing = BooleanArray(DELIVERED_TICKS)
    private var deliveredIdx = 0

    // Each connected link's share of what was sent, as of the last tick. Fixed arrays: no allocation per tick.
    private val shareIds = IntArray(MAX_TRACKED_LINKS)
    private val shares = DoubleArray(MAX_TRACKED_LINKS)
    private var shareCount = 0
    // Ids of the links that left in the last tick (filled by lostShare).
    private val goneIds = IntArray(MAX_TRACKED_LINKS)
    private var goneCount = 0

    // A link-loss cut that is undone if the same links come back soon: a flapping Wi-Fi shouldn't ratchet the target
    // down a share at a time, nor mark a new cliff on each flap.
    private val awayIds = IntArray(MAX_TRACKED_LINKS)
    private var awayCount = 0
    private var awaySinceMs = Long.MIN_VALUE
    private var awayTargetBps = 0
    private var awayLimitBps = 0
    private var awayEpisodeStartMs = Long.MIN_VALUE
    private var awayEpisodeLimitBps = 0
    private var awayLastDecreaseMs = Long.MIN_VALUE

    // NAK and packet deltas per tick over ~2 s.
    private val nakDeltas = LongArray(LOSS_TICKS)
    private val lostDeltas = LongArray(LOSS_TICKS)
    private val packetDeltas = LongArray(LOSS_TICKS)
    private var lossIdx = 0
    private var lastPackets = -1L
    // Each link's NAK and packet counters as of the last tick, by id (fixed arrays: no allocation per tick).
    private val counterIds = IntArray(MAX_TRACKED_LINKS) { -1 }
    private val counterNaks = LongArray(MAX_TRACKED_LINKS)
    private val counterPackets = LongArray(MAX_TRACKED_LINKS)
    private val counterLost = LongArray(MAX_TRACKED_LINKS)
    private val counterOverflow = LongArray(MAX_TRACKED_LINKS)
    private var overflowTicks = 0
    private var counterNext = 0

    // Unrecovered loss in 1 s buckets; bit i of lossHistory = the bucket i seconds ago was bad.
    private var bucketStartMs = Long.MIN_VALUE
    private var bucketLost = 0.0
    private var bucketPackets = 0L
    private var lossHistory = 0
    private val feedback = ReceiverFeedback()
    val receiverDelta: ReceiverDelta? get() = feedback.delta
    var receiverAction = "none"
        private set

    /**
     * [mediaBps]: what the encoder actually produced recently (CBR encoders undershoot on simple scenes).
     * [unrecoveredLossPerSec]: packets per second the receiver lost for good (reported by the server, 0 when it
     * doesn't): at least [LOSS_MIN_PACKETS] and [LOSS_MIN_SHARE] of what was sent in 2 of 3 seconds is a cut.
     */
    fun update(
        nowMs: Long, stats: SenderStats, mediaBps: Long = targetBps.toLong(),
        unrecoveredLossPerSec: Double = 0.0, receiver: ReceiverInput? = null,
    ): Int {
        receiverAction = "none"
        val advice = feedback.update(receiver, nowMs)
        val first = lastUpdateMs == Long.MIN_VALUE
        val dtMs = if (first) 0L else nowMs - lastUpdateMs
        lastUpdateMs = nowMs
        trackLoss(nowMs, stats, dtMs, unrecoveredLossPerSec)
        var connected = 0
        for (i in stats.links.indices) if (stats.links[i].phase == LinkPhase.CONNECTED) connected++
        if (first) {
            rememberShares(stats)
            lastAction = "start"
            return targetBps
        }
        if (connected == 0) { // a tunnel: nothing to measure, keep the target
            feedback.reset()
            if (noLinksSinceMs == Long.MIN_VALUE) noLinksSinceMs = nowMs
            shareCount = 0
            awayCount = 0
            lastAction = "hold (no links)"
            return targetBps
        }
        val queue = saturationQueue(stats)
        saturationQueueMs = queue
        deliveredMediaBps = currentDeliveredMediaBps(stats)
        // Back from a long gap with no links, or a restarted SRT session: the fresh links' delay and delivery figures
        // need a moment to become valid, and the old target may be far above what they carry.
        val gapEnded = noLinksSinceMs != Long.MIN_VALUE && nowMs - noLinksSinceMs > RESUME_AFTER_NO_LINKS_MS
        noLinksSinceMs = Long.MIN_VALUE
        if (gapEnded || resumePending) {
            resumePending = false
            feedback.reset()
            awayCount = 0
            targetBps = min(targetBps, (knownLimitBps * RESUME_SHARE).roundToInt()).coerceIn(minBps, maxBps)
            lastDecreaseMs = nowMs
            queueAtLastCut = 0
            congestedSinceMs = Long.MIN_VALUE
            deliveredRing.fill(0)
            rememberShares(stats)
            lastAction = "hold (resumed at ${targetBps / 1000} kbps)"
            return targetBps
        }
        // Every link silent: overdue ACKs say nothing gets through, not that the bond is congested. Hold everything.
        if (stats.provenLinks == 0 || allQuiet(stats, SILENT_MIN_MS, 3)) {
            if (silentSinceMs == Long.MIN_VALUE) silentSinceMs = nowMs
            lastAction = "hold (all links silent)"
            return targetBps
        }
        if (silentSinceMs != Long.MIN_VALUE) {
            silentSinceMs = Long.MIN_VALUE
            silenceEndedMs = nowMs
        }
        // A link that carried a real share left: take its share off at once.
        val lost = lostShare(stats)
        val joined = linkJoined(stats)
        rememberShares(stats)
        if (lost > LINK_LOSS_MIN_SHARE) {
            val old = targetBps
            rememberAway(nowMs)
            // Shares follow the scheduler, not capacity: the links that stay may carry far more than they did. Never
            // below what they have shown they carry.
            val byShare = targetBps * (1 - min(lost, LINK_LOSS_MAX_SHARE)) * LINK_LOSS_MARGIN
            val remaining = demonstratedMediaBps(stats) * ANCHOR_MARGIN
            targetBps = min(targetBps.toDouble(), max(byShare, remaining)).roundToInt().coerceIn(minBps, maxBps)
            startEpisode(nowMs, old, storm = false)
            lastDecreaseMs = nowMs
            queueAtLastCut = queue
            congestedSinceMs = nowMs
            deliveredRing.fill(0) // the old figures include the link that left
            lastAction = "down (a link carrying ${(lost * 100).roundToInt()}% left the stream)"
            return targetBps
        }
        if (awayCount > 0) {
            // One clear path can hide a backlog elsewhere. Defer the jump while even
            // the reduced target exceeds delivery and the traffic-weighted queue is high.
            val backlog = deliveredMediaBps < targetBps && stats.queueDelayMs > preset.backOffQueueMs
            if (nowMs - awaySinceMs > LINK_RETURN_MS) {
                awayCount = 0
            } else if (!backlog && allBack(stats) && queue <= preset.backOffQueueMs) {
                // Back before anything else went wrong: the cut was for a link that is carrying again. Return to where
                // things were (no higher than the fast-ramp ceiling), as if it had never left.
                val restored = min(awayTargetBps, (awayLimitBps * NEAR_LIMIT).roundToInt())
                targetBps = max(targetBps, restored).coerceIn(minBps, maxBps)
                knownLimitBps = awayLimitBps
                episodeStartMs = awayEpisodeStartMs
                episodeLimitBps = awayEpisodeLimitBps
                lastDecreaseMs = awayLastDecreaseMs
                congestedSinceMs = Long.MIN_VALUE
                awayCount = 0
                deliveredRing.fill(0) // measured without the link
                lastAction = "up (link back, ${targetBps / 1000} kbps)"
                return targetBps
            }
        }
        // A link joined the stream (Wi-Fi back after a while, a helper arriving): the bond can carry more than when
        // the last cliff was found, so climb as before any congestion instead of probing 1% at a time. A storm's cliff
        // stays: it isn't about capacity.
        if (joined && episodeStartMs != Long.MIN_VALUE && !episodeStorm) {
            episodeStartMs = Long.MIN_VALUE
            repeatHits = 0
        }
        recordDelivered(nowMs, stats)
        if (mediaBps > 0 && stats.totalTxBitsPerSec > 0) {
            val r = stats.totalTxBitsPerSec.toDouble() / mediaBps
            overhead = overhead * 0.5 + r * 0.5
            val asked = max(mediaBps, targetBps.toLong())
            stormOverhead = stormOverhead * 0.5 + stats.totalTxBitsPerSec.toDouble() / asked * 0.5
        }
        val sinceDecrease = if (lastDecreaseMs == Long.MIN_VALUE) Long.MAX_VALUE else nowMs - lastDecreaseMs
        // A real resend storm always comes with queueing; overhead alone can spike for a second because the link
        // rate is measured over 1 s while the target moves every 250 ms.
        val storm = stormOverhead > STORM_OVERHEAD && queue > preset.rampQueueMs

        // A sharp capacity drop can fill the latency budget before a second delivery window arrives.
        // Require measured shortfall and full links together before acting on a single overflow tick.
        val pressure = overflowTicks > 0 && queue >= preset.rampQueueMs
        val collapse = pressure && deliveredMediaBps > 0 &&
            deliveredMediaBps < min(mediaBps, targetBps.toLong()) * 0.65 && allFull(stats)
        if (queue > preset.backOffQueueMs || storm || collapse || (pressure && overflowTicks >= 2)) {
            if (congestedSinceMs == Long.MIN_VALUE) congestedSinceMs = nowMs
            congested(nowMs, stats, queue, mediaBps, sinceDecrease, storm, collapse)
        } else if (lossHistory.countOneBits() >= LOSS_BAD_SECONDS) {
            congestedSinceMs = Long.MIN_VALUE
            val to = (targetBps * DECREASE_FACTOR).roundToInt().coerceIn(minBps, maxBps)
            if (to == targetBps) {
                lastAction = "hold (loss, at floor)"
            } else if (sinceDecrease >= DECREASE_INTERVAL_MS) {
                if (sinceDecrease >= EPISODE_GAP_MS) startEpisode(nowMs, targetBps, storm = false)
                targetBps = to
                lastDecreaseMs = nowMs
                queueAtLastCut = queue
                lossHistory = 0
                awayCount = 0
                lastAction = "down (unrecovered loss)"
            } else {
                lastAction = "hold (loss)"
            }
        } else {
            congestedSinceMs = Long.MIN_VALUE
            // Queue and path changes take precedence. Give local backoff time to reach the
            // receiver before reacting to delayed skips. Only one modest cut per loss episode.
            if (advice != ReceiverFeedback.Advice.NONE) {
                val reduce = advice == ReceiverFeedback.Advice.REDUCE && sinceDecrease >= 4_000 &&
                    targetBps > minBps && stats.totalTxBitsPerSec >= targetBps * APP_LIMITED_SHARE
                receiverAction = if (reduce) "reduce" else "hold"
                if (receiver?.active == true) {
                    if (reduce) {
                        targetBps = max(minBps, (targetBps * 0.9).roundToInt())
                        lastDecreaseMs = nowMs
                        queueAtLastCut = queue
                        awayCount = 0
                    }
                    lastAction = if (reduce) "down (receiver skips)" else "hold (receiver skips)"
                    return targetBps
                }
            }
            clear(nowMs, stats, queue, dtMs, sinceDecrease)
        }
        return targetBps
    }

    private fun congested(nowMs: Long, stats: SenderStats, queue: Int, mediaBps: Long, sinceDecrease: Long, storm: Boolean, collapse: Boolean) {
        val emergency = collapse || queue > preset.srtLatencyMs / 3
        val newEpisode = sinceDecrease >= EPISODE_GAP_MS
        // Only delivery measured after the congestion began counts: a window from before it shows what the links
        // carried then (often more, if the capacity just dropped), and would read as "draining" for a second.
        val delivered = fullDelivered(congestedSinceMs + DELIVERY_WINDOW_MS)
        val clampedOverhead = overhead.coerceIn(OVERHEAD_CLAMP_MIN, OVERHEAD_CLAMP_MAX)
        val deliveredMedia = delivered / clampedOverhead
        // Compared with what's already asked of the encoder, not only what it still produces: after a cut it keeps
        // sending at the old rate for ~0.5 s, and that lag mustn't be read as the bond falling further behind.
        val asked = min(mediaBps, targetBps.toLong()).toDouble()
        val shortfall = delivered > 0 && deliveredMedia < asked * SHORTFALL_SHARE
        val behind = delivered > 0 && deliveredMedia < asked
        val growing = queue > queueAtLastCut
        // Congested for a while already, and the links now carry at least what is asked: the queue is draining.
        val draining = delivered > 0 && !behind
        // What the bond can carry, once congestion has lasted a delivery window and every link is full (a link with
        // room left could carry more, so its delivery says nothing about capacity).
        val anchor = if (delivered > 0 && nowMs - congestedSinceMs >= DELIVERY_WINDOW_MS && allFull(stats)) {
            (deliveredMedia * ANCHOR_MARGIN).roundToInt()
        } else Int.MAX_VALUE
        val afterSilence = silenceEndedMs != Long.MIN_VALUE && nowMs - silenceEndedMs < SILENCE_GRACE_MS
        // Resends well past the ordinary, or congestion well below what the links have shown they carry: this
        // episode's cliff is a resend storm, not the bond running out of capacity.
        // A storm: resends past the ordinary, or congestion well below what the links have shown they carry while
        // resends run high. Keyframe bursts alone can lift the ratio for a moment, so plain capacity congestion with
        // ordinary overhead never counts.
        val demonstrated = demonstratedMediaBps(stats) * ANCHOR_MARGIN
        val belowCapacity = stormOverhead > STORM_OVERHEAD || (overhead > STORMY_OVERHEAD && targetBps < demonstrated)
        // Later in an episode the send ratio is no guide (after a cut the encoder sends at the old rate for a while),
        // but delivery during the drain can still show the cliff sat well below capacity.
        if (episodeStartMs != Long.MIN_VALUE && overhead > STORMY_OVERHEAD && episodeLimitBps < demonstrated && !episodeStorm) {
            episodeStorm = true
            episodeSettleMs = max(episodeSettleMs, SETTLE_MS)
        }
        val factor = if (emergency) EMERGENCY_FACTOR else DECREASE_FACTOR
        when {
            // Nothing at all has come back for a few hundred ms: overdue ACKs, not congestion (with traffic flowing,
            // the receiver's ACKs arrive every ~10 ms). Wait to see whether it becomes a silence.
            allQuiet(stats, QUIET_MIN_MS, 2) -> lastAction = "hold (links quiet)"
            // The backlog a silence left behind drains by itself once the links are back, unless they carry less now.
            afterSilence && !shortfall -> lastAction = "hold (draining after silence)"
            // Five seconds since the last cut, but still the same congestion, and the cut is working: a slow drain is
            // not a new cliff (cutting here again is how a 10% overshoot became a halving in testing).
            newEpisode && draining -> lastAction = "hold (draining)"
            newEpisode -> {
                // The first cut of an episode never anchors to delivery: before congestion the links were carrying
                // only what the encoder gave them, which says nothing about what they could carry.
                val to = if (emergency) min((targetBps * factor).roundToInt(), anchor) else (targetBps * factor).roundToInt()
                if (to.coerceIn(minBps, maxBps) == targetBps) {
                    // Already at the floor: a cut that changes nothing marks no cliff (marking one here is how the
                    // limit once sat at the floor for eleven minutes).
                    lastAction = "hold (at floor, queue ${queue}ms)"
                } else {
                    startEpisode(nowMs, targetBps, storm = belowCapacity)
                    cut(nowMs, queue, to, "down")
                }
            }
            else -> {
                // Within an episode. Delivering well under what is asked: the bond is falling behind, cut every half
                // second. Just under it (the margin is within the delivery figure's noise), or with no delivery figure
                // at all: cut once a second while the queue keeps growing. Delivering at least what is asked: the
                // queue is draining and the cut is working.
                var again = false
                var interval = DECREASE_INTERVAL_MS
                if (delivered <= 0L) {
                    again = growing
                    if (emergency) interval = DESCENT_INTERVAL_MS
                } else if (shortfall) {
                    again = true
                    interval = DESCENT_INTERVAL_MS
                } else if (behind) {
                    again = growing
                }
                // An emergency queue that still grows cuts on the faster beat too, unless the links already carry the
                // current target: then the growth is the encoder still sending at the old rate (it lags a cut by up
                // to ~0.5 s), and the queue drains once the cut lands. Real overhead here, not the clamped one, so a
                // storm's resends still count against what the links deliver.
                val emergencyAgain = emergency && growing &&
                    (delivered <= 0L || delivered / max(overhead, OVERHEAD_CLAMP_MIN) < targetBps)
                val to = min((targetBps * factor).roundToInt(), anchor).coerceIn(minBps, maxBps)
                if (to == targetBps) {
                    lastAction = "hold (at floor, queue ${queue}ms)"
                } else if ((again && sinceDecrease >= interval) || (emergencyAgain && sinceDecrease >= DESCENT_INTERVAL_MS)) {
                    cut(nowMs, queue, to, "down")
                } else {
                    lastAction = "hold (draining)"
                }
            }
        }
    }

    private fun cut(nowMs: Long, queue: Int, to: Int, verb: String) {
        // Congestion after a link left is the rest of the bond carrying its traffic: still undone if it returns.
        targetBps = to.coerceIn(minBps, maxBps)
        lastDecreaseMs = nowMs
        queueAtLastCut = queue
        lastAction = "$verb (queue ${queue}ms, overhead ${"%.2f".format(overhead)})"
    }

    /**
     * Only an episode's first cut marks where the cliff is, and only one that changes the target. A storm's cliff is
     * worth sitting under for [SETTLE_MS]. A capacity limit hit once (a stall, a dip) needs no wait: the ramp is fast
     * back up and the queue stops it. Hit again and again at about the same level, it is the bond's real limit, and
     * probing past it each time only pumps the picture: wait 15 s, then 30, then 60 before probing again.
     */
    private fun startEpisode(nowMs: Long, levelBps: Int, storm: Boolean) {
        val repeat = episodeStartMs != Long.MIN_VALUE && nowMs - episodeStartMs < REPEAT_WINDOW_MS &&
            levelBps <= episodeLimitBps * (1 + REPEAT_LEVEL_SPREAD) && levelBps >= episodeLimitBps * (1 - REPEAT_LEVEL_SPREAD)
        repeatHits = if (repeat) repeatHits + 1 else 0
        knownLimitBps = levelBps
        episodeLimitBps = levelBps
        episodeStartMs = nowMs
        episodeStorm = storm
        val capacitySettle = when (repeatHits) {
            0 -> 0L
            1 -> 15_000L
            2 -> 30_000L
            else -> 60_000L
        }
        episodeSettleMs = if (storm) max(SETTLE_MS, capacitySettle) else capacitySettle
    }

    private fun clear(nowMs: Long, stats: SenderStats, queue: Int, dtMs: Long, sinceDecrease: Long) {
        if (stats.totalTxBitsPerSec < targetBps * APP_LIMITED_SHARE) {
            // The links aren't carrying anything like the target (still connecting, or the encoder undershoots a
            // simple scene): no delay samples, so a short queue proves nothing. Never ramp blind (in testing, ramping
            // while the stream hadn't started yet put the target over the cliff before the first packet).
            lastAction = "hold (not sending at target yet)"
            return
        }
        // Real loss isn't a cut by itself, but it is no time to ask for more. NAKs are no guide here: across links with
        // different delays most of them are reordering (a 400 ms link's packets are NAKed as missing before they land).
        if (lossRate > LOSS_HOLD_RATE || (lossHistory and 1) != 0) {
            lastAction = "hold (loss)"
            return
        }
        if (queue >= preset.rampQueueMs || sinceDecrease < HOLD_AFTER_DECREASE_MS) {
            lastAction = "hold (queue ${queue}ms)"
            return
        }
        // What the usable links have shown they carry, in media terms: after a capacity cut the limit never sits below
        // it, so the ramp is fast back up to there. A storm's cliff sits below capacity, so after a storm the limit
        // stays at the cliff until probing shows it has moved.
        val shown = (demonstratedMediaBps(stats) * ANCHOR_MARGIN).roundToInt()
        if (shown > knownLimitBps && !(episodeStorm && episodeStartMs != Long.MIN_VALUE)) knownLimitBps = min(shown, maxBps)
        // Probed well past where the last episode began without trouble: that cliff has moved (the links got better),
        // so climb like before any congestion instead of 1% at a time.
        if (episodeStartMs != Long.MIN_VALUE && targetBps > episodeLimitBps * REPROBE_ABOVE_LIMIT) episodeStartMs = Long.MIN_VALUE
        val fast = targetBps < knownLimitBps * NEAR_LIMIT
        // Past a bond's cliff, storms start at random (the bond is bistable); every probe risks one. So after an
        // episode, sit just under the cliff for a while before probing again.
        val mayProbe = episodeStartMs == Long.MIN_VALUE || nowMs - episodeStartMs >= episodeSettleMs
        if (!fast && !mayProbe) {
            lastAction = "hold (settled under ${knownLimitBps / 1000} kbps)"
            return
        }
        val startup = episodeStartMs == Long.MIN_VALUE
        // No cliff found yet: climb fast to full quality, but only while queues are clearly short. The delay
        // signal is still settling in the first seconds, and a startup storm is the costliest kind.
        if (!fast && startup && queue >= preset.rampQueueMs / 2) {
            lastAction = "hold (queue ${queue}ms)"
            return
        }
        // Clean links (barely any queue, ordinary overhead) before any congestion: climb faster still.
        val clean = startup && overhead < CLEAN_OVERHEAD && queue < preset.rampQueueMs / 4
        val rate = when {
            clean -> RAMP_STARTUP_CLEAN_PER_S
            fast -> RAMP_FAST_PER_S
            startup -> RAMP_STARTUP_PER_S
            // After a capacity drop the old limit can sit far below restored bandwidth.
            // Probe faster only after settling, with clean queues and no resend storm.
            !episodeStorm && queue < preset.rampQueueMs / 4 && overhead < CLEAN_OVERHEAD -> 2 * RAMP_PROBE_PER_S
            else -> RAMP_PROBE_PER_S
        }
        val step = max(MIN_STEP_BPS_PER_S, targetBps * rate) * dtMs / 1000.0
        targetBps = (targetBps + step).roundToInt().coerceIn(minBps, maxBps)
        if (targetBps > knownLimitBps) knownLimitBps = targetBps // probed past it without trouble
        lastAction = when {
            targetBps == maxBps -> "at ceiling"
            fast -> "up"
            else -> "probe"
        }
    }

    /**
     * The bond's congestion signal: the queue of the least-queued usable link among those carrying a real share of the
     * stream. Only when even that one queues is there nowhere left to put more. A link that stalled or bloated sits
     * out of the minimum. Links not usable at all count only when no link is.
     */
    private fun saturationQueue(stats: SenderStats): Int {
        var total = 0L
        for (i in stats.links.indices) {
            val l = stats.links[i]
            if (usable(l)) total += l.txBitsPerSec
        }
        var best = Int.MAX_VALUE
        for (i in stats.links.indices) {
            val l = stats.links[i]
            if (!usable(l)) continue
            if (total > 0 && l.txBitsPerSec < total * SATURATION_MIN_SHARE) continue
            if (l.queueDelayMs < best) best = l.queueDelayMs
        }
        if (best == Int.MAX_VALUE) {
            for (i in stats.links.indices) {
                val l = stats.links[i]
                if (l.phase == LinkPhase.CONNECTED && l.queueDelayMs < best) best = l.queueDelayMs
            }
        }
        return if (best == Int.MAX_VALUE) 0 else best
    }

    /** What the usable links have recently shown they deliver, in media terms (0 when unknown). */
    private fun demonstratedMediaBps(stats: SenderStats): Double {
        var c = 0L
        for (i in stats.links.indices) {
            val l = stats.links[i]
            if (usable(l)) c += l.maxDeliveredBps
        }
        return c / overhead.coerceIn(OVERHEAD_CLAMP_MIN, OVERHEAD_CLAMP_MAX)
    }

    private fun currentDeliveredMediaBps(stats: SenderStats): Long {
        var d = 0L
        for (i in stats.links.indices) {
            val l = stats.links[i]
            if (usable(l)) d += l.deliveredBps
        }
        return (d / overhead.coerceIn(OVERHEAD_CLAMP_MIN, OVERHEAD_CLAMP_MAX)).toLong()
    }

    private fun usable(l: LinkStats) = l.phase == LinkPhase.CONNECTED && l.usable

    private fun recordDelivered(nowMs: Long, stats: SenderStats) {
        var d = 0L
        for (i in stats.links.indices) {
            val l = stats.links[i]
            if (usable(l)) d += l.deliveredBps
        }
        deliveredRing[deliveredIdx] = d
        deliveredAtMs[deliveredIdx] = nowMs
        fullRing[deliveredIdx] = allFull(stats)
        deliveredIdx = (deliveredIdx + 1) % deliveredRing.size
    }

    /**
     * The highest delivery over the last second, from ticks at or after [sinceMs] when every link was full. A tick
     * with room left on some link (the queue had drained, or the encoder gave the links less) shows what they were
     * given, not what they can carry, so it can neither prove nor rule out a shortfall. 0 when there is no such tick.
     */
    private fun fullDelivered(sinceMs: Long): Long {
        var best = 0L
        for (i in deliveredRing.indices) {
            if (fullRing[i] && deliveredAtMs[i] >= sinceMs && deliveredRing[i] > best) best = deliveredRing[i]
        }
        return best
    }

    /** Every connected link has heard nothing for max([minMs], [rtts] x its base RTT). */
    private fun allQuiet(stats: SenderStats, minMs: Long, rtts: Int): Boolean {
        var any = false
        for (i in stats.links.indices) {
            val l = stats.links[i]
            if (l.phase != LinkPhase.CONNECTED) continue
            val ago = l.lastReceivedAgoMs ?: return false
            if (ago <= max(minMs, rtts.toLong() * (l.minRttMs ?: 0))) return false
            any = true
        }
        return any
    }

    // When only one link receives overflow, its counters understate the pressure on
    // the other links. Check actual outstanding packets across the busy paths.
    private fun deeplyQueued(stats: SenderStats): Boolean {
        var busy = 0
        for (i in stats.links.indices) {
            val l = stats.links[i]
            if (!usable(l) || l.txBitsPerSec < stats.totalTxBitsPerSec * SATURATION_MIN_SHARE) continue
            if (l.capPackets <= 0 || l.ownInFlight < 2 * l.capPackets) return false
            busy++
        }
        return busy >= 2
    }

    /**
     * Every usable link carrying a real share of the stream is at its in-flight cap or queueing past the back-off
     * threshold (its ACKs overdue). The same links as [saturationQueue]: a helper with a sliver of the traffic and room
     * left can't take the excess, and mustn't hide that the bond is full.
     */
    private fun allFull(stats: SenderStats): Boolean {
        var total = 0L
        for (i in stats.links.indices) if (usable(stats.links[i])) total += stats.links[i].txBitsPerSec
        for (i in stats.links.indices) {
            val l = stats.links[i]
            if (!usable(l) || (total > 0 && l.txBitsPerSec < total * SATURATION_MIN_SHARE)) continue
            if (l.ownInFlight < l.capPackets && l.queueDelayMs <= preset.backOffQueueMs) return false
        }
        return true
    }

    private fun rememberShares(stats: SenderStats) {
        var total = 0L
        for (i in stats.links.indices) {
            val l = stats.links[i]
            if (usable(l)) total += l.txBitsPerSec
        }
        shareCount = 0
        if (total <= 0) return
        for (i in stats.links.indices) {
            val l = stats.links[i]
            if (!usable(l) || shareCount == MAX_TRACKED_LINKS) continue
            shareIds[shareCount] = l.id
            shares[shareCount] = l.txBitsPerSec.toDouble() / total
            shareCount++
        }
    }

    /**
     * Remembers the state before a link-loss cut (the links that left are in [goneIds]). While an earlier loss is
     * still pending, its links are added and the state from before it is kept.
     */
    private fun rememberAway(nowMs: Long) {
        if (awayCount == 0) {
            awaySinceMs = nowMs
            // A link that stalls shows as congestion first (its ACKs overdue) and leaves a moment later: the level
            // to return to is where that episode began.
            val recent = episodeStartMs != Long.MIN_VALUE && nowMs - episodeStartMs < EPISODE_GAP_MS
            awayTargetBps = if (recent) max(targetBps, episodeLimitBps) else targetBps
            awayLimitBps = knownLimitBps
            awayEpisodeStartMs = episodeStartMs
            awayEpisodeLimitBps = episodeLimitBps
            awayLastDecreaseMs = lastDecreaseMs
        }
        for (k in 0 until goneCount) if (awayCount < MAX_TRACKED_LINKS) awayIds[awayCount++] = goneIds[k]
    }

    /** Every link of the pending link-loss cut is connected again. */
    private fun allBack(stats: SenderStats): Boolean {
        for (k in 0 until awayCount) {
            var back = false
            for (i in stats.links.indices) {
                val l = stats.links[i]
                if (l.id == awayIds[k] && usable(l)) { back = true; break }
            }
            if (!back) return false
        }
        return true
    }

    /** A usable link that wasn't among the usable ones at the last tick (none counts before there were any). */
    private fun linkJoined(stats: SenderStats): Boolean {
        if (shareCount == 0) return false
        for (i in stats.links.indices) {
            val l = stats.links[i]
            if (!usable(l)) continue
            var known = false
            for (k in 0 until shareCount) if (shareIds[k] == l.id) { known = true; break }
            if (!known) return true
        }
        return false
    }

    /**
     * The summed share (as of the last tick) of links that were connected then and aren't now; their ids go to
     * [goneIds].
     */
    private fun lostShare(stats: SenderStats): Double {
        var lost = 0.0
        goneCount = 0
        for (k in 0 until shareCount) {
            var still = false
            for (i in stats.links.indices) {
                val l = stats.links[i]
                if (l.id == shareIds[k] && usable(l)) { still = true; break }
            }
            if (!still) {
                lost += shares[k]
                goneIds[goneCount++] = shareIds[k]
            }
        }
        return lost
    }

    private fun trackLoss(nowMs: Long, stats: SenderStats, dtMs: Long, unrecoveredLossPerSec: Double) {
        var packets = 0L
        var total = 0L
        for (i in stats.links.indices) {
            packets += stats.links[i].packetsSent
            if (usable(stats.links[i])) total += stats.links[i].txBitsPerSec
        }
        // Counters restart with a new session (or a link leaving takes its counts along): a drop is a restart, not
        // negative traffic.
        val dPackets = if (lastPackets < 0 || packets < lastPackets) 0L else packets - lastPackets
        lastPackets = packets
        // NAKs only count from the links that carry the stream: a helper far slower than the rest has its packets
        // NAKed as reordering, which says nothing about whether the bond can take more.
        var dNaks = 0L
        var dLost = 0L
        var dMain = 0L
        var overflow = 0L
        var spillingLinks = 0
        for (i in stats.links.indices) {
            val l = stats.links[i]
            var k = 0
            while (k < MAX_TRACKED_LINKS && counterIds[k] != l.id) k++
            if (k == MAX_TRACKED_LINKS) {
                k = counterNext
                counterNext = (counterNext + 1) % MAX_TRACKED_LINKS
                counterIds[k] = l.id
                counterNaks[k] = l.naks
                counterPackets[k] = l.packetsSent
                counterOverflow[k] = l.overCapSent
                counterLost[k] = l.lostPackets
                continue
            }
            val n = l.naks - counterNaks[k]
            val p = l.packetsSent - counterPackets[k]
            val extra = l.overCapSent - counterOverflow[k]
            counterOverflow[k] = l.overCapSent
            val lo = l.lostPackets - counterLost[k]
            counterNaks[k] = l.naks
            counterPackets[k] = l.packetsSent
            counterLost[k] = l.lostPackets
            if (n < 0 || p < 0 || lo < 0) continue
            if (usable(l) && (total <= 0 || l.txBitsPerSec >= total * SATURATION_MIN_SHARE)) {
                dNaks += n
                dLost += lo
                dMain += p
                if (extra in 1..p) {
                    overflow += extra
                    if (l.deliveredBps > 0) spillingLinks++
                }
            }
        }
        // A keyframe briefly fills every path. Require continuing spillover on consecutive active ticks.
        val spill = spillingLinks >= 2 && overflow * 2 >= dMain
        val uneven = spillingLinks == 1 && overflow * 3 >= dMain && deeplyQueued(stats)
        overflowTicks = if (dtMs in 1..DELIVERY_WINDOW_MS && dMain >= 10 && (spill || uneven)) {
            min(2, overflowTicks + 1)
        } else 0
        nakDeltas[lossIdx] = dNaks
        lostDeltas[lossIdx] = dLost
        packetDeltas[lossIdx] = dMain
        lossIdx = (lossIdx + 1) % LOSS_TICKS
        val sentRecently = packetDeltas.sum()
        nakRate = if (sentRecently >= NAK_MIN_PACKETS) nakDeltas.sum().toDouble() / sentRecently else 0.0
        lossRate = if (sentRecently >= NAK_MIN_PACKETS) lostDeltas.sum().toDouble() / sentRecently else 0.0

        if (bucketStartMs == Long.MIN_VALUE) bucketStartMs = nowMs
        bucketLost += max(0.0, unrecoveredLossPerSec) * dtMs / 1000.0
        bucketPackets += dPackets
        if (nowMs - bucketStartMs >= LOSS_BUCKET_MS) {
            val bad = bucketLost >= LOSS_MIN_PACKETS && bucketPackets > 0 && bucketLost / bucketPackets >= LOSS_MIN_SHARE
            lossHistory = ((lossHistory shl 1) or (if (bad) 1 else 0)) and LOSS_WINDOW_MASK
            bucketStartMs = nowMs
            bucketLost = 0.0
            bucketPackets = 0
        }
    }

    companion object {
        /**
         * Cold start: no delay or capacity measurements yet, so start with margin. The startup probe gets good links
         * to full quality in seconds. (In testing, starting at 3 Mbps on a 5.5 Mbps capped bond, which tips at
         * ~3.3, occasionally lost a couple of packets in the first second.)
         */
        const val DEFAULT_START_BPS = 2_500_000
        const val DECREASE_FACTOR = 0.75
        const val DECREASE_INTERVAL_MS = 1_000L
        /** A queue past a third of the SRT latency is close to packets arriving too late: halve at once. */
        const val EMERGENCY_FACTOR = 0.5
        /** Within an episode, how often a cut may follow while the bond delivers less than is asked of it. */
        const val DESCENT_INTERVAL_MS = 500L
        /** LinkState's delivery window: a delivery figure needs this long to describe the congested state. */
        const val DELIVERY_WINDOW_MS = 500L
        /** Delivered (in media terms) below this share of what's asked = the bond is falling behind. */
        const val SHORTFALL_SHARE = 0.9
        /** A delivery-anchored cut lands this far under what the links delivered, so the queue drains. */
        const val ANCHOR_MARGIN = 0.85
        /** Overhead used to turn delivered link bytes into media, clamped so a storm's spike doesn't distort it. */
        const val OVERHEAD_CLAMP_MIN = 1.1
        const val OVERHEAD_CLAMP_MAX = 1.3
        const val HOLD_AFTER_DECREASE_MS = 2_000L
        /** Link bytes / media bytes above this = resend storm. */
        const val STORM_OVERHEAD = 1.6
        /** Cuts closer together than this belong to the same congestion episode. */
        const val EPISODE_GAP_MS = 5_000L
        const val NEAR_LIMIT = 0.85
        const val RAMP_FAST_PER_S = 0.08
        const val RAMP_PROBE_PER_S = 0.01
        /** Probing before the first congestion: ~3 -> 6 Mbps in ~15 s on links with headroom. */
        const val RAMP_STARTUP_PER_S = 0.05
        /**
         * Before the first congestion, on clean links (overhead under [CLEAN_OVERHEAD], queue under a quarter of the
         * ramp threshold). A measured start ([seed]) needs about this to get from 75% to past the measured capacity
         * within 5 s.
         */
        const val RAMP_STARTUP_CLEAN_PER_S = 0.10
        const val CLEAN_OVERHEAD = 1.3
        /** Overhead past this, with congestion below what the links have shown they carry, marks a storm's cliff. */
        const val STORMY_OVERHEAD = 1.2
        /** Ramp only while the links carry at least this share of the target. */
        const val APP_LIMITED_SHARE = 0.5
        const val SETTLE_MS = 30_000L
        /** Capacity episodes this close together, at levels within [REPEAT_LEVEL_SPREAD] of each other, are the same limit. */
        const val REPEAT_WINDOW_MS = 120_000L
        const val REPEAT_LEVEL_SPREAD = 0.15
        /** Probing this far past where the last episode began, without trouble, means that cliff has moved. */
        const val REPROBE_ABOVE_LIMIT = 1.1
        /** Before any congestion, the "known limit" sits this far above the start bitrate. */
        const val START_LIMIT_FACTOR = 1.2
        const val MIN_STEP_BPS_PER_S = 50_000.0
        /** A measured start ([seed]) begins at this share of the measured capacity. */
        const val SEED_START_SHARE = 0.75
        /** A link silent this long (or 3x its base RTT, if longer) has heard nothing at all. */
        const val SILENT_MIN_MS = 1_000L
        /** All links quiet this long (or 2x their base RTT) defers a congestion cut: it may be the start of a silence. */
        const val QUIET_MIN_MS = 300L
        /** After a silence ends, its leftover backlog is given this long to drain before it can count as congestion. */
        const val SILENCE_GRACE_MS = 3_000L
        /** A gap with no connected links longer than this, or an SRT restart, resumes at [RESUME_SHARE] of the limit. */
        const val RESUME_AFTER_NO_LINKS_MS = 2_000L
        const val RESUME_SHARE = 0.6
        /** Links that left carrying more than this share of the traffic cut the target by that share at once. */
        const val LINK_LOSS_MIN_SHARE = 0.2
        /**
         * The share taken off is capped: shares follow the scheduler, not capacity, so a survivor that carried little
         * may well carry much more. The ramp and the queue take it from there.
         */
        const val LINK_LOSS_MAX_SHARE = 0.7
        const val LINK_LOSS_MARGIN = 0.9
        /** Links carrying less than this share of the stream don't count toward the congestion signal. */
        const val SATURATION_MIN_SHARE = 0.05
        /** A link back within this long of a link-loss cut, with no congestion since, undoes the cut. */
        const val LINK_RETURN_MS = 10_000L
        private const val MAX_TRACKED_LINKS = 16
        private const val DELIVERED_TICKS = 4
        /** Loss on the links carrying the stream above this stops the ramp; it never cuts by itself. */
        const val LOSS_HOLD_RATE = 0.03
        private const val NAK_MIN_PACKETS = 50L
        private const val LOSS_TICKS = 8
        private const val LOSS_BUCKET_MS = 1_000L
        /** Unrecovered loss counts in a second with at least this many lost packets and this share of those sent. */
        const val LOSS_MIN_PACKETS = 3.0
        const val LOSS_MIN_SHARE = 0.005
        /** Bad seconds out of the last three that make a cut (the server's own Weak rule). */
        const val LOSS_BAD_SECONDS = 2
        private const val LOSS_WINDOW_MASK = 0b111
    }
}
