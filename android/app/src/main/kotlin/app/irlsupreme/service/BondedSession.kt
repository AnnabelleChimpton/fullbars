package app.irlsupreme.service

import android.content.Context
import android.util.Log
import app.irlsupreme.engine.StreamEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class BondedSession(
    private val ctx: Context,
    private val engine: StreamEngine,
    private val scope: CoroutineScope,
) {
    private var keyframeJob: Job? = null
    /**
     * Combined connections: the paired server's keyframe backstop ([KeyframeBackstop]). While its slate is on air the
     * status is polled every 400 ms, and the encoder asked for a keyframe when the server waits for one. The same
     * status carries the server's slate checks: they are logged, and a refused or mismatched slate is sent again
     * ([SlateRetry]).
     */
    fun startKeyframeBackstop(log: SessionLog) {
        keyframeJob?.cancel()
        keyframeJob = scope.launch {
            val pairing = BrbPairingStore(SecretStore(ctx)).load() ?: return@launch
            val client = brbClient(pairing)
            val backstop = KeyframeBackstop()
            val slates = SlateRetry()
            var wasOnSlate = false
            var slateReport = ""
            while (isActive) {
                val st = engine.state.value
                val now = android.os.SystemClock.elapsedRealtime()
                backstop.phone(now, trouble = st.connection != app.irlsupreme.engine.ConnectionPhase.LIVE || st.weakSignal)
                runCatching { client.status(timeoutMs = KEYFRAME_POLL_TIMEOUT_MS) }.getOrNull()?.let { s ->
                    val at = android.os.SystemClock.elapsedRealtime()
                    if (backstop.onStatus(at, s.state, s.needKeyframe)) {
                        engine.requestKeyframe()
                        log.line("server waits for a keyframe: asked the encoder (${backstop.requests} this stream)")
                    }
                    if (backstop.serverOnSlate != wasOnSlate) {
                        wasOnSlate = backstop.serverOnSlate
                        log.line("server ${if (wasOnSlate) (if (s.state == "weak") "shows its Weak signal slate" else "shows its slate") else "is back on the camera"}")
                    }
                    val report = slateReport(s)
                    if (report != slateReport) {
                        slateReport = report
                        if (report.isNotEmpty()) log.line("server slate: $report")
                    }
                    if (slates.onStatus(at, s.slateMatches, s.slateRejected) && engine.resendSlate()) {
                        slates.sent(at)
                        log.line("server slate ${if (s.slateRejected != null) "refused" else "doesn't match the live picture"}: sending it again (${slates.tries} this stream)")
                    }
                }
                delay(backstop.nextPollMs(android.os.SystemClock.elapsedRealtime()))
            }
        }
    }

    /** The server's slate checks as one line for the session log: "phone 1080x1920, live 1080x1920, matches". */
    private fun slateReport(s: BrbStatus): String = listOfNotNull(
        s.slateSource?.let { src -> src + (s.slateSize?.let { " $it" } ?: "") },
        s.liveSize?.let { "live $it" },
        s.slateMatches?.let { if (it) "matches" else "doesn't match" },
        s.slateRejected?.let { "refused: $it" },
    ).joinToString(", ")

    /** One control client per pairing for the stream's polls, so they share a connection. */
    private var brbShared: Pair<BrbPairing, BrbClient>? = null

    @Synchronized
    private fun brbClient(pairing: BrbPairing): BrbClient =
        brbShared?.takeIf { it.first == pairing }?.second ?: BrbClient(pairing).also { brbShared = pairing to it }

    /**
     * Engine thread, before the engine stops: tells the paired BRB server this end is on purpose, so it ends the Twitch
     * output (and every Also stream to output) when the session closes instead of holding the slate as for a dropout.
     * Over the stream's own warm connection, so it's one round trip, not a fresh TLS handshake on a busy uplink. If it
     * doesn't get through, the end is marked unconfirmed (Home and the end card say so) and [ServerEnd] keeps trying.
     * [stream] and [epoch] are read when the end was decided, so a stream started since can't take their place.
     */
    fun tellServerEnded(bonded: Boolean, log: SessionLog?, stream: String?, epoch: Int, startMs: Long) {
        if (!bonded || !engine.state.value.running) return
        val t0 = System.nanoTime()
        val u = ServerEnd.Unconfirmed(startMs, stream, System.currentTimeMillis(), BrbStream.pin(ctx))
        ServerEnd.pending(ctx, u, epoch)
        val result = runCatching {
            val pairing = BrbPairingStore(SecretStore(ctx)).load() ?: throw BrbException("no paired BRB server")
            if (!u.matches(pairing.pin, stream)) throw BrbException("pairing changed")
            brbClient(pairing).end(timeoutMs = EndRetry.FIRST_TRY_MS, stream = stream)
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        result.onSuccess { accepted ->
            if (!accepted) {
                log?.line("End rejected as stale. Check the current output.")
                return@onSuccess
            }
            ServerEnd.confirmed(ctx, u)
            log?.line("told the BRB server this end is deliberate ($ms ms)")
        }.onFailure { e ->
            Log.w(TAG, "BRB server end not confirmed: ${e.javaClass.simpleName}: ${e.message}")
            log?.line("couldn't tell the BRB server this end is deliberate ($ms ms): ${e.javaClass.simpleName}: ${e.message}; trying again until it does")
            ServerEnd.retry(ctx, u, epoch)
        }
    }

    private var remoteJob: Job? = null

    /**
     * The mod remote: while live through the paired BRB server, every 2 s tell it what viewers see and apply the
     * scenes mods picked there, exactly like their chat commands.
     */
    fun startRemote(streamId: String, endRemotely: () -> Unit) {
        remoteJob?.cancel()
        remoteJob = scope.launch {
            val pairing = BrbPairingStore(SecretStore(ctx)).load() ?: return@launch
            val client = brbClient(pairing)
            val prefix = "live/${pairing.publishId}-"
            if (!streamId.startsWith(prefix)) return@launch
            val stream = streamId.removePrefix(prefix).ifBlank { return@launch }
            val delivery = SceneDelivery(stream)
            while (isActive) {
                val st = engine.state.value
                // Your own scenes go up with their names, so the remote shows a button for each.
                val own = SceneNames.created.map { (scene, name) -> scene.name to name }
                val raid = raidLineForRemote(RaidState.phase.value, System.currentTimeMillis())
                val (scene, control) = engine.sceneSnapshot()
                runCatching {
                    client.pollRemote(
                        st.running && !st.preview, scene.name, !st.micMuted, own, raid, ModSettings.canEnd(ctx),
                        stream, control, delivery.ack,
                    )
                }.getOrNull()?.forEach { cmd ->
                    if (!isActive) return@launch
                    when (cmd) {
                        is RemoteCommand.Raid -> if (ModSettings.canRaid(ctx)) {
                            Log.i(TAG, "mod remote: raid")
                            RaidState.request(RaidRequest.StartByLogin(cmd.login))
                        } else {
                            Log.i(TAG, "mod remote: raid ignored (mods can't raid, in Settings)")
                        }
                        RemoteCommand.End -> {
                            // The server has ended its outputs already (it checked the streamer allows it); the phone
                            // stops too, or it would reconnect and start the stream again.
                            Log.i(TAG, "mod remote: end the stream")
                            endRemotely()
                        }
                        RemoteCommand.Unraid -> {
                            Log.i(TAG, "mod remote: cancel the raid")
                            RaidState.request(RaidRequest.Cancel)
                        }
                        RemoteCommand.SkipTts -> {
                            Log.i(TAG, "mod remote: skip TTS")
                            TtsQueue.skip()
                        }
                        is RemoteCommand.Scene -> delivery.receive(cmd) {
                            val selected = ModScenes.fromRemote(cmd.name, SceneNames.created)
                            selected != null && engine.setModeratorScene(selected, cmd.revision)
                        }
                    }
                }
                delay(2_000)
            }
        }
    }

    fun stopRemote() {
        remoteJob?.cancel(); remoteJob = null
    }

    fun stopBackstop() {
        keyframeJob?.cancel(); keyframeJob = null
    }

    private companion object {
        const val TAG = "Engine"
        /** A keyframe poll gives up after this: the next one is due soon anyway. */
        private const val KEYFRAME_POLL_TIMEOUT_MS = 1_500L
    }
}

internal data class SceneAck(val receipt: String, val applied: Boolean)

/** One serial poller per broadcast. Repeat the latest ack even when the request or response was lost. */
internal class SceneDelivery(private val stream: String) {
    var ack: SceneAck? = null
        private set

    fun receive(cmd: RemoteCommand.Scene, apply: () -> Boolean) {
        if (stream != cmd.stream || ack?.receipt == cmd.receipt) return
        ack = SceneAck(cmd.receipt, apply())
    }
}
