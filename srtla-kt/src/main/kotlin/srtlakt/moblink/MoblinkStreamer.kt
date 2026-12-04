// SPDX-License-Identifier: Apache-2.0
package srtlakt.moblink

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The streaming phone's side of Moblink ([Moblink]): accepts helper phones, checks their password, and asks each for a
 * tunnel to the BRB server. Every tunnel becomes one more bonding link (`helperIp:tunnelPort`), reported through
 * [onTunnel] / [onTunnelGone]. Advertising over mDNS is the platform's job (Android: NsdManager).
 *
 * The port is open to everyone on the local network, which may be a café's Wi-Fi, so what a stranger can cost before
 * giving the password is bounded: [maxUnidentified] connections at once ([maxUnidentifiedPerAddress] from one address),
 * each with [handshakeTimeoutMs] in all to identify and only small messages until it has.
 *
 * The callbacks run on this class's own threads, often while the stream is ending; an exception from one is logged and
 * swallowed here, since on Android an uncaught exception on any thread ends the whole app (and the stream with it).
 */
class MoblinkStreamer(
    private val password: String,
    private val listenPort: Int = Moblink.DEFAULT_PORT,
    private val onTunnel: (Helper, InetSocketAddress) -> Unit,
    private val onTunnelGone: (Helper) -> Unit,
    private val onStatus: (Helper) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val statusIntervalMs: Long = 5_000,
    /**
     * A helper that couldn't open a tunnel (no mobile data yet, say) is asked again after this long, then twice as
     * long each time up to [tunnelRetryMaxMs], for as long as it stays. A tunnel that opens starts the wait over.
     */
    private val tunnelRetryMs: Long = 1_000,
    private val tunnelRetryMaxMs: Long = 10_000,
    /** Connections that haven't given the password yet: this many at once, the rest are closed as they arrive. */
    private val maxUnidentified: Int = 12,
    private val maxUnidentifiedPerAddress: Int = 3,
    /** How long a connection has, in all, to give the password. */
    private val handshakeTimeoutMs: Int = HANDSHAKE_TIMEOUT_MS,
) {
    /** A connected helper. [localAddress]: this phone's end of its connection (which network it's on). */
    class Helper(val id: String, val name: String, val localAddress: java.net.InetAddress) {
        @Volatile var batteryPercentage: Int? = null
            internal set
        @Volatile var thermal: Moblink.Thermal? = null
            internal set
        @Volatile var tunnel: InetSocketAddress? = null
            internal set
        override fun toString() = "$name ($id)"
    }

    private inner class Session(val ws: WebSocket) {
        val challenge = Moblink.randomString()
        val salt = Moblink.randomString()
        var helper: Helper? = null
        val nextId = AtomicInteger(1)
        val pending = ConcurrentHashMap<Int, Moblink.RequestData>()
        /** Tunnel requests that failed in a row (sets the retry wait). */
        @Volatile var tunnelFailures = 0
        fun request(d: Moblink.RequestData) {
            val id = nextId.getAndIncrement()
            pending[id] = d
            ws.send(Moblink.encode(Moblink.Request(id, d)))
        }
    }

    private val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(listenPort)) }
    val port: Int get() = server.localPort
    private val sessions = ConcurrentHashMap<String, Session>() // by helper id, identified only
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "moblink-timer").apply { isDaemon = true } }
    @Volatile private var running = true
    @Volatile private var destination: Moblink.StartTunnel? = null

    val helpers: List<Helper> get() = sessions.values.mapNotNull { it.helper }

    init {
        Thread(::acceptLoop, "moblink-accept").apply { isDaemon = true; start() }
        timer.scheduleWithFixedDelay(::keepalive, Moblink.PING_INTERVAL_MS, Moblink.PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
        timer.scheduleWithFixedDelay(::askStatus, statusIntervalMs, statusIntervalMs, TimeUnit.MILLISECONDS)
    }

    /** Where helpers should send (the BRB server). Asks every connected helper for a fresh tunnel. */
    fun setDestination(address: String, port: Int) {
        val d = Moblink.StartTunnel(address, port)
        destination = d
        sessions.values.forEach { s -> runCatching { s.request(d) } }
    }

    fun stop() {
        running = false
        runCatching { server.close() }
        timer.shutdownNow()
        sessions.values.forEach { it.ws.close() }
    }

    /** Connections that haven't identified yet, by where they come from. Guarded by itself. */
    private val unidentified = HashMap<InetAddress, Int>()

    /** Counts a new connection from [from] as unidentified, unless there are already too many. */
    private fun admit(from: InetAddress): Boolean = synchronized(unidentified) {
        val mine = unidentified[from] ?: 0
        if (mine >= maxUnidentifiedPerAddress || unidentified.values.sum() >= maxUnidentified) return false
        unidentified[from] = mine + 1
        true
    }

    private fun release(from: InetAddress) = synchronized(unidentified) {
        val mine = (unidentified[from] ?: 0) - 1
        if (mine > 0) unidentified[from] = mine else unidentified.remove(from)
    }

    private fun acceptLoop() {
        while (running) {
            val socket = try { server.accept() } catch (_: IOException) { break }
            val from = socket.inetAddress
            if (from == null || !admit(from)) {
                stranger("moblink: too many connections waiting to identify; closed one from $from")
                runCatching { socket.close() }
                continue
            }
            try {
                Thread({ serve(socket, from) }, "moblink-helper").apply { isDaemon = true; start() }
            } catch (e: Throwable) { // no thread to be had: this connection goes, the stream doesn't
                release(from)
                runCatching { socket.close() }
                stranger("moblink: couldn't serve $from: $e")
            }
        }
    }

    private fun serve(socket: Socket, from: InetAddress) {
        val identified = AtomicBoolean(false)
        // A read timeout starts over with every byte, so a peer could trickle bytes for ever: this ends the wait.
        val deadline = try {
            timer.schedule({ if (!identified.get()) runCatching { socket.close() } }, handshakeTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) { // stopping
            runCatching { socket.close() }
            release(from)
            return
        }
        try {
            val ws = try {
                socket.tcpNoDelay = true
                socket.soTimeout = handshakeTimeoutMs // until it identifies; then pongs arrive every 10 s
                WebSocket.accept(socket)
            } catch (e: IOException) {
                stranger("moblink: handshake from $from failed: $e")
                return
            }
            ws.maxMessage = UNIDENTIFIED_MAX_MESSAGE
            val s = Session(ws)
            try {
                ws.send(Moblink.encode(Moblink.Hello(Moblink.API_VERSION, s.challenge, s.salt)))
                while (running) {
                    val text = ws.receive() ?: break
                    when (val m = Moblink.decodeToStreamer(text)) {
                        is Moblink.Identify -> {
                            identify(s, m) ?: break
                            if (identified.compareAndSet(false, true)) {
                                deadline.cancel(false)
                                release(from)
                                ws.maxMessage = WebSocket.MAX_MESSAGE
                            }
                        }
                        is Moblink.Response -> {
                            val helper = s.helper ?: break // a response before identifying: drop, as Moblin does
                            response(s, helper, m)
                        }
                        null -> if (s.helper != null) log("moblink: ignoring $text") else stranger("moblink: ignoring a message from $from")
                    }
                }
            } catch (e: IOException) {
                if (s.helper != null) log("moblink: ${s.helper}: $e") else stranger("moblink: $from: $e")
            } catch (e: RuntimeException) {
                // Whatever a peer sends, this thread ends quietly: uncaught, it would end the app and the stream.
                stranger("moblink: ${s.helper ?: from}: $e")
            } finally {
                ws.close()
                val h = s.helper
                if (h != null && sessions.remove(h.id, s)) {
                    log("moblink: $h left")
                    if (h.tunnel != null) tunnelGone(h)
                }
            }
        } finally {
            deadline.cancel(false)
            if (!identified.get()) release(from)
        }
    }

    private var strangerLines = 0
    private var strangerWindowNanos = System.nanoTime()

    /** A log line about a peer that hasn't identified: a few a minute, so a stranger can't fill the log. */
    @Synchronized private fun stranger(line: String) {
        val now = System.nanoTime()
        if (now - strangerWindowNanos > 60_000_000_000L) { strangerWindowNanos = now; strangerLines = 0 }
        when (++strangerLines) {
            in 1..STRANGER_LINES_PER_MINUTE -> log(line)
            STRANGER_LINES_PER_MINUTE + 1 -> log("moblink: more like that; quiet for a minute")
        }
    }

    /** Null to drop the connection. */
    private fun identify(s: Session, m: Moblink.Identify): Unit? {
        if (s.helper != null) {
            s.ws.send(Moblink.encode(Moblink.Identified(Moblink.ALREADY_IDENTIFIED)))
            return Unit
        }
        if (m.authentication != Moblink.authentication(password, s.salt, s.challenge)) {
            stranger("moblink: wrong password from ${s.ws.remoteAddress}")
            s.ws.send(Moblink.encode(Moblink.Identified(Moblink.WRONG_PASSWORD)))
            return null
        }
        val h = Helper(m.id, Moblink.cleanName(m.name).ifEmpty { "Helper" }, s.ws.localAddress)
        s.helper = h
        // The same helper reconnecting replaces its old session (and its old tunnel).
        sessions.put(h.id, s)?.let { old ->
            old.helper?.takeIf { it.tunnel != null }?.let(::tunnelGone)
            old.helper?.tunnel = null
            old.ws.close()
        }
        s.ws.setReadTimeout(IDLE_TIMEOUT_MS)
        s.ws.send(Moblink.encode(Moblink.Identified(Moblink.OK)))
        log("moblink: $h joined from ${s.ws.remoteAddress}")
        destination?.let { s.request(it) }
        s.request(Moblink.Status)
        return Unit
    }

    private fun response(s: Session, h: Helper, m: Moblink.Response) {
        val asked = s.pending.remove(m.id) ?: return
        when {
            asked is Moblink.StartTunnel && m.result == Moblink.OK && m.data is Moblink.TunnelStarted -> {
                if (asked != destination) return // superseded by a newer destination
                val endpoint = InetSocketAddress(s.ws.remoteAddress, m.data.port)
                if (h.tunnel != null) tunnelGone(h)
                h.tunnel = endpoint
                s.tunnelFailures = 0
                log("moblink: $h tunnel at $endpoint")
                safely("onTunnel") { onTunnel(h, endpoint) }
            }
            asked is Moblink.StartTunnel -> {
                val wait = tunnelRetryDelayMs(s.tunnelFailures++, tunnelRetryMs, tunnelRetryMaxMs)
                log("moblink: $h couldn't open a tunnel (${m.result}); asking again in ${wait / 1000.0} s")
                askAgainLater(s, h, wait)
            }
            asked == Moblink.Status && m.data is Moblink.StatusReport -> {
                h.batteryPercentage = m.data.batteryPercentage
                h.thermal = m.data.thermal
                // It answers, so it's reachable: a helper still without a tunnel is asked again now rather than at
                // the end of its retry wait (its mobile data may just have come up).
                val d = destination
                if (h.tunnel == null && d != null && s.pending.values.none { it is Moblink.StartTunnel }) runCatching { s.request(d) }
                safely("onStatus") { onStatus(h) }
            }
        }
    }

    private fun tunnelGone(h: Helper) = safely("onTunnelGone") { onTunnelGone(h) }

    private inline fun safely(what: String, block: () -> Unit) {
        try { block() } catch (e: RuntimeException) { log("moblink: $what failed: $e") }
    }

    /** Asks [h] for a tunnel again unless it left, the stream ended, or a newer request is already out. */
    private fun askAgainLater(s: Session, h: Helper, waitMs: Long) {
        if (!running) return
        try {
            timer.schedule({
                val d = destination
                if (running && d != null && sessions[h.id] === s && s.pending.values.none { it is Moblink.StartTunnel }) {
                    runCatching { s.request(d) }
                }
            }, waitMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {} // stopping
    }

    private fun keepalive() {
        val deadline = System.nanoTime() - 2 * Moblink.PING_INTERVAL_MS * 1_000_000
        sessions.values.forEach { s ->
            if (s.ws.lastPongNanos < deadline) {
                log("moblink: ${s.helper} stopped answering")
                s.ws.close() // its reader thread cleans up
            } else runCatching { s.ws.ping() }
        }
    }

    private fun askStatus() = sessions.values.forEach { s -> runCatching { s.request(Moblink.Status) } }

    /** Asks one helper for a new tunnel, e.g. after its link failed. */
    fun restartTunnel(helperId: String) {
        val d = destination ?: return
        sessions[helperId]?.let { s -> runCatching { s.request(d) } }
    }

    internal companion object {
        const val HANDSHAKE_TIMEOUT_MS = 10_000
        const val IDLE_TIMEOUT_MS = 30_000

        /** Before the password: room for an identify message (an id, a name, a hash) and no more. */
        const val UNIDENTIFIED_MAX_MESSAGE = 4096
        private const val STRANGER_LINES_PER_MINUTE = 10

        /** The wait before tunnel request number [failures] + 1: [firstMs], doubling, at most [maxMs]. */
        fun tunnelRetryDelayMs(failures: Int, firstMs: Long, maxMs: Long): Long =
            (firstMs shl failures.coerceIn(0, 20)).coerceAtMost(maxMs)
    }
}
