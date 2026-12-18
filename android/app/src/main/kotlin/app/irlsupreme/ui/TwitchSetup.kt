package app.irlsupreme.ui

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.irlsupreme.service.SecretStore
import app.irlsupreme.service.Twitch
import app.irlsupreme.twitch.ChannelInfo
import app.irlsupreme.twitch.DeviceCode
import app.irlsupreme.twitch.HelixClient
import app.irlsupreme.twitch.TwitchCategory
import app.irlsupreme.twitch.TwitchConfig
import app.irlsupreme.twitch.TwitchException
import app.irlsupreme.twitch.isTransient
import app.irlsupreme.twitch.userMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "Setup"
private const val PENDING_SIGN_IN = "twitch_pending_sign_in"

/** Owns Twitch account, sign-in jobs and the title/category sheet across screen changes. */
internal class TwitchSetup(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val secrets: SecretStore,
    private val notifyUser: (String) -> Unit,
    private val continueStart: () -> Unit,
) {
    private val twitch = Twitch.get(ctx)
    private var signInJob: Job? = null
    private var loadSignInJob: Job? = null
    /** False in a build without a Twitch client ID (debug only: release builds refuse to build without one). */
    val signInAvailable: Boolean = twitch.config.isConfigured
    var signIn by mutableStateOf<SignIn>(SignIn.Checking); private set
    var signInError by mutableStateOf<String?>(null); private set
    /** The signed-in channel's title and category, as Twitch last reported them (null until loaded). */
    var channel by mutableStateOf<ChannelInfo?>(null); private set
    // Stream info sheet (title and category), shown before going public
    var streamInfoOpen by mutableStateOf(false); private set
    var streamInfoBusy by mutableStateOf(false); private set
    var streamInfoError by mutableStateOf<String?>(null); private set
    var categoryResults by mutableStateOf<List<TwitchCategory>>(emptyList()); private set
    /** Saving the sheet carries on into going live (it opened from the main button, not from the Home row). */
    var streamInfoGoesLive by mutableStateOf(false); private set
    private var categorySearchJob: Job? = null
    /** Signed in with a token from an older version that didn't ask for moderator:read:followers, so no follow alerts. */
    var followAlertsNeedSignIn by mutableStateOf(false); private set
    /** What viewer TTS needs from Twitch: its reward and refunds, and the channel's blocked terms. */
    private val TTS_SCOPES = listOf(TwitchConfig.SCOPE_MANAGE_REDEMPTIONS, TwitchConfig.SCOPE_READ_BLOCKED_TERMS)
    /** This sign-in can't make or refund the viewer TTS reward (it predates that permission). */
    var ttsNeedsSignIn by mutableStateOf(false); private set
    /** The 0.10 permissions (raids, followed channels, hype trains, bits, ads), which older sign-ins lack. */
    private val SUPPORT_SCOPES = listOf(
        TwitchConfig.SCOPE_MANAGE_RAIDS, TwitchConfig.SCOPE_READ_FOLLOWS, TwitchConfig.SCOPE_READ_HYPE_TRAIN,
        TwitchConfig.SCOPE_READ_BITS, TwitchConfig.SCOPE_READ_ADS, TwitchConfig.SCOPE_MANAGE_SHOUTOUTS,
    )
    /** Raiding, hype trains, Power-ups and ad breaks need a new sign-in. */
    var supportNeedsSignIn by mutableStateOf(false); private set

    /**
     * At launch and on every return to the app. Shows the saved account at once (no "Checking" flash, no welcome for
     * someone already signed in), then refreshes the token if it is due. Only a definite "sign in again" from Twitch
     * signs the user out: no signal, Twitch busy or a captive portal keeps the account, and going live checks again
     * through prepareBroadcast. Skipped while a sign-in is in progress, so returning from the browser can't undo it.
     */
    internal fun reloadSignIn() {
        if (signIn is SignIn.Waiting || signInJob?.isActive == true || loadSignInJob?.isActive == true) return
        loadSignInJob = scope.launch { loadSignIn() }
    }

    private suspend fun loadSignIn() {
        if (!signInAvailable) { signIn = SignIn.SignedOut; return }
        if (resumePendingSignIn()) return
        val stored = withContext(Dispatchers.IO) { runCatching { twitch.session.stored() }.getOrNull() }
        if (stored == null) {
            signIn = SignIn.SignedOut; followAlertsNeedSignIn = false; ttsNeedsSignIn = false; supportNeedsSignIn = false; channel = null
            return
        }
        val savedLogin = stored.login ?: "your channel"
        if (signIn !is SignIn.SignedIn) signIn = SignIn.SignedIn(savedLogin)
        followAlertsNeedSignIn = !stored.hasScopes(listOf(TwitchConfig.SCOPE_READ_FOLLOWERS))
        ttsNeedsSignIn = !stored.hasScopes(TTS_SCOPES)
        supportNeedsSignIn = !stored.hasScopes(SUPPORT_SCOPES)
        try {
            val token = withContext(Dispatchers.IO) { twitch.session.current() }
            signIn = SignIn.SignedIn(token.login ?: savedLogin)
            followAlertsNeedSignIn = !token.hasScopes(listOf(TwitchConfig.SCOPE_READ_FOLLOWERS))
            ttsNeedsSignIn = !token.hasScopes(TTS_SCOPES)
            supportNeedsSignIn = !token.hasScopes(SUPPORT_SCOPES)
            if (channel == null) loadChannel()
        } catch (e: TwitchException) {
            Log.w(TAG, "sign-in check failed: ${e.message}")
            if (!e.isTransient) { signIn = SignIn.SignedOut; followAlertsNeedSignIn = false; ttsNeedsSignIn = false; supportNeedsSignIn = false; channel = null }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "sign-in check failed: ${e.javaClass.simpleName}")
        }
    }

    /** Title and category for Home and the stream info sheet. Best effort: Home just doesn't show them on failure. */
    private suspend fun loadChannel() {
        try {
            channel = withContext(Dispatchers.IO) { twitch.channelInfo() }
        } catch (e: TwitchException) {
            Log.w(TAG, "channel info failed: ${e.message}")
        }
    }
    /**
     * The sign-in to go back to if a fresh one is abandoned or fails: signing in again (for follow alerts) must not leave
     * someone signed out. The stored token is untouched until the new sign-in completes.
     */
    private var signInBefore: SignIn? = null

    fun startSignIn() {
        signInBefore = signIn as? SignIn.SignedIn
        signInError = null
        if (!signInAvailable) { signInError = TwitchException.MissingClientId().userMessage(); return }
        loadSignInJob?.cancel()
        signInJob?.cancel()
        signInJob = scope.launch {
            val code = try {
                withContext(Dispatchers.IO) { twitch.auth.startDeviceFlow() }
            } catch (e: TwitchException) {
                signInFailed(e.userMessage(), e.message); return@launch
            } catch (e: java.io.IOException) {
                signInFailed("Couldn't reach Twitch. Check your connection and try again.", e.javaClass.simpleName); return@launch
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                signInFailed("Couldn't start signing in. Try again.", e.javaClass.simpleName); return@launch
            }
            // Kept (encrypted) until it ends, so a sign-in survives the phone closing Fullbars in the background while
            // you approve in the browser: the next start picks it up (resumePendingSignIn).
            withContext(Dispatchers.IO) { secrets.put(PENDING_SIGN_IN, code.encode()) }
            signIn = SignIn.Waiting(code)
            openInBrowser(ctx, code.verificationUri)
            finishSignIn(code)
        }
    }

    /** Waits for the approval of [code] and takes the new sign-in, or says why not. Clears the pending sign-in. */
    private suspend fun finishSignIn(code: DeviceCode) {
        try {
            val token = withContext(Dispatchers.IO) { twitch.session.completeSignIn(code) }
            val again = signInBefore != null
            signIn = SignIn.SignedIn(token.login ?: "your channel")
            followAlertsNeedSignIn = !token.hasScopes(listOf(TwitchConfig.SCOPE_READ_FOLLOWERS))
            ttsNeedsSignIn = !token.hasScopes(TTS_SCOPES)
            supportNeedsSignIn = !token.hasScopes(SUPPORT_SCOPES)
            if (again) notifyUser(if (followAlertsNeedSignIn || supportNeedsSignIn) "Signed in again." else "Signed in again. Raids, hype trains and every alert are on.")
            signInBefore = null
            loadChannel()
        } catch (e: TwitchException) {
            signInFailed(e.userMessage(), e.message)
        } catch (e: java.io.IOException) {
            signInFailed("Couldn't reach Twitch. Check your connection and try again.", e.javaClass.simpleName)
        } finally {
            if (signIn !is SignIn.Waiting) withContext(Dispatchers.IO + NonCancellable) { secrets.put(PENDING_SIGN_IN, null) }
        }
    }

    /** Back to the sign-in there was before (if any), with the reason shown where the streamer will see it. */
    private fun signInFailed(message: String, logged: String?) {
        Log.w(TAG, "sign-in failed: $logged")
        signIn = signInBefore ?: SignIn.SignedOut
        signInError = message
        signInBefore = null
    }

    /**
     * A sign-in that was waiting for approval when Fullbars was closed: carry on waiting for it (Twitch keeps the code for
     * 30 minutes), so approving in the browser still works after the phone closed the app. True if one was resumed.
     */
    private suspend fun resumePendingSignIn(): Boolean {
        val code = withContext(Dispatchers.IO) { secrets.get(PENDING_SIGN_IN)?.let { DeviceCode.decode(it) } } ?: return false
        if (System.currentTimeMillis() >= code.expiresAtEpochMs) {
            withContext(Dispatchers.IO) { secrets.put(PENDING_SIGN_IN, null) }
            return false
        }
        val stored = withContext(Dispatchers.IO) { runCatching { twitch.session.stored() }.getOrNull() }
        signInBefore = stored?.let { SignIn.SignedIn(it.login ?: "your channel") }
        signIn = SignIn.Waiting(code)
        signInJob?.cancel()
        signInJob = scope.launch { finishSignIn(code) }
        return true
    }

    fun reopenSignInPage() { (signIn as? SignIn.Waiting)?.let { openInBrowser(ctx, it.code.verificationUri) } }

    fun cancelSignIn() {
        signInJob?.cancel()
        signIn = signInBefore ?: SignIn.SignedOut
        signInBefore = null
        scope.launch(Dispatchers.IO) { secrets.put(PENDING_SIGN_IN, null) }
    }

    /** Signing in again while already signed in (for follow alerts): Home stays as it is, with the code on it. */
    val resigningIn: Boolean get() = signIn is SignIn.Waiting && signInBefore != null

    fun signOut() {
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { twitch.session.signOut() } }
            signIn = SignIn.SignedOut; channel = null; followAlertsNeedSignIn = false; ttsNeedsSignIn = false; supportNeedsSignIn = false
        }
    }

    // ---- stream info (title and category) ----

    /** From the Home row: look at or change the title and category without going live. */
    fun openStreamInfo() = showStreamInfo(goesLive = false)

    fun showStreamInfo(goesLive: Boolean) {
        streamInfoGoesLive = goesLive
        streamInfoError = null
        categoryResults = emptyList()
        streamInfoOpen = true
        if (channel == null) scope.launch {
            streamInfoBusy = true
            try {
                channel = withContext(Dispatchers.IO) { twitch.channelInfo() }
            } catch (e: TwitchException) {
                Log.w(TAG, "channel info failed: ${e.message}")
                streamInfoError = "Couldn't load your title and category. " + e.userMessage()
            } finally {
                streamInfoBusy = false
            }
        }
    }

    fun dismissStreamInfo() {
        streamInfoOpen = false; categorySearchJob?.cancel(); categoryResults = emptyList()
    }

    /** Category suggestions while the user types, a moment after they pause. */
    fun searchCategories(query: String) {
        categorySearchJob?.cancel()
        if (query.isBlank()) { categoryResults = emptyList(); return }
        categorySearchJob = scope.launch {
            delay(300)
            categoryResults = try {
                withContext(Dispatchers.IO) { twitch.searchCategories(query) }
            } catch (e: TwitchException) {
                Log.w(TAG, "category search failed: ${e.message}")
                emptyList()
            }
        }
    }

    /**
     * Saves what changed (nothing is sent when nothing changed), then goes live if the sheet opened from the main
     * button. A failed save keeps the sheet open with the reason; [continueWithoutSaving] then still goes live.
     */
    fun saveStreamInfo(title: String, category: TwitchCategory?) {
        val t = title.trim()
        if (t.isEmpty()) { streamInfoError = "Add a title."; return }
        if (t.length > HelixClient.MAX_TITLE_LENGTH) { streamInfoError = "Keep the title under ${HelixClient.MAX_TITLE_LENGTH} characters."; return }
        val current = channel
        val newTitle = t.takeIf { it != current?.title }
        val newCategory = category?.id?.takeIf { it != current?.categoryId }
        if (newTitle == null && newCategory == null) { finishStreamInfo(); return }
        streamInfoError = null
        streamInfoBusy = true
        scope.launch {
            try {
                channel = withContext(Dispatchers.IO) { twitch.updateChannelInfo(newTitle, newCategory) }
                finishStreamInfo()
            } catch (e: TwitchException) {
                Log.w(TAG, "channel update failed: ${e.message}")
                if (e is TwitchException.SignInRequired || e is TwitchException.Unauthorized) { signIn = SignIn.SignedOut; channel = null }
                streamInfoError = "Couldn't save. " + e.userMessage()
            } finally {
                streamInfoBusy = false
            }
        }
    }

    /** After a failed load or save: go live with whatever Twitch has. */
    fun continueWithoutSaving() = finishStreamInfo()

    private fun finishStreamInfo() {
        val goLive = streamInfoGoesLive
        dismissStreamInfo()
        // A save that found the sign-in gone leaves a blocker ("Sign in"); the go-live bar shows it instead.
        if (goLive) continueStart()
    }

    fun invalidate() {
        signIn = SignIn.SignedOut
        channel = null
    }

    fun updateChannel(info: ChannelInfo?) { channel = info }

    fun acceptKeyMode(on: Boolean): Boolean {
        signInError = if (!on && !signInAvailable) TwitchException.MissingClientId().userMessage() else null
        return signInError == null
    }
}
