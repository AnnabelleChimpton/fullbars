package app.irlsupreme.dji

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import app.irlsupreme.service.ExternalCamera
import app.irlsupreme.service.PocketStatus

/**
 * Keeps the DJI Pocket streaming for as long as the phone is live, including after the camera is power-cycled
 * mid-stream. Joins the camera network (the stream's private hotspot, if that's the choice), owns the Bluetooth
 * link, and:
 *  - retries with backoff (2, 4, 8, then every 15 s) whenever the link fails or drops: a power-cycled Pocket drops
 *    Bluetooth, attempts fail while it boots, then it reconnects and re-pairs silently;
 *  - restarts the camera's stream when the link says "streaming" but no frames have reached the phone for
 *    [PocketWatch.STALL_RESTART_MS] (e.g. its Wi-Fi dropped while Bluetooth stayed up), or for only
 *    [PocketWatch.QUICK_STALL_MS] just after the phone's own Wi-Fi changed ([stationChanged]): Android then moves the
 *    private hotspot to another band, and the Pocket 3 doesn't follow it by itself;
 *  - tells the camera the new name and password when Android restarts the private hotspot.
 * Meanwhile the engine shows the phone camera and mic.
 */
class PocketSession(
    private val context: Context,
    /** How long since the external camera's last frame reached the compositor (null: none yet this stream). */
    private val cameraIdleMs: () -> Long?,
    /** Whether the camera is publishing to the phone's RTMP server right now. */
    private val cameraConnected: () -> Boolean,
    /** The phone's private hotspot (owned by the stream; helper phones may share it), when that's the camera network. */
    private val hotspot: app.irlsupreme.service.PhoneHotspot?,
) {
    private var disconnectedSinceMs = 0L
    private val main = Handler(Looper.getMainLooper())
    private var link: PocketLink? = null
    private var hotspotInfo: CameraHotspot.Info? = null
    @Volatile private var wanted = false
    private var retries = 0
    private var streamingSinceMs = 0L
    private var stationChangedAtMs = 0L
    /** The camera has streamed in this stream: a new link may find it still carrying on that livestream. */
    private var everStreamed = false

    fun start() {
        wanted = true
        retries = 0
        if (ExternalCamera.cameraNet(context) == ExternalCamera.CameraNet.PRIVATE && hotspot != null) {
            // Step 1 is Fullbars' own hotspot starting; it used to read "Connecting to the camera" while no camera was
            // being contacted yet.
            set(PocketState.StartingHotspot)
            hotspot.use(onReady = { info ->
                Log.i(TAG, "camera hotspot ready (STA+AP ${info.staApConcurrent})")
                hotspotInfo = info
                // A restarted hotspot has a new name and password: the camera needs telling. A link still running
                // (one started on the old hotspot) is stopped first, and the camera given a moment before the new one
                // starts: started over the top of the old one's stop, the camera answered nothing for 16 s.
                val old = link
                link = null
                streamingSinceMs = 0
                retries = 0
                if (old == null) attempt()
                else {
                    Log.i(TAG, "Pocket: the hotspot changed; reconnecting")
                    Thread { old.stop(); main.postDelayed({ attempt() }, RELINK_GAP_MS) }.start()
                }
            }, onFailed = { why ->
                // The phone's hotspot keeps retrying by itself (the user may turn off their own hotspot meanwhile);
                // only a phone that forbids hotspots is a dead end.
                set(
                    if (CameraHotspot.isPermanent(why)) PocketState.Failed(why, PocketStep.HOTSPOT)
                    else PocketState.Reconnecting(why, app.irlsupreme.service.PhoneHotspot.RETRY_SECONDS, PocketStep.HOTSPOT),
                )
            }, onLost = {
                // The camera can't stream over a hotspot that's gone: let go of it now, so the link is closed by the
                // time the hotspot is back (about a second) and the camera is told the new one straight away.
                hotspotInfo = null
                link?.let { l -> Log.i(TAG, "Pocket: the hotspot went away"); Thread { l.stop() }.start() }
                link = null
                streamingSinceMs = 0
                disconnectedSinceMs = 0
                set(PocketState.Reconnecting("The phone's hotspot restarted", 1, PocketStep.HOTSPOT))
            })
        } else {
            attempt()
        }
        main.postDelayed(watchdog, WATCHDOG_MS)
    }

    fun stop() {
        wanted = false
        main.removeCallbacksAndMessages(null)
        link?.let { l -> Thread { l.stop() }.start() } // sends the camera's stop frame; may block briefly
        link = null
        hotspotInfo = null // the stream stops the hotspot itself
        PocketStatus.set(null)
    }

    private fun set(s: PocketState) = PocketStatus.set(s)

    /**
     * The phone's own Wi-Fi (the station) just changed: switched off or on, or another network or channel. Android may
     * move the private hotspot to another band for it (2026-11-28, OnePlus 12: from 2.4 GHz ch 1 to 5 GHz ch 36 when the
     * station went off), which drops the camera; for a little while a short gap in its picture restarts it. Main thread.
     */
    fun stationChanged() {
        stationChangedAtMs = System.currentTimeMillis()
    }

    /** A mod's !restartcam: drop the camera's link and start it again now (its stream restarts with it). */
    fun restart() {
        if (!wanted) return
        Log.i(TAG, "Pocket: restarting on request")
        link?.let { l -> Thread { l.stop() }.start() }
        link = null
        streamingSinceMs = 0
        disconnectedSinceMs = 0
        retries = 0
        attempt()
    }

    private fun attempt() {
        if (!wanted || link != null) return // a retry already reconnected
        val (btAddress, _) = ExternalCamera.pocket(context) ?: return set(PocketState.Failed("Find your Pocket 3 in Settings › Camera first"))
        val scanner = DjiScanner(context)
        if (!scanner.bluetoothOn) return retryLater("Turn on Bluetooth", PocketStep.BLUETOOTH)
        val device = scanner.device(btAddress) ?: return set(PocketState.Failed("Find your Pocket 3 again in Settings › Camera"))
        val net = ExternalCamera.cameraNet(context)
        val (ssid, password, address) = when (net) {
            ExternalCamera.CameraNet.PRIVATE -> hotspotInfo?.let { Triple(it.ssid, it.password, it.address) } ?: return
            else -> {
                val (s, p) = ExternalCamera.cameraWifi(context) ?: return set(PocketState.Failed("Add the hotspot or Wi‑Fi in Settings › Camera", PocketStep.HOTSPOT))
                val a = ExternalCamera.phoneAddressFor(context, net) ?: return retryLater(
                    if (net == ExternalCamera.CameraNet.PHONE_HOTSPOT) "Turn on your hotspot" else "Connect this phone to $s",
                    PocketStep.HOTSPOT,
                )
                Triple(s, p, a)
            }
        }
        val url = "rtmp://$address:${ExternalCamera.PORT}/${ExternalCamera.path(context)}"
        Log.i(TAG, "Pocket: connecting (attempt ${retries + 1}, ${net.name.lowercase()}, phone at $address)")
        // Only the current link's news counts: a replaced one failing on its way out mustn't drop its successor.
        lateinit var created: PocketLink
        created = PocketLink(context, device, ExternalCamera.djiIdentity(context)) { s -> main.post { if (link === created) onLinkState(s) } }
        link = created
        created.start(PocketLink.Settings(ssid, password, url, ExternalCamera.pocketKbps(context), hotspot = net != ExternalCamera.CameraNet.WIFI, resume = everStreamed))
    }

    private fun onLinkState(s: PocketState) {
        if (!wanted) return
        when (s) {
            is PocketState.Streaming -> {
                if (streamingSinceMs == 0L) streamingSinceMs = System.currentTimeMillis()
                everStreamed = true
                retries = 0
                set(s)
            }
            is PocketState.Failed -> { link = null; streamingSinceMs = 0; retryLater(s.reason, s.at) }
            PocketState.Stopped -> Unit // our own stop
            else -> set(s)
        }
    }

    /**
     * [at]: the step that failed, so the state (and the live screen) can say where it stopped. [firstMs]: the wait before
     * the first retry.
     */
    private fun retryLater(reason: String, at: PocketStep?, firstMs: Long = 2_000L) {
        if (!wanted) return
        val delay = when (retries++) { 0 -> firstMs; 1 -> 4_000L; 2 -> 8_000L; else -> 15_000L }
        Log.i(TAG, "Pocket: $reason; retrying in ${delay / 1000} s")
        set(PocketState.Reconnecting(reason, (delay / 1000).toInt(), at))
        main.postDelayed({ attempt() }, delay)
    }

    /** The link can say "streaming" while no picture arrives (the camera's Wi-Fi dropped): restart it. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!wanted) return
            val l = link
            val idle = cameraIdleMs()
            val now = System.currentTimeMillis()
            val connected = cameraConnected()
            if (connected || idle == null) disconnectedSinceMs = 0 else if (disconnectedSinceMs == 0L) disconnectedSinceMs = now
            val why = if (l != null && l.streaming) PocketWatch.restartReason(now, streamingSinceMs, idle, disconnectedSinceMs, stationChangedAtMs) else null
            if (l != null && why != null) {
                Log.i(TAG, "Pocket: $why; restarting it")
                disconnectedSinceMs = 0
                link = null
                streamingSinceMs = 0
                Thread { l.stop() }.start()
                // Soon: the old link's stop only needs a moment, and every second here is a second of phone camera.
                retryLater("The Pocket 3 stopped sending", PocketStep.PICTURE, firstMs = RELINK_GAP_MS)
            }
            main.postDelayed(this, WATCHDOG_MS)
        }
    }

    private companion object {
        const val TAG = "Engine"
        const val WATCHDOG_MS = 1_000L
        /** Between stopping one link and starting the next: the camera ignored a start sent during the old one's stop. */
        const val RELINK_GAP_MS = 1_000L
    }
}

/** When [PocketSession] restarts a camera whose link says it's streaming. Pure, for tests. */
internal object PocketWatch {
    /** A camera that ended its stream (a Pocket switched off says goodbye cleanly but keeps Bluetooth a while). */
    const val ENDED_RESTART_MS = 3_000L
    /** A camera whose picture just stopped. Long, so a Pocket hiccup on a busy hotspot doesn't cost a restart. */
    const val STALL_RESTART_MS = 12_000L
    /** The same within [STATION_WINDOW_MS] of the phone's Wi-Fi changing, when the hotspot has likely moved band. */
    const val QUICK_STALL_MS = 2_500L
    const val STATION_WINDOW_MS = 20_000L
    /** A new link's first picture. */
    const val STARTUP_GRACE_MS = 20_000L

    /**
     * Why to restart the camera's stream at [now], or null to leave it. [streamingSinceMs]: when this link said it was
     * streaming. [idleMs]: since the last frame from any link this stream (null: none yet), so a frame from before this
     * link started doesn't count as this link's picture. [disconnectedSinceMs]: since the camera's RTMP connection went
     * (0: connected, or never connected); only a disconnection after this link started streaming means its stream ended,
     * since a restart begins disconnected. [stationChangedAtMs]: when the phone's own Wi-Fi last changed (0: never).
     */
    fun restartReason(now: Long, streamingSinceMs: Long, idleMs: Long?, disconnectedSinceMs: Long, stationChangedAtMs: Long): String? {
        if (streamingSinceMs == 0L) return null
        val streamingFor = now - streamingSinceMs
        if (disconnectedSinceMs > streamingSinceMs && now - disconnectedSinceMs > ENDED_RESTART_MS) return "its stream ended"
        // No picture since this link started (its first frame comes the moment it streams): the startup grace.
        if (idleMs == null || idleMs >= streamingFor) {
            return if (streamingFor > STARTUP_GRACE_MS) "no picture $streamingFor ms after it started" else null
        }
        val afterWifi = stationChangedAtMs != 0L && now - stationChangedAtMs in 0 until STATION_WINDOW_MS
        return when {
            afterWifi && idleMs > QUICK_STALL_MS -> "no frames for $idleMs ms after the phone's Wi-Fi changed"
            idleMs > STALL_RESTART_MS -> "no frames for $idleMs ms"
            else -> null
        }
    }
}
