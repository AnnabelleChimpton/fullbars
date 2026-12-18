package app.irlsupreme.service

import androidx.core.content.edit
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import app.irlsupreme.engine.CameraInput
import app.irlsupreme.engine.OutputTarget
import app.irlsupreme.engine.Scene
import app.irlsupreme.engine.SessionSummary
import app.irlsupreme.engine.StreamConfig
import app.irlsupreme.engine.video.BrandType
import app.irlsupreme.engine.video.SlateAudio
import app.irlsupreme.engine.video.Slates
import app.irlsupreme.twitch.ChatCommand
import app.irlsupreme.twitch.ChatCommandParser
import app.irlsupreme.twitch.ChatConnectionState
import app.irlsupreme.twitch.SubscriptionStatus
import app.irlsupreme.twitch.CommandResult
import app.irlsupreme.twitch.TwitchException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import app.irlsupreme.engine.EngineState
import app.irlsupreme.engine.StreamEngine
import app.irlsupreme.ui.MainActivity
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service that owns the [StreamEngine] for the whole stream, so the stream outlives the UI, which is only
 * a thin client. Holds a partial wake lock and two Wi-Fi locks while live ([WifiLocks]): low latency, which only acts
 * with the screen on and the app in front, and high performance, which keeps Wi-Fi out of power save with the screen
 * off on Android 12 and 13. Started from the visible activity, as Android 14+ requires for camera/microphone
 * foreground services. While live it also tells the engine the battery level and temperature every 10 s and passes on
 * Android's thermal status changes the moment they happen.
 *
 * Starting and stopping the engine take seconds (render setup, waiting for an RTMP camera, the SRT goodbye grace,
 * thread joins), so they run on [engineExec], one at a time and in order; the main thread only flips [live] and
 * starts or stops the side features (hotspot, Pocket, chat, overlays, alerts). Side features never take the stream
 * down: a coroutine that fails is logged by [scope]'s handler, and chat that stops for good just says so.
 */
class StreamService : Service() {
    inner class LocalBinder : Binder() {
        val engine: StreamEngine get() = this@StreamService.engine
    }

    lateinit var engine: StreamEngine
        private set
    private val binder = LocalBinder()
    private val wakeLock by lazy { SessionWakeLock(this, "irlsupreme:stream") { live } }
    private var wifiLocks: WifiLocks? = null
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e(TAG, "a side feature failed; the stream goes on", e) },
    )
    private var twitchJob: Job? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /** engine.start and engine.stop, off the main thread and in the order asked. */
    private val engineExec = Executors.newSingleThreadExecutor { Thread(it, "stream-engine") }

    // Main thread only.
    /** A stream is wanted: from Go live until End (or a failed start). */
    private var live = false
    /** An engine stop is under way; the service goes once it's done. */
    private var ending = false
    /** Bumped on every start and stop, so work posted back for an older one is dropped. */
    private var generation = 0
    /** When this stream started: names its session log, which a late end-request retry writes to. */
    private var startedAtMs = 0L
    private var destroyed = false

    override fun onCreate() {
        super.onCreate()
        // Alerts, chat and the scene cards are drawn in the bundled faces; load them before anything draws.
        BrandType.load(applicationContext)
        EmoteCache.init(applicationContext)
        engine = StreamEngine(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val preview = intent.getBooleanExtra(EXTRA_PREVIEW, false)
                goForeground(preview) // within moments of startForegroundService, whatever happens next
                if (live) { Log.i(TAG, "already live; ignoring a second Go live"); return START_NOT_STICKY }
                val bondHost = intent.getStringExtra(EXTRA_BOND_HOST)
                val url = intent.getStringExtra(EXTRA_URL)
                if (bondHost == null && url == null) return stopAndForget(EndReason.USER) // not live: just goes
                // Only the accepted intent owns the live label. A duplicate start cannot relabel this preview.
                if (intent.hasExtra(EXTRA_TEST)) {
                    getSharedPreferences("settings", MODE_PRIVATE).edit {
                        putBoolean("live_test", intent.getBooleanExtra(EXTRA_TEST, false))
                        putBoolean("live_obs", intent.getBooleanExtra(EXTRA_OBS, false))
                        putBoolean("live_bonded", bondHost != null)
                    }
                }
                acquireLocks()
                val startMs = SessionStore(this).markLive()
                startedAtMs = startMs
                live = true
                sessionActive = true
                ending = false
                val gen = ++generation
                alertsShown.set(0)
                val log = SessionLog(SessionLog.dir(filesDir), startMs, onError = { Log.w(TAG, "session log stopped: $it") })
                    .also { sessionLog = it }
                val broadcasterId = intent.getStringExtra(EXTRA_BROADCASTER_ID)
                // Before the engine starts: it reports its frame-rate fallback while starting.
                startEvents(log)
                engineExec.execute {
                    // The scene cards as the streamer set them, read fresh: the stream and the slates sent to the BRB
                    // server draw them from here, even when no activity ran first.
                    CardStore.apply(this)
                    AlertStyles.apply(this)
                    AlertOptionsStore.state(this)
                    // Built here: the helper password and camera settings are Keystore reads.
                    val target = if (bondHost != null) {
                        StreamRules.bonded(
                            bondHost, intent.getIntExtra(EXTRA_BOND_PORT, 5000), intent.getStringExtra(EXTRA_BOND_STREAM_ID) ?: "live",
                            intent.getStringExtra(EXTRA_BOND_PASSPHRASE), StreamSettings.delay(this), Helpers.hosting(this),
                        )
                    } else {
                        OutputTarget.Rtmp(url!!)
                    }
                    val choices = StreamChoices(
                        width = intent.getIntExtra(EXTRA_WIDTH, 1920),
                        height = intent.getIntExtra(EXTRA_HEIGHT, 1080),
                        bitrate = intent.getIntExtra(EXTRA_BITRATE, 6_000_000),
                        fps = intent.getIntExtra(EXTRA_FPS, 30),
                        camera = ExternalCamera.input(this),
                        autoWeakSignal = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("weak_signal_screen", true),
                        mic = MicSettings.current(this),
                        audio = StreamSettings.audio(this),
                        avOffsetMs = StreamSettings.avOffsetMs(this),
                        autoLipSync = StreamSettings.autoLipSync(this),
                        channelLogin = channelLogin(),
                    )
                    // 60 fps only for the phone camera, where its camera and encoder carry it (the engine checks again).
                    val fps = StreamRules.fps(choices.fps, choices.camera is CameraInput.Phone) {
                        app.irlsupreme.engine.video.CameraCapabilities.supports(this, CameraPrefs.startFacing(this), choices.width, choices.height, 60)
                    }
                    val config = StreamRules.config(target, choices, fps)
                        .copy(startInPreview = preview, captions = CaptionSettings.current(this).options())
                    SessionLogText.startLines(sessionStart(config, choices.fps)).forEach(log::essential)
                    if (target is OutputTarget.Bonded) BrbStream.current(this)?.let { log.essential("server session $it") }
                    // The battery as the stream starts, for the recap's battery per hour and the heat ladder's floor.
                    readBattery()
                    // Open the side the streamer starts on, so the engine's own 60 fps check reads that camera (and
                    // the camera isn't reopened a moment after going live).
                    if (choices.camera is CameraInput.Phone) engine.setCameraFacing(CameraPrefs.startFacing(this))
                    val started = try {
                        engine.start(config)
                    } catch (t: Throwable) {
                        Log.e(TAG, "engine start failed", t)
                        log.essential("engine start threw ${t.javaClass.simpleName}: ${t.message}")
                        runCatching { engine.stop() } // whatever got built
                        false
                    }
                    if (started) {
                        startedTarget = config.target
                        log.line(if (preview) "engine started, in preview: nothing is sent until Go live" else "engine started, connecting")
                    } else {
                        log.essential("start failed: ${engine.state.value.lastError ?: "no reason given"}")
                    }
                    main.post {
                        if (gen != generation || destroyed) return@post // ended while starting; that stop is queued behind us
                        if (started) {
                            startSideFeatures(config, broadcasterId)
                            startLogging(log)
                            startDeviceWatch(log)
                        } else {
                            failedStart()
                        }
                    }
                }
            }
            ACTION_STOP -> return stopAndForget(EndReason.USER)
            ACTION_SCENE -> intent.getStringExtra(EXTRA_SCENE)
                ?.let { runCatching { Scene.valueOf(it) }.getOrNull() }
                ?.let { engine.setScene(it) }
            ACTION_MIC -> engine.setMicMuted(intent.getBooleanExtra(EXTRA_MUTED, false))
            ACTION_GO_LIVE -> {
                val scene = intent.getStringExtra(EXTRA_SCENE)?.let { runCatching { Scene.valueOf(it) }.getOrNull() }
                val gen = generation
                engineExec.execute {
                    val went = engine.goLive(scene)
                    main.post {
                        if (gen != generation || destroyed) return@post
                        if (went) {
                            sessionLog?.essential("go live${scene?.let { " on ${it.name}" } ?: ""}")
                            goForeground(preview = false)
                        }
                    }
                }
            }
        }
        // Not sticky: Android 14+ forbids restarting camera/mic foreground services from the background anyway.
        return START_NOT_STICKY
    }

    /**
     * The signed-in Twitch login, for the scene cards' footer, or empty without a sign-in. A Keystore read
     * (blocking), so it's called on [engineExec] like the rest of the config; a failed read just leaves the footer blank.
     */
    private fun channelLogin(): String =
        runCatching { runBlocking { Twitch.get(this@StreamService).session.storedLogin() } }.getOrNull().orEmpty()

    /** The engine is up: everything around it. Main thread. */
    private fun startSideFeatures(config: StreamConfig, broadcasterId: String?) {
        val target = config.target
        stopHotspot()
        startHotspot(target)
        startOverlays(config.width, config.height)
        SupportLog.clear()
        RaidState.reset()
        HypeTrainNow.clear()
        AdBreaks.clear()
        AlertQueue.onPosted = { a -> main.post { onAlertArrived(a) } }
        altDebugJob?.cancel()
        altDebugJob = scope.launch { for (e in AltStreamDebug.events) onAltStreamEvent(e) }
        startAlerts(config.width, config.height)
        startTts()
        startTips()
        if (target is OutputTarget.Bonded) startRemote()
        if (ExternalCamera.kind(this) == ExternalCamera.Kind.POCKET) startPocket()
        broadcasterId?.let { startTwitch(it) }
        // AltStream gets the stream from the BRB server, never on a test stream (Go live sends it nowhere else then).
        if (target is OutputTarget.Bonded && !getSharedPreferences("settings", MODE_PRIVATE).getBoolean("live_test", false)) {
            AlsoStreamTo.altStreamChannel(this)?.let { startAltStream(it) }
        }
    }

    /**
     * The engine couldn't build its pipeline (its reason is in its state): not live after all. The recap says it
     * didn't start, and why, instead of showing the previous stream's.
     */
    private fun failedStart() {
        val why = engine.state.value.lastError
        Log.w(TAG, "stream didn't start: $why")
        val now = System.currentTimeMillis()
        SessionStore(this).markEnded(SessionSummary(now, now, 0, 0, 0, 0, 0, 0, why))
        stopAndForget(EndReason.FAILED_START, markEnded = false)
    }

    /**
     * What this stream was set up as, for the session log: only settings, never the stream key, URL or passwords.
     * Engine thread (the settings are disk reads).
     */
    private fun sessionStart(config: StreamConfig, requestedFps: Int): SessionStart {
        val kind = ExternalCamera.kind(this)
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).let { "${it.versionName} (${it.longVersionCode})" }
        }.getOrDefault("version unknown")
        return SessionStart(
            config = config,
            // Written by Go live just before it starts this service (the live screen's Test label reads it too).
            test = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("live_test", false),
            cameraKind = when (kind) {
                ExternalCamera.Kind.PHONE -> "phone"
                ExternalCamera.Kind.POCKET -> "DJI Pocket 3 over RTMP"
                ExternalCamera.Kind.RTMP -> "RTMP camera"
            },
            pocket = if (kind == ExternalCamera.Kind.POCKET) {
                "camera network ${ExternalCamera.cameraNet(this).name.lowercase()}, ${ExternalCamera.pocketKbps(this)} kb/s"
            } else null,
            startFacing = CameraPrefs.startFacing(this).name.lowercase(),
            mic = MicSettings.current(this),
            app = version,
            device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}",
            requestedFps = requestedFps,
            wifi = "${app.irlsupreme.dji.StationWifi.describe(this)}; ${app.irlsupreme.dji.StationWifi.concurrency(this)}",
        )
    }

    @Volatile private var sessionLog: SessionLog? = null
    private var logJob: Job? = null
    private val alertsShown = AtomicInteger()
    /** Engine thread: where the running engine streams to (null when it isn't running). */
    @Volatile private var startedTarget: OutputTarget? = null

    /**
     * While live, keeps [log] up to date: every change of health, scene, links, camera and audio as it happens (the
     * engine publishes twice a second, so a short drop between snapshots still shows), the mic and Pocket as they
     * change, and a full snapshot every [SNAPSHOT_EVERY_MS]. Main thread; runs until [stopSideFeatures].
     */
    private fun startLogging(log: SessionLog) {
        logJob?.cancel()
        val mic = MicWindow()
        val startedAt = System.currentTimeMillis()
        logJob = scope.launch {
            launch { engine.micLevel.collect { mic.add(it) } }
            // Music under the card on air, preview included.
            launch { CardMusic.follow(this@StreamService, engine) { log.line(it) } }
            launch {
                var prev: EngineState? = null
                engine.state.collect { st ->
                    SessionLogText.changes(prev, st).forEach(log::line)
                    prev = st
                }
            }
            launch {
                // Settings › Microphone and the live mic sheet write the settings; the stream follows them here, so the
                // page, the sheet and the stream never disagree.
                MicSettings.state(this@StreamService).drop(1).collect {
                    log.line("mic setting now ${micValue(it)}, input ${it.input.name.lowercase()}, low cut ${it.lowCut.name.lowercase()}, " +
                        "leveler ${if (it.voiceLeveler) "on" else "off"}, mono ${if (it.monoVoice) "on" else "off"}")
                    applyMic(it)
                }
            }
            launch {
                // Settings › Microphone › Lip sync: the stream eases to the new offset.
                StreamSettings.avOffsetState(this@StreamService).drop(1).collect { ms ->
                    log.line("lip sync offset now ${SessionLogText.signedMs(ms.toLong())}")
                    engine.setAvOffsetNs(ms * 1_000_000L)
                }
            }
            launch {
                // Captions: the live Scenes sheet's switch (or Settings) writes the setting; the stream follows here.
                CaptionSettings.state(this@StreamService).drop(1).collect { engine.setCaptions(it.options()) }
            }
            launch { PocketStatus.state.collect { s -> s?.let { log.line("pocket: ${it.label}") } } }
            launch {
                PocketScreen.on.drop(1).collect { on ->
                    pocketTime.set(System.currentTimeMillis(), on)
                    log.line(if (on) "pocket screen on" else "pocket screen off (${SessionLogText.duration(pocketTime.totalMs(System.currentTimeMillis()))} so far)")
                }
            }
            var diagnosed = false
            while (isActive) {
                delay(SNAPSHOT_EVERY_MS)
                log.line(SessionLogText.snapshot(engine.state.value, mic.take(), alertsShown.get(), screenOn, PocketScreen.on.value))
                // The audio path's finer health once ~10 s in (the stereo probe has measured by then); again at the end.
                if (!diagnosed && System.currentTimeMillis() - startedAt >= AUDIO_DIAGNOSTICS_AFTER_MS) {
                    diagnosed = true
                    engine.audioDiagnostics()?.let { log.line(it.line()) }
                }
            }
        }
    }

    /** The mic settings into the running stream (each setter is a plain write; an unchanged one does nothing). */
    private fun applyMic(p: MicPrefs) {
        engine.setMicGain(p.gainDb.toFloat())
        engine.setRawMicGain(p.rawGainDb.toFloat())
        engine.setRawMic(p.raw)
        if (!STREAM_USES_MIC_OPTIONS) return
        engine.setLowCut(p.lowCut)
        engine.setVoiceLeveler(p.voiceLeveler)
        engine.setMonoVoice(p.monoVoice)
        engine.setMicInput(p.input)
        engine.setExternalMicGain(p.externalGainDb.toFloat())
    }

    private var eventsJob: Job? = null

    /**
     * The engine's events into [log] as they happen: link events with reasons, bitrate changes (at most one a second),
     * mic input changes and notes. Subscribed at once (not when the coroutine first runs), so what the engine says
     * while starting is kept. A mic change of kind is also shown on the live screen ([MicNotice]).
     */
    private fun startEvents(log: SessionLog) {
        eventsJob?.cancel()
        val lines = EventLines()
        eventsJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            engine.events.collect { e ->
                lines.line(System.currentTimeMillis(), e)?.let(log::line)
                if (e is app.irlsupreme.engine.EngineEvent.MicInput) e.message?.let(MicNotice::post)
            }
        }
    }

    // Main thread only, while live.
    private var batteryJob: Job? = null
    private var keyframeJob: Job? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    /** The screen's state for the snapshots (any thread reads it). */
    @Volatile private var screenOn: Boolean? = null
    private val screenOffTime = TimeOn()
    private val pocketTime = TimeOn()

    /**
     * The phone around the stream: battery level and temperature into the engine every [BATTERY_EVERY_MS], Android's
     * thermal status changes straight to the ladder (it steps up at once instead of at its next tick), and the screen
     * going on and off into [log] (Wi-Fi power save with the screen off shows in the links' RTT next to it).
     */
    private fun startDeviceWatch(log: SessionLog) {
        stopDeviceWatch()
        val now = System.currentTimeMillis()
        val pm = getSystemService(PowerManager::class.java)
        val interactive = pm.isInteractive
        screenOn = interactive
        screenOffTime.reset(now, on = !interactive)
        pocketTime.reset(now, on = PocketScreen.on.value)
        batteryJob = scope.launch {
            while (isActive) {
                readBattery()
                delay(BATTERY_EVERY_MS)
            }
        }
        thermalListener = PowerManager.OnThermalStatusChangedListener { status -> engine.onThermalStatusChanged(status) }
            .also { l -> runCatching { pm.addThermalStatusListener(ContextCompat.getMainExecutor(this), l) } }
        screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val on = intent.action == Intent.ACTION_SCREEN_ON
                if (screenOn == on) return
                screenOn = on
                val t = System.currentTimeMillis()
                screenOffTime.set(t, !on)
                log.line(if (on) "screen on" else "screen off")
            }
        }.also { r ->
            val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
            ContextCompat.registerReceiver(this, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        if (startedTarget is OutputTarget.Bonded) startKeyframeBackstop(log)
        startWifiWatch(log)
    }

    /**
     * The phone's own Wi-Fi (the station) into [log] when its frequency changes: a roam to another channel, a drop, a
     * new network. Only frequencies, never names ([app.irlsupreme.dji.StationWifi]). The hotspot isn't restarted to
     * follow it: that would knock the camera and helpers off mid-stream for a guess. Main thread.
     */
    private fun startWifiWatch(log: SessionLog) {
        val cm = getSystemService(ConnectivityManager::class.java)
        var last = app.irlsupreme.dji.StationWifi.describe(this)
        fun check() {
            val now = app.irlsupreme.dji.StationWifi.describe(this)
            if (now != last) { last = now; log.line("wifi: now $now"); pocket?.stationChanged() }
        }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = check()
            // Also every signal change: only a different frequency or set of networks is logged.
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = check()
            // The lost network can still be listed for a moment: look again shortly after. The Pocket hears now: Android
            // may already be moving the hotspot off the band the station kept it on.
            override fun onLost(network: Network) {
                pocket?.stationChanged()
                main.postDelayed({ if (wifiCallback === this) check() }, 1_000)
            }
        }
        // Wi-Fi without internet too: it shares the radio with the hotspot all the same.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { cm.registerNetworkCallback(request, cb, main) }
            .onSuccess { wifiCallback = cb }
            .onFailure { Log.w(TAG, "wifi watch failed: ${it.javaClass.simpleName}") }
    }

    private fun stopDeviceWatch() {
        batteryJob?.cancel(); batteryJob = null
        keyframeJob?.cancel(); keyframeJob = null
        thermalListener?.let { l -> runCatching { getSystemService(PowerManager::class.java).removeThermalStatusListener(l) } }
        thermalListener = null
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
        wifiCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        wifiCallback = null
    }

    /** The battery's level, temperature and charging into the engine. A failed read leaves them unknown. */
    private fun readBattery() {
        runCatching {
            val bm = getSystemService(BatteryManager::class.java)
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 } ?: -1
            // The sticky battery broadcast: no receiver needed, just its last value.
            val sticky = ContextCompat.registerReceiver(this, null, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
            val tenths = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
            engine.setBattery(pct, bm.isCharging, if (tenths == Int.MIN_VALUE) Float.NaN else tenths / 10f)
        }.onFailure { Log.w(TAG, "battery read failed: ${it.javaClass.simpleName}") }
    }

    /**
     * Combined connections: the paired server's keyframe backstop ([KeyframeBackstop]). While its slate is on air the
     * status is polled every 400 ms, and the encoder asked for a keyframe when the server waits for one. The same
     * status carries the server's slate checks: they are logged, and a refused or mismatched slate is sent again
     * ([SlateRetry]).
     */
    private fun startKeyframeBackstop(log: SessionLog) {
        keyframeJob?.cancel()
        keyframeJob = scope.launch {
            val pairing = BrbPairingStore(SecretStore(this@StreamService)).load() ?: return@launch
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
     * Why a stream ended, for the session log. [deliberate]: someone chose to end it, so the BRB server is told
     * ([BrbClient.end]) and stops the Twitch output instead of waiting for a reconnect. A mod's !end counts: it's as
     * deliberate as the streamer's own hold-to-end, and viewers should see the stream end, not a Signal lost screen.
     */
    private enum class EndReason(val words: String, val deliberate: Boolean) {
        USER("you ended the stream", true),
        MOD("a mod ended the stream from chat (!end)", true),
        FAILED_START("the stream didn't start", false),
        SYSTEM("Android stopped the service while live", false),
        RAID("the stream ended after a raid", true),
        REMOTE("a mod ended the stream from the mod remote", true),
    }

    /**
     * Engine thread, before the engine stops: tells the paired BRB server this end is on purpose, so it ends the Twitch
     * output (and every Also stream to output) when the session closes instead of holding the slate as for a dropout.
     * Over the stream's own warm connection, so it's one round trip, not a fresh TLS handshake on a busy uplink. If it
     * doesn't get through, the end is marked unconfirmed (Home and the end card say so) and [ServerEnd] keeps trying.
     * [stream] and [epoch] are read when the end was decided, so a stream started since can't take their place.
     */
    private fun tellServerEnded(log: SessionLog?, stream: String?, epoch: Int, startMs: Long) {
        if (startedTarget !is OutputTarget.Bonded || !engine.state.value.running) return
        val t0 = System.nanoTime()
        val u = ServerEnd.Unconfirmed(startMs, stream, System.currentTimeMillis(), BrbStream.pin(this))
        ServerEnd.pending(this, u, epoch)
        val result = runCatching {
            val pairing = BrbPairingStore(SecretStore(this)).load() ?: throw BrbException("no paired BRB server")
            if (!u.matches(pairing.pin, stream)) throw BrbException("pairing changed")
            brbClient(pairing).end(timeoutMs = EndRetry.FIRST_TRY_MS, stream = stream)
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        result.onSuccess { accepted ->
            if (!accepted) {
                log?.line("End rejected as stale. Check the current output.")
                return@onSuccess
            }
            ServerEnd.confirmed(this, u)
            log?.line("told the BRB server this end is deliberate ($ms ms)")
        }.onFailure { e ->
            Log.w(TAG, "BRB server end not confirmed: ${e.javaClass.simpleName}: ${e.message}")
            log?.line("couldn't tell the BRB server this end is deliberate ($ms ms): ${e.javaClass.simpleName}: ${e.message}; trying again until it does")
            ServerEnd.retry(this, u, epoch)
        }
    }

    /**
     * While live via Twitch sign-in: run chat for the ticker, apply mods' chat commands (so mods can switch scenes
     * while the streamer's hands are full), and validate the token hourly (a Twitch requirement for apps using OAuth
     * tokens). Chat that ends for good (sign-in revoked, password changed, refresh refused) turns chat off for this
     * stream; the stream goes on.
     */
    private fun startTwitch(broadcasterId: String) {
        twitchJob?.cancel()
        val twitch = Twitch.get(this)
        val hints = HintCooldown()
        twitchJob = scope.launch {
            launch {
                twitch.chat.state.collect { st ->
                    if (st is ChatConnectionState.Stopped) Log.w(TAG, "chat stopped: ${st.reason}")
                    ChatFeed.setStatus(ModReplies.chatStatus(st))
                }
            }
            launch {
                while (isActive) {
                    delay(60 * 60_000L)
                    runCatching { twitch.session.validate() }
                }
            }
            launch {
                twitch.chat.alerts.collect { AlertQueue.post(it) }
            }
            // What a mod takes out of chat leaves the phone's chat and, above all, the stream's: a deleted message
            // used to stay drawn into the video for up to a minute.
            launch {
                twitch.chat.moderation.collect { m ->
                    when (m) {
                        is app.irlsupreme.twitch.ChatModeration.MessageDeleted -> ChatFeed.remove(m.messageId)
                        is app.irlsupreme.twitch.ChatModeration.UserCleared -> ChatFeed.removeUser(m.userId)
                        app.irlsupreme.twitch.ChatModeration.ChatCleared -> ChatFeed.clear(ChatPlatform.TWITCH)
                    }
                }
            }
            launch { runTtsTwitch(twitch) }
            // Which alerts Twitch will actually send this stream: in the log, so a missing follow alert has a reason.
            launch {
                var logged = mapOf<String, SubscriptionStatus>()
                twitch.chat.alertSubscriptions.collect { a ->
                    val now = linkedMapOf(
                        "subs, gifts and raids" to a.notifications, "follows" to a.follows, "your raids" to a.raids,
                        "bits and Power-ups" to a.bits, "hype trains" to a.hypeTrain, "channel points rewards" to a.rewards,
                        "ad breaks" to a.ads, "deleted messages" to a.moderation,
                    )
                    for ((what, st) in now) if (st !is SubscriptionStatus.Pending && logged[what] != st) sessionLog?.line("alerts: $what ${subscriptionWords(st)}")
                    logged = now
                }
            }
            launch {
                twitch.chat.hypeTrain.collect { t ->
                    HypeTrainNow.set(t)
                    if (t != null && t.ended) launch { delay(HypeTrainNow.ENDED_SHOWN_MS); HypeTrainNow.clearEnded(t.id) }
                }
            }
            launch {
                twitch.chat.adBreaks.collect { ad ->
                    AdBreaks.started(ad, System.currentTimeMillis())
                    sessionLog?.line("ad break: ${ad.durationSeconds} s" + if (ad.automatic) " (automatic)" else "")
                    app.irlsupreme.ui.theme.FbHaptics.play(this@StreamService, app.irlsupreme.ui.theme.HapticPattern.TOGGLE)
                }
            }
            launch { runRaids(twitch, broadcasterId) }
            // Shoutouts for raiders, from the Support list: the streamer's message in chat, and Twitch's own card (which
            // needs a live stream, and is allowed once every 2 minutes, the same channel once an hour).
            launch {
                for (id in SupportLog.shoutoutRequests) {
                    val e = SupportLog.entries.value.firstOrNull { it.id == id } ?: continue
                    val toId = e.userId ?: continue
                    if (e.shoutedOut) continue
                    val chatSent = ShoutoutText.of(e, RaidSettings.shoutoutMessage(this@StreamService))?.let { text ->
                        runCatching { twitch.chat.sendChatMessage(broadcasterId, broadcasterId, text).isSent }.getOrDefault(false)
                    }
                    val refused = try {
                        twitch.shoutout(toId); null
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: TwitchException) {
                        sessionLog?.line("shoutout: Twitch answered ${ex.javaClass.simpleName}" + ((ex as? TwitchException.Api)?.status?.let { " $it" } ?: ""))
                        app.irlsupreme.twitch.shoutoutRefusal(ex)
                    }
                    SupportLog.markShoutedOut(id, sent = chatSent == true || refused == null, note = refused?.let { shoutoutNote(it, chatSent == true) })
                    sessionLog?.line(
                        "shoutout: chat " + when (chatSent) { null -> "off"; true -> "sent"; false -> "not sent" } +
                            "; Twitch's card " + (refused?.let { "refused (${it.name.lowercase()})" } ?: "sent"),
                    )
                    delay(THANKS_GAP_MS)
                }
            }
            // Thank-yous asked for from the Support list (or automatic ones), one every 2 s so chat isn't flooded.
            launch {
                SupportLog.canThank.value = true
                try {
                    for (id in SupportLog.thankRequests) {
                        val e = SupportLog.entries.value.firstOrNull { it.id == id } ?: continue
                        if (e.thanked) continue
                        val text = ThankText.of(e, ThankSettings.template(this@StreamService)) ?: continue
                        val sent = runCatching { twitch.chat.sendChatMessage(broadcasterId, broadcasterId, text).isSent }.getOrDefault(false)
                        if (sent) SupportLog.markThanked(id)
                        sessionLog?.line("thanks: " + if (sent) "sent" else "not sent")
                        delay(THANKS_GAP_MS)
                    }
                } finally {
                    SupportLog.canThank.value = false
                }
            }
            try {
                twitch.chat.messages(broadcasterId).collect { msg ->
                    if (msg.messageType == "bits_badge_tier" && msg.notice != null) {
                        SupportLog.add(SupportWords.badge(msg.messageId, msg.chatterDisplayName, msg.notice!!, System.currentTimeMillis()))
                    }
                    val result = ChatCommandParser.parse(msg, ModSettings.policy(this@StreamService))
                    ChatFeed.add(msg, isCommand = result is CommandResult.Accepted)
                    readAloud(msg, result is CommandResult.Accepted)
                    val reply = when (result) {
                        is CommandResult.Accepted -> apply(result.command)?.let { "[${result.issuedByLogin}] $it" }
                        // A mod's typo ("!end" without the confirm word): tell them, but not on every repeat.
                        is CommandResult.Invalid -> if (hints.allow(result.command, System.currentTimeMillis())) "[${msg.chatterLogin}] ${result.hint}" else null
                        else -> null
                    }
                    if (reply != null) launch {
                        runCatching { twitch.chat.sendChatMessage(broadcasterId, broadcasterId, reply) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TwitchException) {
                Log.w(TAG, "chat ended for this stream: ${e.javaClass.simpleName}: ${e.message}")
                ChatFeed.setStatus(ModReplies.CHAT_OFF)
            }
        }
    }

    private var altStreamJob: Job? = null
    private var altDebugJob: Job? = null
    private val altStreamChat by lazy { AltStreamChatClient() }

    /**
     * While the stream also goes to AltStream: its chat joins Twitch's on the live screen and in the stream's chat,
     * marked AltStream, and is read aloud by the same rule. Read only: mod commands and replies stay on Twitch. Its
     * support (tips, memberships, raids, rewards) shows in chat on the phone with a buzz, not as an alert on stream.
     */
    private fun startAltStream(channel: String) {
        altStreamJob?.cancel()
        altStreamJob = scope.launch {
            // The status changes in the log, without the channel name.
            launch {
                ChatFeed.altStreamStatus.collect { s ->
                    if (s != null) sessionLog?.line(
                        "AltStream chat: " + when (s) {
                            AltStreamChatClient.CONNECTED -> "connected"
                            AltStreamChatClient.RECONNECTING -> "reconnecting"
                            else -> "channel not found"
                        },
                    )
                }
            }
            altStreamChat.events(channel) { ChatFeed.setAltStreamStatus(it) }.collect { onAltStreamEvent(it) }
        }
    }

    private fun onAltStreamEvent(e: AltStreamEvent) {
        val now = System.currentTimeMillis()
        when (e) {
            // What was missed while the connection was down goes in chat quietly: no voice, no buzz.
            is AltStreamEvent.Message -> {
                ChatFeed.addLine(AltStreamLines.of(e, now))
                if (!e.missed && ChatSpeechText.shouldRead(e.text, readAloudMode(), isCommand = false, fromStreamer = e.broadcaster, trusted = e.trusted)) {
                    ChatSpeechText.utterance(e.name, e.text, null, blockedWords())?.let { chatSpeaker().say(it) }
                }
            }
            // Support goes the way Twitch's does (alert on stream, Support list, notice, buzz, recap), through
            // AlertQueue, which tells onAlertArrived. A shop purchase has no alert kind: listed and buzzed here instead.
            // What was missed while reconnecting is listed for the recap, quietly, and never drawn late on stream.
            is AltStreamEvent.Support -> {
                val s = AltStreamLines.safe(e, blockedWords())
                val alert = AltStreamAlerts.of(s)
                when {
                    s.missed -> {
                        ChatFeed.addLine(AltStreamLines.of(s, now))
                        SupportLog.add(AltStreamAlerts.entry(s, big = false, atMs = now))
                        sessionLog?.line("AltStream support (missed while reconnecting)")
                    }
                    alert != null -> AlertQueue.post(alert)
                    else -> {
                        val entry = AltStreamAlerts.entry(s, big = false, atMs = now)
                        SupportLog.add(entry)
                        ChatFeed.addSupport(entry)
                        sessionLog?.line("support: shop on AltStream")
                        app.irlsupreme.ui.theme.FbHaptics.play(this, app.irlsupreme.ui.theme.HapticPattern.ALERT)
                        if (readAloudMode() != ReadAloud.OFF) chatSpeaker().say("${entry.name} ${entry.did}")
                    }
                }
            }
            is AltStreamEvent.Delete -> ChatFeed.remove(AltStreamLines.lineId(e.targetId))
            AltStreamEvent.Clear -> ChatFeed.clear(ChatPlatform.ALTSTREAM)
        }
    }

    /**
     * The streamer's raid: requests from the live screen and mods ([RaidState.requests]), and Twitch saying it went.
     * Ends the stream by itself only after Twitch confirms a raid started here ([RaidRules.END_AFTER_MS] later, unless
     * the streamer taps Keep streaming): whether going offline during the countdown cancels a raid isn't documented.
     */
    private suspend fun runRaids(twitch: app.irlsupreme.twitch.TwitchClient, broadcasterId: String) = kotlinx.coroutines.coroutineScope {
        suspend fun chat(text: String) { runCatching { twitch.chat.sendChatMessage(broadcasterId, broadcasterId, text) } }
        suspend fun start(target: RaidTarget, fromChat: Boolean) {
            val p = RaidState.phase.value
            if (p is RaidPhase.Pending || p is RaidPhase.Starting) {
                if (fromChat) chat("A raid is already counting down. !unraid first.")
                return
            }
            RaidState.set(RaidPhase.Starting(target))
            try {
                twitch.startRaid(target.id)
                val now = System.currentTimeMillis()
                val confirmable = twitch.chat.alertSubscriptions.value.raids is SubscriptionStatus.Active
                val pending = RaidPhase.Pending(target, now, now + RaidRules.COUNTDOWN_MS, confirmable)
                RaidState.set(pending)
                sessionLog?.line("raid: started (90 s countdown${if (confirmable) "" else "; Twitch won't confirm it, so no automatic end"})")
                // Twitch should have said by now: the streamer, who may have walked off, is told firmly so they can end.
                launch {
                    delay(pending.goesAtMs + RaidRules.OVERDUE_MS - System.currentTimeMillis() + 500)
                    if (RaidState.phase.value == pending) {
                        sessionLog?.line("raid: Twitch hasn't confirmed it went; offering to end")
                        app.irlsupreme.ui.theme.FbHaptics.play(this@StreamService, app.irlsupreme.ui.theme.HapticPattern.ALERT_BIG)
                    }
                }
                if (RaidSettings.endingCard(this@StreamService)) engine.setScene(Scene.ENDING)
                RaidRules.chatMessage(RaidSettings.message(this@StreamService), target)?.let { chat(it) }
                if (fromChat) chat("Raiding ${target.name} in 90 seconds. !unraid to cancel.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: TwitchException) {
                val why = app.irlsupreme.twitch.raidRefusal(e)
                RaidState.set(RaidPhase.Failed(target, why, System.currentTimeMillis()))
                sessionLog?.line("raid: refused (${why.name.lowercase()})")
                if (fromChat) chat(RaidRules.refusalWords(why, target.name))
            }
        }
        fun went(t: RaidTarget, viewers: Int) {
                if (!t.id.startsWith("debug-")) RaidFriends.remember(this@StreamService, t)
                val now = System.currentTimeMillis()
                // Only a raid started here ends the stream by itself; one started on Twitch just offers to.
                val startedHere = RaidState.phase.value.let { it is RaidPhase.Pending && it.target.id == t.id }
                val endAt = if (startedHere) RaidRules.endAt(now, RaidSettings.autoEnd(this@StreamService)) else null
                RaidState.set(RaidPhase.Sent(t, viewers, endAt))
                sessionLog?.line("raid: sent ($viewers viewers)" + if (endAt != null) "; ending in ${RaidRules.END_AFTER_MS / 1000} s" else "")
                // The 10 s to Keep streaming start now: felt, whatever is on screen.
                if (endAt != null) app.irlsupreme.ui.theme.FbHaptics.play(this@StreamService, app.irlsupreme.ui.theme.HapticPattern.ALERT_BIG)
                if (endAt != null) launch {
                    delay(endAt - now)
                    val p = RaidState.phase.value
                    if (p is RaidPhase.Sent && p.endAtMs == endAt) main.post { stopAndForget(EndReason.RAID) }
                }
        }
        launch { twitch.chat.raidsOut.collect { out -> went(RaidTarget(out.toId, out.toLogin, out.toName), out.viewers) } }
        for (r in RaidState.requests) when (r) {
            is RaidRequest.Start -> start(r.target, fromChat = false)
            is RaidRequest.StartByLogin -> {
                val u = runCatching { twitch.userByLogin(r.login) }.getOrNull()
                if (u == null) {
                    RaidState.set(RaidPhase.Failed(null, app.irlsupreme.twitch.RaidRefusal.NOT_FOUND, System.currentTimeMillis()))
                    chat(RaidRules.refusalWords(app.irlsupreme.twitch.RaidRefusal.NOT_FOUND, r.login))
                } else {
                    start(RaidTarget(u.id, u.login, u.displayName), fromChat = true)
                }
            }
            RaidRequest.Cancel -> {
                val p = RaidState.phase.value
                if (p is RaidPhase.Pending || p is RaidPhase.Starting) {
                    runCatching { twitch.cancelRaid() }
                    RaidState.set(RaidPhase.Idle)
                    sessionLog?.line("raid: cancelled")
                }
            }
            RaidRequest.KeepStreaming -> (RaidState.phase.value as? RaidPhase.Sent)?.let {
                RaidState.set(it.copy(endAtMs = null))
                sessionLog?.line("raid: kept streaming")
            }
            // The streamer's own button: their end, not one made for them.
            RaidRequest.EndNow -> main.post { stopAndForget(EndReason.USER) }
            is RaidRequest.SimulateSent -> if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) went(r.target, r.viewers)
            RaidRequest.Dismiss -> RaidState.phase.value.let { if (it is RaidPhase.Failed || (it is RaidPhase.Sent && it.endAtMs == null)) RaidState.set(RaidPhase.Idle) }
        }
    }

    /** Applies a mod command (chat or the mod remote; any thread); returns a short acknowledgement for chat (null = none). */
    private fun apply(command: ChatCommand): String? = when (command) {
        ChatCommand.Brb -> { engine.setScene(Scene.BRB); "BRB card on" }
        ChatCommand.Live -> {
            engine.setScene(Scene.LIVE)
            ModReplies.backLive(micStillOff = engine.state.value.micMuted)
        }
        ChatCommand.Privacy -> { engine.setScene(Scene.PRIVACY); "Privacy on: Privacy card, mic off" }
        ChatCommand.StartingSoon -> { engine.setScene(Scene.STARTING_SOON); "Starting soon card on" }
        ChatCommand.Ending -> { engine.setScene(Scene.ENDING); "Ending card on" }
        // The raid's own replies come once Twitch answers (runRaids).
        is ChatCommand.Raid -> { RaidState.request(RaidRequest.StartByLogin(command.login)); null }
        ChatCommand.Unraid -> {
            val p = RaidState.phase.value
            if (p is RaidPhase.Pending || p is RaidPhase.Starting) { RaidState.request(RaidRequest.Cancel); "Raid cancelled" } else "No raid to cancel"
        }
        is ChatCommand.ShowScene -> SceneNames.match(command.name)?.let { showScene(it) }
            ?: ModReplies.noScene(SceneNames.offered().map { SceneNames.name(it) })
        ChatCommand.RestartCam -> {
            val p = pocket
            if (p != null) main.post { p.restart() } else engine.restartCamera()
            ModReplies.restartCam(pocket = p != null, externalShown = engine.state.value.activeSource == "camera")
        }
        ChatCommand.End -> { scope.launch { delay(1_500); main.post { stopAndForget(EndReason.MOD) } }; "Ending the stream" }
        is ChatCommand.Quality -> "Quality changes from chat aren't supported yet"
        // TODO(viewer TTS): stop the speaking message and reply "Skipped" once the TTS player is wired in.
        ChatCommand.Skip -> if (TtsQueue.now.value != null) { TtsQueue.skip(); "TTS skipped" } else null
    }

    /** Shows [scene] for a mod (`!scene`, the mod remote): a built-in as its own command does, your own scenes directly. */
    private fun showScene(scene: Scene): String? = ModScenes.command(scene)?.let { apply(it) } ?: run {
        engine.setScene(scene)
        ModReplies.sceneOn(SceneNames.name(scene))
    }

    @Volatile private var pocket: app.irlsupreme.dji.PocketSession? = null

    /** DJI Pocket 3 as the camera, kept streaming (with reconnects) for as long as the phone is live. */
    private fun startPocket() {
        pocket = app.irlsupreme.dji.PocketSession(this, { engine.externalCameraIdleMs() }, { engine.externalCameraConnected() }, hotspot)
            .also { it.start() }
    }

    private var hotspot: PhoneHotspot? = null
    private var beacon: HotspotBeacon? = null

    /**
     * The phone's private hotspot, for the Pocket (if that's its network) and helper phones (if accepted): helpers
     * get its name and password over Bluetooth ([HotspotBeacon]) and join it by themselves. When helpers wanted one
     * and don't get it, [HelperHotspotStatus.problem] says why for the live screen.
     */
    private fun startHotspot(target: OutputTarget) {
        HelperHotspotStatus.problem.value = null
        val forPocket = ExternalCamera.kind(this) == ExternalCamera.Kind.POCKET &&
            ExternalCamera.cameraNet(this) == ExternalCamera.CameraNet.PRIVATE
        val helpers = (target as? OutputTarget.Bonded)?.helpers?.takeIf { Helpers.makeHotspot(this) }
        // A phone that can't be a hotspot and a Wi-Fi client at once would drop its own Wi-Fi link for helpers. On
        // mobile data alone there's nothing to drop.
        val concurrent = runCatching { getSystemService(WifiManager::class.java).isStaApConcurrencySupported }.getOrDefault(false)
        val forHelpers = helpers != null && (concurrent || forPocket || !onWifi())
        if (helpers != null && !forHelpers) {
            Log.i(TAG, "helpers: no hotspot (this phone can't keep its Wi-Fi alongside one)")
            HelperHotspotStatus.problem.value = ModReplies.NO_HOTSPOT_ON_WIFI
        }
        if (!forPocket && !forHelpers) return
        val hs = PhoneHotspot(this) { sessionLog?.line(it) }.also { hotspot = it }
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
                    beacon = HotspotBeacon(this@StreamService, k, HotspotShare.Credentials(info.ssid, info.password, info.security))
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
        val cm = getSystemService(ConnectivityManager::class.java)
        cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }.getOrDefault(true)

    private var overlayJob: Job? = null
    private var alertJob: Job? = null

    private var remoteJob: Job? = null

    /**
     * The mod remote: while live through the paired BRB server, every 2 s tell it what viewers see and apply the
     * scenes mods picked there, exactly like their chat commands.
     */
    private fun startRemote() {
        remoteJob?.cancel()
        remoteJob = scope.launch {
            val pairing = BrbPairingStore(SecretStore(this@StreamService)).load() ?: return@launch
            val client = brbClient(pairing)
            while (isActive) {
                val st = engine.state.value
                // Your own scenes go up with their names, so the remote shows a button for each.
                val own = SceneNames.created.map { (scene, name) -> scene.name to name }
                val raid = raidLineForRemote(RaidState.phase.value, System.currentTimeMillis())
                runCatching { client.pollRemote(st.running, st.scene.name, !st.micMuted, own, raid, ModSettings.canEnd(this@StreamService)) }.getOrNull()?.forEach { cmd ->
                    when (cmd) {
                        is RemoteCommand.Raid -> if (ModSettings.canRaid(this@StreamService)) {
                            Log.i(TAG, "mod remote: raid")
                            RaidState.request(RaidRequest.StartByLogin(cmd.login))
                        } else {
                            Log.i(TAG, "mod remote: raid ignored (mods can't raid, in Settings)")
                        }
                        RemoteCommand.End -> {
                            // The server has ended its outputs already (it checked the streamer allows it); the phone
                            // stops too, or it would reconnect and start the stream again.
                            Log.i(TAG, "mod remote: end the stream")
                            main.post { stopAndForget(EndReason.REMOTE) }
                        }
                        RemoteCommand.Unraid -> {
                            Log.i(TAG, "mod remote: cancel the raid")
                            RaidState.request(RaidRequest.Cancel)
                        }
                        RemoteCommand.SkipTts -> {
                            Log.i(TAG, "mod remote: skip TTS")
                            TtsQueue.skip()
                        }
                        is RemoteCommand.Scene -> {
                            val scene = ModScenes.fromRemote(cmd.name, SceneNames.created)
                            if (scene != null) {
                                Log.i(TAG, "mod remote: ${SceneNames.logName(scene)}")
                                showScene(scene)
                            }
                        }
                    }
                }
                delay(2_000)
            }
        }
    }

    private var speaker: ChatSpeaker? = null

    /** The one chat speaker, made when first needed. Locked: Twitch chat, AltStream chat and support can ask at once. */
    @Synchronized private fun chatSpeaker(): ChatSpeaker = speaker ?: ChatSpeaker(this).also { speaker = it }

    /** Reads [m] into the streamer's headphones if Settings › Twitch › Read chat aloud says so (and headphones are on). */
    private fun readAloudMode(): ReadAloud =
        ReadAloud.entries.firstOrNull { it.name == getSharedPreferences("settings", MODE_PRIVATE).getString("read_aloud", null) } ?: ReadAloud.OFF

    private fun readAloud(m: app.irlsupreme.twitch.ChatMessage, isCommand: Boolean) {
        val mode = readAloudMode()
        if (!ChatSpeechText.shouldRead(m, mode, isCommand)) return
        val text = ChatSpeechText.utterance(m, blockedWords()) ?: return
        chatSpeaker().say(text)
    }

    /**
     * Support arriving, told to the streamer at once, who is usually looking at the camera, not the phone: into the
     * Support list and the on-screen chat, a buzz from here (felt whatever is on screen: another app, the Pocket screen)
     * and the sentence read aloud when chat is. It doesn't wait for the card's turn on stream, or for a card at all:
     * a held, filtered or turned-off alert is still listed. Buzzes for what shows on stream, every channel points
     * redemption (they often ask for something), and big moments, which get the longer buzz; a hype train its own.
     * On the first real stream a 5-sub gift went unnoticed, and later a whole hype train. Main thread.
     */
    private fun onAlertArrived(a: app.irlsupreme.twitch.TwitchAlert) {
        if (!live) return
        val kind = AlertKind.of(a)
        val o = AlertOptionsStore.state(this).value.of(kind)
        val shows = SampleAlert.isSample(a) || AlertFilter.verdict(a, o) == AlertVerdict.SHOW
        val big = AlertFilter.isBig(a, o)
        val entry = SupportWords.entry(a, big, System.currentTimeMillis())
        SupportLog.add(entry)
        ChatFeed.addSupport(entry)
        val hype = a as? app.irlsupreme.twitch.TwitchAlert.HypeTrain
        // The kind only: who sent it stays out of the log.
        sessionLog?.line(
            if (hype != null) "hype train: " + when (hype.phase) {
                app.irlsupreme.twitch.HypePhase.BEGIN -> "started at level ${hype.level}"
                app.irlsupreme.twitch.HypePhase.LEVEL -> "reached level ${hype.level}"
                app.irlsupreme.twitch.HypePhase.END -> "ended at level ${hype.level}"
            }
            else "support: ${kind.name.lowercase()}" + (if (entry.platform == ChatPlatform.ALTSTREAM) " on AltStream" else "") +
                (if (big) " (big)" else "") + (if (shows) "" else " (not shown on stream)"),
        )
        if (shows || big || kind == AlertKind.REWARD || hype != null) {
            val pattern = when {
                hype != null && hype.phase != app.irlsupreme.twitch.HypePhase.END -> app.irlsupreme.ui.theme.HapticPattern.HYPE_TRAIN
                big -> app.irlsupreme.ui.theme.HapticPattern.ALERT_BIG
                else -> app.irlsupreme.ui.theme.HapticPattern.ALERT
            }
            app.irlsupreme.ui.theme.FbHaptics.play(this, pattern)
            if (readAloudMode() != ReadAloud.OFF) chatSpeaker().say("${entry.name} ${entry.did}")
        }
        if (entry.canThank && !SampleAlert.isSample(a) && ThankSettings.auto(this)) SupportLog.thank(entry.id)
        // A raider is someone to raid back one day.
        if (a is app.irlsupreme.twitch.TwitchAlert.Raid && !SampleAlert.isSample(a) && a.userId != null && a.login != null) {
            RaidFriends.remember(this, RaidTarget(a.userId!!, a.login!!, a.user))
        }
    }

    // --- Viewer TTS ---------------------------------------------------------------------------------------------------

    private var ttsJob: Job? = null
    private var ttsSpeaker: TtsSpeaker? = null
    private var ttsEarbuds: SoundPlayer? = null
    /** The channel's Twitch blocked terms, fetched as the stream starts (empty without the scope). */
    @Volatile private var ttsTwitchTerms: List<String> = emptyList()
    /** Includes points waiting in the player after they leave the queue. */
    private val redemptions = RedemptionLedger()

    /**
     * An alert the streamer wants said out loud ([AlertSay], per kind), handed to viewer TTS as its card comes in: a
     * thank-you goes at once (after the chime), said over its own card; with the viewer's message it waits the
     * streamer's wait like any viewer text, so a mod can !skip it. Only while viewer TTS is on.
     */
    /** The streamer's own blocked words and, when they've asked for them, the channel's Twitch blocked terms. */
    private fun blockedWords(): List<String> = TtsSettings.current(this).let { it.ownList + (if (it.twitchTerms) ttsTwitchTerms else emptyList()) }

    private fun sayAlert(a: app.irlsupreme.twitch.TwitchAlert, card: AlertCard) {
        val tts = TtsSettings.current(this)
        if (!tts.on) return
        val o = AlertOptionsStore.state(this).value.of(AlertKind.of(a))
        if (!AlertFilter.says(a, o)) return
        val blocked = tts.ownList + (if (tts.twitchTerms) ttsTwitchTerms else emptyList())
        if (AlertSpeech.messageBlocked(a, o.say, blocked)) sessionLog?.line("tts: alert message left out (blocked word)")
        val line = AlertSpeech.line(a, o.say, blocked) ?: return
        val withWords = o.say == AlertSay.MESSAGE && line.length > (AlertSpeech.line(a, AlertSay.THANKS, blocked)?.length ?: 0)
        TtsQueue.post(
            TtsRequest(
                "alert-${card.id}", TtsSource.ALERT, card.name, line, alertId = card.id,
                waitS = if (withWords) null else 0, notBeforeMs = System.currentTimeMillis() + ALERT_SAY_DELAY_MS,
            ),
        )
    }

    private fun settleTts(r: TtsRequest, spoken: Boolean) {
        if (r.source != TtsSource.POINTS) return
        val id = r.redemptionId ?: return
        redemptions.finish(id, spoken)?.let { sendDecision(it) }
    }

    private fun sendDecision(decision: RewardDecision) {
        val app = applicationContext
        TtsPending.save(app, decision)
        ttsAfterScope.launch { TtsPending.send(app, decision) }
    }

    /** The reward this stream unpaused, paused again when the stream ends. */
    @Volatile private var ttsRewardUp: String? = null

    /**
     * Twitch's side of viewer TTS for this stream, following the settings as they change (Scenes' switch included):
     * the channel's blocked terms once; Fullbars' "Make me talk" reward found or made, matched to the price, cooldown
     * and prompt, unpaused, and its redemptions queued; paused again when TTS or channel points go off, and when the
     * stream ends ([pauseTtsReward]). Failures are logged and leave TTS on bits only.
     */
    private suspend fun runTtsTwitch(twitch: app.irlsupreme.twitch.TwitchClient) = kotlinx.coroutines.coroutineScope {
        launch {
            twitch.chat.redemptions.collect { r ->
                if (!redemptions.accept(r.id, r.rewardId) { TtsPending.save(applicationContext, it) }) return@collect
                TtsQueue.post(TtsRequest("points-${r.id}", TtsSource.POINTS, r.user, r.text, redemptionId = r.id, rewardId = r.rewardId))
            }
        }
        var termsTried = false
        val test = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("live_test", false)
        val public = engine.state.map { rewardAllowed(it.preview, test, it.liveSinceMs) }.distinctUntilChanged()
        combine(TtsSettings.state(this@StreamService), public) { settings, allowed ->
            TtsReward.wanted(settings) to allowed
        }.distinctUntilChanged().collect { (w, allowed) ->
            if (w.on && w.twitchTerms && !termsTried) {
                termsTried = true
                runCatching { twitch.blockedTerms() }
                    .onSuccess { ttsTwitchTerms = it; sessionLog?.line("tts: ${it.size} Twitch blocked terms") }
                    .onFailure { sessionLog?.line("tts: Twitch blocked terms unavailable (${it.javaClass.simpleName})") }
            }
            if (!allowed || !w.on || !w.pointsOn) {
                twitch.chat.setRedemptionReward(null)
                pauseTtsReward(leftover = true)
                return@collect
            }
            val reward = runCatching { ensureTtsReward(twitch, w) }
                .onFailure { sessionLog?.line("tts: no channel points reward (${it.javaClass.simpleName})") }
                .getOrNull() ?: return@collect
            TtsSettings.update(this@StreamService) { it.copy(rewardId = reward) }
            ttsRewardUp = reward
            TtsRewardUp.mark(this@StreamService, reward)
            if (!isActive || !sessionActive) {
                pauseTtsReward()
                return@collect
            }
            twitch.chat.setRedemptionReward(reward)
            sessionLog?.line("tts: channel points reward up")
        }
    }

    /** Fullbars' reward, made if it's gone, set to [w] and unpaused; its id. */
    private suspend fun ensureTtsReward(twitch: app.irlsupreme.twitch.TwitchClient, w: TtsReward): String {
        val saved = TtsSettings.current(this).rewardId
        val mine = twitch.customRewards(onlyManageable = true)
        val found = mine.firstOrNull { it.id == saved } ?: mine.firstOrNull { it.title == TtsReward.TITLE }
        return if (found == null) {
            twitch.createCustomReward(TtsReward.TITLE, w.cost, w.prompt, userInputRequired = true, globalCooldownSec = w.cooldownS, isPaused = false).id
        } else {
            twitch.updateCustomReward(found.id, isPaused = false, cost = w.cost, globalCooldownSec = w.cooldownS, prompt = w.prompt, isEnabled = true).id
        }
    }

    /** Pauses the reward this stream unpaused, so viewers can't spend points while nobody will hear them. */
    /**
     * [leftover]: also a reward an earlier stream left open (the app was killed before it could pause it). Tried a few
     * times, on a scope that outlives the service, and given up on if this stream puts a reward up again meanwhile.
     */
    private fun pauseTtsReward(leftover: Boolean = false) {
        val id = ttsRewardUp ?: (if (leftover) TtsRewardUp.marked(this) else null) ?: return
        ttsRewardUp = null
        val app = applicationContext
        ttsAfterScope.launch {
            if (!TtsRewardUp.pause(app, id) { ttsRewardUp == null }) Log.w(TAG, "tts: pausing the reward failed; it's tried again when the app next opens")
        }
    }

    private fun stopTts() {
        ttsJob?.cancel(); ttsJob = null
        pauseTtsReward()
        engine.stopSpeech()
        ttsEarbuds?.stop(); ttsEarbuds = null
        ttsSpeaker?.shutdown(); ttsSpeaker = null
        // Points still waiting go back to the viewers who spent them.
        TtsQueue.clear().forEach { settleTts(it, spoken = false) }
        TtsQueue.show(null)
        TtsQueue.onDropped { }
        redemptions.close().forEach(::sendDecision)
        ttsTwitchTerms = emptyList()
    }

    /**
     * Viewer TTS, one message at a time ([TtsQueue]): filtered ([TtsText.prepare]: a drop is logged by reason and
     * refunded), held for the streamer's wait (mods can !skip meanwhile) and until no alert card is up and alerts may
     * show (not on Privacy, a weak signal, a lost camera or a held card) with the mic on, then mixed into the stream in
     * its own slot ([StreamEngine.playSpeech]) and, in headphones only, played to the streamer at the same moment.
     * Synthesis runs during the wait. The log has the source and the voice, never who or what.
     */
    private fun startTts() {
        stopTts()
        redemptions.open()
        val speaker = TtsSpeaker(this).also { ttsSpeaker = it }
        val earbuds = SoundPlayer(this).also { ttsEarbuds = it }
        val audio = getSystemService(android.media.AudioManager::class.java)
        val testStream = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("live_test", false)
        TtsQueue.onDropped { r ->
            sessionLog?.line("tts: dropped (queue full)${if (r.source == TtsSource.POINTS) ", refunded" else ""}")
            settleTts(r, spoken = false)
        }
        // The message being worked on when the loop fails: refunded, and cleared off the screen, before it starts again.
        var inFlight: TtsRequest? = null
        val ttsFailed = { e: Throwable, n: Int ->
            sideLoopFailed("tts", e, n)
            inFlight?.let { settleTts(it, spoken = false) }
            inFlight = null
            TtsQueue.show(null)
            runCatching { engine.stopSpeech() }
            Unit
        }
        ttsJob = scope.launch { keepGoing(onFailure = ttsFailed) {
            var skipsSeen = TtsQueue.skips.value
            fun skipped() = TtsQueue.skips.value != skipsSeen
            fun refundWord(r: TtsRequest) = if (r.source == TtsSource.POINTS) ", refunded" else ""
            fun afterSkip(r: TtsRequest, p: TtsPrefs) {
                skipsSeen = TtsQueue.skips.value
                sessionLog?.line("tts: skipped${refundWord(r)}")
                settleTts(r, spoken = false)
                if (p.skipClearsQueue) TtsQueue.clear().forEach {
                    sessionLog?.line("tts: cleared by a skip${refundWord(it)}")
                    settleTts(it, spoken = false)
                }
            }
            fun canSpeak(r: TtsRequest): Boolean {
                val st = engine.state.value
                return AlertQueue.current.value.let { it == null || it.id == r.alertId } && engine.alertsAllowed && AlertHold.allowed(st) && !st.micMuted
            }
            while (isActive) {
                inFlight = null
                val r = TtsQueue.next()
                inFlight = r
                if (r == null) {
                    skipsSeen = TtsQueue.skips.value // a skip with nothing up doesn't carry over to the next one
                    delay(TTS_POLL_MS)
                    continue
                }
                val p = TtsSettings.current(this@StreamService)
                if (!p.on && r.source != TtsSource.TEST) { settleTts(r, spoken = false); continue }
                val blocked = p.ownList + (if (p.twitchTerms) ttsTwitchTerms else emptyList())
                val prep = TtsText.prepare(r.text, blocked)
                if (prep is TtsPrepared.Drop) {
                    sessionLog?.line("tts: dropped (${prep.why.reason})${refundWord(r)}")
                    settleTts(r, spoken = false)
                    continue
                }
                prep as TtsPrepared.Speak
                val speakAt = maxOf(System.currentTimeMillis() + (r.waitS ?: p.waitS) * 1000L, r.notBeforeMs)
                TtsQueue.show(TtsNow(r.user, speaking = false, speakAtMs = speakAt, waiting = TtsQueue.waiting()))
                val clip = async { speaker.synthesize(prep.text) }
                while (!skipped() && (System.currentTimeMillis() < speakAt || !canSpeak(r))) delay(TTS_POLL_MS)
                if (skipped()) {
                    clip.cancel()
                    afterSkip(r, p)
                    TtsQueue.show(null)
                    continue
                }
                val c = clip.await()
                if (c == null) {
                    sessionLog?.line("tts: dropped (the phone couldn't speak it)${refundWord(r)}")
                    settleTts(r, spoken = false)
                    TtsQueue.show(null)
                    continue
                }
                engine.playSpeech(c, p.gainDb.toFloat())
                val heard = TtsHeard.of(Headphones.connected(audio), p.earbuds, testStream)
                if (heard != TtsHeard.NOT_HERE) earbuds.play(c.toPcmClip())
                TtsQueue.show(TtsNow(r.user, speaking = true, speakAtMs = speakAt, waiting = TtsQueue.waiting()))
                sessionLog?.line("tts: spoken (${r.source.word}; ${heard.words})")
                while (engine.speechPlaying && !skipped()) delay(TTS_POLL_MS)
                if (skipped()) {
                    engine.stopSpeech()
                    earbuds.stop()
                    afterSkip(r, p)
                } else {
                    settleTts(r, spoken = true)
                }
                TtsQueue.show(null)
                delay(TTS_GAP_MS)
            }
        } }
    }

    private var tipsJob: Job? = null

    /**
     * Tips from StreamElements and Streamlabs, if their tokens are set (Settings › Overlays › Tips), as alerts. Any
     * stream, signed in to Twitch or not.
     */
    private fun startTips() {
        tipsJob?.cancel()
        AlertQueue.tipProblems.value = emptySet()
        tipsJob = scope.launch {
            val secrets = SecretStore(this@StreamService)
            val se = secrets.get("tips_se_jwt")?.trim()?.takeIf { it.isNotEmpty() }
            val sl = secrets.get("tips_sl_token")?.trim()?.takeIf { it.isNotEmpty() }
            if (se == null && sl == null) return@launch
            val client = app.irlsupreme.twitch.TipsClient()
            fun watch(name: String, flow: kotlinx.coroutines.flow.Flow<app.irlsupreme.twitch.TwitchAlert.Tip>) = launch {
                try {
                    // A tipper types their own name: it's cleaned before it reaches the card, the list or chat.
                    flow.collect { AlertQueue.post(it.copy(user = TipName.safe(it.user, blockedWords()))) }
                } catch (e: app.irlsupreme.twitch.TwitchException.Unauthorized) {
                    Log.w(TAG, "tips: $name refused its token")
                    AlertQueue.tipProblems.value = AlertQueue.tipProblems.value + name
                }
            }
            se?.let { watch("StreamElements", client.streamElements(it)) }
            sl?.let { watch("Streamlabs", client.streamlabs(it)) }
        }
    }

    /**
     * Shows queued alerts one at a time ([AlertQueue]) on a [width] x [height] stream. While viewers see Privacy, Weak
     * signal, Camera lost or nothing at all, the next alert waits, chime and all ([AlertHold], and the engine's own
     * `alertsAllowed`), so nobody hears a chime over a card that hides its alert; the queue keeps the newest
     * [AlertQueue.MAX_WAITING] meanwhile. Alerts turned off in Settings are dropped, as before.
     */
    private fun startAlerts(width: Int, height: Int) {
        alertJob?.cancel()
        AlertQueue.clear()
        // Each alert is taken off the queue before it's checked, so the one checked is the one shown.
        val turn = AlertQueue.turn()
        alertJob = scope.launch { keepGoing(onFailure = { e, n -> sideLoopFailed("alerts", e, n) }) {
            while (isActive) {
                val a = turn.next()
                if (a == null) { AlertQueue.awaitPosted(); continue }
                val s = OverlayStore.load(this@StreamService)
                if (!s.alertsOn) { turn.done(); continue }
                // The streamer's on/off and minimums: a filtered alert is dropped at once, never shown or chimed.
                // Test an alert's pretend ones always show, so each kind's look can be checked whatever its minimum.
                if (!SampleAlert.isSample(a)) {
                    val kind = AlertKind.of(a)
                    val verdict = AlertFilter.verdict(a, AlertOptionsStore.state(this@StreamService).value.of(kind))
                    if (verdict != AlertVerdict.SHOW) {
                        turn.done()
                        // The kind and why only: never who sent it.
                        sessionLog?.line(AlertFilter.logLine(kind, verdict))
                        continue
                    }
                }
                if (!engine.alertsAllowed || !AlertHold.allowed(engine.state.value)) { delay(AlertTiming.HOLD_POLL_MS); continue }
                turn.done()
                showAlert(a, AlertText.card(a), s, width, height)
            }
        } }
    }

    /**
     * A side loop failed and is being started again ([keepGoing]): in the session log by what it was, never the
     * message (it could quote a viewer), and not on every repeat.
     */
    private fun sideLoopFailed(what: String, e: Throwable, failures: Int) {
        Log.e(TAG, "$what failed (x$failures); starting again", e)
        if (failures <= 3 || failures % 20 == 0) sessionLog?.line("$what: stopped on ${e.javaClass.simpleName}, started again (x$failures)")
    }

    /**
     * One alert: drawn once, handed to the engine's alert layer (which wipes it in, holds it for its
     * dwell and wipes it out), with the chime started so its attack lands on the first fully revealed frame. Returns
     * after the exit and the gap before the next alert.
     */
    private suspend fun showAlert(alert: app.irlsupreme.twitch.TwitchAlert, card: AlertCard, s: OverlaySettings, width: Int, height: Int) {
        val st = engine.state.value
        val onCard = AlertHold.onCard(st.scene)
        // A corner layer only counts where it's drawn: over a card, only if the streamer put the layers on cards too.
        val layers = if (onCard && !s.onCards) emptySet() else OverlayLayout.occupied(s)
        val occupied = LiveElements.alertOccupied(layers, onCard && cardColumnTaken)
        val graphic = OverlayComposer.alertGraphic(card, width, height, onCard, occupied, AlertOptionsStore.state(this).value)
        val cut = AlertTiming.cut(st.thermalRung)
        val enterMs = AlertTiming.enterMs(graphic.tier, cut)
        // The kind's own sound (or the chime, or none), read before the alert goes up so it starts on time.
        val sound = if (s.alertSound) AlertSoundChoices.prepare(this, card.kind, card.style) else null
        engine.showAlert(graphic)
        // The kind only: who sent it and their message stay out of the log.
        sessionLog?.line("alert shown: ${card.style.name.lowercase()} (${alertsShown.incrementAndGet()} this stream)")
        sound?.play(engine, enterMs)?.let { sessionLog?.line(it) }
        try {
            delay(enterMs)
            AlertQueue.show(card) // fully revealed: the Live screen announces it now
            sayAlert(alert, card)
            delay(card.dwellMs)
        } finally {
            AlertQueue.show(null)
        }
        delay(AlertTiming.exitMs(cut) + AlertTiming.GAP_MS)
    }

    /** What the overlay loop redraws on: chat, the overlay settings, emotes arriving, the card on screen, card settings. */
    private data class OverlayInputs(
        val lines: List<ChatLine>, val rev: Int, val emotes: Int, val card: Slates.Card?, val cards: Map<Slates.Card, CardText>,
    )

    /** The card on screen's right-hand column (timers, chat) is taken, so an alert on it keeps left. Any thread. */
    @Volatile private var cardColumnTaken = false

    /**
     * Keeps the stream's overlay (chat, text, image: [OverlaySettings]) drawn while live, plus the live elements of
     * the phone-drawn card on screen ([LiveElements]: countdown, time away, chat, socials). Alerts aren't part of it
     * (the engine's alert layer draws them from their own small bitmaps). Redraws when chat or the settings change, at
     * most every [MIN_REDRAW_MS] (a busy chat still moves, in steps), at once when a card comes or goes, once a second
     * on the second while a card's timer is up (and only then; every 5 s from thermal rung 2, when the engine shows no
     * more), and every [REDRAW_EVERY_MS] regardless so old chat lines go; skips identical frames, so a quiet chat
     * costs nothing.
     *
     * Over a chosen card (BRB, Starting soon, Ending) the engine shows the overlay only with its "on cards" switch. When
     * the streamer left that off but the card has elements, the bitmap holds just those and the switch goes on, but
     * only once that bitmap has had time to be uploaded ([LiveElements.switchSettleMs]: a few frames, or a whole hot
     * upload interval from thermal rung 2), so the Live-only layers never show on the card; the web overlay is held
     * back meanwhile, since the switch would let it through too. Memory: at most two overlay bitmaps of the stream's
     * size exist at once (one held by the engine, one being drawn), as before.
     */
    private fun startOverlays(width: Int, height: Int) {
        overlayJob?.cancel()
        overlayJob = scope.launch(Dispatchers.Default) { keepGoing(onFailure = { e, n -> sideLoopFailed("overlay", e, n) }) {
            var lastKey: Any? = null
            var lastBrowser: String? = null
            var image: android.graphics.Bitmap? = null
            var imageStamp = -1L
            val clock = CardClock()
            /** Whether the last pushed bitmap drew anything; it stands while the key is unchanged. */
            var lastDrewSomething = false
            /**
             * When the current run of pushes fit for a card (none of the streamer's Live-only layers) began, on
             * elapsedRealtime; null while the newest push has those layers. The engine starts with no overlay, which
             * is fit, so the run starts "long ago".
             */
            var cardSafeSince: Long? = Long.MIN_VALUE / 2
            val cardShown = engine.state
                .map { LiveElements.cardOnScreen(it.scene, it.weakSignal, it.activeSource) }
                .distinctUntilChanged()
            // Emote images arrive after their messages: a new one redraws the chat with it.
            val inputs = combine(ChatFeed.lines, OverlayStore.changes, EmoteCache.version, cardShown, CardStore.state(this@StreamService)) {
                    lines, rev, emotes, card, cards -> OverlayInputs(lines, rev, emotes, card, cards)
                }
                .stateIn(this)
            while (isActive) {
                val drawn = inputs.value
                val now = android.os.SystemClock.elapsedRealtime()
                val s = OverlayStore.load(this@StreamService)
                val card = drawn.card
                val upFor = clock.update(card, now)
                val plan = card?.let { cardPlan(it, s, upFor) }
                // Over a chosen card without "on cards", the bitmap carries only the card's own elements.
                val cardOnly = card != null && card != Slates.Card.CAMERA_LOST && !s.onCards && plan != null
                cardColumnTaken = plan != null && (plan.timers.isNotEmpty() || plan.chat)

                val file = OverlayStore.imageFile(this@StreamService)
                val stamp = if (s.imageOn && file.exists()) file.lastModified() else -1L
                if (stamp != imageStamp) {
                    image?.recycle()
                    image = if (stamp >= 0) OverlayStore.loadImage(this@StreamService) else null
                    imageStamp = stamp
                }
                val watchesChat = OverlayRefresh.chatVisible(s.chat, cardOnly, plan?.chat == true)
                val chat = if (watchesChat) OverlayLayout.visibleChat(drawn.lines, System.currentTimeMillis()) else emptyList()
                val key = listOf(s, stamp, chat.map { it.id }, if (watchesChat) EmoteCache.version.value else 0, plan, cardOnly)
                val redraw = key != lastKey
                val bmp = if (redraw) OverlayComposer.compose(s, chat, image, width, height, plan, userLayers = !cardOnly) else null
                if (redraw) lastDrewSomething = bmp != null
                val cardElements = cardOnly && lastDrewSomething
                // The page goes before the switch can let it through, and comes back once the card's elements go.
                val hold = LiveElements.holdBrowser(card, s.onCards, cardElements)
                val url = if (s.browserOn && !hold) OverlayStore.browserUrl(this@StreamService) else null
                if (url != lastBrowser) {
                    lastBrowser = url
                    engine.setBrowserOverlay(url?.let { app.irlsupreme.engine.video.BrowserSource.Content.Url(it) })
                }
                val rung = engine.state.value.thermalRung
                if (redraw) {
                    val wanted = LiveElements.overlayOnCards(s.onCards, cardElements)
                    // Hot, the engine uploads a pushed bitmap up to 5 s late, so the wait for it follows the rung.
                    val settle = LiveElements.switchSettleMs(rung)
                    val wait = LiveElements.switchWaitMs(cardSafeSince, now, settle)
                    val switch = LiveElements.safeSwitch(wanted, heldBitmapFitForCards = wait == 0L)
                    engine.setOverlay(bmp, switch)
                    val fit = bmp == null || cardOnly || s.onCards
                    cardSafeSince = if (!fit) null else cardSafeSince ?: now
                    if (switch != wanted) {
                        // Switch held off for now: draw again once this bitmap must be on the render thread, then flip
                        // it. A card change meanwhile ends the wait (the next pass works out the switch afresh).
                        lastKey = null
                        val shown = drawn.card
                        withTimeoutOrNull(LiveElements.switchWaitMs(cardSafeSince, now, settle).coerceAtLeast(1L)) {
                            inputs.first { it.card != shown }
                        }
                        continue
                    }
                    lastKey = key
                }
                // A timer changes on the card's whole seconds (every 5 s when hot); nothing else ticks.
                val untilNext = if (plan?.ticking == true) {
                    LiveElements.msToNextTick(upFor, LiveElements.tickPeriodMs(rung)) + TICK_SLACK_MS
                } else REDRAW_EVERY_MS
                fun left() = untilNext - (android.os.SystemClock.elapsedRealtime() - now)
                // A card coming or going is drawn at once; anything else waits at least MIN_REDRAW_MS, never past a tick.
                withTimeoutOrNull(minOf(OverlayRefresh.interval(rung, MIN_REDRAW_MS), left()).coerceAtLeast(1L)) { inputs.first { it.card != drawn.card } }
                if (inputs.value.card == drawn.card && left() > 0) withTimeoutOrNull(left()) { inputs.first { it != drawn } }
            }
        } }
    }

    /**
     * What the overlay draws over [card], up [upForMs] (null when nothing): its settings from Settings › Scene cards,
     * read fresh each pass so a change mid-stream shows. A failure to read them draws nothing extra rather than
     * stopping the overlay.
     */
    private fun cardPlan(card: Slates.Card, s: OverlaySettings, upForMs: Long): CardOverlayPlan? {
        if (!LiveElements.drawsOn(card)) return null
        return runCatching {
            val style = Slates.style(card)
            val look = LiveElements.look(
                card, background = style.background != null || style.backgroundGif != null, picture = style.picture != null,
                layout = style.layout, web = style.webUrl != null, headline = Slates.copy(card, SlateAudio.ON, style).headline,
            )
            // The streamer's chat layer is already on this card: always on Camera lost (it stands in for Live), and on
            // the chosen cards when they put their layers on cards.
            val userChat = s.chat && (card == Slates.Card.CAMERA_LOST || s.onCards)
            LiveElements.plan(card, CardStore.elements(this, card), CardStore.socials(this), upForMs, userChat, look)
        }.onFailure { Log.w(TAG, "card elements skipped: ${it.javaClass.simpleName}") }.getOrNull()
    }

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

    /** Everything around the engine. Main thread. */
    private fun stopSideFeatures() {
        stopPocket()
        stopHotspot()
        overlayJob?.cancel(); overlayJob = null
        alertJob?.cancel(); alertJob = null
        AlertQueue.onPosted = null
        HypeTrainNow.clear()
        AdBreaks.clear()
        twitchJob?.cancel(); twitchJob = null
        stopTts()
        tipsJob?.cancel(); tipsJob = null
        synchronized(this) { speaker?.shutdown(); speaker = null }
        remoteJob?.cancel(); remoteJob = null
        AlertQueue.clear()
        altStreamJob?.cancel(); altStreamJob = null
        altDebugJob?.cancel(); altDebugJob = null
        ChatFeed.clear()
        logJob?.cancel(); logJob = null
        eventsJob?.cancel(); eventsJob = null
        stopDeviceWatch()
    }

    /**
     * Ends the stream: side features now, then (for a deliberate end of a bonded stream) a word to the BRB server, then
     * the engine on [engineExec] (after a start still under way), then the service. End, chat's !end and the mod remote
     * all come here on the main thread; only the first one counts.
     */
    private fun stopAndForget(reason: EndReason, markEnded: Boolean = true): Int {
        if (destroyed) return START_NOT_STICKY // a late request after onDestroy: everything is already stopped
        if (!live) {
            // Nothing streaming (a second End, or a start without a target): just make sure the service goes, and if
            // an earlier stop failed partway with the engine still running, stop it again.
            if (!ending) {
                engineExec.execute { if (engine.state.value.running) stopEngine(markEnded = true) }
                releaseLocks(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
            return START_NOT_STICKY
        }
        live = false
        sessionActive = false
        ending = true
        // On a deliberate end, viewers see the Ending card and hear nothing from here on: the last second or two while
        // the server is told and the output stops must not be the camera and mic the streamer thinks are off.
        if (reason.deliberate && engine.state.value.running) runCatching {
            engine.setMicMuted(true)
            engine.setScene(Scene.ENDING)
        }
        // Read now, before anything else can start: the stream this end is for.
        val endStream = BrbStream.current(this)
        val endEpoch = EndRetry.epoch
        val endStartMs = startedAtMs
        if (reason == EndReason.MOD || reason == EndReason.RAID || reason == EndReason.REMOTE) tellEndedForYou(reason)
        val gen = ++generation
        val log = sessionLog
        sessionLog = null
        log?.essential("ending: ${reason.words}")
        engine.audioDiagnostics()?.let { log?.line(it.line()) }
        val now = System.currentTimeMillis()
        val screenOffMs = screenOffTime.totalMs(now)
        val pocketMs = pocketTime.totalMs(now)
        SessionStore(this).saveSupport(SupportSummary.of(SupportLog.entries.value), RaidState.recapLine())
        stopSideFeatures()
        engineExec.execute {
            // The engine stops whatever happens while telling the server.
            try {
                if (reason.deliberate) tellServerEnded(log, endStream, endEpoch, endStartMs)
            } catch (t: Throwable) {
                Log.w(TAG, "telling the server about the end: ${t.javaClass.simpleName}")
            } finally {
                stopEngine(markEnded, log, reason.words, screenOffMs, pocketMs)
            }
            main.post {
                if (gen != generation || destroyed) return@post // a new stream started meanwhile: it owns the service
                ending = false
                releaseLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Engine thread (or onDestroy). A start that failed already cleaned up and keeps its reason in the state. Ends and
     * closes the stream's [log], if any, with [why] and the recap.
     */
    private fun stopEngine(markEnded: Boolean, log: SessionLog? = null, why: String = "", screenOffMs: Long = 0, pocketScreenMs: Long = 0) {
        val wasRunning = engine.state.value.running
        if (wasRunning) {
            try {
                engine.stop()
            } catch (t: Throwable) {
                Log.e(TAG, "engine stop failed", t)
                log?.essential("engine stop threw ${t.javaClass.simpleName}: ${t.message}")
            }
            if (markEnded) SessionStore(this).markEnded(engine.lastSession.value)
        }
        startedTarget = null
        if (log != null) {
            val summary = engine.lastSession.value.takeIf { wasRunning }
            SessionLogText.endLines(why, summary, alertsShown.get(), java.time.ZoneId.systemDefault(), screenOffMs, pocketScreenMs)
                .forEach(log::essential)
            log.close()
        }
    }

    override fun onDestroy() {
        destroyed = true
        sessionActive = false
        main.removeCallbacksAndMessages(null)
        val log = sessionLog
        sessionLog = null
        if (live) {
            log?.essential("ending: ${EndReason.SYSTEM.words}")
            stopSideFeatures()
        }
        live = false
        scope.cancel()
        // Normally the engine stopped already. If Android ends the service mid-stream, stop it after whatever is queued.
        engineExec.execute { stopEngine(markEnded = true, log, EndReason.SYSTEM.words) }
        engineExec.shutdown()
        releaseLocks()
        super.onDestroy()
    }

    /** [preview]: the stream is in preview, not live yet; the notification says so until Go live. */
    private fun goForeground(preview: Boolean = false) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Live stream", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(app.irlsupreme.R.drawable.ic_stat_fullbars)
            .setContentTitle(if (preview) "Preview: not live yet" else "You're live")
            .setContentText(if (preview) "Tap to check your shot and go live" else "Tap to open the live screen")
            .setContentIntent(open)
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
        startForeground(
            NOTIFICATION_ID, n,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
    }

    /**
     * An end the streamer didn't make themselves (a mod's !end, the end after a raid): a firm buzz and a notification
     * that says who ended it, since they may be looking at the camera, another app, or nothing at all.
     */
    private fun tellEndedForYou(reason: EndReason) {
        app.irlsupreme.ui.theme.FbHaptics.play(this, app.irlsupreme.ui.theme.HapticPattern.HOLD_DONE)
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(ENDED_CHANNEL, "Stream ended", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val text = when (reason) {
            EndReason.MOD -> "A mod ended your stream (!end)."
            EndReason.REMOTE -> "A mod ended your stream from the mod remote."
            EndReason.RAID -> RaidState.recapLine()?.let { "$it. Your stream ended after the raid." } ?: "Your stream ended after the raid."
            else -> return
        }
        val n = Notification.Builder(this, ENDED_CHANNEL)
            .setSmallIcon(app.irlsupreme.R.drawable.ic_stat_fullbars)
            .setContentTitle("Your stream ended")
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(ENDED_NOTIFICATION_ID, n) }
    }

    private fun acquireLocks() {
        wakeLock.acquire()
        if (wifiLocks == null) {
            wifiLocks = WifiLocks.of(getSystemService(WifiManager::class.java)).apply { acquire("irlsupreme:stream") }
        }
    }

    private fun releaseLocks() {
        wakeLock.release()
        wifiLocks?.release(); wifiLocks = null
    }

    companion object {
        private const val TAG = "Engine"
        private const val CHANNEL = "live"
        private const val NOTIFICATION_ID = 1
        private const val ENDED_CHANNEL = "ended"
        private const val ENDED_NOTIFICATION_ID = 2
        private const val MIN_REDRAW_MS = 300L
        private const val REDRAW_EVERY_MS = 5_000L
        /** Draw a timer just after its second turns, never just before (which would show the old figure again). */
        private const val TICK_SLACK_MS = 15L
        /** How often the session log writes a full snapshot (changes are written as they happen). */
        private const val SNAPSHOT_EVERY_MS = 5_000L
        /** How often the battery is read into the engine. */
        private const val BATTERY_EVERY_MS = 10_000L
        /** When the audio path's finer health first goes into the log. */
        private const val AUDIO_DIAGNOSTICS_AFTER_MS = 10_000L
        /** A keyframe poll gives up after this: the next one is due soon anyway. */
        private const val KEYFRAME_POLL_TIMEOUT_MS = 1_500L
        /** How often the TTS player looks at its queue, the skip and the speech (ms), and its gap after a message. */
        private const val TTS_POLL_MS = 100L
        private const val TTS_GAP_MS = 600L
        /** A thank-you starts this long after its card is in, once the chime has landed. */
        private const val ALERT_SAY_DELAY_MS = 900L
        /** Between thank-yous sent to chat. */
        private const val THANKS_GAP_MS = 2_000L
        /**
         * Settling viewer TTS on Twitch (refunds, pausing the reward) as a stream ends: short calls that must outlive
         * the service's own scope, which is cancelled when it's destroyed.
         */
        private val ttsAfterScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** A start or stream is active (binding from Home alone does not count): nothing should tidy up after "the last stream" meanwhile. */
        @Volatile internal var sessionActive = false
            private set
        const val ACTION_START = "app.irlsupreme.START"
        const val ACTION_STOP = "app.irlsupreme.STOP"
        const val ACTION_SCENE = "app.irlsupreme.SCENE"
        const val ACTION_MIC = "app.irlsupreme.MIC"
        /** Ends the preview and starts sending; [EXTRA_SCENE] optionally names the scene viewers see first. */
        const val ACTION_GO_LIVE = "app.irlsupreme.GO_LIVE"
        /** Start in preview: nothing is sent until [ACTION_GO_LIVE]. */
        const val EXTRA_PREVIEW = "preview"
        private const val EXTRA_TEST = "test"
        private const val EXTRA_OBS = "obs"
        const val EXTRA_SCENE = "scene"
        const val EXTRA_MUTED = "muted"
        const val EXTRA_URL = "url"
        const val EXTRA_WIDTH = "w"
        const val EXTRA_HEIGHT = "h"
        const val EXTRA_BITRATE = "bps"
        /** The frame rate asked for, 30 or 60; the service and the engine check 60 against the phone. */
        const val EXTRA_FPS = "fps"
        const val EXTRA_BROADCASTER_ID = "broadcaster"
        const val EXTRA_BOND_HOST = "bond_host"
        const val EXTRA_BOND_PORT = "bond_port"
        const val EXTRA_BOND_STREAM_ID = "bond_stream_id"
        const val EXTRA_BOND_PASSPHRASE = "bond_passphrase"

        fun start(ctx: Context, url: String, width: Int, height: Int, bitrate: Int, broadcasterId: String? = null, fps: Int = 30, preview: Boolean = false, test: Boolean? = null) {
            ctx.startForegroundService(
                Intent(ctx, StreamService::class.java).setAction(ACTION_START)
                    .apply { if (test != null) putExtra(EXTRA_TEST, test) }
                    .putExtra(EXTRA_URL, url).putExtra(EXTRA_WIDTH, width)
                    .putExtra(EXTRA_HEIGHT, height).putExtra(EXTRA_BITRATE, bitrate).putExtra(EXTRA_FPS, fps)
                    .putExtra(EXTRA_BROADCASTER_ID, broadcasterId).putExtra(EXTRA_PREVIEW, preview),
            )
        }

        /**
         * "Combine connections": stream to a paired BRB server, which sends it on to Twitch (the app sets the
         * server's output first). [streamId] is "live/PUBLISH_ID-SESSION" for a paired server.
         */
        fun startBonded(
            ctx: Context, host: String, port: Int, streamId: String, passphrase: String?,
            width: Int, height: Int, bitrate: Int, broadcasterId: String? = null, fps: Int = 30, preview: Boolean = false,
            test: Boolean? = null, obs: Boolean = false,
        ) {
            ctx.startForegroundService(
                Intent(ctx, StreamService::class.java).setAction(ACTION_START)
                    .apply { if (test != null) putExtra(EXTRA_TEST, test) }
                    .putExtra(EXTRA_OBS, obs)
                    .putExtra(EXTRA_BOND_HOST, host).putExtra(EXTRA_BOND_PORT, port).putExtra(EXTRA_BOND_STREAM_ID, streamId)
                    .putExtra(EXTRA_BOND_PASSPHRASE, passphrase)
                    .putExtra(EXTRA_WIDTH, width).putExtra(EXTRA_HEIGHT, height).putExtra(EXTRA_BITRATE, bitrate).putExtra(EXTRA_FPS, fps)
                    .putExtra(EXTRA_BROADCASTER_ID, broadcasterId).putExtra(EXTRA_PREVIEW, preview),
            )
        }

        /** Ends the preview: the stream starts sending, on [scene] if given (else whatever is showing). */
        fun goLive(ctx: Context, scene: Scene? = null) {
            ctx.startService(Intent(ctx, StreamService::class.java).setAction(ACTION_GO_LIVE).putExtra(EXTRA_SCENE, scene?.name))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, StreamService::class.java).setAction(ACTION_STOP))
        }
    }
}

/** The words [StreamService] puts on screen and in chat, kept apart so they can be tested. */
internal object ModReplies {
    /** Chat stopped for good this stream; the reason (for the logs) is never shown raw. */
    const val CHAT_OFF = "Chat is off. Sign in to Twitch again after the stream."
    const val NO_HOTSPOT_ON_WIFI = "No helper hotspot: this phone can't run one while it's on Wi‑Fi. Put helpers on the same Wi‑Fi instead."
    const val NO_BEACON = "Helpers can't get the hotspot over Bluetooth. Turn Bluetooth on, or type its name and password on each helper."

    fun chatStatus(state: ChatConnectionState): String = when (state) {
        is ChatConnectionState.Connected -> "Chat connected"
        is ChatConnectionState.Reconnecting -> "Chat reconnecting…"
        is ChatConnectionState.Stopped -> CHAT_OFF
        else -> "Chat connecting…"
    }

    fun backLive(micStillOff: Boolean) = if (micStillOff) "Back on camera (mic still off)" else "Back on camera"

    /** A mod showed one of your own scenes. */
    fun sceneOn(name: String) = "$name card on"

    /** `!scene` with a name that isn't one; lists what is, so the mod can try again. */
    fun noScene(names: List<String>) = "No scene by that name. Try: ${names.joinToString(", ")}"

    /** [pocket]: the Pocket's feed is restarted; otherwise the phone camera (the backup, if an RTMP camera is on air). */
    fun restartCam(pocket: Boolean, externalShown: Boolean) = when {
        pocket -> "Restarting the Pocket feed"
        externalShown -> "Restarting the phone camera"
        else -> "Restarting camera"
    }
}

/** Which command a mod's pick of a built-in scene is, and which scene the mod remote asked for. Pure, for tests. */
internal object ModScenes {
    /** The built-in [scene]'s own command (so `!scene brb` does exactly what `!brb` does); null for your own scenes. */
    fun command(scene: Scene): ChatCommand? = when (scene) {
        Scene.LIVE -> ChatCommand.Live
        Scene.BRB -> ChatCommand.Brb
        Scene.PRIVACY -> ChatCommand.Privacy
        Scene.STARTING_SOON -> ChatCommand.StartingSoon
        Scene.ENDING -> ChatCommand.Ending
        Scene.CUSTOM_1, Scene.CUSTOM_2, Scene.CUSTOM_3, Scene.CUSTOM_4 -> null
    }

    /** The scene a remote pick ([id], a scene's enum name) is, if it exists: your own only while made ([created]). */
    fun fromRemote(id: String, created: Map<Scene, String>): Scene? =
        Scene.entries.firstOrNull { it.name == id }?.takeIf { !it.isCustom || it in created }
}

/** At most one reply per command per [windowMs], so a mod repeating a typo doesn't make the channel spam back. */
internal class HintCooldown(private val windowMs: Long = 10_000) {
    private val lastMs = HashMap<String, Long>()

    @Synchronized
    fun allow(command: String, nowMs: Long): Boolean {
        val last = lastMs[command]
        if (last != null && nowMs - last < windowMs) return false
        lastMs[command] = nowMs
        return true
    }
}

/** An alert subscription's state in the session log's words. */
internal fun subscriptionWords(s: SubscriptionStatus): String = when (s) {
    SubscriptionStatus.Pending -> "being set up"
    SubscriptionStatus.Active -> "on"
    SubscriptionStatus.NeedsSignIn -> "off: this Twitch sign-in doesn't allow it (sign in again)"
    is SubscriptionStatus.Failed -> "off: Twitch refused (${s.reason.take(120)})"
}

/**
 * Whether the live screen's Pocket screen (black, dimmed, for a phone in a pocket) is on: the live screen sets it, the
 * session log records when and for how long.
 */
object PocketScreen {
    val on = MutableStateFlow(false)
}

/**
 * Something about the mic the streamer should know now ("External mic disconnected"), for the live screen's notice
 * line; null once shown. Posted by the stream service from the engine's mic events.
 */
object MicNotice {
    val text = MutableStateFlow<Pair<String, Long>?>(null)

    fun post(message: String) { text.value = message to System.currentTimeMillis() }
}
