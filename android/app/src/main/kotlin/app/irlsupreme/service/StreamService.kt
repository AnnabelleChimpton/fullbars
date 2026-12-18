package app.irlsupreme.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.IBinder
import android.util.Log
import androidx.core.content.edit
import app.irlsupreme.engine.CameraInput
import app.irlsupreme.engine.OutputTarget
import app.irlsupreme.engine.Scene
import app.irlsupreme.engine.SessionSummary
import app.irlsupreme.engine.StreamConfig
import app.irlsupreme.engine.StreamEngine
import app.irlsupreme.engine.video.BrandType
import app.irlsupreme.twitch.ChatCommand
import app.irlsupreme.twitch.ChatConnectionState
import app.irlsupreme.twitch.SubscriptionStatus
import app.irlsupreme.ui.MainActivity
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Foreground service that owns the [StreamEngine] for the whole stream, so the stream outlives the UI, which is only
 * a thin client. Holds a partial wake lock and two Wi-Fi locks while live ([WifiLocks]): low latency, which only acts
 * with the screen on and the app in front, and high performance, which keeps Wi-Fi out of power save with the screen
 * off on Android 12 and 13. Started from the visible activity, as Android 14+ requires for camera/microphone
 * foreground services. While live it also tells the engine the battery level and temperature every 10 s and passes on
 * Android's thermal status changes the moment they happen.
 *
 * Starting and stopping the engine take seconds (render setup, waiting for an RTMP camera, the SRT goodbye grace,
 * thread joins), so they run on [engineExec], one at a time and in order; the main thread updates [lifecycle] and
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
    private val cameras by lazy { CameraConnections(this, engine, scope, main, ::logLine) }
    private val chat by lazy {
        StreamChat(this, engine, scope, main, speech, { lifecycle.active }, ::logLine, ::apply) { automatic ->
            main.post { stopAndForget(if (automatic) EndReason.RAID else EndReason.USER) }
        }
    }
    private val visuals by lazy {
        StreamVisuals(this, engine, scope, speech, { sessionLog }, alertsShown, ::sideLoopFailed)
    }
    private val speech by lazy { ViewerSpeech(this, engine, scope, { sessionActive }, ::logLine, ::sideLoopFailed) }
    private val bond by lazy {
        BondedSession(this, engine, scope, { showScene(it) }) {
            main.post { stopAndForget(EndReason.REMOTE) }
        }
    }
    private val monitor by lazy { SessionMonitor(this, engine, scope, main, alertsShown::get) { cameras.stationChanged() } }
    private val wakeLock by lazy { SessionWakeLock(this, "irlsupreme:stream") { lifecycle.active } }
    private var wifiLocks: WifiLocks? = null
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e(TAG, "a side feature failed; the stream goes on", e) },
    )
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /** engine.start and engine.stop, off the main thread and in the order asked. */
    private val engineExec = Executors.newSingleThreadExecutor { Thread(it, "stream-engine") }

    private val lifecycle = StreamLifecycle()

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
                if (lifecycle.active || lifecycle.destroyed) { Log.i(TAG, "already live; ignoring a second Go live"); return START_NOT_STICKY }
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
                val gen = lifecycle.begin(startMs)
                sessionActive = true
                alertsShown.set(0)
                val log = SessionLog(SessionLog.dir(filesDir), startMs, onError = { Log.w(TAG, "session log stopped: $it") })
                    .also { sessionLog = it }
                val broadcasterId = intent.getStringExtra(EXTRA_BROADCASTER_ID)
                // Before the engine starts: it reports its frame-rate fallback while starting.
                monitor.startEvents(log)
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
                    monitor.readBattery()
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
                        if (!lifecycle.current(gen)) return@post // ended while starting; that stop is queued behind us
                        if (started) {
                            startSideFeatures(config, broadcasterId)
                            monitor.start(log)
                            if (config.target is OutputTarget.Bonded) bond.startKeyframeBackstop(log)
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
                val gen = lifecycle.generation
                engineExec.execute {
                    val went = engine.goLive(scene)
                    main.post {
                        if (!lifecycle.current(gen)) return@post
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
        cameras.startHotspot(target)
        visuals.startOverlays(config.width, config.height)
        SupportLog.clear()
        chat.begin()
        visuals.startAlerts(config.width, config.height)
        speech.startTts()
        visuals.startTips()
        if (target is OutputTarget.Bonded) bond.startRemote()
        if (ExternalCamera.kind(this) == ExternalCamera.Kind.POCKET) cameras.startPocket()
        broadcasterId?.let { chat.startTwitch(it) }
        // AltStream gets the stream from the BRB server, never on a test stream (Go live sends it nowhere else then).
        if (target is OutputTarget.Bonded && !getSharedPreferences("settings", MODE_PRIVATE).getBoolean("live_test", false)) {
            AlsoStreamTo.altStreamChannel(this)?.let { chat.startAltStream(it) }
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
    private fun logLine(message: String) { sessionLog?.line(message) }
    private val alertsShown = AtomicInteger()
    /** Engine thread: where the running engine streams to (null when it isn't running). */
    @Volatile private var startedTarget: OutputTarget? = null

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
            val restartedPocket = cameras.restartCamera()
            ModReplies.restartCam(pocket = restartedPocket, externalShown = engine.state.value.activeSource == "camera")
        }
        ChatCommand.End -> { scope.launch { delay(1_500); main.post { stopAndForget(EndReason.MOD) } }; "Ending the stream" }
        is ChatCommand.Quality -> "Quality changes from chat aren't supported yet"
        ChatCommand.Skip -> if (TtsQueue.now.value != null) { TtsQueue.skip(); "TTS skipped" } else null
    }

    /** Shows [scene] for a mod (`!scene`, the mod remote): a built-in as its own command does, your own scenes directly. */
    private fun showScene(scene: Scene): String? = ModScenes.command(scene)?.let { apply(it) } ?: run {
        engine.setScene(scene)
        ModReplies.sceneOn(SceneNames.name(scene))
    }

    /**
     * A side loop failed and is being started again ([keepGoing]): in the session log by what it was, never the
     * message (it could quote a viewer), and not on every repeat.
     */
    private fun sideLoopFailed(what: String, e: Throwable, failures: Int) {
        Log.e(TAG, "$what failed (x$failures); starting again", e)
        if (failures <= 3 || failures % 20 == 0) sessionLog?.line("$what: stopped on ${e.javaClass.simpleName}, started again (x$failures)")
    }

    /** Everything around the engine. Main thread. */
    private fun stopSideFeatures() {
        cameras.stop()
        visuals.stopDrawing()
        chat.stopTwitch()
        speech.stopTts()
        visuals.stopTips()
        chat.stopSpeaker()
        bond.stopRemote()
        AlertQueue.clear()
        chat.stopAltStream()
        monitor.stop()
        bond.stopBackstop()
    }

    /**
     * Ends the stream: side features now, then (for a deliberate end of a bonded stream) a word to the BRB server, then
     * the engine on [engineExec] (after a start still under way), then the service. End, chat's !end and the mod remote
     * all come here on the main thread; only the first one counts.
     */
    private fun stopAndForget(reason: EndReason, markEnded: Boolean = true): Int {
        if (lifecycle.destroyed) return START_NOT_STICKY // a late request after onDestroy: everything is already stopped
        if (!lifecycle.active) {
            // Nothing streaming (a second End, or a start without a target): just make sure the service goes, and if
            // an earlier stop failed partway with the engine still running, stop it again.
            if (!lifecycle.ending) {
                engineExec.execute { if (engine.state.value.running) stopEngine(markEnded = true) }
                releaseLocks(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
            return START_NOT_STICKY
        }
        val gen = lifecycle.beginEnd()
        sessionActive = false
        // On a deliberate end, viewers see the Ending card and hear nothing from here on: the last second or two while
        // the server is told and the output stops must not be the camera and mic the streamer thinks are off.
        if (reason.deliberate && engine.state.value.running) runCatching {
            engine.setMicMuted(true)
            engine.setScene(Scene.ENDING)
        }
        // Read now, before anything else can start: the stream this end is for.
        val endStream = BrbStream.current(this)
        val endEpoch = EndRetry.epoch
        val endStartMs = lifecycle.startedAtMs
        if (reason == EndReason.MOD || reason == EndReason.RAID || reason == EndReason.REMOTE) tellEndedForYou(reason)
        val log = sessionLog
        sessionLog = null
        log?.essential("ending: ${reason.words}")
        engine.audioDiagnostics()?.let { log?.line(it.line()) }
        val now = System.currentTimeMillis()
        val screenOffMs = monitor.screenOffMs(now)
        val pocketMs = monitor.pocketMs(now)
        SessionStore(this).saveSupport(SupportSummary.of(SupportLog.entries.value), RaidState.recapLine())
        stopSideFeatures()
        engineExec.execute {
            // The engine stops whatever happens while telling the server.
            try {
                if (reason.deliberate) bond.tellServerEnded(startedTarget is OutputTarget.Bonded, log, endStream, endEpoch, endStartMs)
            } catch (t: Throwable) {
                Log.w(TAG, "telling the server about the end: ${t.javaClass.simpleName}")
            } finally {
                stopEngine(markEnded, log, reason.words, screenOffMs, pocketMs)
            }
            main.post {
                if (!lifecycle.finishEnd(gen)) return@post // a newer stream owns the service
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
        val wasActive = lifecycle.destroy()
        sessionActive = false
        main.removeCallbacksAndMessages(null)
        val log = sessionLog
        sessionLog = null
        if (wasActive) {
            log?.essential("ending: ${EndReason.SYSTEM.words}")
            stopSideFeatures()
        }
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
