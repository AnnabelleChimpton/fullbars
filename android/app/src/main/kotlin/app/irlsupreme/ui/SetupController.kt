package app.irlsupreme.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.core.net.toUri
import app.irlsupreme.dji.DjiScanner
import app.irlsupreme.dji.FoundCamera
import app.irlsupreme.engine.Facing
import app.irlsupreme.engine.SessionSummary
import app.irlsupreme.service.AlsoStreamTo
import app.irlsupreme.service.BrbClient
import app.irlsupreme.service.BrbException
import app.irlsupreme.service.BrbPairing
import app.irlsupreme.service.BrbPairingStore
import app.irlsupreme.service.CameraPrefs
import app.irlsupreme.service.ExternalCamera
import app.irlsupreme.service.SecretStore
import app.irlsupreme.service.SessionStore
import app.irlsupreme.service.StreamDelay
import app.irlsupreme.service.StreamService
import app.irlsupreme.service.StreamSettings
import app.irlsupreme.service.UnexpectedEnd
import app.irlsupreme.twitch.TwitchCategory
import app.irlsupreme.twitch.TwitchException
import app.irlsupreme.twitch.userMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "Setup"

/** Said when a helper code turns up in the server pairing scanner. */
internal const val HELPER_CODE_NOT_PAIRING =
    "That's a helper phone's code, not a server pairing code. To lend this phone's data to it, scan it from Settings › Helper phones."

/**
 * Stable API for Home and Settings. Coordinates permission prompts and preview launches while
 * account, pairing and server status keep their own state across navigation.
 */
class SetupController internal constructor(private val ctx: Context, private val scope: CoroutineScope) {
    private val secrets = SecretStore(ctx)
    private val account = TwitchSetup(ctx, scope, secrets, { snackbar = it }) {
        if (blocker == null) startGoLive()
    }
    private val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val pairingStore = BrbPairingStore(secrets)
    private val session = SessionStore(ctx)
    private val djiScanner = DjiScanner(ctx)

    // Wired by rememberSetupController to activity-result launchers.
    internal var launchPermissions: (Array<String>) -> Unit = {}
    internal var launchDjiPermissions: (Array<String>) -> Unit = {}
    internal var launchQrScan: () -> Unit = {}
    internal var launchHelperPermissions: (Array<String>) -> Unit = {}
    /** Whether the activity is at least STARTED: Android 12+ refuses a foreground service started from the background. */
    internal var isStarted: () -> Boolean = { true }

    /**
     * Secret-backed fields (stream key, camera Wi-Fi, pairing, tip tokens, overlay URL) load off the main thread at
     * start-up: each is a Keystore decrypt, and there are several. The screens wait for this (a frame or two).
     */
    var loaded by mutableStateOf(false); private set

    // Twitch
    val signInAvailable get() = account.signInAvailable
    val signIn get() = account.signIn
    val signInError get() = account.signInError
    var useKey by mutableStateOf(!signInAvailable || prefs.getBoolean("use_key", false)); private set
    var key by mutableStateOf(""); private set
    var ingest by mutableStateOf(prefs.getString("ingest", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_INGEST); private set
    /** A blank ingest field means Twitch's default (it's saved as typed, so it must never break the stream URL). */
    private val effectiveIngest: String get() = ingest.trim().ifBlank { DEFAULT_INGEST }

    val channel get() = account.channel

    // This stream
    /**
     * Test (Twitch bandwidth test, not public) is the default on every launch, deliberately: nobody goes public by
     * accident, and the Test/Live choice sits next to the button so nobody streams to no one without seeing it.
     */
    var testMode by mutableStateOf(true)
    var quality by mutableStateOf(
        Quality.entries.firstOrNull { it.name == prefs.getString("quality", null) } ?: defaultQuality(Build.VERSION.MEDIA_PERFORMANCE_CLASS),
    ); private set
    var orientation by mutableStateOf(
        StreamOrientation.entries.firstOrNull { it.name == prefs.getString("orientation", null) } ?: StreamOrientation.LANDSCAPE,
    ); private set
    private val outW: Int get() = orientation.size(quality).first
    private val outH: Int get() = orientation.size(quality).second

    /** The frame rate chosen in Settings › Video (30 or 60); 60 only runs where [can60] says so. */
    var fps by mutableIntStateOf(StreamSettings.fps(ctx)); private set
    /** Whether 60 fps can run at this quality and shape on the start camera (null until checked: [checkFps]). */
    var can60 by mutableStateOf<Boolean?>(null); private set
    /** What a stream asks for: 60 only with the phone camera; the service and engine check the phone again. */
    private val streamFps: Int get() = if (fps == 60 && cameraKind == ExternalCamera.Kind.PHONE) 60 else 30
    /** Combined connections' delay (Settings › Combine connections). */
    var delay by mutableStateOf(StreamSettings.delay(ctx)); private set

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

    // Combine connections / BRB server
    var combine by mutableStateOf(prefs.getBoolean("combine", false)); private set
    var sendToObs by mutableStateOf(prefs.getBoolean("send_to_obs", false)); private set
    var pairing by mutableStateOf<BrbPairing?>(null); private set
    private val server = ServerStatusController(
        ctx, scope, { pairing }, { combine }, { busy }, { engineRunning }, { snackbar = it },
    )
    private val connections = ConnectionSetup(
        ctx, scope, pairingStore, { launchQrScan() }, { launchHelperPermissions(it) }, { snackbar = it },
    ) { paired, udpOk ->
        pairing = paired
        changeCombine(true)
        snackbar = pairedMessage(paired, udpOk)
    }
    val pasteLink get() = connections.pasteLink
    val pairingBusy get() = connections.pairingBusy
    val pairingError get() = connections.pairingError
    val helpersOn get() = connections.helpersOn
    val helperLink get() = connections.helperLink
    val helperPassword get() = connections.helperPassword
    val deviceName get() = connections.deviceName
    val helpingHost get() = connections.helpingHost
    val helperHotspot get() = connections.helperHotspot
    val brbStatus get() = server.brbStatus
    val brbOk get() = server.brbOk
    val brbServerStatus get() = server.brbServerStatus
    val serverOnAir get() = server.serverOnAir
    val endingOnServer get() = server.endingOnServer
    val brbUdpBlocked get() = server.brbUdpBlocked

    // Going live
    var busy by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    /** The last go-live failure needs a fresh Twitch sign-in. */
    var errorNeedsSignIn by mutableStateOf(false); private set
    /** The last go-live failure was the BRB server: offer Connection settings. */
    var errorNeedsServer by mutableStateOf(false); private set
    /** Camera or mic access was refused; offer the app's system settings. */
    var permissionDenied by mutableStateOf(false); private set
    var showPermissionExplainer by mutableStateOf(false); private set

    val streamInfoOpen get() = account.streamInfoOpen
    val streamInfoBusy get() = account.streamInfoBusy
    val streamInfoError get() = account.streamInfoError
    val categoryResults get() = account.categoryResults
    val streamInfoGoesLive get() = account.streamInfoGoesLive

    // After a stream
    var unexpectedEnd by mutableStateOf<UnexpectedEnd?>(null); private set
    var recap by mutableStateOf<SessionSummary?>(null); private set
    /** Whether the most recent start was a Twitch test stream (for the live screen and the recap). */
    val lastStartWasTest: Boolean get() = prefs.getBoolean("live_test", false)
    /**
     * Whether the most recent start went through the BRB server. Only then do viewers see the BRB screen through a
     * drop; on a direct stream every drop is a real disconnect from Twitch, and the recap must say so.
     */
    val lastStartWasBonded: Boolean get() = prefs.getBoolean("live_bonded", false)

    /** One-shot message for the snackbar. */
    var snackbar by mutableStateOf<String?>(null)

    /**
     * After DONE: the recap folded into one line ("0:01:22 · no drops"), until the next stream. In memory only: it's a
     * reminder of what just happened, not a record.
     */
    var lastStream by mutableStateOf<SessionSummary?>(null); private set
    /** The bonding links the last stream used, when this app session saw it (null after a restart: unknown). */
    var recapLinks by mutableStateOf<Int?>(null); private set
    /** The last stream's support, for the recap's Thanks to; null when nobody gave or did anything. */
    var recapSupport by mutableStateOf<app.irlsupreme.service.SupportSummary?>(null); private set
    /** "Raided Sam with 34 viewers" when the last stream ended with a raid. */
    var recapRaid by mutableStateOf<String?>(null); private set
    /**
     * A clean test just ended and the bus moved to LIVE by itself: Home moves focus to "Go live now" once, then clears
     * this.
     */
    var handoffToLive by mutableStateOf(false); internal set
    /** The recap whose count-up and announcement already ran (by end time), so they play once, not on every return. */
    private var recapIntroFor = 0L
    private var engineRunning = false
    /** A stream is running on this phone (preview included). */
    val streaming: Boolean get() = engineRunning
    private var peakLinks = 0

    init {
        // A TTS reward left open by a stream Android killed is paused now, if no stream is running.
        scope.launch(Dispatchers.IO) {
            if (!StreamService.sessionActive) {
                runCatching { app.irlsupreme.service.TtsRewardUp.pauseLeftover(ctx) }
                app.irlsupreme.service.TtsPending.resume(ctx)
            }
        }
        scope.launch {
            val s = withContext(Dispatchers.IO) {
                val wifi = ExternalCamera.cameraWifi(ctx) // one read for both fields
                LoadedSecrets(
                    key = secrets.get("stream_key") ?: "",
                    camSsid = wifi?.first ?: "", camPassword = wifi?.second ?: "",
                    pairing = pairingStore.load(),
                    overlayUrl = secrets.get("overlay_url") ?: "",
                    tipsSeJwt = secrets.get("tips_se_jwt") ?: "",
                    tipsSlToken = secrets.get("tips_sl_token") ?: "",
                )
            }
            key = s.key; camSsid = s.camSsid; camPassword = s.camPassword; pairing = s.pairing
            overlayUrl = s.overlayUrl; tipsSeJwt = s.tipsSeJwt; tipsSlToken = s.tipsSlToken
            loaded = true
        }
    }

    private class LoadedSecrets(
        val key: String, val camSsid: String, val camPassword: String, val pairing: BrbPairing?,
        val overlayUrl: String, val tipsSeJwt: String, val tipsSlToken: String,
    )

    // ---- derived state ----

    /** Combine on, Twitch chosen, but neither sign-in nor a key: the BRB server keeps whatever output it has. */
    val serverDecides: Boolean
        get() = serverDecides(combine, pairing != null, sendToObs, useKey, key.isNotBlank(), signIn)

    /** The stream goes to the user's home OBS (through the paired BRB server), not Twitch. */
    val sendsToObs: Boolean get() = combine && pairing != null && sendToObs

    /** In server-decides mode, the server's own output records only: nothing reaches viewers. */
    private val serverOnlyRecords: Boolean get() = serverDecides && brbServerStatus?.outputKind == "record"

    /**
     * The server has an output of its own (set on the server) that isn't just recording, so "server decides" really
     * streams somewhere. Home then skips the sign-in welcome for this setup.
     */
    val serverHasOwnOutput: Boolean get() = serverDecides && brbServerStatus?.outputKind.let { it != null && it != "record" }

    /** Where the stream goes and how, in words: the Home Twitch row and Settings › Twitch both use this. */
    val destinationSummary: String
        get() {
            val s = signIn
            return when {
                sendsToObs -> "Through your server" + ((s as? SignIn.SignedIn)?.let { " · chat as ${it.login}" } ?: "")
                serverOnlyRecords -> if (useKey) "No stream key yet · your server would only record"
                else "Not signed in · your server would only record"
                serverDecides -> if (useKey) "No stream key, so your server's own settings" else "Your server's own settings"
                // Key mode with a sign-in: chat, alerts and mod commands follow the signed-in account, so name it.
                useKey -> when {
                    key.isBlank() -> "Stream key · not added yet"
                    s is SignIn.SignedIn -> "Stream key · chat from ${s.login}'s channel"
                    else -> "Stream key"
                }
                s is SignIn.Checking -> "Checking your account…"
                s is SignIn.SignedIn -> "Signed in as ${s.login}"
                s is SignIn.Waiting -> "Waiting for you to approve on Twitch"
                else -> "Not signed in"
            }
        }

    /** The Test/Live choice does something only when the phone tells Twitch (directly or via the server). */
    val audienceApplies: Boolean get() = !sendsToObs && !serverDecides

    /** The stream goes to the signed-in channel, so its title and category are what viewers will see. */
    val showsStreamInfo: Boolean get() = signInAvailable && signIn is SignIn.SignedIn && !useKey && !sendsToObs

    val blocker: Blocker?
        get() = if (!loaded) null else goLiveBlocker(
            combine = combine, paired = pairing != null, sendToObs = sendToObs, useKey = useKey, hasKey = key.isNotBlank(),
            signIn = signIn, serverOutput = brbServerStatus?.outputKind,
            camera = cameraKind, pocketChosen = pocketDevice != null, cameraNet = cameraNet,
            hasCameraWifi = camSsid.isNotBlank(), hotspotUp = hotspotUp,
        )

    /** Mirrors [blocker] exactly, so the button and the hint under it never disagree. */
    val canGo: Boolean get() = loaded && !busy && blocker == null

    /** A clean test's recap is on screen and the bus is on LIVE: the CTA reads "Go live now". */
    val cleanTestHandoff: Boolean
        get() = audienceApplies && !testMode && recap?.let { isCleanTest(it, lastStartWasTest) } == true

    val mainLabel: String
        get() = when {
            sendsToObs -> "Start sending to My OBS"
            testMode && audienceApplies -> "Start test"
            cleanTestHandoff -> "Go live now"
            else -> "Go live"
        }

    /** Where the pre-flight check probes (Twitch's ingest; the BRB server is probed by this controller, see [brbCheck]). */
    val checkHost: String
        get() = if (combine) pairing?.host ?: TWITCH_INGEST_HOST
        else effectiveIngest.replace("rtmps://", "https://").toUri().host ?: TWITCH_INGEST_HOST
    val checkPort: Int get() = if (combine) pairing?.port ?: 443 else 443
    val checkingBrbServer: Boolean get() = combine && pairing != null

    /** The BRB server's health for the Ready check, from the same probe as the Home Connection row (so they agree). */
    val brbCheck: BrbCheck?
        get() = if (!checkingBrbServer) null
        else server.check(checkPort)

    val rtmpUrls: List<String> get() = ExternalCamera.urls(ctx)

    // ---- actions ----

    val followAlertsNeedSignIn get() = account.followAlertsNeedSignIn
    val ttsNeedsSignIn get() = account.ttsNeedsSignIn
    val supportNeedsSignIn get() = account.supportNeedsSignIn
    internal fun reloadSignIn() = account.reloadSignIn()

    internal fun resetBrbStatus() = server.resetBrbStatus()
    internal suspend fun refreshBrbStatus(autoEnd: Boolean = true) = server.refreshBrbStatus(autoEnd)

    /** Re-checks the phone's hotspot for a Pocket 3 that joins it (it can be switched off from quick settings). */
    internal suspend fun refreshHotspot() {
        hotspotUp = if (!watchesHotspot) true
        else withContext(Dispatchers.IO) { ExternalCamera.phoneAddressFor(ctx, ExternalCamera.CameraNet.PHONE_HOTSPOT) != null }
    }

    internal val watchesHotspot: Boolean
        get() = cameraKind == ExternalCamera.Kind.POCKET && cameraNet == ExternalCamera.CameraNet.PHONE_HOTSPOT

    /** Android's hotspot settings where the device has that page, otherwise the network settings. */
    fun openHotspotSettings() {
        for (action in listOf("android.settings.TETHER_SETTINGS", Settings.ACTION_WIRELESS_SETTINGS)) {
            if (runCatching { ctx.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
        }
    }

    fun endOnServer(auto: Boolean = false) = server.endOnServer(auto)

    fun openInspector() = openUrl(ctx, TWITCH_INSPECTOR_URL)

    /**
     * After a stream ends (and at start-up): the unexpected-end explanation and the recap. [afterStream]: this app
     * session just watched the stream end, so a clean test hands on to Live (at a cold start Test stays the default).
     */
    internal fun refreshSession(afterStream: Boolean = false) {
        app.irlsupreme.service.ServerEnd.load(ctx)
        session.consumeUnexpectedEnd()?.let { unexpectedEnd = it }
        // A preview closed before going live (nothing sent, nothing wrong) has nothing to recap.
        val r = session.unseenSummary()?.takeUnless { cancelledPreview(it) }
        recap = r
        recapSupport = if (r != null) session.support() else null
        recapRaid = if (r != null) session.raidLine() else null
        recapLinks = when {
            !lastStartWasBonded -> 1
            afterStream && peakLinks > 0 -> peakLinks
            else -> null
        }
        if (r != null) lastStream = null
        if (afterStream && r != null && audienceApplies && isCleanTest(r, lastStartWasTest)) {
            testMode = false
            handoffToLive = true
        }
    }

    /** Called as the engine starts and stops; [links] is how many bonding links it has right now. */
    internal fun onEngine(running: Boolean, links: Int) {
        if (running && !engineRunning) peakLinks = 0 // a new stream counts afresh
        engineRunning = running
        if (running) peakLinks = maxOf(peakLinks, links)
    }

    /** Whether the recap ending at [endedAtMs] still has to play its count-up and announcement: true only once. */
    internal fun claimRecapIntro(endedAtMs: Long): Boolean {
        if (recapIntroFor == endedAtMs) return false
        recapIntroFor = endedAtMs
        return true
    }

    fun dismissUnexpectedEnd() { unexpectedEnd = null }
    fun dismissRecap() { lastStream = recap; session.dismissSummary(); recap = null }

    val resigningIn get() = account.resigningIn
    fun startSignIn() {
        error = null
        errorNeedsSignIn = false
        account.startSignIn()
    }

    fun cancelSignIn() = account.cancelSignIn()
    fun reopenSignInPage() = account.reopenSignInPage()
    fun signOut() = account.signOut()

    fun chooseUseKey(on: Boolean) {
        if (!account.acceptKeyMode(on)) return
        useKey = on; error = null
        prefs.edit { putBoolean("use_key", on) }
    }

    /**
     * Encrypted on disk a moment after typing stops (a Keystore round trip per keystroke made typing stutter), and
     * again at go-live. A pasted "rtmps://…/app/KEY" line keeps only the key.
     */
    fun updateKey(v: String) {
        val k = normalizeStreamKey(v)
        key = k; error = null
        writeLater("stream_key") { secrets.put("stream_key", k.trim().ifEmpty { null }) }
    }

    fun openStreamInfo() = account.openStreamInfo()
    fun dismissStreamInfo() = account.dismissStreamInfo()
    fun searchCategories(query: String) = account.searchCategories(query)
    fun saveStreamInfo(title: String, category: TwitchCategory?) = account.saveStreamInfo(title, category)
    fun continueWithoutSaving() = account.continueWithoutSaving()

    fun updateIngest(v: String) { ingest = v; prefs.edit { putString("ingest", v) } }
    fun resetIngest() = updateIngest(DEFAULT_INGEST)
    val ingestIsDefault: Boolean get() = effectiveIngest == DEFAULT_INGEST

    fun chooseQuality(q: Quality) { quality = q; prefs.edit { putString("quality", q.name) } }
    fun chooseFps(f: Int) { fps = f; StreamSettings.setFps(ctx, f) }
    fun chooseDelay(d: StreamDelay) { delay = d; StreamSettings.setDelay(ctx, d) }

    /**
     * Works out [can60] for the current quality, shape and start camera: reads the camera's and encoder's lists, off
     * the main thread. Only the phone camera films 60.
     */
    fun checkFps() {
        val w = outW
        val h = outH
        val facing = startFacing
        if (cameraKind != ExternalCamera.Kind.PHONE) { can60 = false; return }
        scope.launch {
            can60 = withContext(Dispatchers.Default) { app.irlsupreme.engine.video.CameraCapabilities.supports(ctx, facing, w, h, 60) }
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
        if (!on && wasPocket) snackbar = "Camera switched to the phone camera"
    }

    fun chooseCameraNet(n: ExternalCamera.CameraNet) { cameraNet = n; ExternalCamera.setCameraNet(ctx, n) }
    fun updateCamSsid(v: String) { camSsid = v; saveCameraWifi() }
    fun updateCamPassword(v: String) { camPassword = v; saveCameraWifi() }
    private fun saveCameraWifi() {
        val (ssid, password) = camSsid to camPassword
        writeLater("camera_wifi") { ExternalCamera.setCameraWifi(ctx, ssid, password) }
    }

    private val pendingWrites = LinkedHashMap<String, Pair<Job, () -> Unit>>()

    /**
     * Saves a typed secret once typing pauses, off the main thread: each save is a Keystore encrypt. [flushWrites]
     * runs anything still waiting when the screen goes away (rotation, leaving the app) or before going live.
     */
    private fun writeLater(tag: String, write: () -> Unit) {
        pendingWrites.remove(tag)?.first?.cancel()
        val job = scope.launch {
            delay(WRITE_DELAY_MS)
            pendingWrites.remove(tag)
            withContext(Dispatchers.IO) { write() }
        }
        pendingWrites[tag] = job to write
    }

    internal fun flushWrites() {
        val waiting = pendingWrites.values.toList()
        pendingWrites.clear()
        waiting.forEach { (job, write) -> job.cancel(); write() }
        app.irlsupreme.service.AlsoStreamTo.flush(ctx)
    }

    private val djiPermissions = buildList {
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

    fun changeCombine(on: Boolean) { combine = on; error = null; errorNeedsServer = false; prefs.edit { putBoolean("combine", on) } }

    var weakSignalScreen by mutableStateOf(prefs.getBoolean("weak_signal_screen", true)); private set

    // Mod remote: the link comes from the paired server.
    var remoteLink by mutableStateOf<String?>(null); private set
    var remoteError by mutableStateOf<String?>(null); private set
    fun loadRemoteLink() = remoteCall { it.remoteLink() }
    fun resetRemoteLink() = remoteCall { it.resetRemote() }
    private fun remoteCall(op: (BrbClient) -> String) {
        val p = pairing ?: return
        remoteError = null
        scope.launch {
            try {
                remoteLink = withContext(Dispatchers.IO) { op(BrbClient(p)) }
            } catch (e: java.io.IOException) {
                remoteError = (e as? BrbException)?.message ?: "Can't reach your server right now."
            }
        }
    }
    var readAloud by mutableStateOf(
        app.irlsupreme.service.ReadAloud.entries.firstOrNull { it.name == prefs.getString("read_aloud", null) } ?: app.irlsupreme.service.ReadAloud.OFF,
    ); private set
    fun changeReadAloud(r: app.irlsupreme.service.ReadAloud) { readAloud = r; prefs.edit { putString("read_aloud", r.name) } }

    // Overlays
    var overlays by mutableStateOf(app.irlsupreme.service.OverlayStore.load(ctx)); private set
    var overlayImageStamp by androidx.compose.runtime.mutableLongStateOf(app.irlsupreme.service.OverlayStore.imageFile(ctx).lastModified()); private set
    internal var launchImagePick: () -> Unit = {}
    // Loaded off the main thread in init, like the other secrets.
    var overlayUrl by mutableStateOf(""); private set
    var tipsSeJwt by mutableStateOf(""); private set
    var tipsSlToken by mutableStateOf(""); private set
    fun changeTipsSeJwt(v: String) { tipsSeJwt = v; writeLater("tips_se_jwt") { secrets.put("tips_se_jwt", v.trim().ifEmpty { null }) } }
    fun changeTipsSlToken(v: String) { tipsSlToken = v; writeLater("tips_sl_token") { secrets.put("tips_sl_token", v.trim().ifEmpty { null }) } }
    fun changeOverlayUrl(v: String) { overlayUrl = v; writeLater("overlay_url") { app.irlsupreme.service.OverlayStore.setBrowserUrl(ctx, v) } }

    fun updateOverlays(s: app.irlsupreme.service.OverlaySettings) { overlays = s; app.irlsupreme.service.OverlayStore.save(ctx, s) }
    fun pickOverlayImage() = launchImagePick()
    internal fun onImagePicked(uri: Uri?) {
        uri ?: return
        scope.launch {
            val ok = withContext(Dispatchers.IO) { app.irlsupreme.service.OverlayStore.setImage(ctx, uri) }
            if (!ok) { snackbar = "Couldn't use that image."; return@launch }
            overlayImageStamp = app.irlsupreme.service.OverlayStore.imageFile(ctx).lastModified()
            updateOverlays(overlays.copy(imageOn = true))
        }
    }
    fun removeOverlayImage() {
        app.irlsupreme.service.OverlayStore.clearImage(ctx)
        overlayImageStamp = 0L
        updateOverlays(overlays.copy(imageOn = false))
    }
    fun changeWeakSignalScreen(on: Boolean) { weakSignalScreen = on; prefs.edit { putBoolean("weak_signal_screen", on) } }

    fun changeSendToObs(on: Boolean) { sendToObs = on; prefs.edit { putBoolean("send_to_obs", on) } }

    fun scanPairingCode() = connections.scanPairingCode()
    internal fun onQrScanned(contents: String?) = connections.onQrScanned(contents)
    internal fun onHelperPermissions() = connections.onHelperPermissions()
    fun changeHelpersOn(on: Boolean) = connections.changeHelpersOn(on)
    fun changeHelperHotspot(on: Boolean) = connections.changeHelperHotspot(on)
    fun newHelperCode() = connections.newHelperCode()
    fun scanHelperCode() = connections.scanHelperCode()
    fun useHelperLink(link: String) = connections.useHelperLink(link)
    fun useMoblinStreamer(password: String, address: String) = connections.useMoblinStreamer(password, address)
    fun startHelping() = connections.startHelping()
    fun stopHelping() = connections.stopHelping()
    fun updatePasteLink(v: String) = connections.updatePasteLink(v)
    fun confirmPairing(link: String) = connections.confirmPairing(link)

    /** What pairing changed, from where streams will actually go now (not a promise that they go to Twitch). */
    private fun pairedMessage(p: BrbPairing, udpOk: Boolean): String = when {
        !udpOk -> "Paired, but UDP port ${p.port} looks blocked. Allow UDP ${p.port} in your server's firewall " +
            "(and your provider's security list) or streams won't connect."
        sendToObs -> "Paired with ${p.label}. Combine connections is on; streams go to your home OBS through it."
        (signIn is SignIn.SignedIn && !useKey) || (useKey && key.isNotBlank()) ->
            "Paired with ${p.label}. Combine connections is on; streams go to Twitch through it."
        else -> "Paired with ${p.label}. Sign in to Twitch (or add a stream key) to go live through it."
    }

    fun cancelPairing() = connections.cancelPairing()

    fun forgetServer() { pairingStore.clear(); pairing = null; resetBrbStatus() }

    // ---- going live ----

    private fun needsLocalNetwork() = cameraKind != ExternalCamera.Kind.PHONE ||
        (combine && helpersOn) || localEndpoint(checkHost)

    private fun neededPermissions() = buildList {
        if (Build.VERSION.SDK_INT >= 37 && needsLocalNetwork()) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
        add(Manifest.permission.CAMERA)
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        if (cameraKind == ExternalCamera.Kind.POCKET) addAll(djiPermissions)
        if (combine && helpersOn && helperHotspot) addAll(connections.hostPermissions)
    }.distinct()

    /**
     * The main button. A public stream to the signed-in channel first shows its title and category (so a first public
     * stream doesn't land in last week's game); then camera/mic access is explained once before Android's prompts.
     */
    fun onMainButton() {
        error = null; errorNeedsSignIn = false; errorNeedsServer = false; permissionDenied = false
        // The button is disabled while blocked; this guards a tap that lands as the state changes (a key just cleared).
        if (busy || blocker != null) return
        if (showsStreamInfo && audienceApplies && !testMode) { account.showStreamInfo(goesLive = true); return }
        startGoLive()
    }

    private fun startGoLive() {
        val missing = neededPermissions().filterNot { hasPermission(ctx, it) }
        when {
            missing.isEmpty() -> goLive()
            !prefs.getBoolean("perm_explained", false) &&
                (Manifest.permission.CAMERA in missing || Manifest.permission.RECORD_AUDIO in missing) -> showPermissionExplainer = true
            else -> launchPermissions(missing.toTypedArray())
        }
    }

    fun confirmPermissionExplainer() {
        showPermissionExplainer = false
        prefs.edit { putBoolean("perm_explained", true) }
        launchPermissions(neededPermissions().filterNot { hasPermission(ctx, it) }.toTypedArray())
    }

    fun dismissPermissionExplainer() { showPermissionExplainer = false }

    internal fun onPermissions(result: Map<String, Boolean>) {
        fun granted(p: String) = result[p] ?: hasPermission(ctx, p)
        when {
            !granted(Manifest.permission.CAMERA) || !granted(Manifest.permission.RECORD_AUDIO) -> {
                error = "Camera and microphone access are needed to go live."; permissionDenied = true
            }
            Build.VERSION.SDK_INT >= 37 && needsLocalNetwork() && !granted(Manifest.permission.ACCESS_LOCAL_NETWORK) -> {
                error = "Allow Nearby devices to connect to your local network."; permissionDenied = true
            }
            // Without these the Pocket can't be found or started, and the stream would fail after it went on air.
            cameraKind == ExternalCamera.Kind.POCKET && djiPermissions.any { !granted(it) } -> {
                error = "Allow Nearby devices so Fullbars can start your Pocket 3."; permissionDenied = true
            }
            else -> goLive()
        }
    }

    fun openAppSettings() {
        ctx.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** The last stream went to the streamer's own OBS ("My OBS"), which does the broadcasting to Twitch. */
    val lastStartWasObs: Boolean get() = prefs.getBoolean("live_obs", false)

    /**
     * Starts the stream service, or says why not. Android 12+ throws when a foreground service is started while the
     * app is in the background, which can happen after a slow server call if the user switched apps meanwhile.
     */
    private fun startService(start: () -> Unit) {
        if (!isStarted()) { error = BACKGROUND_START; return }
        try {
            start()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "service start refused: ${e.javaClass.simpleName}")
            error = BACKGROUND_START
        } catch (e: SecurityException) {
            Log.w(TAG, "service start refused: ${e.javaClass.simpleName}")
            error = "Android didn't let Fullbars start the stream. Check the app's permissions and try again."
            permissionDenied = true
        }
    }

    /** A Twitch failure at go-live, in plain words; "sign in again" when the account needs it. */
    private fun onTwitchFailure(e: TwitchException) {
        Log.w(TAG, "go live: ${e.message}")
        if (e is TwitchException.SignInRequired || e is TwitchException.Unauthorized) {
            account.invalidate()
            errorNeedsSignIn = true
        }
        error = e.userMessage()
    }

    /** The BRB server didn't answer (or refused): the Home row turns red and the error offers Connection settings. */
    private fun onBrbFailure(e: java.io.IOException) {
        Log.w(TAG, "go live: BRB server: ${e.javaClass.simpleName}")
        server.unreachable()
        errorNeedsServer = true
        error = (e as? BrbException)?.message
            ?: "Couldn't reach your server. Try again, or turn off Combine connections to go live straight to Twitch."
    }

    private fun goLive() {
        if (busy || StreamService.sessionActive || endingOnServer) return
        error = null
        flushWrites()
        val plan = PreviewPlan(
            pairedServer = pairing, combine = combine, obs = sendToObs, signedIn = signIn is SignIn.SignedIn,
            useKey = useKey, key = key.trim(), ingest = effectiveIngest, testMode = testMode,
            width = outW, height = outH, bitrate = quality.bitrate, fps = streamFps,
        )
        plan.problem()?.let { error = it; return }
        val extras = if (combine && !plan.audience.test) AlsoStreamTo.toSend(ctx) else emptyList()
        val offerSignIn = !useKey && signInAvailable
        busy = true
        scope.launch {
            try {
                val start = plan.prepare(ctx, secrets, extras, account::updateChannel, server::update)
                if (start == null) {
                    error = "Your server would only record. Sign in to Twitch or add a stream key first."
                    errorNeedsSignIn = offerSignIn
                } else startService(start)
            } catch (e: TwitchException) {
                onTwitchFailure(e)
            } catch (e: java.io.IOException) {
                when {
                    plan.server != null -> onBrbFailure(e)
                    plan.route == GoLiveRoute.DIRECT_SIGNED_IN -> {
                        Log.w(TAG, "go live: ${e.javaClass.simpleName}")
                        error = "Couldn't reach Twitch. Check your connection and try again."
                    }
                    else -> goLiveFailed(e)
                }
            } catch (e: Exception) {
                goLiveFailed(e)
            } finally {
                busy = false
            }
        }
    }

    /**
     * Go live failed in a way nothing above expected (the phone's Keystore refusing to save the key, an answer that
     * couldn't be read): an error on Home, where the app used to close instead.
     */
    private fun goLiveFailed(e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        Log.w(TAG, "go live: ${e.javaClass.simpleName}")
        error = if (e is java.security.GeneralSecurityException || e is java.security.ProviderException) {
            "This phone couldn't save your stream key just now. Try again; restarting the phone usually clears it."
        } else {
            "Something went wrong starting the stream. Try again."
        }
    }

    private companion object {
        const val WRITE_DELAY_MS = 400L
        const val BACKGROUND_START = "Go live didn't start because the app was in the background. Tap again."
    }
}

internal fun hasPermission(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
