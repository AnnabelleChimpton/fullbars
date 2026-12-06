package app.irlsupreme.service

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/*
 * AltStream chat, read while live and shown with Twitch chat. AltStream's public API needs no sign-in for a public
 * channel: GET /api/chat?channel=<name> gives the last day of chat, and /api/chat/stream?channel=<name> is a
 * Server-Sent Events feed of what's said from then on (60 requests a minute per address). Read only: answering in
 * AltStream chat would need a bot token the streamer makes on AltStream.
 */

/** The channel name the streamer typed, or pasted as a link, as AltStream's API wants it; null if it isn't one. */
object AltStreamChannel {
    private val name = Regex("^[a-z0-9_][a-z0-9_.-]{0,39}$")

    fun normalize(input: String): String? {
        var s = input.trim()
        s = s.substringBefore('?').substringBefore('#').trimEnd('/')
        s = s.replaceFirst(Regex("(?i)^https?://"), "").replaceFirst(Regex("(?i)^(www\\.)?altstream\\.online/"), "")
        s = s.removePrefix("@").lowercase(Locale.ROOT)
        return s.takeIf { name.matches(it) }
    }
}

/** Something that happened in AltStream chat. */
sealed interface AltStreamEvent {
    /**
     * A chat message. [text] is what they typed (empty for a sticker on its own, named by [sticker]). [highlight]: paid
     * for with channel points to stand out. [trusted]: a mod or a subscriber of this channel, for Read chat aloud.
     * [missed]: said while the connection was down, filled in on rejoining (see [AltStreamSeen.missed]).
     */
    data class Message(
        val id: String?,
        val name: String,
        val color: String?,
        val text: String,
        val sticker: String? = null,
        val broadcaster: Boolean = false,
        val trusted: Boolean = false,
        val highlight: Boolean = false,
        val sentAtMs: Long? = null,
        val missed: Boolean = false,
    ) : AltStreamEvent

    /**
     * Support: a tip, a membership, a shop purchase, a raid, a reward redeemed. [did] follows the name ("tipped
     * $5.00"). [amount]: a tip's money, ready to show; [tier]: a membership's tier name; [viewers]: a raid's;
     * [reward]: the reward's name.
     */
    data class Support(
        val id: String?,
        val name: String,
        val did: String,
        val message: String?,
        val missed: Boolean = false,
        val kind: AltSupportKind = AltSupportKind.TIP,
        val amount: String? = null,
        val tier: String? = null,
        val viewers: Long? = null,
        val reward: String? = null,
    ) : AltStreamEvent

    /** A mod deleted a message. */
    data class Delete(val targetId: String) : AltStreamEvent

    /** A mod cleared the chat. */
    data object Clear : AltStreamEvent
}

/**
 * AltStream's chat events, from the JSON its feed and its recent-chat endpoint send. Reads both shapes its docs show:
 * v1 (flat: author, userColor, text, roles) and v2 (nested: author{displayName, color, roles}, message{text}), one event
 * or an array of them, and fields wrapped in a `data` object. Anything it can't read is skipped.
 */
object AltStreamChatParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * [text]'s events. [sseType]: the feed's own `event:` name for it, used when the JSON doesn't say its type (the
     * docs show the type inside the JSON, but the feed itself hasn't been seen yet).
     */
    fun parse(text: String, sseType: String? = null): List<AltStreamEvent> {
        val el = runCatching { json.parseToJsonElement(text) }.getOrNull() ?: return emptyList()
        return when (el) {
            is JsonArray -> el.mapNotNull { (it as? JsonObject)?.let { o -> event(o, sseType) } }
            is JsonObject -> listOfNotNull(event(el, sseType))
            else -> emptyList()
        }
    }

    internal fun event(o: JsonObject, sseType: String? = null): AltStreamEvent? {
        val data = o.obj("data")
        // The feed's event name only when it's one of these: a generic one ("chat") mustn't turn messages into unknowns.
        val fromFeed = sseType?.lowercase(Locale.ROOT)?.takeIf { it in knownTypes }
        val type = (o.str("type") ?: o.str("event") ?: data?.str("type"))?.lowercase(Locale.ROOT) ?: fromFeed ?: "message"
        val id = o.str("id") ?: o.obj("message")?.str("id") ?: data?.str("id")
        return when (type) {
            "message", "reply", "highlight" -> message(o, data, id, highlight = type == "highlight")
            "redemption" -> {
                val reward = (o.str("rewardName") ?: data?.str("rewardName") ?: o.obj("reward")?.str("name") ?: data?.obj("reward")?.str("name"))?.let { clean(it, MAX_LABEL) }
                support(o, data, id, if (reward != null) "redeemed $reward" else "redeemed a reward", data?.str("userInput") ?: o.str("userInput"))
                    .copy(kind = AltSupportKind.REWARD, reward = reward)
            }
            "tip" -> {
                val amount = money(data?.get("amount") ?: o["amount"], data?.str("currency") ?: o.str("currency"))
                support(o, data, id, if (amount != null) "tipped $amount" else "tipped", data?.str("message") ?: o.str("message"))
                    .copy(kind = AltSupportKind.TIP, amount = amount)
            }
            "subscription" -> {
                val tier = (data?.str("tier") ?: o.str("tier"))?.let { clean(it, MAX_LABEL) }
                support(o, data, id, if (tier != null) "became a supporter ($tier)" else "became a supporter", data?.str("message"))
                    .copy(kind = AltSupportKind.SUPPORTER, tier = tier)
            }
            "shop" -> support(o, data, id, "bought from your shop", data?.str("message")).copy(kind = AltSupportKind.SHOP)
            "raid", "raid_received" -> {
                val raider = data?.get("raider") ?: o["raider"]
                val name = (raider as? JsonObject)?.let { it.str("displayName") ?: it.str("name") ?: it.str("username") } ?: (raider as? JsonPrimitive)?.contentOrNull()
                val viewers = (data?.get("viewerCount") ?: o["viewerCount"] ?: data?.get("viewers"))?.let { (it as? JsonPrimitive)?.longOrNull }
                val did = if (viewers != null) "raided with $viewers viewer${if (viewers == 1L) "" else "s"}" else "raided"
                AltStreamEvent.Support(
                    id, name?.let { clean(it, MAX_NAME) }?.ifEmpty { null } ?: authorName(o, data) ?: SOMEONE, did, null,
                    kind = AltSupportKind.RAID, viewers = viewers,
                )
            }
            "delete" -> (o.str("targetId") ?: data?.str("targetId"))?.let { AltStreamEvent.Delete(it) }
            "clear" -> AltStreamEvent.Clear
            else -> null
        }
    }

    private fun message(o: JsonObject, data: JsonObject?, id: String?, highlight: Boolean): AltStreamEvent.Message? {
        val msg = o["message"]
        val text = (msg as? JsonObject)?.str("text") ?: (msg as? JsonPrimitive)?.contentOrNull() ?: o.str("text") ?: data?.str("text") ?: ""
        val sticker = (msg as? JsonObject)?.obj("sticker")?.str("name") ?: o.str("stickerName") ?: o.obj("sticker")?.str("name")
            ?: o.str("stickerUrl")?.let { stickerName(it) }
        if (text.isBlank() && sticker == null) return null
        val author = o.obj("author")
        val roles = o.obj("roles") ?: author?.obj("roles")
        val broadcaster = roles?.bool("broadcaster") == true || o.bool("isBroadcaster") == true
        val trusted = roles?.bool("moderator") == true || roles?.bool("subscriber") == true || roles?.bool("channelSubscriber") == true ||
            o.bool("isSubscriber") == true
        return AltStreamEvent.Message(
            id = id,
            name = authorName(o, data) ?: SOMEONE,
            color = (o.str("userColor") ?: author?.str("color"))?.takeIf { hex.matches(it) },
            text = clean(text, MAX_TEXT),
            sticker = sticker?.let { clean(it, MAX_LABEL) },
            broadcaster = broadcaster,
            trusted = trusted,
            highlight = highlight,
            sentAtMs = (o["sentAt"] as? JsonPrimitive)?.longOrNull,
        )
    }

    private fun support(o: JsonObject, data: JsonObject?, id: String?, did: String, message: String?) =
        AltStreamEvent.Support(id, authorName(o, data) ?: SOMEONE, did, message?.let { clean(it, MAX_TEXT) }?.ifEmpty { null })

    /** Who: v1's author string, v2's author object, or a support event's `from`. */
    private fun authorName(o: JsonObject, data: JsonObject?): String? {
        val a = o["author"]
        return listOfNotNull(
            (a as? JsonObject)?.str("displayName"), (a as? JsonPrimitive)?.contentOrNull(), o.str("authorUsername"),
            data?.str("from"), data?.str("username"), (a as? JsonObject)?.str("channelName"),
        ).map { clean(it, MAX_NAME) }.firstOrNull { it.isNotEmpty() }
    }

    /** "$5.00", "£3", "10 CAD": the amount with its currency, as people say it. */
    internal fun money(amount: JsonElement?, currency: String?): String? {
        val p = amount as? JsonPrimitive ?: return null
        // A figure sent as text ("5.00") is said as written; a number gets cents only when it has them.
        val n = if (p.isString) null else p.doubleOrNull
        val figure = when {
            n == null -> p.contentOrNull()?.let { clean(it, MAX_FIGURE) }?.ifEmpty { null } ?: return null
            n % 1.0 == 0.0 -> n.toLong().toString()
            else -> String.format(Locale.ROOT, "%.2f", n)
        }
        return when (val code = currency?.let { clean(it, MAX_CURRENCY) }?.uppercase(Locale.ROOT)) {
            null, "" -> figure
            "USD" -> "$$figure"
            "GBP" -> "£$figure"
            "EUR" -> "€$figure"
            else -> "$figure $code"
        }
    }

    private fun stickerName(url: String) = url.substringAfterLast('/').substringBefore('.').ifEmpty { null }

    /** The event types AltStream's docs list. */
    private val knownTypes = setOf(
        "message", "reply", "highlight", "redemption", "tip", "subscription", "shop", "raid", "raid_received", "delete", "clear",
    )

    private val hex = Regex("^#[0-9A-Fa-f]{6}$")

    /**
     * Words from AltStream as the app will show and say them: on one line, without control characters or the marks
     * that reverse text direction, and no longer than [max]. Its own limits aren't documented, and these words go on
     * the stream and into the streamer's ears.
     */
    internal fun clean(s: String, max: Int): String = unsafe.replace(s, " ").trim().take(max).trimEnd()

    private val unsafe = Regex("[\\p{Cc}\u202A-\u202E\u2066-\u2069]+")
    private const val MAX_NAME = 40
    private const val MAX_TEXT = 500
    private const val MAX_LABEL = 60
    private const val MAX_FIGURE = 12
    private const val MAX_CURRENCY = 5
    private const val SOMEONE = "Someone"

    private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull()
    private fun JsonObject.bool(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
    private fun JsonPrimitive.contentOrNull(): String? = if (this is JsonNull) null else content
}

/** One Server-Sent Event: its `event:` name, if the feed gave one, and its data. */
data class SseFrame(val type: String?, val data: String)

/**
 * Server-Sent Events, a line at a time: [line] gives back the event when the blank line that ends it arrives. A bare
 * JSON line (a feed that sends one object per line without `data:`) is taken as an event of its own.
 */
class SseFrames {
    private val data = StringBuilder()
    private var has = false
    private var type: String? = null

    fun line(l: String): SseFrame? {
        if (l.isEmpty()) {
            val t = type
            type = null
            if (!has) return null
            return SseFrame(t, data.toString()).also { data.setLength(0); has = false }
        }
        if (!has && type == null && (l.startsWith("{") || l.startsWith("["))) return SseFrame(null, l)
        if (l.startsWith(":")) return null // a comment, often a keep-alive
        val field = l.substringBefore(':')
        var value = if (':' in l) l.substringAfter(':') else ""
        if (value.startsWith(' ')) value = value.substring(1)
        when (field) {
            "data" -> {
                if (has) data.append('\n')
                data.append(value)
                has = true
            }
            "event" -> type = value.trim().ifEmpty { null }
        }
        return null
    }
}

/**
 * Which messages are new. Before the first feed opens, the recent chat is read as the [baseline]: what was said before
 * the stream, never shown. After a dropped connection, the recent chat fills in what was [missed]. A message the feed
 * sends twice shows once.
 */
class AltStreamSeen(private val keep: Int = 1000) {
    private val ids = LinkedHashSet<String>()

    /**
     * The baseline has been read: from then on the recent chat is what was missed. Until it has (AltStream couldn't be
     * asked), the next recent chat read is still the baseline, or a day of old chat would show as missed.
     */
    var baselined = false
        private set

    /** Marks [id] seen; true if it wasn't already. A message without an id can't be told apart, so it's always new. */
    fun admit(id: String?): Boolean {
        if (id == null) return true
        if (!ids.add(id)) return false
        if (ids.size > keep) ids.remove(ids.first())
        return true
    }

    /** The chat from before the stream: marked seen so it never shows. */
    fun baseline(recent: List<AltStreamEvent>) {
        recent.forEach { admit(idOf(it)) }
        baselined = true
    }

    /** What was said while the feed was down: the recent chat not seen yet, flagged [AltStreamEvent.Message.missed]. */
    fun missed(recent: List<AltStreamEvent>): List<AltStreamEvent> = recent.mapNotNull { e ->
        val id = idOf(e) ?: return@mapNotNull null // can't tell if it was seen
        if (!admit(id)) return@mapNotNull null
        when (e) {
            is AltStreamEvent.Message -> e.copy(missed = true)
            is AltStreamEvent.Support -> e.copy(missed = true)
            else -> null // a deletion or a clear in the past is already reflected in what's listed
        }
    }

    companion object {
        fun idOf(e: AltStreamEvent): String? = (e as? AltStreamEvent.Message)?.id ?: (e as? AltStreamEvent.Support)?.id
    }
}

/**
 * Reads one AltStream channel's chat for as long as it's collected, rejoining after a dropped connection (2 s, then
 * longer, up to a minute). [onStatus] gets the short status the live screen shows.
 */
class AltStreamChatClient(
    private val http: OkHttpClient = defaultHttp,
    private val base: String = BASE,
    private val backoff: (Int) -> Long = ::backoffMs,
) {
    /** How one try at the feed went. */
    internal enum class Outcome {
        /** It opened, then ended or dropped: rejoin quickly, without saying reconnecting. */
        ENDED,
        /** It didn't open (no connection, or AltStream refused): say reconnecting, and wait longer each time. */
        REFUSED,
        /** AltStream has no such channel. */
        NOT_FOUND,
    }

    fun events(channel: String, onStatus: (String) -> Unit): Flow<AltStreamEvent> = channelFlow {
        val seen = AltStreamSeen()
        var failures = 0
        var checked = false
        while (isActive) {
            // Once, a channel that isn't there says so rather than waiting on a feed that never speaks.
            if (!checked) {
                when (channelExists(channel)) {
                    false -> { onStatus(notFound(channel)); delay(NOT_FOUND_RETRY_MS); continue }
                    true -> checked = true
                    null -> Unit // couldn't tell: try the feed anyway
                }
            }
            val t0 = System.nanoTime()
            val outcome = try {
                stream(channel, seen, onStatus)
            } catch (e: IOException) {
                if (!isActive) break
                Outcome.REFUSED
            }
            if (!isActive) break
            val livedMs = (System.nanoTime() - t0) / 1_000_000
            when (outcome) {
                Outcome.NOT_FOUND -> { onStatus(notFound(channel)); delay(NOT_FOUND_RETRY_MS); continue }
                // A feed that lasted a while worked; one that closes as soon as it opens backs off like a failure, so
                // rejoining can't eat AltStream's 60 requests a minute.
                Outcome.ENDED -> failures = if (livedMs >= HEALTHY_MS) 0 else failures + 1
                Outcome.REFUSED -> { failures++; onStatus(RECONNECTING) }
            }
            delay(backoff(failures))
        }
    }.flowOn(Dispatchers.IO)

    /** One try at the feed. Events go out as they arrive; a drop after it opened is [Outcome.ENDED], not an error. */
    private suspend fun ProducerScope<AltStreamEvent>.stream(channel: String, seen: AltStreamSeen, onStatus: (String) -> Unit): Outcome {
        // The baseline comes before the feed opens: taken after, a message said in between would be in both, marked
        // seen by the baseline and so dropped from the feed.
        val catchUp = seen.baselined
        if (!catchUp) recent(channel)?.let { seen.baseline(it) }
        val call = sseHttp.newCall(Request.Builder().url(url("api/chat/stream", channel)).header("Accept", "text/event-stream").build())
        // A blocking read doesn't notice cancellation: cancelling the call ends it.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
        try {
            call.execute().use { resp ->
                if (resp.code == 404) return Outcome.NOT_FOUND
                if (!resp.isSuccessful) return Outcome.REFUSED
                onStatus(CONNECTED)
                // Rejoining: what was said while the feed was down. (A message said just now may come back here and
                // then again on the feed, where it's dropped as seen.)
                if (catchUp) recent(channel)?.let { r -> seen.missed(r).forEach { send(it) } }
                try {
                    val src = resp.body.source()
                    val frames = SseFrames()
                    while (isActive) {
                        val line = src.readUtf8Line() ?: break
                        val frame = frames.line(line) ?: continue
                        for (e in AltStreamChatParser.parse(frame.data, frame.type)) {
                            if (seen.admit(AltStreamSeen.idOf(e))) send(e)
                        }
                    }
                } catch (e: IOException) {
                    if (!isActive) throw e
                    // A quiet feed timing out, or a drop: it worked until then.
                }
                return Outcome.ENDED
            }
        } finally {
            watcher.cancel()
        }
    }

    /** The recent chat, oldest first; null when it couldn't be read. */
    private fun recent(channel: String): List<AltStreamEvent>? = runCatching {
        http.newCall(Request.Builder().url(url("api/chat", channel).newBuilder().addQueryParameter("limit", "50").build()).build()).execute().use { r ->
            if (!r.isSuccessful) return null
            AltStreamChatParser.parse(r.body.string()).sortedBy { (it as? AltStreamEvent.Message)?.sentAtMs ?: 0L }
        }
    }.getOrNull()

    /** Whether the channel exists; null when AltStream couldn't be asked. */
    private fun channelExists(channel: String): Boolean? = runCatching {
        val u = base.toHttpUrl().newBuilder().addPathSegments("api/v1/channels").addPathSegment(channel).build()
        http.newCall(Request.Builder().url(u).build()).execute().use { r ->
            when {
                r.code == 404 -> false
                r.isSuccessful -> true
                else -> null
            }
        }
    }.getOrNull()

    private fun url(path: String, channel: String) =
        base.toHttpUrl().newBuilder().addPathSegments(path).addQueryParameter("channel", channel).build()

    /** The feed stays open between messages, so it waits minutes, not seconds, before calling a quiet line dead. */
    private val sseHttp: OkHttpClient by lazy { http.newBuilder().readTimeout(5, TimeUnit.MINUTES).callTimeout(0, TimeUnit.MILLISECONDS).build() }

    companion object {
        const val BASE = "https://altstream.online/"
        const val CONNECTED = "AltStream chat connected"
        const val RECONNECTING = "AltStream chat reconnecting…"
        fun notFound(channel: String) = "No AltStream channel called $channel"

        /** The wait before rejoining after [failures] failed tries in a row: 2 s after a feed that worked, then longer. */
        fun backoffMs(failures: Int): Long = if (failures <= 0) 2_000L else minOf(60_000L, 2_000L shl minOf(failures, 5))

        private const val NOT_FOUND_RETRY_MS = 5 * 60_000L

        /** A feed open at least this long was working, whatever ended it. */
        private const val HEALTHY_MS = 10_000L
        private val defaultHttp by lazy {
            OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
        }
    }
}

/** Pretend AltStream events from the debug hooks, handled as if the feed sent them. Nothing else writes here. */
object AltStreamDebug {
    val events = kotlinx.coroutines.channels.Channel<AltStreamEvent>(kotlinx.coroutines.channels.Channel.UNLIMITED)
}

/** What kind of support an AltStream event is. */
enum class AltSupportKind { TIP, SUPPORTER, SHOP, RAID, REWARD }

/**
 * AltStream support as the alerts Twitch's become, so it goes through the same path: the on-stream alert with the
 * streamer's settings for its kind, the Support list, the notice line, the buzz and the recap. Its id starts with
 * "altstream-" ([AltStreamLines.lineId]), which is how the Support list knows where it came from. A shop purchase has no
 * alert kind of its own: null, and it's listed without one. Pure, for tests.
 */
object AltStreamAlerts {
    const val ID_PREFIX = "altstream-"

    fun of(e: AltStreamEvent.Support): app.irlsupreme.twitch.TwitchAlert? {
        val id = AltStreamLines.lineId(e.id)
        return when (e.kind) {
            AltSupportKind.TIP -> app.irlsupreme.twitch.TwitchAlert.Tip(id, e.name, e.amount.orEmpty())
            AltSupportKind.SUPPORTER -> app.irlsupreme.twitch.TwitchAlert.Sub(id, e.name, "1000", prime = false, months = null, message = e.message)
            AltSupportKind.RAID -> app.irlsupreme.twitch.TwitchAlert.Raid(id, e.name, e.viewers?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: 0)
            AltSupportKind.REWARD -> app.irlsupreme.twitch.TwitchAlert.Reward(id, e.name, e.reward ?: "a reward", 0, e.message)
            AltSupportKind.SHOP -> null
        }
    }

    /** [e] as a Support list entry: through its alert when it has one, as itself (a shop purchase) when not. */
    fun entry(e: AltStreamEvent.Support, big: Boolean, atMs: Long): SupportEntry =
        of(e)?.let { SupportWords.entry(it, big, atMs) }
            ?: SupportEntry(AltStreamLines.lineId(e.id), atMs, null, e.name, e.did + " on AltStream", thanksFor = null, message = e.message, platform = ChatPlatform.ALTSTREAM)

    fun isAltStream(id: String): Boolean = id.startsWith(ID_PREFIX)
}

/**
 * AltStream events as chat lines. A [missed][AltStreamEvent.Message.missed] line is dated just before the stream
 * chat's window, so the streamer can catch up on the phone but it never lands on the stream as if just said. Pure.
 */
object AltStreamLines {
    fun of(e: AltStreamEvent.Message, nowMs: Long): ChatLine = ChatLine(
        id = lineId(e.id),
        name = e.name,
        color = e.color,
        text = e.text.ifBlank { e.sticker?.let { ":$it:" }.orEmpty() },
        isCommand = false,
        atMs = at(e.missed, nowMs),
        notice = if (e.highlight) "highlighted" else null,
        platform = ChatPlatform.ALTSTREAM,
    )

    fun of(e: AltStreamEvent.Support, nowMs: Long): ChatLine = ChatLine(
        id = lineId(e.id),
        name = e.name,
        color = null,
        text = e.message.orEmpty(),
        isCommand = false,
        atMs = at(e.missed, nowMs),
        notice = e.did,
        support = true,
        platform = ChatPlatform.ALTSTREAM,
    )

    /**
     * [e] with its name cleaned like a Twitch tip's ([TipName.safe]): AltStream's tips come from Ko-fi and Buy Me a
     * Coffee, where the tipper types the name, so one with a link or a blocked word becomes "Someone".
     */
    fun safe(e: AltStreamEvent.Support, blocked: Collection<String>): AltStreamEvent.Support = e.copy(name = TipName.safe(e.name, blocked))

    private fun at(missed: Boolean, nowMs: Long) = if (missed) nowMs - OverlayLayout.CHAT_MAX_AGE_MS - 1 else nowMs

    /** The line id for AltStream message [id]: its own namespace, so it can't clash with a Twitch id. */
    fun lineId(id: String?): String = "altstream-" + (id ?: java.util.UUID.randomUUID().toString())
}
