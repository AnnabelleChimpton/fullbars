package app.irlsupreme.ui

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.irlsupreme.service.BrbClient
import app.irlsupreme.service.BrbException
import app.irlsupreme.service.BrbPairing
import app.irlsupreme.service.BrbStatus
import app.irlsupreme.service.srtlaReachable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "Setup"

/** Checks server health and reconciles an outstanding End only for the paired stream. */
internal class ServerStatusController(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val currentPairing: () -> BrbPairing?,
    private val combining: () -> Boolean,
    private val starting: () -> Boolean,
    private val running: () -> Boolean,
    private val notifyUser: (String) -> Unit,
) {
    private val pairing get() = currentPairing()
    private val combine get() = combining()
    private val busy get() = starting()
    private val engineRunning get() = running()
    var brbStatus by mutableStateOf<String?>(null); private set
    var brbOk by mutableStateOf(false); private set
    /** The paired server's last status (its output, test flag, slate), or null when unknown or unreachable. */
    var brbServerStatus by mutableStateOf<BrbStatus?>(null); private set
    /**
     * Not streaming here, but the server is still on air with its slate (an end it never heard, or Android stopped the
     * app): what Home says, with End it now. Null when it isn't.
     */
    var serverOnAir by mutableStateOf<String?>(null); private set
    /** End it now is on its way. */
    var endingOnServer by mutableStateOf(false); private set
    /** The control API answers over TCP but SRTLA gets no answer on UDP: a firewall rule is missing. */
    var brbUdpBlocked by mutableStateOf(false); private set
    private var brbLatencyMs by mutableStateOf<Long?>(null)
    private var brbChecked by mutableStateOf(false)
    private val AUTO_END_EVERY_MS = 30_000L
    /** Back to "unknown" when the pairing or Combine changes, so nothing stale about the old server shows. */
    internal fun resetBrbStatus() {
        brbStatus = null; brbOk = false; brbServerStatus = null; brbUdpBlocked = false; brbLatencyMs = null; brbChecked = false
        serverOnAir = null
    }

    /**
     * The paired server's status: its control API over TLS, then SRTLA over UDP (the stream's own path). Refreshed every
     * 30 s while the app is open and not streaming. "Checking…" shows only before the first answer, so the Home row
     * doesn't flicker on every refresh.
     */
    internal suspend fun refreshBrbStatus(autoEnd: Boolean = true) {
        val p = pairing ?: return
        if (!combine) return
        if (brbStatus == null) brbStatus = "Checking your server…"
        try {
            val t0 = System.nanoTime()
            val st = withContext(Dispatchers.IO) { BrbClient(p).status() }
            val ms = (System.nanoTime() - t0) / 1_000_000
            val udp = withContext(Dispatchers.IO) { srtlaReachable(p.host, p.port) }
            if (pairing != p) return
            brbOk = true; brbServerStatus = st; brbLatencyMs = ms; brbUdpBlocked = !udp
            checkServerOnAir(st, autoEnd)
            brbStatus = if (!udp) "Answers, but UDP ${p.port} looks blocked"
            else "Ready · sends to ${st.outputLabel}" + if (st.phoneSlate) " · has your Signal lost card" else ""
        } catch (e: java.io.IOException) {
            if (pairing != p) return
            brbOk = false; brbServerStatus = null; brbUdpBlocked = false; brbLatencyMs = null
            brbStatus = (e as? BrbException)?.message ?: "Can't reach your server right now."
        } catch (e: Exception) {
            // An answer that isn't what a BRB server sends (a proxy's page, a much older server): said, not a crash on
            // every 30 s check.
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "server check: ${e.javaClass.simpleName}")
            if (pairing != p) return
            brbOk = false; brbServerStatus = null; brbUdpBlocked = false; brbLatencyMs = null
            brbStatus = "Your server answered, but not as expected. It may need an update."
        }
        brbChecked = true
    }
    /**
     * The server's answer while this phone isn't streaming. On its slate or Weak signal screen means it's still showing
     * it on Twitch and every Also stream to output. If this phone ended a stream the server never heard about, that's
     * finished here at once (the streamer already chose to end it); otherwise Home offers End it now. Back to waiting
     * means whatever was pending is over.
     */
    private fun checkServerOnAir(st: BrbStatus, autoEnd: Boolean) {
        val pending = app.irlsupreme.service.ServerEnd.unconfirmed.value
        val same = pending?.matches(pairing?.pin, st.stream) == true
        val held = !engineRunning && !busy && st.state in setOf("slate", "weak", "live", "error")
        if (!held) {
            serverOnAir = null
            if (pending != null && same && !engineRunning && st.state == "waiting") app.irlsupreme.service.ServerEnd.confirmed(ctx, pending)
            return
        }
        val screen = when (st.state) {
            "weak" -> "Weak signal screen"
            "slate" -> "Signal lost card"
            "error" -> "output error"
            else -> "live video"
        }
        serverOnAir = "Your server reports $screen on ${st.outputLabel}" +
            (if (st.extras.isNotEmpty()) " and ${st.extras.joinToString { it.name }}" else "") + "."
        // By itself at most every 30 s, however the end goes: never a loop against a server that answers but won't end.
        val now = System.currentTimeMillis()
        if (autoEnd && same && !endingOnServer && now - lastAutoEndAt > AUTO_END_EVERY_MS) {
            lastAutoEndAt = now
            endOnServer(auto = true)
        }
    }

    private var lastAutoEndAt = 0L

    /**
     * Tells the server the stream is over: its slate comes off Twitch and every Also stream to output at once. From
     * Home's End it now, and by itself for an end this phone made that the server never heard.
     */
    fun endOnServer(auto: Boolean = false) {
        val p = pairing ?: return
        if (endingOnServer || busy || engineRunning) return
        endingOnServer = true
        scope.launch {
            // The pending end's own name; only with none pending, the last stream's (a name read during a Go live
            // could already be the new stream's, but there's no Go live while Home shows this).
            val pending = app.irlsupreme.service.ServerEnd.unconfirmed.value
            val stream = brbServerStatus?.stream ?: pending?.takeIf { it.pin == p.pin }?.stream
            if (auto && pending?.matches(p.pin, stream) != true || stream == null) {
                endingOnServer = false
                notifyUser("Check your server before ending this stream.")
                return@launch
            }
            val ok = withContext(Dispatchers.IO) { runCatching { BrbClient(p).end(timeoutMs = 10_000, stream = stream) }.getOrNull() == true }
            endingOnServer = false
            if (ok) {
                if (pending != null && pending.matches(p.pin, stream)) app.irlsupreme.service.ServerEnd.confirmed(ctx, pending)
                serverOnAir = null
                notifyUser(if (auto) "Your server hadn't heard the stream end. It has now." else "Your server ended the stream.")
            } else if (!auto) {
                notifyUser("Couldn't end it on your server. Try again in a moment.")
            }
            refreshBrbStatus(autoEnd = false)
        }
    }

    fun check(port: Int) = BrbCheck(
        checked = brbChecked, reachable = brbOk, udpBlocked = brbUdpBlocked, ms = brbLatencyMs, port = port,
    )

    fun unreachable() { brbOk = false }
    fun update(status: BrbStatus) { brbServerStatus = status }
}
