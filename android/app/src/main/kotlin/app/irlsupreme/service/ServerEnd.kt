package app.irlsupreme.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Making sure the BRB server knows a stream ended on purpose. Without that word the server takes the end for a
 * dropout and keeps the slate on Twitch and every Also stream to output for up to 10 minutes (on 2026-12-05 a raid's
 * end was lost that way). When the first try fails, the end is [unconfirmed] (kept with the session, so it survives
 * the app being closed) and retried in the background, holding its own wake lock and trying at once whenever a network
 * comes back, until the server confirms, a new stream starts, or the active retry budget expires. Home and the
 * end-of-stream card read [unconfirmed] to warn the streamer and offer to end it.
 */
object ServerEnd {
    /**
     * An end the server hasn't confirmed: the stream that started at [startMs], named [stream] (null: no name), ended
     * at [endedAtMs].
     */
    data class Unconfirmed(val startMs: Long, val stream: String?, val endedAtMs: Long = startMs, val pin: String? = null) {
        fun matches(serverPin: String?, id: String?): Boolean =
            pin != null && pin == serverPin && stream != null && stream == id

        /** Limit active retries. Only an acknowledgement or server status can clear the warning. */
        fun stale(nowMs: Long): Boolean = nowMs - endedAtMs > EndRetry.GIVE_UP_AFTER_MS
    }

    private val _unconfirmed = MutableStateFlow<Unconfirmed?>(null)
    val unconfirmed: StateFlow<Unconfirmed?> = _unconfirmed.asStateFlow()

    /** What the session remembers, after the app was closed. Main thread or not: a prefs read. */
    @Synchronized fun load(ctx: Context) {
        val u = SessionStore(ctx).endUnconfirmed()
        if (_unconfirmed.value == u) return
        _unconfirmed.value = u
        if (u != null && u.pin != null && u.stream != null && !u.stale(System.currentTimeMillis())) retry(ctx, u, EndRetry.epoch)
    }

    /** Called only after the server acknowledged the complete new session. */
    @Synchronized fun started(ctx: Context, id: String, pin: String) {
        EndRetry.streamStarted()
        BrbStream.remember(ctx, id, pin)
        if (_unconfirmed.value?.pin == pin) clear(ctx)
    }

    @Synchronized fun pending(ctx: Context, u: Unconfirmed, epoch: Int) {
        if (!EndRetry.sameStream(epoch)) return
        _unconfirmed.value = u
        SessionStore(ctx).setEndUnconfirmed(u)
    }

    /** Only if [u] is still the one pending: a newer end isn't cleared by an older one's retry. */
    @Synchronized fun confirmed(ctx: Context, u: Unconfirmed) { if (_unconfirmed.value == u) clear(ctx) }

    /**
     * A new stream through the server started: an earlier unconfirmed end no longer applies (the server ends what it
     * was holding when the new stream is set up), and must never be sent against the new one.
     */
    @Synchronized private fun clear(ctx: Context) {
        _unconfirmed.value = null
        SessionStore(ctx).setEndUnconfirmed(null)
    }

    /**
     * Retries [u] in the background until it's confirmed. [epoch]: [EndRetry.epoch] when the stream ended, so the
     * retries stop if a new bonded stream starts. The outcome goes in that stream's session log.
     */
    fun retry(ctx: Context, u: Unconfirmed, epoch: Int) {
        val app = ctx.applicationContext
        fun note(text: String) = SessionLog.appendLater(app.filesDir, u.startMs, text)
        Thread({ try { run(app, u, epoch, ::note) } catch (t: Throwable) { note("stopped telling the BRB server about the end: ${t.javaClass.simpleName}") } }, "brb-end-retry")
            .apply { isDaemon = true }.start()
    }

    private fun run(app: Context, u: Unconfirmed, epoch: Int, note: (String) -> Unit) {
        run {
            val pairing = BrbPairingStore(SecretStore(app)).load() ?: return
            if (!u.matches(pairing.pin, BrbStream.current(app))) return
            val client = BrbClient(pairing) // one client for every try: the connection stays warm once it's up
            val wake = app.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "irlsupreme:end")
                ?.apply { setReferenceCounted(false); acquire(EndRetry.GIVE_UP_AFTER_MS) }
            val nudges = LinkedBlockingQueue<Unit>(1)
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { nudges.offer(Unit) }
            }
            runCatching { cm?.registerDefaultNetworkCallback(cb) }
            val started = System.currentTimeMillis()
            try {
                var attempt = 0
                while (true) {
                    // Wait for the next try, or less when a network has just come back.
                    nudges.poll(EndRetry.delayMs(attempt), TimeUnit.MILLISECONDS)
                    nudges.clear()
                    attempt++
                    if (!EndRetry.sameStream(epoch) || _unconfirmed.value != u) {
                        note("stopped telling the BRB server about the end: a new stream started")
                        return
                    }
                    if (u.stale(System.currentTimeMillis()) || System.currentTimeMillis() - started > EndRetry.GIVE_UP_AFTER_MS) {
                        note("End still unconfirmed. Check the server's output.")
                        return
                    }
                    val accepted = runCatching { client.end(timeoutMs = EndRetry.TIMEOUT_MS, stream = u.stream) }.getOrNull()
                    if (accepted == false) {
                        note("server rejected an old End. Check the current output.")
                        return
                    }
                    if (accepted == true) {
                        confirmed(app, u)
                        note("told the BRB server this end is deliberate (try ${attempt + 1})")
                        return
                    }
                }
            } catch (_: InterruptedException) {
                // the process is going away
            } finally {
                runCatching { cm?.unregisterNetworkCallback(cb) }
                wake?.let { if (it.isHeld) it.release() }
            }
        }
    }
}
