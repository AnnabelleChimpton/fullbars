package app.irlsupreme.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.util.Log
import app.irlsupreme.engine.OutputTarget
import app.irlsupreme.engine.StreamEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class CameraConnections(
    private val ctx: Context,
    private val engine: StreamEngine,
    private val scope: CoroutineScope,
    private val main: android.os.Handler,
    private val log: (String) -> Unit,
) {
    @Volatile private var pocket: app.irlsupreme.dji.PocketSession? = null

    /** DJI Pocket 3 as the camera, kept streaming (with reconnects) for as long as the phone is live. */
    fun startPocket() {
        pocket = app.irlsupreme.dji.PocketSession(ctx, { engine.externalCameraIdleMs() }, { engine.externalCameraConnected() }, hotspot)
            .also { it.start() }
    }

    private var hotspot: PhoneHotspot? = null
    private var beacon: HotspotBeacon? = null

    /**
     * The phone's private hotspot, for the Pocket (if that's its network) and helper phones (if accepted): helpers
     * get its name and password over Bluetooth ([HotspotBeacon]) and join it by themselves. When helpers wanted one
     * and don't get it, [HelperHotspotStatus.problem] says why for the live screen.
     */
    fun startHotspot(target: OutputTarget) {
        stopHotspot()
        HelperHotspotStatus.problem.value = null
        val forPocket = ExternalCamera.kind(ctx) == ExternalCamera.Kind.POCKET &&
            ExternalCamera.cameraNet(ctx) == ExternalCamera.CameraNet.PRIVATE
        val helpers = (target as? OutputTarget.Bonded)?.helpers?.takeIf { Helpers.makeHotspot(ctx) }
        // A phone that can't be a hotspot and a Wi-Fi client at once would drop its own Wi-Fi link for helpers. On
        // mobile data alone there's nothing to drop.
        val concurrent = runCatching { ctx.getSystemService(WifiManager::class.java).isStaApConcurrencySupported }.getOrDefault(false)
        val forHelpers = helpers != null && (concurrent || forPocket || !onWifi())
        if (helpers != null && !forHelpers) {
            Log.i(TAG, "helpers: no hotspot (this phone can't keep its Wi-Fi alongside one)")
            HelperHotspotStatus.problem.value = ModReplies.NO_HOTSPOT_ON_WIFI
        }
        if (!forPocket && !forHelpers) return
        val hs = PhoneHotspot(ctx) { log(it) }.also { hotspot = it }
        if (helpers == null || !forHelpers) return
        var keys: HotspotShare.Keys? = null
        // Called again with new details whenever Android restarts the hotspot mid-stream.
        hs.use(onReady = { info ->
            HelperHotspotStatus.state.value = info.ssid to info.password
            HelperHotspotStatus.problem.value = null
            scope.launch { // PBKDF2 takes a moment: off the main thread (once per stream)
                val k = keys ?: HotspotShare.Keys(helpers.password).also { keys = it }
                main.post {
                    if (hotspot !== hs || hs.current !== info) return@post // the stream ended, or a newer hotspot
                    beacon?.stop()
                    beacon = HotspotBeacon(ctx, k, HotspotShare.Credentials(info.ssid, info.password, info.security))
                        .takeIf { it.start() }
                    if (beacon == null) HelperHotspotStatus.problem.value = ModReplies.NO_BEACON
                }
            }
        }, onFailed = {
            Log.w(TAG, "helpers: no hotspot: $it")
            HelperHotspotStatus.problem.value = "No helper hotspot: $it"
        }, onLost = {
            beacon?.stop(); beacon = null
            HelperHotspotStatus.state.value = null
        })
    }

    /** Whether this phone is on a Wi-Fi network as a client right now. */
    @Suppress("DEPRECATION") // allNetworks: also Wi-Fi without internet, which a hotspot would still knock off
    private fun onWifi(): Boolean = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }.getOrDefault(true)

    private fun stopHotspot() {
        beacon?.stop(); beacon = null
        hotspot?.stop(); hotspot = null
        HelperHotspotStatus.state.value = null
        HelperHotspotStatus.problem.value = null
    }

    private fun stopPocket() {
        pocket?.stop()
        pocket = null
    }

    fun stationChanged() { pocket?.stationChanged() }

    fun restartCamera(): Boolean {
        val current = pocket
        if (current != null) main.post { current.restart() } else engine.restartCamera()
        return current != null
    }

    fun stop() {
        stopPocket()
        stopHotspot()
    }

    private companion object {
        const val TAG = "Engine"
    }
}
