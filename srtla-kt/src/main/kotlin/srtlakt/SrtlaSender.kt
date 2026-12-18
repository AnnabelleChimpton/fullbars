// SPDX-License-Identifier: Apache-2.0
package srtlakt

import srtlakt.protocol.Srt
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.ClosedSelectorException
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * UDP front-end for [SrtlaCore].
 *
 * The local SRT caller (e.g. libsrt) sends to [localPort]; every uplink is a [DatagramChannel] connected to the
 * receiver. On Android, supply a [channelFactory] that binds the channel to a specific `android.net.Network`
 * (`network.bindSocket(channel.socket())`) so each link really leaves through its own interface.
 *
 * One background thread owns the core; public methods are thread-safe.
 *
 * [clock]: milliseconds, never negative (the core keeps flag bits above the send times it logs). The default counts
 * from when this class was first loaded.
 * [log]: one-off diagnostics (socket buffer sizes the OS granted, sockets replaced); never called per packet.
 * [onThreadStart]: runs first on the sender thread, e.g. to raise its scheduling priority on Android.
 * [linkSendBufferBytes] / [clientReceiveBufferBytes]: socket buffers to ask for (0 = leave the OS default). The OS may
 * grant less (Android clamps to wmem_max / rmem_max); what it granted is in the stats and logged once.
 */
class SrtlaSender(
    listenAddress: InetSocketAddress = InetSocketAddress("127.0.0.1", 0),
    private val config: SrtlaConfig = SrtlaConfig(),
    private val tickIntervalMs: Long = 50,
    private val clock: () -> Long = { (System.nanoTime() - CLOCK_ORIGIN_NS) / 1_000_000 + 1 },
    private val onEvent: (SrtlaEvent) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val onThreadStart: () -> Unit = {},
    private val linkSendBufferBytes: Int = DEFAULT_LINK_SEND_BUFFER,
    clientReceiveBufferBytes: Int = DEFAULT_CLIENT_RECEIVE_BUFFER,
) : AutoCloseable {

    private val selector = Selector.open()
    private val clientChannel = DatagramChannel.open().apply {
        configureBlocking(false)
        // A keyframe arrives from the caller as one burst of hundreds of datagrams; while a link is busy the default
        // localhost buffer (~200 KB) overflowed and dropped them silently, leaving gaps SRT had to repair end to end.
        if (clientReceiveBufferBytes > 0) runCatching { setOption(StandardSocketOptions.SO_RCVBUF, clientReceiveBufferBytes) }
        bind(listenAddress)
    }
    /** The localhost receive buffer the OS actually granted. */
    val clientReceiveBufferGranted: Int = runCatching { clientChannel.getOption(StandardSocketOptions.SO_RCVBUF) }.getOrDefault(0)
    private val core = SrtlaCore(config, onEvent = ::emit)

    /**
     * The caller's listener and logger run on the sender's one thread, where an exception would end every link at
     * once (and, uncaught, the app): whatever they throw stays with them.
     */
    private fun emit(e: SrtlaEvent) {
        try { onEvent(e) } catch (x: RuntimeException) { say("srtla: the event listener failed on $e: $x") }
    }

    private fun say(line: String) {
        try { log(line) } catch (_: RuntimeException) {}
    }

    /**
     * A link's socket and what's needed to open it again (same id, new socket: see [relink]). [channel] is null while
     * no socket could be opened for it yet; the sender keeps trying.
     */
    private class LinkIo(val label: String, val remote: InetSocketAddress, val factory: () -> DatagramChannel, var channel: DatagramChannel?)
    private val linkIo = HashMap<Int, LinkIo>()
    private val commands = ConcurrentLinkedQueue<() -> Unit>()
    private val nextLinkId = AtomicInteger(0)
    private val started = CountDownLatch(1)
    @Volatile private var running = false
    @Volatile private var threadStarted = false
    private val cleaned = AtomicBoolean(false)
    @Volatile private var clientAddress: SocketAddress? = null
    /** When [clientAddress] last sent (the loop's clock). Loop thread only. */
    private var clientLastMs = 0L
    @Volatile var stats: SenderStats = SenderStats.EMPTY
        private set
    /** Sends that failed with an error, all links together (also in [SenderStats.sendErrors]). */
    @Volatile var sendErrors: Long = 0
        private set
    @Volatile private var clientSendDrops: Long = 0

    private val thread = Thread(::loop, "srtla-sender").apply { isDaemon = true }
    private val rx = ByteBuffer.allocate(MAX_DATAGRAM)
    private val rxArray = rx.array()
    /** Reused view of [rxArray] for sending what was just received (every data packet): no allocation per packet. */
    private val rxView = ByteBuffer.wrap(rxArray)

    val localPort: Int get() = (clientChannel.localAddress as InetSocketAddress).port

    init {
        say("srtla: localhost receive buffer ${clientReceiveBufferGranted / 1024} KB (asked ${clientReceiveBufferBytes / 1024} KB)")
    }

    fun start(): SrtlaSender {
        running = true
        clientChannel.register(selector, SelectionKey.OP_READ, CLIENT)
        threadStarted = true
        thread.start()
        started.await()
        return this
    }

    /**
     * Adds an uplink and returns its id. The channel is created (and bound) by [channelFactory], which may be called
     * again later to replace the socket (see [relink]). [priority] and [hint]: see [LinkPriority] and [LinkHint].
     *
     * A link whose socket can't be opened yet (its network is still settling) is kept, reported once as down, and
     * opened as soon as the factory can: it used to be dropped for good, with nothing to retry.
     */
    fun addLink(
        label: String,
        remote: InetSocketAddress,
        priority: LinkPriority = LinkPriority.PRIMARY,
        hint: LinkHint = LinkHint.UNKNOWN,
        channelFactory: () -> DatagramChannel = { DatagramChannel.open() },
    ): Int {
        val id = nextLinkId.getAndIncrement()
        post {
            linkIo[id] = LinkIo(label, remote, channelFactory, null)
            core.addLink(id, label, priority, hint)
            val failure = replaceChannel(id, "first socket")
            if (failure != null) {
                emit(SrtlaEvent.LinkDown(id, label, "could not open: ${failure.message}"))
                repair.openFailed(id, clock())
            }
        }
        return id
    }

    fun removeLink(id: Int) = post {
        core.removeLink(id)
        linkIo.remove(id)?.let { runCatching { it.channel?.close() } }
        repair.forget(id)
    }

    fun setLinkPriority(id: Int, priority: LinkPriority) = post { core.setPriority(id, priority) }
    fun setLinkHint(id: Int, hint: LinkHint) = post { core.setHint(id, hint) }
    /** Shrinks link [id]'s in-flight cap to [scale] of what it has earned (1.0 = normal). */
    fun setLinkCapScale(id: Int, scale: Double) = post { core.setCapScale(id, scale) }

    /**
     * Replaces link [id]'s socket with a fresh one from its factory and registers it again, keeping the id (UI labels
     * and helper mappings stay). For when the network's address changed: a connected socket keeps its old source
     * address, so no amount of REG2 retries on it would help.
     */
    fun relink(id: Int) = post {
        if (linkIo[id] == null) return@post
        if (replaceChannel(id, "address changed") == null) core.relink(id) else repair.openFailed(id, clock())
    }

    /**
     * Stops the thread and closes every socket. The thread closes them itself as it ends, since the links are its
     * own; a sender that was never started has no thread, so they're closed here.
     */
    override fun close() {
        running = false
        if (!threadStarted) { cleanup(); return }
        runCatching { selector.wakeup() }
        thread.join(2_000)
        if (thread.isAlive) {
            // Busy in a callback: it can't be waited for, but it must not wake to a selector that still works. Closing
            // the selector and the local port is safe from here; the links stay the thread's to close when it ends.
            say("srtla: the sender thread is still busy; closing under it")
            runCatching { clientChannel.close() }
            runCatching { selector.close() }
        }
    }

    /** Loop thread, or [close] when there never was one. */
    private fun cleanup() {
        if (!cleaned.compareAndSet(false, true)) return
        linkIo.values.forEach { runCatching { it.channel?.close() } }
        runCatching { clientChannel.close() }
        runCatching { selector.close() }
    }

    private fun post(cmd: () -> Unit) {
        commands.add(cmd)
        selector.wakeup()
    }

    private fun open(id: Int, label: String, remote: InetSocketAddress, factory: () -> DatagramChannel): DatagramChannel {
        val ch = factory()
        try {
            ch.configureBlocking(false)
            if (ch.localAddress == null) ch.bind(null)
            // Room for a keyframe burst. Kept moderate: anything queued here is delay the link's in-flight cap counts
            // but can't take back. A factory-made channel that refuses the option still works with the default.
            if (linkSendBufferBytes > 0) runCatching { ch.setOption(StandardSocketOptions.SO_SNDBUF, linkSendBufferBytes) }
            ch.connect(remote)
            ch.register(selector, SelectionKey.OP_READ, id)
        } catch (e: IOException) {
            runCatching { ch.close() }
            throw e
        }
        say("srtla: link $label send buffer ${sendBufferOf(ch) / 1024} KB (asked ${linkSendBufferBytes / 1024} KB)")
        return ch
    }

    private fun sendBufferOf(ch: DatagramChannel): Int = runCatching { ch.getOption(StandardSocketOptions.SO_SNDBUF) }.getOrDefault(0)

    /**
     * Opens a new socket for link [id] before closing the old one, so a failed open leaves the link as it was. Null
     * when it worked, or why it didn't (the caller decides whether to try again: see [LinkRepair]).
     */
    private fun replaceChannel(id: Int, why: String): Exception? {
        val io = linkIo[id] ?: return IOException("no such link")
        val fresh = try {
            open(id, io.label, io.remote, io.factory)
        } catch (e: Exception) { // the factory is the caller's: on Android, binding to a network that just went
            return e
        }
        runCatching { io.channel?.close() }
        io.channel = fresh
        repair.opened(id)
        core.setSendBufferBytes(id, sendBufferOf(fresh))
        say("srtla: link ${io.label}: new socket ($why)")
        return null
    }

    /** Links owed a new socket whose time to try again has come. Loop thread. */
    private fun reopenDue(now: Long) {
        repair.due(now, dueLinks)
        for (i in 0 until dueLinks.size) {
            val id = dueLinks[i]
            val io = linkIo[id]
            if (io == null) { repair.forget(id); continue }
            val failure = replaceChannel(id, "trying again")
            if (failure == null) {
                core.relink(id)
            } else {
                val tries = repair.openFailed(id, now)
                if (tries <= 3 || tries % 20 == 0) say("srtla: link ${io.label}: still no socket after $tries tries: $failure")
            }
        }
        dueLinks.clear()
    }

    private val repair = LinkRepair(config.sendErrorsToFail)
    private val dueLinks = ArrayList<Int>()
    private val failedLinks = ArrayList<Pair<Int, String>>()

    private fun view(buf: ByteArray, off: Int, len: Int): ByteBuffer {
        if (buf !== rxArray) return ByteBuffer.wrap(buf, off, len) // the core's own control packets: rare
        rxView.clear()
        rxView.position(off)
        rxView.limit(off + len)
        return rxView
    }

    private val output = object : SrtlaOutput {
        override fun toLink(linkId: Int, buf: ByteArray, off: Int, len: Int): Boolean {
            val ch = linkIo[linkId]?.channel ?: return false // no socket yet
            return try {
                // 0 means the socket's send buffer is full: not a failure of the network, so it doesn't count
                // towards declaring the link dead. The core tries another link.
                val sent = ch.write(view(buf, off, len)) > 0
                if (sent) repair.sendWorked(linkId)
                sent
            } catch (e: IOException) {
                sendErrors++
                // The OS says this network is gone: fail fast instead of waiting for the proof-of-delivery timeout,
                // and open a new socket (a socket pinned to a stale source address never recovers by itself).
                // Deferred to the end of the loop iteration; we're inside a core callback here.
                val now = clock()
                if (repair.sendFailed(linkId, now)) {
                    failedLinks += linkId to "network error: ${e.message}"
                    say("srtla: link ${linkIo[linkId]?.label} send failure confirmed in ${repair.failureSpanMs(linkId, now)} ms")
                }
                false
            }
        }

        override fun toClient(buf: ByteArray, off: Int, len: Int) {
            val addr = clientAddress ?: return
            try {
                if (clientChannel.send(view(buf, off, len), addr) == 0) clientSendDrops++
            } catch (_: IOException) {
                sendErrors++
            }
        }
    }

    private fun loop() {
        runCatching(onThreadStart)
        started.countDown()
        try {
            var faults = 0
            while (running) {
                try {
                    selector.select(tickIntervalMs)
                } catch (e: IOException) {
                    stopped("can't wait on its sockets: $e")
                    break
                } catch (e: ClosedSelectorException) {
                    stopped("its selector was closed")
                    break
                }
                // One bad packet or one failing command costs that packet or command, not the thread: every link of
                // the stream runs on it.
                try {
                    pass()
                } catch (e: RuntimeException) {
                    if (++faults <= 5 || faults % 1000 == 0) say("srtla: carried on after $e (fault $faults)")
                }
            }
        } finally {
            cleanup()
        }
    }

    /** The loop ended without [close] being called: nothing is bonded any more, and the caller should know. */
    private fun stopped(why: String) {
        if (!running) return // closing
        running = false
        say("srtla: sender stopped: $why")
        emit(SrtlaEvent.SenderStopped(why))
    }

    private var lastTick = Long.MIN_VALUE

    /** One turn of the loop: commands, what the sockets have, repairs, and the tick when it's due. */
    private fun pass() {
        while (true) {
            val cmd = commands.poll() ?: break
            try { cmd() } catch (e: RuntimeException) { say("srtla: a command failed: $e") }
        }

        val keys = selector.selectedKeys().iterator()
        while (keys.hasNext()) {
            val key = keys.next()
            keys.remove()
            if (!key.isValid || !key.isReadable) continue
            val ch = key.channel() as DatagramChannel
            val att = key.attachment()
            if (att == CLIENT) drainClient(ch) else drainLink(ch, att as Int)
        }

        val now = clock()
        if (failedLinks.isNotEmpty()) {
            failedLinks.forEach { (id, why) ->
                core.onLinkFailed(id, now, why)
                val failure = replaceChannel(id, "send errors")
                if (failure != null) {
                    say("srtla: link ${linkIo[id]?.label}: couldn't open a new socket (send errors): $failure")
                    repair.openFailed(id, now)
                }
            }
            failedLinks.clear()
        }
        if (repair.waiting) reopenDue(now)
        if (lastTick == Long.MIN_VALUE || now - lastTick >= tickIntervalMs) {
            core.tick(now, output)
            stats = core.stats(now).copy(
                sendErrors = sendErrors,
                clientSendDrops = clientSendDrops,
                clientReceiveBufferBytes = clientReceiveBufferGranted,
            )
            lastTick = now
        }
    }

    /**
     * Everything the local caller has queued, until the socket is empty: a full localhost buffer drops the caller's
     * packets silently. Bounded only so a runaway sender can't stall housekeeping forever.
     */
    private fun drainClient(ch: DatagramChannel) {
        // The clock is a () -> Long, so each read boxes a Long: read it once per batch, not once per packet. A batch
        // of datagrams takes well under a millisecond to hand out.
        var now = 0L
        repeat(CLIENT_DRAIN_MAX) { i ->
            if (i % CLOCK_EVERY_PACKETS == 0) now = clock()
            rx.clear()
            val from = try {
                ch.receive(rx)
            } catch (_: IOException) {
                null
            } ?: return
            if (from == clientAddress) {
                clientLastMs = now
            } else if (ClientLock.takesOver(clientAddress != null, now - clientLastMs, Srt.isHandshakeInduction(rxArray, rx.position()))) {
                clientAddress = from
                clientLastMs = now
            } else {
                return@repeat // not our caller: dropped, and the receiver's replies stay where they were going
            }
            core.onClientPacket(rxArray, rx.position(), now, output)
        }
    }

    /** A link's socket is connected, so read() (no sender address to allocate). Bounded so one link can't starve the others. */
    private fun drainLink(ch: DatagramChannel, id: Int) {
        var now = 0L
        repeat(LINK_DRAIN_MAX) { i ->
            if (i % CLOCK_EVERY_PACKETS == 0) now = clock()
            rx.clear()
            val n = try {
                ch.read(rx)
            } catch (_: IOException) {
                0
            }
            if (n <= 0) return
            core.onLinkPacket(id, rxArray, n, now, output)
        }
    }

    companion object {
        private const val CLIENT = "client"
        private const val MAX_DATAGRAM = 2048
        private const val CLIENT_DRAIN_MAX = 4096
        private const val LINK_DRAIN_MAX = 64
        private const val CLOCK_EVERY_PACKETS = 32
        private val CLOCK_ORIGIN_NS = System.nanoTime()
        /** About a second of a 6-8 Mbps stream: a keyframe burst fits, a weak link can't hide seconds of queue. */
        const val DEFAULT_LINK_SEND_BUFFER = 1 shl 20
        const val DEFAULT_CLIENT_RECEIVE_BUFFER = 4 shl 20
    }
}

/**
 * Who the sender's local port listens to. The port is on localhost, where any app on the phone can send: the first
 * sender is the SRT caller, and another address takes its place only by opening a new SRT connection (its first
 * handshake packet) after the caller has gone quiet, which is what a caller reconnecting from a new socket looks like.
 * A caller that is still streaming is never quiet this long, so nothing else can take its replies or add to its stream.
 */
internal object ClientLock {
    const val QUIET_MS = 200L

    fun takesOver(hasCaller: Boolean, callerQuietMs: Long, isHandshakeInduction: Boolean): Boolean =
        !hasCaller || (isHandshakeInduction && callerQuietMs >= QUIET_MS)
}

/**
 * Which links are owed a new socket, and when to try. Sends that keep failing mean the socket's network is gone:
 * after [errorsToFail] in a row the link is failed and its socket replaced. A replacement that can't be opened (the
 * network isn't usable yet) is tried again after [firstMs], then twice as long each time up to [maxMs], until it
 * opens, the old socket sends again, or the link is removed. Before, one failed replacement was the only one, and the
 * link kept its dead socket. Not thread-safe: the sender's thread only. No clock of its own.
 */
internal class LinkRepair(private val errorsToFail: Int, private val firstMs: Long = 500, private val maxMs: Long = 5_000) {
    private class Wait(var atMs: Long, var tries: Int)
    private class Streak(val startMs: Long, var count: Int = 0)
    private val errors = HashMap<Int, Streak>()
    private val waits = HashMap<Int, Wait>()

    /** Any link is waiting for a socket. */
    val waiting: Boolean get() = waits.isNotEmpty()

    /** A send on [id] failed. True when that makes [errorsToFail] in a row: fail the link and replace its socket now. */
    fun sendFailed(id: Int, nowMs: Long): Boolean {
        val streak = errors.getOrPut(id) { Streak(nowMs) }
        return ++streak.count == errorsToFail
    }

    fun failureSpanMs(id: Int, nowMs: Long): Long = nowMs - errors.getValue(id).startMs

    /** A send on [id] went out: its socket works, so it needs no other. Called per packet: no allocation. */
    fun sendWorked(id: Int) {
        if (errors.isNotEmpty()) errors.remove(id)
        if (waits.isNotEmpty()) waits.remove(id)
    }

    /** No socket could be opened for [id] at [nowMs]. Returns how many tries that makes in a row. */
    fun openFailed(id: Int, nowMs: Long): Int {
        val w = waits.getOrPut(id) { Wait(0, 0) }
        w.tries++
        w.atMs = nowMs + delayMs(w.tries)
        return w.tries
    }

    /** [id] has a new socket. */
    fun opened(id: Int) = forget(id)

    fun forget(id: Int) {
        errors.remove(id)
        waits.remove(id)
    }

    /** Adds to [into] the links whose next try is due at [nowMs]. */
    fun due(nowMs: Long, into: MutableList<Int>) {
        for ((id, w) in waits) if (nowMs >= w.atMs) into += id
    }

    fun delayMs(tries: Int): Long = (firstMs shl (tries - 1).coerceIn(0, 20)).coerceAtMost(maxMs)
}
