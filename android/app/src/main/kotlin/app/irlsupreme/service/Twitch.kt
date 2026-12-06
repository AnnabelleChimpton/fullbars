package app.irlsupreme.service

import android.content.Context
import app.irlsupreme.twitch.ChatMessage
import app.irlsupreme.twitch.TokenStore
import app.irlsupreme.twitch.TwitchClient
import app.irlsupreme.twitch.TwitchConfig
import app.irlsupreme.twitch.TwitchToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Twitch tokens in the Keystore-encrypted [SecretStore]; never logged. */
class SecretTokenStore(private val secrets: SecretStore) : TokenStore {
    override suspend fun load(): TwitchToken? =
        secrets.get(KEY)?.let { runCatching { TwitchToken.fromJson(it) }.getOrNull() }

    override suspend fun save(token: TwitchToken) = secrets.put(KEY, token.toJson())
    override suspend fun clear() = secrets.put(KEY, null)

    private companion object { const val KEY = "twitch_token" }
}

/** One TwitchClient per process (shares its HTTP connection pool between the UI and the stream service). */
object Twitch {
    @Volatile private var client: TwitchClient? = null

    fun get(context: Context): TwitchClient = client ?: synchronized(this) {
        client ?: TwitchClient(TwitchConfig.fromBuildConfig(), SecretTokenStore(SecretStore(context.applicationContext)))
            .also { client = it }
    }
}

/** A chat line for the live screen ticker and Chat sheet. [atMs]: when it arrived, so the ticker can let old lines go. */
data class ChatLine(
    val id: String,
    val name: String,
    val color: String?,
    val text: String,
    val isCommand: Boolean,
    val atMs: Long = System.currentTimeMillis(),
    /** [text] in pieces with Twitch emotes marked (empty: no emotes, just [text]). */
    val fragments: List<app.irlsupreme.twitch.ChatFragment> = emptyList(),
    /** A Twitch notice in words that follow the name ("watched 12 streams in a row"); [text] is then optional. */
    val notice: String? = null,
    /**
     * Support (a sub, a gift, bits, a reward...), put in chat by the app rather than typed: highlighted on the phone,
     * and left out of the stream's chat, where viewers already see its alert.
     */
    val support: Boolean = false,
    /** Who said it (Twitch's user id), so everything from someone timed out or banned can be taken down. */
    val userId: String? = null,
    /** Whose chat it came from. Lines from anywhere but Twitch carry the platform's name as a small mark. */
    val platform: ChatPlatform = ChatPlatform.TWITCH,
)

/** Where a [ChatLine] was said. [mark]: the small label in front of the name, none for Twitch, the home chat. */
enum class ChatPlatform(val mark: String?) {
    TWITCH(null),
    ALTSTREAM("AltStream"),
}

/** Where a [ChatLine]'s notice ends and its message starts, when it has both. */
const val CHAT_NOTICE_SEPARATOR = " · "

/** Recent chat, published by [StreamService] while live and read by the live screen. */
object ChatFeed {
    /**
     * Lines kept for the live screen's Chat sheet, where you scroll back to read what you missed while walking. The
     * ticker only shows the last few; a few hundred short lines are a few tens of KB.
     */
    const val KEEP = 200

    private val _lines = MutableStateFlow<List<ChatLine>>(emptyList())
    val lines: StateFlow<List<ChatLine>> = _lines.asStateFlow()

    private val _status = MutableStateFlow<String?>(null)
    /** Short chat connection status ("Chat connected", "Chat reconnecting…"), null when not using Twitch. */
    val status: StateFlow<String?> = _status.asStateFlow()

    private val _altStreamStatus = MutableStateFlow<String?>(null)
    /** AltStream chat's own status, null when not reading it. */
    val altStreamStatus: StateFlow<String?> = _altStreamStatus.asStateFlow()

    fun add(m: ChatMessage, isCommand: Boolean) {
        m.fragments.forEach { if (it is app.irlsupreme.twitch.ChatFragment.Emote) EmoteCache.request(it.id) }
        _lines.update { (it + ChatLine(m.messageId, m.chatterDisplayName, m.color, m.text, isCommand, fragments = m.fragments, notice = m.notice, userId = m.chatterUserId)).takeLast(KEEP) }
    }

    /** Everything [userId] said on Twitch: a mod timed them out or banned them. */
    fun removeUser(userId: String) = _lines.update { lines -> lines.filterNot { it.platform == ChatPlatform.TWITCH && it.userId == userId } }

    /** [e] as a highlighted line: the name, what they did, and their message if any. */
    fun addSupport(e: SupportEntry) {
        // In chat the platform's mark already says where it came from, so the words don't say it again.
        val did = e.platform.mark?.let { e.did.removeSuffix(" on $it") } ?: e.did
        _lines.update { (it + ChatLine("support-${e.id}", e.name, null, e.message.orEmpty(), isCommand = false, notice = did, support = true, platform = e.platform)).takeLast(KEEP) }
    }

    /** A line from another platform's chat (AltStream), unless one with its id is already here. */
    fun addLine(l: ChatLine) {
        _lines.update { lines -> if (lines.any { it.id == l.id }) lines else (lines + l).takeLast(KEEP) }
    }

    /** A message a mod deleted. */
    fun remove(id: String) = _lines.update { lines -> lines.filterNot { it.id == id } }

    /** A mod cleared [platform]'s chat: its lines go, the rest stay. */
    fun clear(platform: ChatPlatform) = _lines.update { lines -> lines.filterNot { it.platform == platform } }

    fun setAltStreamStatus(s: String?) { _altStreamStatus.value = s }

    fun setStatus(s: String?) { _status.value = s }

    fun clear() {
        _lines.value = emptyList()
        _status.value = null
        _altStreamStatus.value = null
    }
}
