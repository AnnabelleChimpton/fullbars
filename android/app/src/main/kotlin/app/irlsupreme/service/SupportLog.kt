package app.irlsupreme.service

import app.irlsupreme.twitch.HypePhase
import app.irlsupreme.twitch.TwitchAlert
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * One thing a viewer gave or did this stream, as the streamer's Support list shows it. [did] follows the name ("gifted
 * 5 subs", "cheered 500 bits"); [thanksFor] is what a thank-you names ("the 5 gift subs"), null when it isn't one to
 * thank (a hype train, a Bits badge). [big]: a big moment (a longer buzz, a notice that waits to be seen).
 */
data class SupportEntry(
    val id: String,
    val atMs: Long,
    val kind: AlertKind?,
    val name: String,
    val did: String,
    val thanksFor: String?,
    val message: String? = null,
    val big: Boolean = false,
    val thanked: Boolean = false,
    /** For the recap's totals: bits, subs gifted, viewers, or a tip's hundredths. */
    val amount: Long = 0,
    /** A raider's channel (id and login), so they can be shouted out. */
    val userId: String? = null,
    val login: String? = null,
    val shoutedOut: Boolean = false,
    /** What happened to the last shoutout, when it wasn't simply sent ("Twitch's card needs you live"). */
    val shoutoutNote: String? = null,
    /** Where it came from. Only Twitch's can be thanked from the app (it can't post in AltStream chat). */
    val platform: ChatPlatform = ChatPlatform.TWITCH,
) {
    /** Whether Thank can answer it: something to thank for, in a chat the app can post in. */
    val canThank: Boolean get() = thanksFor != null && platform == ChatPlatform.TWITCH

    /** Whether this one can be shouted out: a raider whose channel Twitch named. */
    val canShoutOut: Boolean get() = userId != null && login != null
}

/** Plain words for each kind of support. Pure, for tests. */
object SupportWords {
    /** [a] as a Support list entry at [atMs]. */
    fun entry(a: TwitchAlert, big: Boolean, atMs: Long): SupportEntry {
        val alt = AltStreamAlerts.isAltStream(a.id)
        return SupportEntry(
            id = a.id,
            atMs = atMs,
            kind = AlertKind.of(a),
            name = if (a is TwitchAlert.HypeTrain) "Hype train" else a.user.trim().ifEmpty { "Someone" },
            // AltStream's word for a sub is a supporter; where it came from goes on the end, for the list and recap.
            did = if (alt) (if (a is TwitchAlert.Sub) "became a supporter" else did(a)) + " on AltStream" else did(a),
            thanksFor = thanksFor(a),
            message = message(a),
            big = big,
            amount = amount(a),
            userId = (a as? TwitchAlert.Raid)?.userId,
            login = (a as? TwitchAlert.Raid)?.login,
            platform = if (alt) ChatPlatform.ALTSTREAM else ChatPlatform.TWITCH,
        )
    }

    /** What [a]'s viewer did, in words that follow their name. */
    fun did(a: TwitchAlert): String = when (a) {
        is TwitchAlert.Follow -> "followed"
        is TwitchAlert.Sub -> when {
            a.upgrade -> "upgraded their sub"
            (a.months ?: 0) > 1 -> "resubscribed for ${a.months} months"
            a.prime -> "subscribed with Prime"
            else -> "subscribed"
        } + tierWords(a.tier)
        is TwitchAlert.GiftSubs -> "gifted ${count(a.count, "sub")}"
        is TwitchAlert.Cheer -> "cheered ${count(a.bits, "bit")}"
        is TwitchAlert.Raid -> "raided with ${count(a.viewers, "viewer")}"
        is TwitchAlert.Tip -> "tipped ${a.amount.trim()}"
        is TwitchAlert.PowerUp -> "used ${a.what} (${count(a.bits, "bit")})"
        is TwitchAlert.Charity -> "donated ${a.amount.trim()}" + (a.charity?.let { " to $it" } ?: "")
        is TwitchAlert.HypeTrain -> when (a.phase) {
            HypePhase.BEGIN -> "started" + if (a.level > 1) " at level ${a.level}" else ""
            HypePhase.LEVEL -> "reached level ${a.level}"
            HypePhase.END -> "ended at level ${a.level}" + if (a.user != "Chat") ", led by ${a.user}" else ""
        }
        is TwitchAlert.Reward -> "redeemed ${a.title}"
    }

    /** What a thank-you names, after "for": null when [a] isn't one to thank someone for. */
    fun thanksFor(a: TwitchAlert): String? = when (a) {
        is TwitchAlert.Follow -> "the follow"
        is TwitchAlert.Sub -> when {
            a.upgrade -> "upgrading your sub"
            (a.months ?: 0) > 1 -> "the ${a.months} months"
            a.prime -> "the Prime sub"
            else -> "subscribing"
        }
        is TwitchAlert.GiftSubs -> if (a.count == 1) "the gift sub" else "the ${a.count} gift subs"
        is TwitchAlert.Cheer -> if (a.bits == 1) "the bit" else "the ${a.bits} bits"
        is TwitchAlert.Raid -> "the raid"
        is TwitchAlert.Tip -> a.amount.trim().ifEmpty { null }?.let { "the $it tip" } ?: "the tip"
        is TwitchAlert.PowerUp -> a.what
        is TwitchAlert.Charity -> a.amount.trim().ifEmpty { null }?.let { "the $it donation" } ?: "the donation"
        is TwitchAlert.HypeTrain -> null
        is TwitchAlert.Reward -> "redeeming ${a.title}"
    }

    private fun message(a: TwitchAlert): String? = when (a) {
        is TwitchAlert.Sub -> a.message
        is TwitchAlert.Cheer -> a.message
        is TwitchAlert.PowerUp -> a.message
        is TwitchAlert.Reward -> a.text
        else -> null
    }?.replace(Regex("\\s+"), " ")?.trim()?.ifEmpty { null }

    private fun amount(a: TwitchAlert): Long = when (a) {
        is TwitchAlert.GiftSubs -> a.count.toLong()
        is TwitchAlert.Cheer -> a.bits.toLong()
        is TwitchAlert.PowerUp -> a.bits.toLong()
        is TwitchAlert.Raid -> a.viewers.toLong()
        is TwitchAlert.HypeTrain -> a.level.toLong()
        else -> 0
    }

    private fun tierWords(tier: String): String = when (tier) {
        "2000" -> " at Tier 2"
        "3000" -> " at Tier 3"
        else -> ""
    }

    fun count(n: Int, word: String) = "${"%,d".format(java.util.Locale.US, n)} ${if (n == 1) word else word + "s"}"

    fun capitalised(s: String): String = s.trim().removePrefix("a ").removePrefix("an ").replaceFirstChar { it.uppercase() }

    /** A Bits badge milestone (a chat notice), as an entry. */
    fun badge(id: String, name: String, notice: String, atMs: Long) =
        SupportEntry(id, atMs, null, name, notice, thanksFor = null)
}

/**
 * The thank-you sent to chat for an entry: the streamer's [template] with {name} and {what} filled in ("Thank you
 * {name} for {what}!"). Null when the entry isn't one to thank. Pure, for tests.
 */
object ThankText {
    const val DEFAULT = "Thank you {name} for {what}!"
    /** Twitch's longest chat message. */
    private const val MAX = 500

    fun of(e: SupportEntry, template: String): String? {
        if (!e.canThank) return null
        val what = e.thanksFor ?: return null
        val name = if (e.name.equals("anonymous", ignoreCase = true) || e.name == TipName.SOMEONE) "" else "@${e.name.removePrefix("@")}"
        val t = template.trim().ifEmpty { DEFAULT }
        return AlertTemplate.fill(t, mapOf("name" to name, "what" to what).filterValues { it.isNotEmpty() }).take(MAX).ifBlank { null }
    }
}

/**
 * The shoutout sent to chat for a raider: the streamer's [template] with {channel} (their name) and {login} (for the
 * twitch.tv link) filled in. Null when the entry has no channel, or the streamer cleared the message. Pure, for tests.
 */
object ShoutoutText {
    const val DEFAULT = "Go check out {channel} at twitch.tv/{login} and give them a follow!"

    fun of(e: SupportEntry, template: String): String? {
        val login = e.login ?: return null
        return AlertTemplate.fill(template, mapOf("channel" to e.name, "login" to login)).take(500).ifBlank { null }
    }
}

/**
 * This stream's support, newest first, for the live screen's Support list, the thank-you buttons and the recap. Kept
 * in memory; [clear]ed when the next stream starts, so the recap can still read it after this one ends.
 */
object SupportLog {
    /** The most kept; a stream with more than this has plenty to thank anyway. */
    const val MAX = 300

    private val _entries = MutableStateFlow<List<SupportEntry>>(emptyList())
    val entries: StateFlow<List<SupportEntry>> = _entries.asStateFlow()

    private val _unread = MutableStateFlow(0)
    /** Entries since the streamer last looked at the list. */
    val unread: StateFlow<Int> = _unread.asStateFlow()

    /** Whether thank-yous can be sent now: the stream is signed in to Twitch and its chat is up. */
    val canThank = MutableStateFlow(false)

    /** Thank-yous the streamer asked for, by entry id: the stream service sends them (it has Twitch). */
    val thankRequests = Channel<String>(Channel.UNLIMITED)

    fun add(e: SupportEntry) {
        var added = false
        _entries.update { list ->
            if (list.any { it.id == e.id }) list else { added = true; (listOf(e) + list).take(MAX) }
        }
        if (added) _unread.update { it + 1 }
    }

    fun markThanked(id: String) = _entries.update { list -> list.map { if (it.id == id) it.copy(thanked = true) else it } }

    fun markShoutedOut(id: String, sent: Boolean, note: String?) =
        _entries.update { list -> list.map { if (it.id == id) it.copy(shoutedOut = it.shoutedOut || sent, shoutoutNote = note) else it } }

    /** Shoutouts the streamer asked for, by entry id. */
    val shoutoutRequests = Channel<String>(Channel.UNLIMITED)

    /** Asks for [id]'s raider to be shouted out: a message in chat, and Twitch's own shoutout card. */
    fun shoutout(id: String) { shoutoutRequests.trySend(id) }

    fun markRead() { _unread.value = 0 }

    /** Asks for [id]'s thank-you to be sent to chat. */
    fun thank(id: String) { thankRequests.trySend(id) }

    fun clear() {
        _entries.value = emptyList()
        _unread.value = 0
        while (thankRequests.tryReceive().isSuccess) Unit
        while (shoutoutRequests.tryReceive().isSuccess) Unit
    }
}

/**
 * What a stream's support came to, for the recap: totals by kind, the hype train's best level, and who to thank
 * (newest first). Stored with the last session's summary ([SessionStore]).
 */
data class SupportSummary(
    val subs: Int = 0,
    val giftSubs: Int = 0,
    val bits: Long = 0,
    val tips: Int = 0,
    val raids: Int = 0,
    val donations: Int = 0,
    val rewards: Int = 0,
    val follows: Int = 0,
    val hypeLevel: Int = 0,
    /** "Sam · gifted 5 subs", newest first, at most [MAX_NAMES]; follows and rewards aren't listed. */
    val thanks: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = this == SupportSummary()

    /** "4 subs · 1,200 bits · 1 raid · hype train level 3", or null when nothing came in. */
    fun headline(): String? = listOfNotNull(
        subs.takeIf { it > 0 }?.let { SupportWords.count(it, "sub") },
        giftSubs.takeIf { it > 0 }?.let { SupportWords.count(it, "gift sub") },
        bits.takeIf { it > 0 }?.let { SupportWords.count(it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), "bit") },
        tips.takeIf { it > 0 }?.let { SupportWords.count(it, "tip") },
        donations.takeIf { it > 0 }?.let { SupportWords.count(it, "donation") },
        raids.takeIf { it > 0 }?.let { SupportWords.count(it, "raid") },
        hypeLevel.takeIf { it > 0 }?.let { "hype train level $it" },
        follows.takeIf { it > 0 }?.let { SupportWords.count(it, "follow") },
        rewards.takeIf { it > 0 }?.let { SupportWords.count(it, "reward") },
    ).joinToString(" · ").ifEmpty { null }

    /** One line of totals, then one line per name: kept with the last session ([SessionStore]). */
    fun encode(): String = (listOf(listOf(subs, giftSubs, bits, tips, raids, donations, rewards, follows, hypeLevel).joinToString(",")) +
        thanks.map { it.replace(Regex("\\s+"), " ").trim() }).joinToString("\n")

    companion object {
        const val MAX_NAMES = 50

        fun of(entries: List<SupportEntry>): SupportSummary {
            var s = SupportSummary()
            for (e in entries) s = when (e.kind) {
                AlertKind.SUB -> s.copy(subs = s.subs + 1)
                AlertKind.GIFT -> s.copy(giftSubs = s.giftSubs + e.amount.toInt())
                AlertKind.BITS, AlertKind.POWER_UP -> s.copy(bits = s.bits + e.amount)
                AlertKind.TIP -> s.copy(tips = s.tips + 1)
                AlertKind.CHARITY -> s.copy(donations = s.donations + 1)
                AlertKind.RAID -> s.copy(raids = s.raids + 1)
                AlertKind.REWARD -> s.copy(rewards = s.rewards + 1)
                AlertKind.FOLLOW -> s.copy(follows = s.follows + 1)
                AlertKind.HYPE_TRAIN -> s.copy(hypeLevel = maxOf(s.hypeLevel, e.amount.toInt()))
                null -> s
            }
            val names = entries.filter { it.thanksFor != null && it.kind != AlertKind.FOLLOW && it.kind != AlertKind.REWARD }
                .take(MAX_NAMES).map { "${it.name} · ${it.did}" }
            return s.copy(thanks = names)
        }

        /** [stored] as [encode] wrote it; null when there's nothing (or it can't be read). */
        fun decode(stored: String?): SupportSummary? {
            if (stored.isNullOrBlank()) return null
            val lines = stored.split('\n')
            val n = lines.first().split(',').map { it.trim().toLongOrNull() ?: return null }
            if (n.size < 9) return null
            fun i(k: Int) = n[k].coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            return SupportSummary(
                subs = i(0), giftSubs = i(1), bits = n[2].coerceAtLeast(0), tips = i(3), raids = i(4), donations = i(5),
                rewards = i(6), follows = i(7), hypeLevel = i(8),
                thanks = lines.drop(1).map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_NAMES),
            ).takeIf { !it.isEmpty }
        }
    }
}
