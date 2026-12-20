package app.irlsupreme.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import app.irlsupreme.engine.EngineState
import app.irlsupreme.engine.StreamEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

internal class SessionMonitor(
    private val ctx: Context,
    private val engine: StreamEngine,
    private val scope: CoroutineScope,
    private val main: android.os.Handler,
    private val alertCount: () -> Int,
    private val stationChanged: () -> Unit,
) {
    private var logJob: Job? = null

    var timeline = StreamTimeline(false)
        private set

    fun start(log: SessionLog, bonded: Boolean) {
        timeline = StreamTimeline(bonded)
        active = WeakReference(this)
        check.value = timeline.currentCheck
        startLogging(log)
        startDeviceWatch(log)
    }

    fun finishTimeline() {
        val elapsed = android.os.SystemClock.elapsedRealtime()
        timeline.observe(engine.state.value, BondedSession.air.value, System.currentTimeMillis(), elapsed)
        timeline.finish(elapsed)
    }

    fun stop() {
        finishTimeline()
        if (active?.get() === this) {
            active = null
            check.value = null
        }
        logJob?.cancel(); logJob = null
        eventsJob?.cancel(); eventsJob = null
        stopDeviceWatch()
    }

    fun screenOffMs(now: Long) = screenOffTime.totalMs(now)
    fun pocketMs(now: Long) = pocketTime.totalMs(now)

    /**
     * While live, keeps [log] up to date: every change of health, scene, links, camera and audio as it happens (the
     * engine publishes twice a second, so a short drop between snapshots still shows), the mic and Pocket as they
     * change, and a full snapshot every [SNAPSHOT_EVERY_MS]. Main thread; runs until [stop].
     */
    private fun startLogging(log: SessionLog) {
        logJob?.cancel()
        val session = timeline
        val mic = MicWindow()
        val startedAt = System.currentTimeMillis()
        logJob = scope.launch {
            launch { engine.micLevel.collect { mic.add(it) } }
            SessionAudio(ctx, engine).follow(this, log)
            launch {
                var prev: EngineState? = null
                engine.state.collect { st ->
                    SessionLogText.changes(prev, st).forEach(log::line)
                    prev = st
                }
            }
            launch {
                engine.state.combine(BondedSession.air) { st, air -> st to air }.collect { (st, air) ->
                    session.observe(st, air, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())
                    if (isActive) check.value = session.currentCheck
                }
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
                log.line(SessionLogText.snapshot(engine.state.value, mic.take(), alertCount(), screenOn, PocketScreen.on.value))
                // The audio path's finer health once ~10 s in (the stereo probe has measured by then); again at the end.
                if (!diagnosed && System.currentTimeMillis() - startedAt >= AUDIO_DIAGNOSTICS_AFTER_MS) {
                    diagnosed = true
                    engine.audioDiagnostics()?.let { log.line(it.line()) }
                }
            }
        }
    }

    private var eventsJob: Job? = null

    /**
     * The engine's events into [log] as they happen: link events with reasons, bitrate changes (at most one a second),
     * mic input changes and notes. Subscribed at once (not when the coroutine first runs), so what the engine says
     * while starting is kept. A mic change of kind is also shown on the live screen ([MicNotice]).
     */
    fun startEvents(log: SessionLog) {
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
        val pm = ctx.getSystemService(PowerManager::class.java)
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
            .also { l -> runCatching { pm.addThermalStatusListener(ContextCompat.getMainExecutor(ctx), l) } }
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
            ContextCompat.registerReceiver(ctx, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        startWifiWatch(log)
    }

    /**
     * The phone's own Wi-Fi (the station) into [log] when its frequency changes: a roam to another channel, a drop, a
     * new network. Only frequencies, never names ([app.irlsupreme.dji.StationWifi]). The hotspot isn't restarted to
     * follow it: that would knock the camera and helpers off mid-stream for a guess. Main thread.
     */
    private fun startWifiWatch(log: SessionLog) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        var last = app.irlsupreme.dji.StationWifi.describe(ctx)
        fun check() {
            val now = app.irlsupreme.dji.StationWifi.describe(ctx)
            if (now != last) { last = now; log.line("wifi: now $now"); stationChanged() }
        }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = check()
            // Also every signal change: only a different frequency or set of networks is logged.
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = check()
            // The lost network can still be listed for a moment: look again shortly after. The Pocket hears now: Android
            // may already be moving the hotspot off the band the station kept it on.
            override fun onLost(network: Network) {
                stationChanged()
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
        thermalListener?.let { l -> runCatching { ctx.getSystemService(PowerManager::class.java).removeThermalStatusListener(l) } }
        thermalListener = null
        screenReceiver?.let { runCatching { ctx.unregisterReceiver(it) } }
        screenReceiver = null
        wifiCallback?.let { cb -> runCatching { ctx.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        wifiCallback = null
    }

    /** The battery's level, temperature and charging into the engine. A failed read leaves them unknown. */
    fun readBattery() {
        runCatching {
            val bm = ctx.getSystemService(BatteryManager::class.java)
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 } ?: -1
            // The sticky battery broadcast: no receiver needed, just its last value.
            val sticky = ContextCompat.registerReceiver(ctx, null, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
            val tenths = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
            engine.setBattery(pct, bm.isCharging, if (tenths == Int.MIN_VALUE) Float.NaN else tenths / 10f)
        }.onFailure { Log.w(TAG, "battery read failed: ${it.javaClass.simpleName}") }
    }

    companion object {
        // Set and cleared on Main by the service. Never mark an outgoing session from a stale UI.
        private val check = MutableStateFlow<TestCheck?>(null)
        val testCheck = check.asStateFlow()
        private var active: WeakReference<SessionMonitor>? = null

        fun markMoment(engine: StreamEngine): Long? {
            val session = active?.get()?.takeIf { it.engine === engine } ?: return null
            return session.timeline.mark(engine.state.value, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())
        }

        private const val TAG = "Engine"
        /** How often the session log writes a full snapshot (changes are written as they happen). */
        private const val SNAPSHOT_EVERY_MS = 5_000L
        /** How often the battery is read into the engine. */
        private const val BATTERY_EVERY_MS = 10_000L
        /** When the audio path's finer health first goes into the log. */
        private const val AUDIO_DIAGNOSTICS_AFTER_MS = 10_000L
    }
}
