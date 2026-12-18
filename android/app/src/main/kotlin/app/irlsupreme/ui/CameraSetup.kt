package app.irlsupreme.ui

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import app.irlsupreme.dji.DjiScanner
import app.irlsupreme.dji.FoundCamera
import app.irlsupreme.engine.Facing
import app.irlsupreme.service.CameraPrefs
import app.irlsupreme.service.ExternalCamera
import app.irlsupreme.service.StreamSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A capability result applies only to the camera and output dimensions that were probed. */
internal data class CaptureFormat(val kind: ExternalCamera.Kind, val facing: Facing, val width: Int, val height: Int) {
    fun supportFrom(result: Pair<CaptureFormat, Boolean>?): Boolean? =
        if (kind != ExternalCamera.Kind.PHONE) false else result?.takeIf { it.first == this }?.second

    fun requestedFps(fps: Int) = if (kind == ExternalCamera.Kind.PHONE && fps == 60) 60 else 30
}

internal class CameraSetup(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val launchDjiPermissions: (Array<String>) -> Unit,
    private val writeLater: (String, () -> Unit) -> Unit,
    private val notifyUser: (String) -> Unit,
) {
    private val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val djiScanner = DjiScanner(ctx)
    var quality by mutableStateOf(
        Quality.entries.firstOrNull { it.name == prefs.getString("quality", null) } ?: defaultQuality(Build.VERSION.MEDIA_PERFORMANCE_CLASS),
    ); private set
    var orientation by mutableStateOf(
        StreamOrientation.entries.firstOrNull { it.name == prefs.getString("orientation", null) } ?: StreamOrientation.LANDSCAPE,
    ); private set
    val outW: Int get() = orientation.size(quality).first
    val outH: Int get() = orientation.size(quality).second

    /** The frame rate chosen in Settings › Video (30 or 60); 60 only runs where [can60] says so. */
    var fps by mutableIntStateOf(StreamSettings.fps(ctx)); private set
    /** Whether 60 fps can run at this quality and shape on the start camera (null until checked: [checkFps]). */
    private val format get() = CaptureFormat(cameraKind, startFacing, outW, outH)
    private var checked by mutableStateOf<Pair<CaptureFormat, Boolean>?>(null)
    val can60 get() = format.supportFrom(checked)
    private var probe: Job? = null
    /** What a stream asks for: 60 only with the phone camera; the service and engine check the phone again. */
    val streamFps: Int get() = format.requestedFps(fps)
    // Camera
    var cameraKind by mutableStateOf(ExternalCamera.kind(ctx)); private set
    /** Which phone camera a stream starts on (Settings › Camera, "Start on"); flipping while live doesn't change it. */
    var startFacing by mutableStateOf(CameraPrefs.startFacing(ctx)); private set
    var labsDji by mutableStateOf(ExternalCamera.labsDji(ctx)); private set
    var cameraNet by mutableStateOf(ExternalCamera.cameraNet(ctx)); private set
    var camSsid by mutableStateOf(""); private set
    var camPassword by mutableStateOf(""); private set
    var pocketDevice by mutableStateOf(ExternalCamera.pocket(ctx)); private set
    var scanning by mutableStateOf(false); private set
    var found by mutableStateOf<List<FoundCamera>>(emptyList()); private set
    var scanError by mutableStateOf<String?>(null); private set
    /** Whether the phone's own hotspot is on, for a Pocket 3 that joins it. Assumed on until checked. */
    var hotspotUp by mutableStateOf(true); private set

    /** Re-checks the phone's hotspot for a Pocket 3 that joins it (it can be switched off from quick settings). */
    internal suspend fun refreshHotspot() {
        hotspotUp = if (!watchesHotspot) true
        else withContext(Dispatchers.IO) { ExternalCamera.phoneAddressFor(ctx, ExternalCamera.CameraNet.PHONE_HOTSPOT) != null }
    }

    internal val watchesHotspot: Boolean
        get() = cameraKind == ExternalCamera.Kind.POCKET && cameraNet == ExternalCamera.CameraNet.PHONE_HOTSPOT

    fun chooseQuality(q: Quality) { quality = q; prefs.edit { putString("quality", q.name) } }
    fun chooseFps(f: Int) { fps = f; StreamSettings.setFps(ctx, f) }
    /**
     * Works out [can60] for the current quality, shape and start camera: reads the camera's and encoder's lists, off
     * the main thread. Only the phone camera films 60.
     */
    fun checkFps() {
        probe?.cancel()
        val request = format
        if (request.kind != ExternalCamera.Kind.PHONE) return
        probe = scope.launch {
            val supported = withContext(Dispatchers.Default) {
                app.irlsupreme.engine.video.CameraCapabilities.supports(ctx, request.facing, request.width, request.height, 60)
            }
            if (request == format) checked = request to supported
        }
    }

    fun chooseOrientation(o: StreamOrientation) { orientation = o; prefs.edit { putString("orientation", o.name) } }

    fun chooseCamera(k: ExternalCamera.Kind) { cameraKind = k; ExternalCamera.setKind(ctx, k) }
    fun chooseStartFacing(f: Facing) { startFacing = f; CameraPrefs.setStartFacing(ctx, f) }

    fun setLabs(on: Boolean) {
        val wasPocket = cameraKind == ExternalCamera.Kind.POCKET
        labsDji = on
        ExternalCamera.setLabsDji(ctx, on)
        cameraKind = ExternalCamera.kind(ctx)
        if (!on && wasPocket) notifyUser("Camera switched to the phone camera")
    }

    fun chooseCameraNet(n: ExternalCamera.CameraNet) { cameraNet = n; ExternalCamera.setCameraNet(ctx, n) }
    fun updateCamSsid(v: String) { camSsid = v; saveCameraWifi() }
    fun updateCamPassword(v: String) { camPassword = v; saveCameraWifi() }
    private fun saveCameraWifi() {
        val (ssid, password) = camSsid to camPassword
        writeLater("camera_wifi") { ExternalCamera.setCameraWifi(ctx, ssid, password) }
    }

    val djiPermissions = buildList {
        add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        if (Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    /** "Find my Pocket 3" / "Find another": asks for Nearby devices (Bluetooth), then scans. */
    fun findPocket() { scanError = null; launchDjiPermissions(djiPermissions.toTypedArray()) }

    internal fun onDjiPermissions(granted: Map<String, Boolean>) {
        if (granted.values.all { it }) startScan()
        else scanError = "Allow Nearby devices so Fullbars can find and start your Pocket 3."
    }

    private fun startScan() {
        djiScanner.stop()
        found = emptyList(); scanning = true; scanError = null
        djiScanner.scan(8, onUpdate = { found = it.filter { c -> c.model == null || c.model in 0x0020..0x0022 } }) { problem ->
            scanning = false
            if (problem != null) scanError = problem
            else if (found.isEmpty()) scanError = "No Pocket 3 found. Turn it on, keep it close and close DJI Mimo."
        }
    }

    fun choosePocket(cam: FoundCamera) {
        ExternalCamera.setPocket(ctx, cam.address, cam.name)
        pocketDevice = cam.address to cam.name
        djiScanner.stop(); scanning = false; found = emptyList()
    }

    fun loadWifi(ssid: String, password: String) {
        camSsid = ssid
        camPassword = password
    }

    fun dispose() {
        probe?.cancel()
        djiScanner.stop()
    }
}
