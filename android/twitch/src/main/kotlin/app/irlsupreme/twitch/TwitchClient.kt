package app.irlsupreme.twitch

import okhttp3.OkHttpClient

/** Everything needed to go live, fetched after sign-in. [publishUrl] embeds the stream key (redacted in toString). */
data class BroadcastSetup(
    val user: TwitchUser,
    val channel: ChannelInfo,
    val ingest: IngestServer,
    val publishUrl: PublishUrl,
)

/**
 * Convenience facade wiring the pieces together with one OkHttpClient.
 *
 * ```
 * val twitch = TwitchClient(TwitchConfig.fromBuildConfig(), encryptedTokenStore)
 * val code = twitch.auth.startDeviceFlow()          // show code.userCode / open code.verificationUri
 * twitch.session.completeSignIn(code)               // suspends until approved
 * val setup = twitch.prepareBroadcast(bandwidthTest = true)
 * engine.publish(setup.publishUrl.url)
 * twitch.chat.messages(setup.user.id).collect { ... }
 * ```
 */
class TwitchClient(
    val config: TwitchConfig,
    tokenStore: TokenStore,
    http: OkHttpClient = TwitchHttp.defaultClient(),
    clock: () -> Long = System::currentTimeMillis,
    chatOptions: ChatOptions = ChatOptions(),
) {
    val auth = TwitchAuth(config, http, clock)
    val session = TwitchSession(auth, tokenStore, clock)
    val helix = HelixClient(config, http)
    val ingest = TwitchIngest(config, http)
    val chat = TwitchChatClient(config, helix, session, http, chatOptions)

    /** Fetches user, channel info and stream key, picks an ingest and builds the RTMPS URL. */
    suspend fun prepareBroadcast(bandwidthTest: Boolean = false): BroadcastSetup {
        val (user, channel, key) = session.withToken { token ->
            val user = helix.getCurrentUser(token)
            Triple(user, helix.getChannelInfo(token, user.id), helix.getStreamKey(token, user.id))
        }
        val server = ingest.pickIngest()
        return BroadcastSetup(user, channel, server, buildPublishUrl(key, server, bandwidthTest))
    }

    /**
     * The signed-in channel's title and category, so the streamer sees what viewers will see before going public.
     * Uses the user id saved at sign-in when there is one (one request instead of two).
     */
    suspend fun channelInfo(): ChannelInfo = session.withToken { token ->
        helix.getChannelInfo(token, token.userId ?: helix.getCurrentUser(token).id)
    }

    /**
     * Changes the signed-in channel's title and/or category (scope channel:manage:broadcast, requested at sign-in).
     * Pass only what changes. Returns the channel as Twitch now reports it.
     */
    suspend fun updateChannelInfo(title: String? = null, categoryId: String? = null): ChannelInfo = session.withToken { token ->
        val id = token.userId ?: helix.getCurrentUser(token).id
        if (title != null || categoryId != null) helix.updateChannel(token, id, title, categoryId)
        helix.getChannelInfo(token, id)
    }

    /** Categories matching [query], for the stream info sheet. */
    suspend fun searchCategories(query: String): List<TwitchCategory> = session.withToken { token ->
        helix.searchCategories(token, query)
    }

    /**
     * The signed-in channel's channel points rewards (scope channel:manage:redemptions); with [onlyManageable], only
     * the ones Fullbars created. [TwitchException.Forbidden] when the channel has no channel points.
     */
    suspend fun customRewards(onlyManageable: Boolean = true): List<CustomReward> = session.withToken { token ->
        helix.getCustomRewards(token, userId(token), onlyManageable)
    }

    /** Creates a channel points reward on the signed-in channel. See [HelixClient.createCustomReward]. */
    suspend fun createCustomReward(
        title: String,
        cost: Int,
        prompt: String? = null,
        userInputRequired: Boolean = true,
        globalCooldownSec: Int = 0,
        isPaused: Boolean = false,
    ): CustomReward = session.withToken { token ->
        helix.createCustomReward(token, userId(token), title, cost, prompt, userInputRequired, globalCooldownSec, isPaused)
    }

    /** Changes a reward Fullbars created; pass only what changes. See [HelixClient.updateCustomReward]. */
    suspend fun updateCustomReward(
        rewardId: String,
        isPaused: Boolean? = null,
        cost: Int? = null,
        globalCooldownSec: Int? = null,
        prompt: String? = null,
        isEnabled: Boolean? = null,
    ): CustomReward = session.withToken { token ->
        helix.updateCustomReward(token, userId(token), rewardId, isPaused, cost, globalCooldownSec, prompt, isEnabled)
    }

    /** Fulfils (keeps the points) or cancels (refunds) a waiting redemption. See [HelixClient.updateRedemptionStatus]. */
    suspend fun updateRedemptionStatus(rewardId: String, redemptionId: String, status: RedemptionStatus) = session.withToken { token ->
        helix.updateRedemptionStatus(token, userId(token), rewardId, redemptionId, status)
    }

    /** The signed-in channel's blocked terms (scope moderator:read:blocked_terms), every page. */
    suspend fun blockedTerms(): List<String> = session.withToken { token ->
        val id = userId(token)
        helix.getBlockedTerms(token, id, id)
    }

    /** Queues a raid from the signed-in channel to [toId] (scope channel:manage:raids). See [HelixClient.startRaid]. */
    suspend fun startRaid(toId: String) = session.withToken { token -> helix.startRaid(token, userId(token), toId) }

    /** Cancels the signed-in channel's pending raid; false when there was none. */
    suspend fun cancelRaid(): Boolean = session.withToken { token -> helix.cancelRaid(token, userId(token)) }

    /** Live channels the signed-in user follows (scope user:read:follows), most viewers first. */
    suspend fun followedLiveChannels(): List<LiveChannel> = session.withToken { token ->
        helix.getFollowedStreams(token, userId(token)).sortedByDescending { it.viewers ?: 0 }
    }

    /** Live channels matching [query], for the raid picker's search. */
    suspend fun searchLiveChannels(query: String): List<LiveChannel> = session.withToken { token -> helix.searchLiveChannels(token, query) }

    /** Twitch's own shoutout for [toId] in the signed-in channel (scope moderator:manage:shoutouts). */
    suspend fun shoutout(toId: String) = session.withToken { token -> val id = userId(token); helix.sendShoutout(token, id, toId, id) }

    /** Which of [userIds] are live now. */
    suspend fun liveChannels(userIds: List<String>): List<LiveChannel> = session.withToken { token -> helix.getLiveStreams(token, userIds) }

    /** The user with [login], or null when there's none. */
    suspend fun userByLogin(login: String): TwitchUser? = session.withToken { token -> helix.getUsersByLogin(token, listOf(login)).firstOrNull() }

    private suspend fun userId(token: TwitchToken): String = token.userId ?: helix.getCurrentUser(token).id
}
