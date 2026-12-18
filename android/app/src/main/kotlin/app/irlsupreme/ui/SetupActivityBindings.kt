package app.irlsupreme.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.delay

/** Creates the controller with its activity-result launchers and background refreshes. [running]: the engine streams. */
@Composable
fun rememberSetupController(running: Boolean, links: Int = 0): SetupController {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val c = remember { SetupController(ctx, scope) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { c.onPermissions(it) }
    val djiPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { c.onDjiPermissions(it) }
    val helperPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { c.onHelperPermissions() }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { r -> c.onQrScanned(r.contents) }
    c.launchPermissions = { permissions.launch(it) }
    c.launchDjiPermissions = { djiPermissions.launch(it) }
    c.launchHelperPermissions = { helperPermissions.launch(it) }
    c.isStarted = { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { c.onImagePicked(it) }
    c.launchImagePick = {
        imagePicker.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }
    c.launchQrScan = { scanner.launch(scanOptions()) }
    // At launch and on every return (from the browser, from settings, after signal came back): check the sign-in again.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { c.reloadSignIn() }
    // Typed secrets still waiting to be saved: save them before the app goes to the background or the screen goes.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { c.flushWrites() }
    DisposableEffect(c) { onDispose { c.disposeCamera(); c.flushWrites() } }
    // The paired server's status every 30 s while the app is on screen and not streaming (it used to be read once).
    LaunchedEffect(c.pairing, c.combine, running) {
        c.resetBrbStatus()
        if (running) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                c.refreshBrbStatus()
                delay(30_000)
            }
        }
    }
    // A Pocket 3 on the phone's hotspot: is the hotspot on? It can be switched off from quick settings at any time.
    LaunchedEffect(c.cameraKind, c.cameraNet, running) {
        if (running) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            do {
                c.refreshHotspot()
                if (c.watchesHotspot) delay(5_000)
            } while (c.watchesHotspot)
        }
    }
    // The bonding links while live, for the recap's LINKS count (the engine's summary doesn't keep it).
    LaunchedEffect(running, links) { c.onEngine(running, links) }
    val wasRunning = remember { booleanArrayOf(false) }
    LaunchedEffect(running) {
        // Back from a stream (or at launch): Test is the safe default again, as it always was; only a clean test that
        // this session just watched end moves the bus on to Live (refreshSession).
        if (running) {
            wasRunning[0] = true
        } else {
            c.testMode = true
            c.refreshSession(afterStream = wasRunning[0])
            wasRunning[0] = false
        }
    }
    return c
}

private fun scanOptions() = ScanOptions()
    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
    .setPrompt("Scan the code your server shows")
    .setBeepEnabled(false)
    .setOrientationLocked(false)

fun openUrl(ctx: Context, url: String) {
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/**
 * Opens [url] in a web browser, never an app that claims the link. Twitch's device approval page (twitch.tv/activate) is
 * claimed by the Twitch app, which opens its own home screen instead and never shows "approve", so a phone with the
 * Twitch app installed could never finish signing in. Falls back to [openUrl] when no browser is found.
 */
fun openInBrowser(ctx: Context, url: String) {
    val browser = browserPackage(ctx)
    if (browser != null) {
        val ok = runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).setPackage(browser).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        if (ok) return
    }
    openUrl(ctx, url)
}

/** The default web browser's package, or any installed browser's if there's no default; never Twitch's own app. */
private fun browserPackage(ctx: Context): String? {
    val pm = ctx.packageManager
    val probe = Intent(Intent.ACTION_VIEW, "https://www.example.com".toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
    val default = pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    if (default != null && default != "android" && !default.startsWith("tv.twitch")) return default
    return pm.queryIntentActivities(probe, 0).map { it.activityInfo.packageName }.firstOrNull { !it.startsWith("tv.twitch") }
}
