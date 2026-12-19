package app.irlsupreme.ui

import android.os.Build
import app.irlsupreme.engine.SessionSummary
import app.irlsupreme.service.ExternalCamera
import app.irlsupreme.twitch.DeviceCode

/** Quality presets: the user picks a "Quality", never a bitrate or codec. Output is always H.264. */
enum class Quality(val title: String, val detail: String, val width: Int, val height: Int, val bitrate: Int) {
    HD1080("1080p", "Sharpest", 1920, 1080, 6_000_000),
    HD720("720p", "Steadier on weak signal", 1280, 720, 3_500_000),
    ;

    /** Video + audio, as the pre-flight check estimates it. */
    val gbPerHour: Double get() = (bitrate / 1000 + 128) * 1000.0 * 3600 / 8 / 1e9
    val mbps: String get() = if (bitrate % 1_000_000 == 0) "${bitrate / 1_000_000}" else "%.1f".format(bitrate / 1e6)
    /** "6 Mb/s": one unit everywhere, never kbps or Mbps. */
    val rate: String get() = "$mbps Mb/s"
    /** "Up to 6 Mb/s · about 2.8 GB per hour" */
    val summary: String get() = "Up to $rate · about %.1f GB per hour".format(gbPerHour)
}

/**
 * Which way the stream is shaped, chosen before going live and fixed for the whole stream (like PRISM Live, Larix and
 * Streamlabs). The live screen locks to it; turning the phone to its other side flips the picture with the screen.
 */
enum class StreamOrientation(val title: String, val detail: String) {
    LANDSCAPE("Landscape", "16:9, the usual shape for Twitch"),
    PORTRAIT("Portrait", "9:16, vertical video. Hold the phone upright"),
    ;

    /** Output size for [q]: the quality's landscape size, turned on its side for portrait. */
    fun size(q: Quality): Pair<Int, Int> = if (this == PORTRAIT) q.height to q.width else q.width to q.height
}

/** Twitch's global RTMPS ingest; used only for the paste-a-key fallback (sign-in picks the ingest itself). */
const val DEFAULT_INGEST = "rtmps://ingest.global-contribute.live-video.net:443/app/"
internal const val TWITCH_INGEST_HOST = "ingest.global-contribute.live-video.net"

private val AGGRESSIVE_OEMS = setOf("oneplus", "oppo", "realme")

/** OnePlus/Oppo/Realme stop background apps ~5 min after screen-off unless "Allow background activity" is on. */
val isAggressiveOem: Boolean get() = Build.MANUFACTURER.lowercase() in AGGRESSIVE_OEMS

sealed interface SignIn {
    data object Checking : SignIn
    data object SignedOut : SignIn
    data class Waiting(val code: DeviceCode) : SignIn
    data class SignedIn(val login: String) : SignIn
}

/** Why the main button is disabled, with where to fix it. */
enum class Blocker(val text: String, val action: String?) {
    PAIR_SERVER("Pair your server, or turn off Combine connections", "Set up"),
    SIGN_IN("Sign in to Twitch to go live", "Sign in"),
    /** Device-code sign-in in progress: no action, or a second tap would throw away the code being approved. */
    APPROVING("Approve the sign-in on Twitch to continue", null),
    CHECKING("Checking your Twitch account…", null),
    ADD_KEY("Add your Twitch stream key", "Add"),
    // The Pocket's blockers use the Camera page's step words (PocketSteps): step 1 "Find your Pocket 3", step 2 "Choose
    // its hotspot or Wi‑Fi". One name per thing: Pocket 3 (the camera), hotspot, Wi‑Fi. After the first real stream the
    // old "Choose your camera for Camera link" read as a riddle.
    CHOOSE_POCKET("Find your Pocket 3 first", "Set up"),
    CAMERA_WIFI("Add the hotspot or Wi‑Fi for your Pocket 3", "Add"),
    HOTSPOT_OFF("Turn on your hotspot so your Pocket 3 can join it", "Settings"),
}

/**
 * The Home verdict. [ready] is the only case that may say "Ready for 1080p" (in the Preflight header); [text] is
 * otherwise the reason, so it never claims more than the button can do. [warning]: nothing blocks going live but a
 * reading isn't good (weak upload, a hot phone); the dock line says so, with "Use 720p" when [suggest720].
 */
internal data class ReadyVerdict(val text: String, val ready: Boolean, val suggest720: Boolean = false, val warning: Boolean = false)

/**
 * One pure source for the verdict, gated on [goLiveBlocker] first: a phone with great signal still isn't "ready" while
 * sign-in or the camera link is missing (the old card said "Ready" before sign-in). Then the preflight readings decide:
 * still running ([preflight] null), good, or the worst finding in words.
 */
internal fun readyVerdict(blocker: Blocker?, preflight: Preflight?, quality: Quality): ReadyVerdict = when {
    blocker != null -> ReadyVerdict(blocker.text, ready = false)
    preflight == null -> ReadyVerdict("Checking your setup…", ready = false)
    preflight.verdict.level == Level.GOOD -> ReadyVerdict(
        if (preflight.readings.brbPort != null) "Server reachable" else "Ready for ${quality.title}", ready = true,
    )
    else -> ReadyVerdict(
        preflight.verdict.text, ready = false, suggest720 = preflight.verdict.suggest720 && quality == Quality.HD1080, warning = true,
    )
}

/** A stream closed from its preview: it never went live and nothing went wrong, so there's no recap to show. */
internal fun cancelledPreview(s: SessionSummary): Boolean = s.liveSinceMs == 0L && s.lastError == null && s.bytesSent == 0L

/** Only a bonded private test with current server evidence may select Live automatically. */
internal fun isCleanTest(
    s: SessionSummary, wasTest: Boolean, bonded: Boolean = false,
    report: app.irlsupreme.service.BondedReport? = null,
): Boolean =
    wasTest && s.liveDurationMs > 0 && s.recoveredDrops == 0 && s.encoderRecoveries == 0 && s.lastError == null &&
        (!bonded || report?.check == app.irlsupreme.service.TestCheck.READY)

/**
 * Combine on, Twitch chosen, but neither sign-in nor a key: the BRB server keeps whatever output it already has (set on
 * the server, or left from the last stream). Its default is to record on the server, which reaches no viewers.
 */
internal fun serverDecides(combine: Boolean, paired: Boolean, sendToObs: Boolean, useKey: Boolean, hasKey: Boolean, signIn: SignIn) =
    combine && paired && !sendToObs && !(signIn is SignIn.SignedIn && !useKey) && !(useKey && hasKey)

/** Where Go live sends the stream, and through what. */
internal enum class GoLiveRoute {
    /** Combine connections is on but no server is paired. */
    PAIR_FIRST,
    /** Through the BRB server to home OBS. */
    BONDED_OBS,
    /** Through the BRB server to Twitch, with the ingest address the sign-in gives. */
    BONDED_SIGNED_IN,
    /** Through the BRB server to Twitch, with the stream key. */
    BONDED_KEY,
    /** Through the BRB server to whatever output it already has: the app tells it nothing ([serverDecides]). */
    BONDED_SERVER_DECIDES,
    /** Straight to Twitch, signed in. */
    DIRECT_SIGNED_IN,
    /** Straight to Twitch, with the stream key. */
    DIRECT_KEY,
    /** Straight to Twitch, but there's neither a sign-in in use nor a key. */
    NEED_KEY,
    ;

    /**
     * Whether a start on this route with Test chosen is a Twitch bandwidth test (seen by nobody). Only where the app
     * itself hands Twitch's address over. Home OBS goes to home OBS whatever was chosen, so it is never called a test
     * here; with the server's own output, goLive() asks the server what it has instead. Also stream to is held back
     * only from real tests.
     */
    fun isTest(testChosen: Boolean): Boolean = testChosen && (this == BONDED_SIGNED_IN || this == BONDED_KEY || this == DIRECT_SIGNED_IN || this == DIRECT_KEY)
}

/**
 * Which way Go live goes. Pure: this is the branching that decides where a stream key is sent and whether a start
 * counts as a test, pulled out of goLive() so it can be tested. [signedIn]: a finished Twitch sign-in.
 */
internal fun goLiveRoute(combine: Boolean, paired: Boolean, sendToObs: Boolean, signedIn: Boolean, useKey: Boolean, hasKey: Boolean): GoLiveRoute = when {
    combine && !paired -> GoLiveRoute.PAIR_FIRST
    combine && sendToObs -> GoLiveRoute.BONDED_OBS
    combine && signedIn && !useKey -> GoLiveRoute.BONDED_SIGNED_IN
    combine && useKey && hasKey -> GoLiveRoute.BONDED_KEY
    combine -> GoLiveRoute.BONDED_SERVER_DECIDES
    signedIn && !useKey -> GoLiveRoute.DIRECT_SIGNED_IN
    hasKey -> GoLiveRoute.DIRECT_KEY
    else -> GoLiveRoute.NEED_KEY
}

/**
 * Why Go live can't work yet, or null when it can. Pure, so the rules are tested (SetupLogicTest) and the button and the
 * hint under it can never disagree. [serverOutput] is the paired server's output kind from its last status, if known.
 */
internal fun goLiveBlocker(
    combine: Boolean,
    paired: Boolean,
    sendToObs: Boolean,
    useKey: Boolean,
    hasKey: Boolean,
    signIn: SignIn,
    serverOutput: String?,
    camera: ExternalCamera.Kind,
    pocketChosen: Boolean,
    cameraNet: ExternalCamera.CameraNet,
    hasCameraWifi: Boolean,
    hotspotUp: Boolean,
): Blocker? {
    val twitchSignIn = !useKey && !(combine && sendToObs)
    return when {
        combine && !paired -> Blocker.PAIR_SERVER
        twitchSignIn && signIn is SignIn.Waiting -> Blocker.APPROVING
        // Without this an early tap would fall into "server decides" and stream to whatever the server had.
        twitchSignIn && signIn is SignIn.Checking -> Blocker.CHECKING
        // The server would only record: nobody would see the stream, while the app said Live.
        serverDecides(combine, paired, sendToObs, useKey, hasKey, signIn) && serverOutput == "record" ->
            if (useKey) Blocker.ADD_KEY else Blocker.SIGN_IN
        !combine && twitchSignIn && signIn is SignIn.SignedOut -> Blocker.SIGN_IN
        !combine && useKey && !hasKey -> Blocker.ADD_KEY
        camera == ExternalCamera.Kind.POCKET && !pocketChosen -> Blocker.CHOOSE_POCKET
        camera == ExternalCamera.Kind.POCKET && cameraNet != ExternalCamera.CameraNet.PRIVATE && !hasCameraWifi -> Blocker.CAMERA_WIFI
        camera == ExternalCamera.Kind.POCKET && cameraNet == ExternalCamera.CameraNet.PHONE_HOTSPOT && !hotspotUp -> Blocker.HOTSPOT_OFF
        else -> null
    }
}

/**
 * 1080p only on phones that declare a media performance class (Android 12's S or later: flagship-grade encoders and
 * cooling); everything else starts at 720p, which streams cooler and steadier. Never saved, so a phone that
 * gets an update still gets the right default until the user picks one.
 */
internal fun defaultQuality(mediaPerformanceClass: Int): Quality =
    if (mediaPerformanceClass >= Build.VERSION_CODES.S) Quality.HD1080 else Quality.HD720

/**
 * People paste the whole server line from OBS or Twitch's dashboard ("rtmps://….live-video.net:443/app/live_123_abc").
 * Keep only the key after "/app/" so the URL the app builds isn't doubled; anything else stays exactly as typed.
 */
internal fun normalizeStreamKey(v: String): String {
    val t = v.trim()
    val prefix = Regex("^rtmps?://[^/\\s]+/app/", RegexOption.IGNORE_CASE).find(t) ?: return v
    return t.substring(prefix.range.last + 1)
}

/** Twitch's own tool for seeing a test stream arrive: nobody, the streamer included, can watch a bandwidth test. */
const val TWITCH_INSPECTOR_URL = "https://inspector.twitch.tv/"

/**
 * [login]'s Stream Manager on Twitch's dashboard, where "Edit Stream Info" holds the go-live notification. Twitch's API
 * can set the title and category but not that text, so this is the only place it changes. Pure, for tests.
 */
internal fun twitchStreamManagerUrl(login: String): String =
    // Twitch logins are letters, digits and underscores; anything else can't be part of one.
    "https://dashboard.twitch.tv/u/" + login.trim().lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it == '_' } + "/stream-manager"

/** Recognize LAN addresses without resolving user-provided host names on the UI thread. */
internal fun localEndpoint(host: String): Boolean {
    val name = host.removeSurrounding("[", "]").trimEnd('.').lowercase()
    if (name.isEmpty()) return false
    if (':' !in name && name.any { it != '.' && !it.isDigit() }) {
        return '.' !in name || name.endsWith(".local") || name.endsWith(".lan") || name.endsWith(".home.arpa")
    }
    val address = runCatching { java.net.InetAddress.getByName(name.substringBefore('%')) }.getOrNull() ?: return false
    return address.isSiteLocalAddress || address.isLinkLocalAddress ||
        (address is java.net.Inet6Address && (address.address[0].toInt() and 0xfe) == 0xfc)
}
