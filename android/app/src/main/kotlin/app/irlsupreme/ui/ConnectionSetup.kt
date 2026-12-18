package app.irlsupreme.ui

import android.Manifest
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.irlsupreme.service.BrbClient
import app.irlsupreme.service.BrbException
import app.irlsupreme.service.BrbPairing
import app.irlsupreme.service.BrbPairingStore
import app.irlsupreme.service.HelperService
import app.irlsupreme.service.Helpers
import app.irlsupreme.service.PendingPairing
import app.irlsupreme.service.srtlaReachable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "Setup"

/** Owns scanner intent and the permission continuation shared by server pairing and helper mode. */
internal class ConnectionSetup(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val pairingStore: BrbPairingStore,
    private val launchQrScan: () -> Unit,
    private val launchHelperPermissions: (Array<String>) -> Unit,
    private val notifyUser: (String) -> Unit,
    private val onPaired: (BrbPairing, Boolean) -> Unit,
) {
    var pasteLink by mutableStateOf(""); private set
    var pairingBusy by mutableStateOf(false); private set
    var pairingError by mutableStateOf<String?>(null); private set

    fun scanPairingCode() { pairingError = null; scanningForHelper = false; launchQrScan() }

    /** Which button opened the scanner: a code is only acted on as what the streamer went looking for. */
    private var scanningForHelper = false

    /**
     * A helper code turns this phone into another phone's helper, lending it mobile data, the moment it's scanned. So
     * that only happens from the helper page's own scanner: scanned as a server pairing code (a code on a shared
     * screen, a sticker) it is named for what it is and nothing starts. A server pairing code always asks first.
     */
    internal fun onQrScanned(contents: String?) {
        val v = contents?.trim() ?: return
        when {
            !v.startsWith("fullbars://helper") -> PendingPairing.link.value = v
            scanningForHelper -> useHelperLink(v)
            else -> notifyUser(HELPER_CODE_NOT_PAIRING)
        }
    }

    // Helper phones
    var helpersOn by mutableStateOf(Helpers.hostingOn(ctx)); private set
    var helperLink by mutableStateOf(Helpers.pairingLink(ctx)); private set
    val helperPassword: String get() = Helpers.hostPassword(ctx)
    val deviceName: String get() = Helpers.deviceName(ctx)
    var helpingHost by mutableStateOf(Helpers.host(ctx)); private set

    var helperHotspot by mutableStateOf(Helpers.makeHotspot(ctx)); private set

    fun changeHelpersOn(on: Boolean) {
        helpersOn = on
        Helpers.setHostingOn(ctx, on)
        if (on && helperHotspot) withHelperPermissions(hostPermissions) {}
    }

    fun changeHelperHotspot(on: Boolean) {
        helperHotspot = on
        Helpers.setMakeHotspot(ctx, on)
        if (on) withHelperPermissions(hostPermissions) {}
    }

    /** Streaming phone: its private hotspot (Nearby devices) and sharing it over Bluetooth. */
    val hostPermissions = buildList {
        add(Manifest.permission.BLUETOOTH_ADVERTISE); add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        if (Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    /** Helper phone: finding the streaming phone's hotspot over Bluetooth (optional: it still works by hand). */
    private val helperPermissions = buildList {
        add(Manifest.permission.BLUETOOTH_SCAN)
        add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    private var afterHelperPermissions: (() -> Unit)? = null

    /** Asks for what's missing, then carries on whatever the answer: these only make helpers smoother. */
    private fun withHelperPermissions(wanted: List<String>, then: () -> Unit) {
        val missing = wanted.filterNot { hasPermission(ctx, it) }
        if (missing.isEmpty()) { then(); return }
        afterHelperPermissions = then
        launchHelperPermissions(missing.toTypedArray())
    }

    internal fun onHelperPermissions() { afterHelperPermissions?.invoke(); afterHelperPermissions = null }

    fun newHelperCode() { Helpers.newHostPassword(ctx); helperLink = Helpers.pairingLink(ctx) }

    fun scanHelperCode() { scanningForHelper = true; launchQrScan() }

    /** A scanned or tapped fullbars://helper link: this phone becomes that streaming phone's helper. */
    fun useHelperLink(link: String) {
        val h = Helpers.parseLink(link) ?: run { notifyUser("That isn't a Fullbars helper code."); return }
        Helpers.saveHost(ctx, h)
        helpingHost = h
        startHelping()
    }

    /** For Moblin streamers: their password, typed in (and optionally their address). */
    fun useMoblinStreamer(password: String, address: String) {
        if (password.isBlank()) return
        val h = Helpers.Host("", password.trim(), address.trim().takeIf { it.isNotEmpty() })
        Helpers.saveHost(ctx, h)
        helpingHost = h
        startHelping()
    }

    fun startHelping() {
        if (Helpers.host(ctx) == null) return
        withHelperPermissions(helperPermissions) {
            if (Build.VERSION.SDK_INT >= 37 && !hasPermission(ctx, Manifest.permission.ACCESS_LOCAL_NETWORK)) {
                notifyUser("Allow Nearby devices to connect to the streaming phone.")
            } else HelperService.start(ctx)
        }
    }
    fun stopHelping() = HelperService.stop(ctx)

    fun updatePasteLink(v: String) {
        pasteLink = v
        if (v.trim().startsWith("fullbars://")) PendingPairing.link.value = v.trim()
    }

    /** Pair button in the pairing dialog: proves the token and the pinned key work, then saves and turns Combine on. */
    fun confirmPairing(link: String) {
        val p = BrbPairing.parse(link) ?: run { pairingError = "That isn't a Fullbars pairing code."; return }
        if (Build.VERSION.SDK_INT >= 37 && localEndpoint(p.host) && !hasPermission(ctx, Manifest.permission.ACCESS_LOCAL_NETWORK)) {
            withHelperPermissions(listOf(Manifest.permission.ACCESS_LOCAL_NETWORK)) {
                if (hasPermission(ctx, Manifest.permission.ACCESS_LOCAL_NETWORK)) confirmPairing(link)
                else pairingError = "Allow Nearby devices to pair with a local BRB server."
            }
            return
        }
        pairingBusy = true
        pairingError = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { BrbClient(p).status() }
                // TCP worked; the stream itself is UDP. Still pair (the rule can be added later), but say so now.
                val udpOk = withContext(Dispatchers.IO) { srtlaReachable(p.host, p.port) }
                withContext(Dispatchers.IO) { pairingStore.save(p) }
                onPaired(p, udpOk)
                PendingPairing.link.value = null
                pasteLink = ""
            } catch (e: java.io.IOException) {
                pairingError = (e as? BrbException)?.message ?: "Couldn't reach that server. Is it running, and is TCP port ${p.port} open?"
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "pairing: ${e.javaClass.simpleName}")
                pairingError = "That address answered, but not like a Fullbars BRB server. Check the pairing code."
            } finally {
                pairingBusy = false
            }
        }
    }

    fun cancelPairing() { PendingPairing.link.value = null; pairingError = null; pasteLink = "" }
}
