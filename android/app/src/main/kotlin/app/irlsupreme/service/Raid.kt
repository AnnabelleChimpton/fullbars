package app.irlsupreme.service

import android.content.Context
import app.irlsupreme.twitch.LiveChannel
import app.irlsupreme.twitch.RaidRefusal
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A channel to raid: its Twitch id, login and display name. */
data class RaidTarget(val id: String, val login: String, val name: String) {
    companion object {
        fun of(c: LiveChannel) = RaidTarget(c.id, c.login, c.name)
    }
}

/** Where the streamer's raid is. */
sealed interface RaidPhase {
    data object Idle : RaidPhase
    /** Asking Twitch to start it. */
    data class Starting(val target: RaidTarget) : RaidPhase
    /**
     * Twitch is counting down; it goes at about [goesAtMs]. [confirmable]: Twitch will say when it went (the
     * `channel.raid` subscription is on), so the stream can end by itself; without it, the app only offers to end.
     */
    data class Pending(val target: RaidTarget, val startedAtMs: Long, val goesAtMs: Long, val confirmable: Boolean) : RaidPhase
    /** It went with [viewers]. [endAtMs]: when the stream ends by itself; null when it stays up. */
    data class Sent(val target: RaidTarget, val viewers: Int, val endAtMs: Long?) : RaidPhase
    data class Failed(val target: RaidTarget?, val reason: RaidRefusal, val atMs: Long) : RaidPhase
}

/** What the live screen (or a mod) asks of the raid; the stream service carries it out (it has Twitch). */
sealed interface RaidRequest {
    data class Start(val target: RaidTarget) : RaidRequest
    /** From a mod's `!raid name`: the channel is looked up first. */
    data class StartByLogin(val login: String) : RaidRequest
    data object Cancel : RaidRequest
    data object KeepStreaming : RaidRequest
    /** End now: after a raid went, or when it should have gone and Twitch never said. */
    data object EndNow : RaidRequest
    data object Dismiss : RaidRequest
    /** Debug builds only: carry on as if Twitch said [target]'s raid went, without asking Twitch for anything. */
    data class SimulateSent(val target: RaidTarget, val viewers: Int) : RaidRequest
}

/** The raid for the live screen, and the requests it sends. Set by the stream service. */
object RaidState {
    private val _phase = MutableStateFlow<RaidPhase>(RaidPhase.Idle)
    val phase: StateFlow<RaidPhase> = _phase.asStateFlow()

    val requests = Channel<RaidRequest>(Channel.UNLIMITED)

    fun set(p: RaidPhase) { _phase.value = p }

    fun request(r: RaidRequest) { requests.trySend(r) }

    /** The recap's line when this stream ended with a raid. */
    fun recapLine(): String? = (phase.value as? RaidPhase.Sent)?.let { "Raided ${it.target.name} with ${SupportWords.count(it.viewers, "viewer")}" }

    fun reset() {
        _phase.value = RaidPhase.Idle
        while (requests.tryReceive().isSuccess) Unit
    }
}

/** The raid's timings and words. Pure, for tests. */
object RaidRules {
    /** Twitch's countdown before a raid goes. */
    const val COUNTDOWN_MS = 90_000L
    /** After a raid went, how long before the stream ends by itself (time to wave goodbye, or tap Keep streaming). */
    const val END_AFTER_MS = 10_000L
    /** Past the countdown by this much without word from Twitch, the app says the raid should have gone. */
    const val OVERDUE_MS = 15_000L

    /** When a raid that went at [sentAtMs] ends the stream: null when it shouldn't ([autoEnd] off). */
    fun endAt(sentAtMs: Long, autoEnd: Boolean): Long? = if (autoEnd) sentAtMs + END_AFTER_MS else null

    /** Whether [p] has run past its countdown long enough that Twitch should have said it went. */
    fun overdue(p: RaidPhase.Pending, nowMs: Long): Boolean = nowMs > p.goesAtMs + OVERDUE_MS

    /** Seconds left, rounded up, never below 0. */
    fun secondsLeft(atMs: Long, nowMs: Long): Int = ((atMs - nowMs + 999) / 1000).coerceAtLeast(0).toInt()

    /** "1:05". */
    fun clock(seconds: Int): String = "${seconds / 60}:${"%02d".format(seconds % 60)}"

    /** Why the raid didn't start, in plain words. */
    fun refusalWords(r: RaidRefusal, name: String?): String = when (r) {
        RaidRefusal.REFUSED -> "${name ?: "That channel"} doesn't take raids from you right now, or the raid is too big."
        RaidRefusal.ALREADY_RAIDING -> "A raid is already counting down. Cancel it first."
        RaidRefusal.TOO_MANY -> "Too many raids in 10 minutes. Try again shortly."
        RaidRefusal.NOT_FOUND -> "Twitch can't find ${name ?: "that channel"}."
        RaidRefusal.SIGN_IN -> "Raiding needs a new Twitch permission. Sign in to Twitch again after the stream."
        RaidRefusal.OTHER -> "Couldn't reach Twitch. Try again."
    }

    /** The streamer's raid message with {channel} filled in; null when they cleared it. */
    fun chatMessage(template: String, target: RaidTarget): String? =
        AlertTemplate.fill(template, mapOf("channel" to target.name)).take(500).ifBlank { null }
}

/** How the raid is going, for the mod remote's page: "Raiding Sam in 1:12"; empty without one. Pure, for tests. */
fun raidLineForRemote(p: RaidPhase, nowMs: Long): String = when (p) {
    RaidPhase.Idle -> ""
    is RaidPhase.Starting -> "Starting a raid to ${p.target.name}"
    is RaidPhase.Pending -> "Raiding ${p.target.name} in ${RaidRules.clock(RaidRules.secondsLeft(p.goesAtMs, nowMs))}"
    is RaidPhase.Sent -> "Raided ${p.target.name} with ${SupportWords.count(p.viewers, "viewer")}"
    is RaidPhase.Failed -> RaidRules.refusalWords(p.reason, p.target?.name)
}

/** What the Support list says when Twitch's shoutout card didn't go, after [chatSent] said whether the message did. */
fun shoutoutNote(r: app.irlsupreme.twitch.ShoutoutRefusal, chatSent: Boolean): String {
    val lead = if (chatSent) "Message sent. " else ""
    return lead + when (r) {
        app.irlsupreme.twitch.ShoutoutRefusal.NOT_LIVE -> "Twitch's shoutout card only works while you're live (not on a Test stream)."
        app.irlsupreme.twitch.ShoutoutRefusal.TOO_SOON -> "Twitch allows a shoutout card every 2 minutes, the same channel once an hour. Try again shortly."
        app.irlsupreme.twitch.ShoutoutRefusal.SIGN_IN -> "Twitch's shoutout card needs a new permission: sign in to Twitch again after the stream."
        app.irlsupreme.twitch.ShoutoutRefusal.REFUSED -> "Twitch won't send that channel a shoutout card from yours."
        app.irlsupreme.twitch.ShoutoutRefusal.OTHER -> "Twitch's shoutout card didn't go. Try again."
    }
}

/** The streamer's raid settings (Settings › Raid). */
/**
 * What mods may do beyond scenes: end the stream, and start a raid (which ends it too when End the stream after the
 * raid is on). Both on unless the streamer says otherwise in Settings > Twitch > Mods.
 */
object ModSettings {
    private const val CAN_END = "mods_can_end"
    private const val CAN_RAID = "mods_can_raid"

    fun canEnd(context: Context): Boolean = prefs(context).getBoolean(CAN_END, true)
    fun setCanEnd(context: Context, on: Boolean) = prefs(context).edit().putBoolean(CAN_END, on).apply()

    /** From chat (!raid) and from the mod remote. */
    fun canRaid(context: Context): Boolean = prefs(context).getBoolean(CAN_RAID, true)
    fun setCanRaid(context: Context, on: Boolean) = prefs(context).edit().putBoolean(CAN_RAID, on).apply()

    fun policy(context: Context) = app.irlsupreme.twitch.CommandPolicy(modsCanEnd = canEnd(context), modsCanRaid = canRaid(context))

    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
}

object RaidSettings {
    const val DEFAULT_MESSAGE = "We're raiding {channel}! Thanks for hanging out."
    const val MAX_MESSAGE = 300
    private const val MESSAGE = "raid_message"
    private const val ENDING_CARD = "raid_ending_card"
    private const val AUTO_END = "raid_auto_end"
    private const val SHOUTOUT = "shoutout_message"

    /** The message sent to chat with a shoutout for whoever raided in; empty: none (Twitch's own card still goes). */
    fun shoutoutMessage(context: Context): String = prefs(context).getString(SHOUTOUT, null) ?: ShoutoutText.DEFAULT
    fun setShoutoutMessage(context: Context, v: String) = prefs(context).edit().putString(SHOUTOUT, v.trim().take(MAX_MESSAGE)).apply()

    /** The message sent to chat as a raid starts; empty: none. */
    fun message(context: Context): String = prefs(context).getString(MESSAGE, null) ?: DEFAULT_MESSAGE
    fun setMessage(context: Context, v: String) = prefs(context).edit().putString(MESSAGE, v.trim().take(MAX_MESSAGE)).apply()

    /** Switch to the Ending card as the raid starts. */
    fun endingCard(context: Context): Boolean = prefs(context).getBoolean(ENDING_CARD, true)
    fun setEndingCard(context: Context, on: Boolean) = prefs(context).edit().putBoolean(ENDING_CARD, on).apply()

    /** End the stream a few seconds after the raid goes. */
    fun autoEnd(context: Context): Boolean = prefs(context).getBoolean(AUTO_END, true)
    fun setAutoEnd(context: Context, on: Boolean) = prefs(context).edit().putBoolean(AUTO_END, on).apply()

    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
}

/**
 * Channels the streamer has raided or been raided by, newest first, for the raid picker's "raid friends". Kept as
 * "id|login|name" lines; at most [MAX].
 */
object RaidFriends {
    const val MAX = 50
    private const val KEY = "raid_friends"

    fun all(context: Context): List<RaidTarget> = decode(prefs(context).getString(KEY, null))

    fun remember(context: Context, t: RaidTarget) {
        val p = prefs(context)
        p.edit().putString(KEY, encode(add(decode(p.getString(KEY, null)), t))).apply()
    }

    /** [list] with [t] first, once. Pure, for tests. */
    fun add(list: List<RaidTarget>, t: RaidTarget): List<RaidTarget> = (listOf(t) + list.filter { it.id != t.id }).take(MAX)

    fun encode(list: List<RaidTarget>): String = list.joinToString("\n") { "${it.id}|${it.login}|${it.name.replace('|', ' ').replace('\n', ' ')}" }

    fun decode(s: String?): List<RaidTarget> = s.orEmpty().split('\n').mapNotNull { line ->
        val p = line.split('|')
        if (p.size < 3 || p[0].isBlank() || p[1].isBlank()) null else RaidTarget(p[0], p[1], p[2].ifBlank { p[1] })
    }.distinctBy { it.id }.take(MAX)

    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
}
