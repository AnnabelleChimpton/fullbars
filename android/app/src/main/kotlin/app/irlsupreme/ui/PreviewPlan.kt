package app.irlsupreme.ui

import android.content.Context
import app.irlsupreme.service.BrbClient
import app.irlsupreme.service.BrbPairing
import app.irlsupreme.service.BrbStatus
import app.irlsupreme.service.SecretStore
import app.irlsupreme.service.StreamService
import app.irlsupreme.service.Twitch
import app.irlsupreme.twitch.ChannelInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Capture once before any network call. A custom key may not inject its own query or fragment.
internal class StartAudience(val test: Boolean) {
    companion object {
        fun twitchIngest(base: String): Boolean {
            val uri = runCatching { java.net.URI(base) }.getOrNull() ?: return false
            val host = uri.host?.lowercase() ?: return false
            return uri.rawUserInfo == null && (host.endsWith(".live-video.net") || host.endsWith(".twitch.tv"))
        }
    }

    fun keyUrl(base: String, key: String) = checked(base.trimEnd('/') + "/" + key + if (test) "?bandwidthtest=true" else "")
    fun checked(url: String): String {
        val destination = java.net.URI(url)
        require(destination.scheme in setOf("rtmp", "rtmps") && destination.host != null)
        require(destination.rawFragment == null && destination.rawQuery == (if (test) "bandwidthtest=true" else null))
        return url
    }
}


/** Immutable inputs for one tap. A plain class keeps credentials out of generated toString methods. */
internal class PreviewPlan(
    pairedServer: BrbPairing?, combine: Boolean, obs: Boolean, private val signedIn: Boolean,
    useKey: Boolean, private val key: String, private val ingest: String, testMode: Boolean,
    private val width: Int, private val height: Int, private val bitrate: Int, private val fps: Int,
) {
    val server = pairedServer.takeIf { combine }
    val route = goLiveRoute(combine, server != null, obs, signedIn, useKey, key.isNotBlank())
    val audience = StartAudience(route.isTest(testMode))

    fun problem(): String? = when {
        route == GoLiveRoute.PAIR_FIRST -> "Pair your server first."
        route == GoLiveRoute.NEED_KEY -> "Paste your Twitch stream key first."
        audience.test && (route == GoLiveRoute.BONDED_KEY || route == GoLiveRoute.DIRECT_KEY) &&
            !StartAudience.twitchIngest(ingest) -> "Private tests need a Twitch ingest server. Reset the ingest in Settings."
        else -> null
    }

    /** The caller checks foreground state immediately before invoking the returned service start.
     * A record-only server has no broadcast destination and returns null. */
    suspend fun prepare(
        ctx: Context, secrets: SecretStore, extras: List<Pair<String, String>>,
        channel: (ChannelInfo) -> Unit, status: (BrbStatus) -> Unit,
    ): (() -> Unit)? {
        check(problem() == null)
        val twitch = Twitch.get(ctx)
        suspend fun chatUser() = if (!signedIn) null else withContext(Dispatchers.IO) {
            runCatching { twitch.session.current().userId }.getOrNull()
        }
        val client = server?.let { BrbClient(it) }
        val name = server?.let { app.irlsupreme.service.BrbStream.name(System.currentTimeMillis()) }
        var test = audience.test
        var url: String? = null
        val userId = when (route) {
            GoLiveRoute.BONDED_OBS -> chatUser()
            GoLiveRoute.BONDED_SIGNED_IN, GoLiveRoute.DIRECT_SIGNED_IN -> {
                val setup = withContext(Dispatchers.IO) { twitch.prepareBroadcast(bandwidthTest = test) }
                channel(setup.channel)
                url = audience.checked(setup.publishUrl.url)
                setup.user.id
            }
            GoLiveRoute.BONDED_KEY, GoLiveRoute.DIRECT_KEY -> {
                withContext(Dispatchers.IO) { secrets.put("stream_key", key) }
                url = audience.keyUrl(ingest, key)
                chatUser()
            }
            GoLiveRoute.BONDED_SERVER_DECIDES -> {
                val st = withContext(Dispatchers.IO) { checkNotNull(client).status() }
                status(st)
                if (st.outputKind == "record") return null
                test = st.outputKind == "twitch" && st.outputTest
                null
            }
            GoLiveRoute.PAIR_FIRST, GoLiveRoute.NEED_KEY -> error("Incomplete preview plan")
        }
        if (server == null) {
            val direct = checkNotNull(url)
            return { StreamService.start(ctx, direct, width, height, bitrate, userId, fps, preview = true, test = test) }
        }
        checkNotNull(client)
        checkNotNull(name)
        val obs = route == GoLiveRoute.BONDED_OBS
        withContext(Dispatchers.IO) {
            client.configure(name, url, obs, test, if (test) emptyList() else extras)
            app.irlsupreme.service.ServerEnd.started(ctx, name, server.pin)
        }
        return {
            StreamService.startBonded(ctx, server.host, server.port, "live/${server.publishId}-$name", server.srtPassphrase,
                width, height, bitrate, userId, fps, preview = true, test = test, obs = obs)
        }
    }
}
