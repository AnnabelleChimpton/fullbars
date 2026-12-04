package app.irlsupreme.twitch

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** A chat badge, e.g. setId="moderator", id="1". */
data class ChatBadge(val setId: String, val id: String, val info: String?)

/** A piece of a chat message: plain text, or a Twitch emote (drawn from its id; [Emote.name] is its text). */
sealed interface ChatFragment {
    val text: String

    data class Text(override val text: String) : ChatFragment
    data class Emote(override val text: String, val id: String) : ChatFragment
}

/**
 * Twitch's fragments as [ChatFragment]s: emotes kept, everything else (mentions, cheermotes) as text. An emote id is
 * only trusted when it looks like one, since it ends up in an image URL and a file name.
 */
internal fun chatFragments(dto: List<FragmentDto>?): List<ChatFragment> = dto.orEmpty().map { f ->
    val id = f.emote?.id
    if (f.type == "emote" && id != null && EMOTE_ID.matches(id)) ChatFragment.Emote(f.text, id) else ChatFragment.Text(f.text)
}

private val EMOTE_ID = Regex("[A-Za-z0-9_]{1,64}")

/**
 * A cheer's own words: the message without its cheermotes ("Cheer100"), which Twitch marks as fragments of their own.
 * Without fragments, words shaped like a cheermote (letters then a number) are dropped. Null when nothing is left.
 */
internal fun cheerWords(dto: ChatTextDto): String? {
    val f = dto.fragments
    val text = if (!f.isNullOrEmpty()) f.filter { it.type != "cheermote" }.joinToString("") { it.text }
    else dto.text.split(' ').filterNot { CHEERMOTE.matches(it) }.joinToString(" ")
    return text.replace(Regex("\\s+"), " ").trim().ifEmpty { null }
}

private val CHEERMOTE = Regex("[A-Za-z]+[0-9]+")

/** One `channel.chat.message` event (https://dev.twitch.tv/docs/eventsub/reference/chat#channel-chat-message). */
data class ChatMessage(
    val messageId: String,
    val broadcasterUserId: String,
    val chatterUserId: String,
    val chatterLogin: String,
    val chatterDisplayName: String,
    /** Hex name color like "#FF0000", or null when the user never set one. */
    val color: String?,
    val text: String,
    val badges: List<ChatBadge>,
    /** text, channel_points_highlighted, channel_points_sub_only, user_intro, power_ups_*. */
    val messageType: String,
    val replyParentMessageId: String?,
    /** Non-null when the message came from another channel in a Shared Chat session. */
    val sourceBroadcasterUserId: String?,
    /** Bits cheered with this message, if any. */
    val bits: Int? = null,
    /** With [bits]: the message's own words, without the cheermotes; null when there are none. */
    val cheerMessage: String? = null,
    /** [text] in pieces, with Twitch emotes marked, so they can be drawn as images. Empty: just [text]. */
    val fragments: List<ChatFragment> = emptyList(),
    /**
     * Non-null for a Twitch notice shown in chat rather than something typed, in words that follow the name, e.g.
     * "watched 12 streams in a row" for a shared watch streak. [text] is then the viewer's own message, often empty.
     */
    val notice: String? = null,
) {
    val isBroadcaster: Boolean get() = chatterUserId == broadcasterUserId || badges.any { it.setId == "broadcaster" }
    val isModerator: Boolean get() = badges.any { it.setId == "moderator" }
    val isVip: Boolean get() = badges.any { it.setId == "vip" }
    val isSubscriber: Boolean get() = badges.any { it.setId == "subscriber" || it.setId == "founder" }

    /** True when the message was sent in a different channel and relayed by Shared Chat. */
    val isFromSharedChat: Boolean get() = sourceBroadcasterUserId != null && sourceBroadcasterUserId != broadcasterUserId
}

/**
 * Something a viewer gave or did, worth telling the streamer about and maybe an on-stream alert. From
 * `channel.chat.notification` (subs, resubs, upgrades, gift subs, pay-it-forwards, raids, charity donations: all with
 * the chat scope Fullbars already has), `channel.bits.use` (cheers, Power-ups; needs bits:read) or cheers in
 * `channel.chat.message` without it, `channel.follow` v2 (needs moderator:read:followers), `channel.hype_train.*` v2,
 * and channel points redemptions. [id] is Twitch's message id, for de-duplication.
 */
sealed interface TwitchAlert {
    val id: String
    /** Who did it ("Anonymous" for anonymous gifts and cheers). */
    val user: String

    data class Follow(override val id: String, override val user: String) : TwitchAlert
    /**
     * [tier]: "1000", "2000", "3000" (or Prime); [months]: cumulative, when Twitch says (resubs). [message]: what the
     * viewer wrote with it, when they wrote something. [upgrade]: a gifted or Prime sub turned into a paid one.
     */
    data class Sub(
        override val id: String,
        override val user: String,
        val tier: String,
        val prime: Boolean,
        val months: Int?,
        val message: String? = null,
        val upgrade: Boolean = false,
    ) : TwitchAlert
    /** One person gifting [count] subs (a batch shows once, not once per recipient; a pay-it-forward is one). */
    data class GiftSubs(override val id: String, override val user: String, val count: Int, val tier: String) : TwitchAlert
    /** [userId] / [login]: the raider's channel, when Twitch says, so they can be raided back. */
    data class Raid(
        override val id: String,
        override val user: String,
        val viewers: Int,
        val userId: String? = null,
        val login: String? = null,
    ) : TwitchAlert
    /** [message]: the words cheered with, without the Cheer100-style tokens; null when there are none. */
    data class Cheer(override val id: String, override val user: String, val bits: Int, val message: String? = null) : TwitchAlert
    /** A tip through StreamElements or Streamlabs ([TipsClient]); [amount] is ready to show ("$4.20"). */
    data class Tip(override val id: String, override val user: String, val amount: String) : TwitchAlert
    /**
     * A Power-up bought with Bits: [what] in words that follow "used" ("a giant emote", "a message effect", "an
     * on-screen celebration", or a Custom Power-up's title). [message]: the viewer's words, when there are some.
     */
    data class PowerUp(override val id: String, override val user: String, val bits: Int, val what: String, val message: String? = null) : TwitchAlert
    /** A donation to the channel's charity campaign; [amount] is ready to show ("$10.00"). */
    data class Charity(override val id: String, override val user: String, val amount: String, val charity: String? = null) : TwitchAlert
    /**
     * A hype train starting, reaching a new [level], or ending. [user] is its top contributor, or "Chat" when Twitch
     * names nobody. [total]: points so far (Bits count 1 each, subs 500/1000/2500 by tier).
     */
    data class HypeTrain(override val id: String, override val user: String, val level: Int, val phase: HypePhase, val total: Int) : TwitchAlert
    /**
     * A channel points redemption of one of the channel's rewards (not Fullbars' viewer TTS reward), or one of
     * Twitch's own (a highlighted message, an emote unlock). [cost] in channel points, 0 when unknown. [text]: what the
     * viewer typed, when the reward asks for something.
     */
    data class Reward(override val id: String, override val user: String, val title: String, val cost: Int, val text: String? = null) : TwitchAlert
}

enum class HypePhase { BEGIN, LEVEL, END }

/**
 * A hype train as Twitch last described it (`channel.hype_train.begin/progress/end` v2). [progress] of [goal] points
 * toward the next level; [expiresAt] (ISO-8601) when it runs out unless someone adds to it, null once [ended].
 * [kind]: regular, treasure, golden_kappa or mythic. [shared]: running across several channels in a Shared Chat.
 */
data class HypeTrainState(
    val id: String,
    val level: Int,
    val progress: Int,
    val goal: Int,
    val total: Int,
    val expiresAt: String?,
    val kind: String,
    val shared: Boolean,
    val top: List<HypeContributor>,
    val ended: Boolean = false,
)

/** One of a hype train's top contributors: [type] bits, subscription or other; [total] in points. */
data class HypeContributor(val name: String, val type: String, val total: Int)

/** The streamer's own raid going out (`channel.raid` from their channel): [viewers] went to [toName]. */
data class RaidSent(val toId: String, val toLogin: String, val toName: String, val viewers: Int)

/** An ad break starting on the channel (`channel.ad_break.begin`), [durationSeconds] long. */
data class AdBreak(val durationSeconds: Int, val automatic: Boolean)

/**
 * A viewer redeeming Fullbars' channel points reward (`channel.channel_points_custom_reward_redemption.add`).
 * [id] is the redemption's id, for [TwitchClient.updateRedemptionStatus]; [user] is the display name; [text] is what
 * the viewer typed, trimmed (empty when the reward asks for nothing).
 */
data class Redemption(
    val id: String,
    val rewardId: String,
    val user: String,
    val userLogin: String,
    val text: String,
    val rewardTitle: String = "",
    val cost: Int = 0,
)

/** Parsed EventSub WebSocket frame (https://dev.twitch.tv/docs/eventsub/handling-websocket-events/). */
/** Something a mod (or Twitch) took out of chat. */
sealed interface ChatModeration {
    /** One message, by the id its [ChatMessage.messageId] had. */
    data class MessageDeleted(val messageId: String) : ChatModeration
    /** Everything [userId] said: they were timed out or banned. */
    data class UserCleared(val userId: String) : ChatModeration
    data object ChatCleared : ChatModeration
}

internal sealed interface EventSubMessage {
    val messageId: String

    data class Welcome(override val messageId: String, val sessionId: String, val keepaliveTimeoutSeconds: Int?) : EventSubMessage
    data class Keepalive(override val messageId: String) : EventSubMessage
    data class Reconnect(override val messageId: String, val reconnectUrl: String) : EventSubMessage
    data class Notification(override val messageId: String, val subscriptionType: String, val event: JsonObject) : EventSubMessage
    data class Revocation(override val messageId: String, val subscriptionType: String, val status: String) : EventSubMessage
    data class Unknown(override val messageId: String, val type: String) : EventSubMessage
}

internal object EventSubParser {
    fun parse(text: String): EventSubMessage {
        val frame = decodeOrThrow("EventSub frame") { TwitchJson.decodeFromString(FrameDto.serializer(), text) }
        val id = frame.metadata.messageId
        val payload = frame.payload
        return when (frame.metadata.messageType) {
            "session_welcome" -> {
                val session = payload.session ?: throw TwitchException.Protocol("welcome without session")
                EventSubMessage.Welcome(id, session.id, session.keepaliveTimeoutSeconds)
            }
            "session_keepalive" -> EventSubMessage.Keepalive(id)
            "session_reconnect" -> {
                val url = payload.session?.reconnectUrl ?: throw TwitchException.Protocol("reconnect without reconnect_url")
                EventSubMessage.Reconnect(id, url)
            }
            "notification" -> EventSubMessage.Notification(
                id,
                frame.metadata.subscriptionType ?: payload.subscription?.type.orEmpty(),
                payload.event ?: JsonObject(emptyMap()),
            )
            "revocation" -> EventSubMessage.Revocation(
                id,
                frame.metadata.subscriptionType ?: payload.subscription?.type.orEmpty(),
                payload.subscription?.status ?: "unknown",
            )
            else -> EventSubMessage.Unknown(id, frame.metadata.messageType)
        }
    }

    /** A `channel.chat.message_delete`, `channel.chat.clear_user_messages` or `channel.chat.clear` event; null if it names nothing. */
    fun parseModeration(type: String, event: JsonObject): ChatModeration? {
        fun str(k: String) = (event[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.ifEmpty { null }
        return when (type) {
            TwitchChatClient.MESSAGE_DELETE_TYPE -> str("message_id")?.let { ChatModeration.MessageDeleted(it) }
            TwitchChatClient.CLEAR_USER_TYPE -> str("target_user_id")?.let { ChatModeration.UserCleared(it) }
            TwitchChatClient.CLEAR_TYPE -> ChatModeration.ChatCleared
            else -> null
        }
    }

    fun parseChatMessage(event: JsonObject): ChatMessage {
        val e = decodeOrThrow("channel.chat.message event") { TwitchJson.decodeFromJsonElement(ChatEventDto.serializer(), event) }
        return ChatMessage(
            messageId = e.messageId,
            broadcasterUserId = e.broadcasterUserId,
            chatterUserId = e.chatterUserId,
            chatterLogin = e.chatterUserLogin,
            chatterDisplayName = e.chatterUserName,
            color = e.color?.takeIf { it.isNotBlank() },
            text = e.message.text,
            badges = e.badges.orEmpty().map { ChatBadge(it.setId, it.id, it.info?.takeIf { i -> i.isNotBlank() }) },
            messageType = e.messageType ?: "text",
            replyParentMessageId = e.reply?.parentMessageId,
            sourceBroadcasterUserId = e.sourceBroadcasterUserId,
            bits = e.cheer?.bits?.takeIf { it > 0 },
            cheerMessage = if ((e.cheer?.bits ?: 0) > 0) cheerWords(e.message) else null,
            fragments = chatFragments(e.message.fragments).takeIf { f -> f.any { it is ChatFragment.Emote } }.orEmpty(),
        )
    }

    /**
     * A `channel.chat.notification` as an alert, or null for the kinds that aren't one (announcements, upgrades, ...)
     * and for the individual gifts of a community gift batch (the batch itself is the alert).
     */
    fun parseChatNotification(messageId: String, event: JsonObject): TwitchAlert? {
        val e = decodeOrThrow("channel.chat.notification event") { TwitchJson.decodeFromJsonElement(ChatNotificationDto.serializer(), event) }
        val who = if (e.chatterIsAnonymous == true) "Anonymous" else e.chatterUserName ?: "Someone"
        val said = e.message?.text?.trim()?.ifEmpty { null }
        return when (e.noticeType) {
            "sub" -> e.sub?.let { TwitchAlert.Sub(messageId, who, it.subTier ?: "1000", it.isPrime == true, null, said) }
            "resub" -> e.resub?.let { TwitchAlert.Sub(messageId, who, it.subTier ?: "1000", it.isPrime == true, it.cumulativeMonths, said) }
            "community_sub_gift" -> e.communitySubGift?.let { TwitchAlert.GiftSubs(messageId, who, it.total ?: 1, it.subTier ?: "1000") }
            "sub_gift" -> e.subGift?.takeIf { it.communityGiftId.isNullOrEmpty() }?.let { TwitchAlert.GiftSubs(messageId, who, 1, it.subTier ?: "1000") }
            "raid" -> e.raid?.let { TwitchAlert.Raid(messageId, it.userName ?: who, it.viewerCount ?: 0, it.userId?.ifBlank { null }, it.userLogin?.ifBlank { null }) }
            "gift_paid_upgrade" -> TwitchAlert.Sub(messageId, who, "1000", prime = false, months = null, message = said, upgrade = true)
            "prime_paid_upgrade" -> TwitchAlert.Sub(messageId, who, e.primePaidUpgrade?.subTier ?: "1000", prime = false, months = null, message = said, upgrade = true)
            "pay_it_forward" -> TwitchAlert.GiftSubs(messageId, who, 1, "1000")
            "charity_donation" -> e.charityDonation?.let { d ->
                val amount = d.amount?.let { money(it.value, it.decimalPlaces ?: it.decimalPlace ?: 2, it.currency) } ?: return null
                TwitchAlert.Charity(messageId, who, amount, d.charityName?.ifBlank { null })
            }
            else -> null
        }
    }

    /**
     * A `channel.chat.notification` that Twitch shows in chat as a line of its own and Fullbars has no alert for, as a
     * chat message with [ChatMessage.notice] set: so far a viewer sharing their watch streak. Null for everything else.
     */
    fun parseChatNotice(messageId: String, event: JsonObject): ChatMessage? {
        val e = decodeOrThrow("channel.chat.notification event") { TwitchJson.decodeFromJsonElement(ChatNotificationDto.serializer(), event) }
        val notice = when (e.noticeType) {
            "watch_streak" -> e.watchStreak?.streakCount?.takeIf { it > 0 }?.let { "watched $it streams in a row" } ?: "shared a watch streak"
            "bits_badge_tier" -> e.bitsBadgeTier?.tier?.takeIf { it > 0 }?.let { "unlocked the ${"%,d".format(java.util.Locale.US, it)} Bits badge" } ?: return null
            else -> return null
        }
        val login = e.chatterUserLogin ?: return null
        val text = e.message?.text.orEmpty()
        return ChatMessage(
            messageId = e.messageId ?: messageId,
            broadcasterUserId = e.broadcasterUserId.orEmpty(),
            chatterUserId = e.chatterUserId.orEmpty(),
            chatterLogin = login,
            chatterDisplayName = e.chatterUserName ?: login,
            color = e.color?.takeIf { it.isNotBlank() },
            text = text,
            badges = e.badges.orEmpty().map { ChatBadge(it.setId, it.id, it.info?.takeIf { i -> i.isNotBlank() }) },
            messageType = e.noticeType,
            replyParentMessageId = null,
            sourceBroadcasterUserId = e.sourceBroadcasterUserId,
            fragments = chatFragments(e.message?.fragments).takeIf { f -> f.any { it is ChatFragment.Emote } }.orEmpty(),
            notice = notice,
        )
    }

    fun parseRedemption(event: JsonObject): Redemption {
        val e = decodeOrThrow("channel points redemption event") { TwitchJson.decodeFromJsonElement(RedemptionDto.serializer(), event) }
        val rewardId = e.reward?.id ?: throw TwitchException.Protocol("redemption without reward")
        return Redemption(
            id = e.id,
            rewardId = rewardId,
            user = e.userName ?: e.userLogin,
            userLogin = e.userLogin,
            text = e.userInput.orEmpty().trim(),
            rewardTitle = e.reward.title.orEmpty(),
            cost = e.reward.cost ?: 0,
        )
    }

    fun parseFollow(messageId: String, event: JsonObject): TwitchAlert.Follow {
        val e = decodeOrThrow("channel.follow event") { TwitchJson.decodeFromJsonElement(FollowDto.serializer(), event) }
        return TwitchAlert.Follow(messageId, e.userName)
    }

    /**
     * A `channel.bits.use` event: a cheer, a Power-up or a Custom Power-up. Null for kinds this client doesn't know
     * (Twitch adds them now and then).
     */
    fun parseBitsUse(messageId: String, event: JsonObject): TwitchAlert? {
        val e = decodeOrThrow("channel.bits.use event") { TwitchJson.decodeFromJsonElement(BitsUseDto.serializer(), event) }
        val who = e.userName?.ifBlank { null } ?: e.userLogin?.ifBlank { null } ?: "Anonymous"
        val words = e.message?.let { cheerWords(it) }
        return when (e.type) {
            "cheer" -> TwitchAlert.Cheer(messageId, who, e.bits, words)
            "power_up" -> TwitchAlert.PowerUp(messageId, who, e.bits, powerUpWords(e.powerUp?.type), words)
            "custom_power_up" -> TwitchAlert.PowerUp(messageId, who, e.bits, e.customPowerUp?.title?.ifBlank { null } ?: "a Power-up", words)
            else -> null
        }
    }

    /** A hype train event (begin, progress or end, all v2) as its current state. */
    fun parseHypeTrain(event: JsonObject, ended: Boolean): HypeTrainState {
        val e = decodeOrThrow("hype train event") { TwitchJson.decodeFromJsonElement(HypeTrainDto.serializer(), event) }
        return HypeTrainState(
            id = e.id,
            level = e.level.coerceAtLeast(1),
            progress = e.progress ?: 0,
            goal = e.goal ?: 0,
            total = e.total,
            expiresAt = if (ended) null else e.expiresAt?.ifBlank { null },
            kind = e.type?.ifBlank { null } ?: "regular",
            shared = e.isSharedTrain == true,
            top = e.topContributions.orEmpty().map { HypeContributor(it.userName?.ifBlank { null } ?: it.userLogin.orEmpty(), it.type.orEmpty(), it.total) },
            ended = ended,
        )
    }

    /** A `channel.raid` event from the streamer's own channel: their raid went. */
    fun parseRaidOut(event: JsonObject): RaidSent {
        val e = decodeOrThrow("channel.raid event") { TwitchJson.decodeFromJsonElement(RaidEventDto.serializer(), event) }
        return RaidSent(e.toId, e.toLogin, e.toName?.ifBlank { null } ?: e.toLogin, e.viewers)
    }

    fun parseAdBreak(event: JsonObject): AdBreak {
        val e = decodeOrThrow("channel.ad_break.begin event") { TwitchJson.decodeFromJsonElement(AdBreakDto.serializer(), event) }
        return AdBreak(e.durationSeconds, e.isAutomatic == true)
    }

    /**
     * A `channel.channel_points_automatic_reward_redemption.add` v2 event (Twitch's own channel points rewards: a
     * highlighted message, an emote unlock) as a [TwitchAlert.Reward].
     */
    fun parseAutomaticReward(messageId: String, event: JsonObject): TwitchAlert.Reward {
        val e = decodeOrThrow("automatic reward event") { TwitchJson.decodeFromJsonElement(AutomaticRewardDto.serializer(), event) }
        val title = when (e.reward?.type) {
            "send_highlighted_message" -> "Highlight my message"
            "single_message_bypass_sub_mode" -> "Message in sub-only mode"
            "random_sub_emote_unlock" -> "Unlock a random emote"
            "chosen_sub_emote_unlock" -> "Unlock an emote"
            "chosen_modified_sub_emote_unlock" -> "Unlock a modified emote"
            else -> "A channel points reward"
        }
        return TwitchAlert.Reward(
            e.id ?: messageId, e.userName?.ifBlank { null } ?: e.userLogin.orEmpty(), title, e.reward?.channelPoints ?: 0,
            e.message?.text?.trim()?.ifEmpty { null },
        )
    }
}

/** A Power-up's kind in words that follow "used". */
internal fun powerUpWords(type: String?): String = when (type) {
    "gigantify_an_emote" -> "a giant emote"
    "message_effect" -> "a message effect"
    "celebration" -> "an on-screen celebration"
    else -> "a Power-up"
}

/** [value] in the currency's smallest units with [decimals] places, ready to show: "$10.00", "€5.00", "12.50 XYZ". */
internal fun money(value: Long, decimals: Int, currency: String?): String {
    val amount = java.math.BigDecimal.valueOf(value, decimals.coerceIn(0, 6))
    val code = currency?.trim()?.uppercase()?.takeIf { it.length == 3 } ?: return amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()
    return runCatching {
        val f = java.text.NumberFormat.getCurrencyInstance(java.util.Locale.US)
        f.currency = java.util.Currency.getInstance(code)
        f.format(amount)
    }.getOrElse { "${amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()} $code" }
}

@Serializable
internal data class FrameDto(val metadata: MetadataDto, val payload: PayloadDto = PayloadDto())

@Serializable
internal data class MetadataDto(
    @SerialName("message_id") val messageId: String,
    @SerialName("message_type") val messageType: String,
    @SerialName("subscription_type") val subscriptionType: String? = null,
)

@Serializable
internal data class PayloadDto(
    val session: SessionDto? = null,
    val subscription: EventSubSubscriptionDto? = null,
    val event: JsonObject? = null,
)

@Serializable
internal data class SessionDto(
    val id: String,
    val status: String? = null,
    @SerialName("keepalive_timeout_seconds") val keepaliveTimeoutSeconds: Int? = null,
    @SerialName("reconnect_url") val reconnectUrl: String? = null,
)

@Serializable
internal data class EventSubSubscriptionDto(val id: String? = null, val type: String? = null, val status: String? = null)

@Serializable
internal data class ChatEventDto(
    @SerialName("broadcaster_user_id") val broadcasterUserId: String,
    @SerialName("chatter_user_id") val chatterUserId: String,
    @SerialName("chatter_user_login") val chatterUserLogin: String,
    @SerialName("chatter_user_name") val chatterUserName: String,
    @SerialName("message_id") val messageId: String,
    val message: ChatTextDto,
    val color: String? = null,
    val badges: List<BadgeDto>? = null,
    @SerialName("message_type") val messageType: String? = null,
    val reply: ReplyDto? = null,
    @SerialName("source_broadcaster_user_id") val sourceBroadcasterUserId: String? = null,
    val cheer: CheerDto? = null,
)

@Serializable
internal data class ChatTextDto(val text: String, val fragments: List<FragmentDto>? = null)

@Serializable
internal data class FragmentDto(val type: String = "text", val text: String = "", val emote: EmoteDto? = null)

@Serializable
internal data class EmoteDto(val id: String? = null)

@Serializable
internal data class CheerDto(val bits: Int = 0)

@Serializable
internal data class ChatNotificationDto(
    @SerialName("notice_type") val noticeType: String,
    @SerialName("broadcaster_user_id") val broadcasterUserId: String? = null,
    @SerialName("chatter_user_id") val chatterUserId: String? = null,
    @SerialName("chatter_user_login") val chatterUserLogin: String? = null,
    @SerialName("chatter_user_name") val chatterUserName: String? = null,
    @SerialName("chatter_is_anonymous") val chatterIsAnonymous: Boolean? = null,
    @SerialName("message_id") val messageId: String? = null,
    val color: String? = null,
    val badges: List<BadgeDto>? = null,
    val message: ChatTextDto? = null,
    @SerialName("source_broadcaster_user_id") val sourceBroadcasterUserId: String? = null,
    @SerialName("watch_streak") val watchStreak: WatchStreakDto? = null,
    val sub: SubDto? = null,
    val resub: ResubDto? = null,
    @SerialName("sub_gift") val subGift: SubGiftDto? = null,
    @SerialName("community_sub_gift") val communitySubGift: CommunitySubGiftDto? = null,
    val raid: RaidDto? = null,
    @SerialName("prime_paid_upgrade") val primePaidUpgrade: SubDto? = null,
    @SerialName("charity_donation") val charityDonation: CharityDonationDto? = null,
    @SerialName("bits_badge_tier") val bitsBadgeTier: BitsBadgeTierDto? = null,
)

@Serializable
internal data class CharityDonationDto(@SerialName("charity_name") val charityName: String? = null, val amount: AmountDto? = null)

/** Twitch spells the places both ways: decimal_place in chat notifications, decimal_places in charity events. */
@Serializable
internal data class AmountDto(
    val value: Long = 0,
    @SerialName("decimal_place") val decimalPlace: Int? = null,
    @SerialName("decimal_places") val decimalPlaces: Int? = null,
    val currency: String? = null,
)

@Serializable
internal data class BitsBadgeTierDto(val tier: Int? = null)

@Serializable
internal data class BitsUseDto(
    @SerialName("user_login") val userLogin: String? = null,
    @SerialName("user_name") val userName: String? = null,
    val bits: Int = 0,
    val type: String = "",
    val message: ChatTextDto? = null,
    @SerialName("power_up") val powerUp: PowerUpDto? = null,
    @SerialName("custom_power_up") val customPowerUp: CustomPowerUpDto? = null,
)

@Serializable
internal data class PowerUpDto(val type: String? = null)

@Serializable
internal data class CustomPowerUpDto(val title: String? = null)

@Serializable
internal data class HypeTrainDto(
    val id: String,
    val level: Int = 1,
    val total: Int = 0,
    val progress: Int? = null,
    val goal: Int? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
    val type: String? = null,
    @SerialName("is_shared_train") val isSharedTrain: Boolean? = null,
    @SerialName("top_contributions") val topContributions: List<HypeContributionDto>? = null,
)

@Serializable
internal data class HypeContributionDto(
    @SerialName("user_login") val userLogin: String? = null,
    @SerialName("user_name") val userName: String? = null,
    val type: String? = null,
    val total: Int = 0,
)

@Serializable
internal data class RaidEventDto(
    @SerialName("to_broadcaster_user_id") val toId: String,
    @SerialName("to_broadcaster_user_login") val toLogin: String,
    @SerialName("to_broadcaster_user_name") val toName: String? = null,
    val viewers: Int = 0,
)

@Serializable
internal data class AdBreakDto(
    @SerialName("duration_seconds") val durationSeconds: Int = 0,
    @SerialName("is_automatic") val isAutomatic: Boolean? = null,
)

@Serializable
internal data class AutomaticRewardDto(
    val id: String? = null,
    @SerialName("user_login") val userLogin: String? = null,
    @SerialName("user_name") val userName: String? = null,
    val reward: AutomaticRewardInfoDto? = null,
    val message: ChatTextDto? = null,
)

@Serializable
internal data class AutomaticRewardInfoDto(val type: String? = null, @SerialName("channel_points") val channelPoints: Int? = null)

@Serializable
internal data class SubDto(@SerialName("sub_tier") val subTier: String? = null, @SerialName("is_prime") val isPrime: Boolean? = null)

@Serializable
internal data class ResubDto(
    @SerialName("sub_tier") val subTier: String? = null,
    @SerialName("is_prime") val isPrime: Boolean? = null,
    @SerialName("cumulative_months") val cumulativeMonths: Int? = null,
)

@Serializable
internal data class SubGiftDto(@SerialName("sub_tier") val subTier: String? = null, @SerialName("community_gift_id") val communityGiftId: String? = null)

@Serializable
internal data class CommunitySubGiftDto(val total: Int? = null, @SerialName("sub_tier") val subTier: String? = null)

@Serializable
internal data class RaidDto(
    @SerialName("user_id") val userId: String? = null,
    @SerialName("user_login") val userLogin: String? = null,
    @SerialName("user_name") val userName: String? = null,
    @SerialName("viewer_count") val viewerCount: Int? = null,
)

@Serializable
internal data class WatchStreakDto(
    @SerialName("streak_count") val streakCount: Int? = null,
    @SerialName("channel_points_awarded") val channelPointsAwarded: Int? = null,
)

@Serializable
internal data class RedemptionDto(
    val id: String,
    @SerialName("user_login") val userLogin: String,
    @SerialName("user_name") val userName: String? = null,
    @SerialName("user_input") val userInput: String? = null,
    val status: String? = null,
    val reward: RedemptionRewardDto? = null,
)

@Serializable
internal data class RedemptionRewardDto(val id: String, val title: String? = null, val cost: Int? = null)

@Serializable
internal data class FollowDto(@SerialName("user_name") val userName: String)

@Serializable
internal data class BadgeDto(@SerialName("set_id") val setId: String, val id: String, val info: String? = null)

@Serializable
internal data class ReplyDto(@SerialName("parent_message_id") val parentMessageId: String? = null)
