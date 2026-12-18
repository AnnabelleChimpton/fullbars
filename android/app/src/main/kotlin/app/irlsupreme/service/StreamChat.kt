package app.irlsupreme.service

import android.content.Context
import android.util.Log
import app.irlsupreme.engine.Scene
import app.irlsupreme.engine.StreamEngine
import app.irlsupreme.twitch.ChatCommand
import app.irlsupreme.twitch.ChatCommandParser
import app.irlsupreme.twitch.ChatConnectionState
import app.irlsupreme.twitch.CommandResult
import app.irlsupreme.twitch.SubscriptionStatus
import app.irlsupreme.twitch.TwitchException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class StreamChat(
    private val ctx: Context,
    private val engine: StreamEngine,
    private val scope: CoroutineScope,
    private val main: android.os.Handler,
    private val speech: ViewerSpeech,
    private val live: () -> Boolean,
    private val log: (String) -> Unit,
    private val onCommand: (ChatCommand) -> String?,
    private val endRaid: (automatic: Boolean) -> Unit,
) {
    private var twitchJob: Job? = null

    /**
     * While live via Twitch sign-in: run chat for the ticker, apply mods' chat commands (so mods can switch scenes
     * while the streamer's hands are full), and validate the token hourly (a Twitch requirement for apps using OAuth
     * tokens). Chat that ends for good (sign-in revoked, password changed, refresh refused) turns chat off for this
     * stream; the stream goes on.
     */
    fun startTwitch(broadcasterId: String) {
        twitchJob?.cancel()
        val twitch = Twitch.get(ctx)
        val hints = HintCooldown()
        twitchJob = scope.launch {
            launch {
                twitch.chat.state.collect { st ->
                    if (st is ChatConnectionState.Stopped) Log.w(TAG, "chat stopped: ${st.reason}")
                    ChatFeed.setStatus(ModReplies.chatStatus(st))
                }
            }
            launch {
                while (isActive) {
                    delay(60 * 60_000L)
                    runCatching { twitch.session.validate() }
                }
            }
            launch {
                twitch.chat.alerts.collect { AlertQueue.post(it) }
            }
            // What a mod takes out of chat leaves the phone's chat and, above all, the stream's: a deleted message
            // used to stay drawn into the video for up to a minute.
            launch {
                twitch.chat.moderation.collect { m ->
                    when (m) {
                        is app.irlsupreme.twitch.ChatModeration.MessageDeleted -> ChatFeed.remove(m.messageId)
                        is app.irlsupreme.twitch.ChatModeration.UserCleared -> ChatFeed.removeUser(m.userId)
                        app.irlsupreme.twitch.ChatModeration.ChatCleared -> ChatFeed.clear(ChatPlatform.TWITCH)
                    }
                }
            }
            launch { speech.runTtsTwitch(twitch) }
            // Which alerts Twitch will actually send this stream: in the log, so a missing follow alert has a reason.
            launch {
                var logged = mapOf<String, SubscriptionStatus>()
                twitch.chat.alertSubscriptions.collect { a ->
                    val now = linkedMapOf(
                        "subs, gifts and raids" to a.notifications, "follows" to a.follows, "your raids" to a.raids,
                        "bits and Power-ups" to a.bits, "hype trains" to a.hypeTrain, "channel points rewards" to a.rewards,
                        "ad breaks" to a.ads, "deleted messages" to a.moderation,
                    )
                    for ((what, st) in now) if (st !is SubscriptionStatus.Pending && logged[what] != st) log("alerts: $what ${subscriptionWords(st)}")
                    logged = now
                }
            }
            launch {
                twitch.chat.hypeTrain.collect { t ->
                    HypeTrainNow.set(t)
                    if (t != null && t.ended) launch { delay(HypeTrainNow.ENDED_SHOWN_MS); HypeTrainNow.clearEnded(t.id) }
                }
            }
            launch {
                twitch.chat.adBreaks.collect { ad ->
                    AdBreaks.started(ad, System.currentTimeMillis())
                    log("ad break: ${ad.durationSeconds} s" + if (ad.automatic) " (automatic)" else "")
                    app.irlsupreme.ui.theme.FbHaptics.play(ctx, app.irlsupreme.ui.theme.HapticPattern.TOGGLE)
                }
            }
            launch { runRaids(twitch, broadcasterId) }
            // Shoutouts for raiders, from the Support list: the streamer's message in chat, and Twitch's own card (which
            // needs a live stream, and is allowed once every 2 minutes, the same channel once an hour).
            launch {
                for (id in SupportLog.shoutoutRequests) {
                    val e = SupportLog.entries.value.firstOrNull { it.id == id } ?: continue
                    val toId = e.userId ?: continue
                    if (e.shoutedOut) continue
                    val chatSent = ShoutoutText.of(e, RaidSettings.shoutoutMessage(ctx))?.let { text ->
                        runCatching { twitch.chat.sendChatMessage(broadcasterId, broadcasterId, text).isSent }.getOrDefault(false)
                    }
                    val refused = try {
                        twitch.shoutout(toId); null
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: TwitchException) {
                        log("shoutout: Twitch answered ${ex.javaClass.simpleName}" + ((ex as? TwitchException.Api)?.status?.let { " $it" } ?: ""))
                        app.irlsupreme.twitch.shoutoutRefusal(ex)
                    }
                    SupportLog.markShoutedOut(id, sent = chatSent == true || refused == null, note = refused?.let { shoutoutNote(it, chatSent == true) })
                    log(
                        "shoutout: chat " + when (chatSent) { null -> "off"; true -> "sent"; false -> "not sent" } +
                            "; Twitch's card " + (refused?.let { "refused (${it.name.lowercase()})" } ?: "sent"),
                    )
                    delay(THANKS_GAP_MS)
                }
            }
            // Thank-yous asked for from the Support list (or automatic ones), one every 2 s so chat isn't flooded.
            launch {
                SupportLog.canThank.value = true
                try {
                    for (id in SupportLog.thankRequests) {
                        val e = SupportLog.entries.value.firstOrNull { it.id == id } ?: continue
                        if (e.thanked) continue
                        val text = ThankText.of(e, ThankSettings.template(ctx)) ?: continue
                        val sent = runCatching { twitch.chat.sendChatMessage(broadcasterId, broadcasterId, text).isSent }.getOrDefault(false)
                        if (sent) SupportLog.markThanked(id)
                        log("thanks: " + if (sent) "sent" else "not sent")
                        delay(THANKS_GAP_MS)
                    }
                } finally {
                    SupportLog.canThank.value = false
                }
            }
            try {
                twitch.chat.messages(broadcasterId).collect { msg ->
                    if (msg.messageType == "bits_badge_tier" && msg.notice != null) {
                        SupportLog.add(SupportWords.badge(msg.messageId, msg.chatterDisplayName, msg.notice!!, System.currentTimeMillis()))
                    }
                    val result = ChatCommandParser.parse(msg, ModSettings.policy(ctx))
                    ChatFeed.add(msg, isCommand = result is CommandResult.Accepted)
                    readAloud(msg, result is CommandResult.Accepted)
                    val reply = when (result) {
                        is CommandResult.Accepted -> onCommand(result.command)?.let { "[${result.issuedByLogin}] $it" }
                        // A mod's typo ("!end" without the confirm word): tell them, but not on every repeat.
                        is CommandResult.Invalid -> if (hints.allow(result.command, System.currentTimeMillis())) "[${msg.chatterLogin}] ${result.hint}" else null
                        else -> null
                    }
                    if (reply != null) launch {
                        runCatching { twitch.chat.sendChatMessage(broadcasterId, broadcasterId, reply) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TwitchException) {
                Log.w(TAG, "chat ended for this stream: ${e.javaClass.simpleName}: ${e.message}")
                ChatFeed.setStatus(ModReplies.CHAT_OFF)
            }
        }
    }

    private var altStreamJob: Job? = null
    private var altDebugJob: Job? = null
    private val altStreamChat by lazy { AltStreamChatClient() }

    /**
     * While the stream also goes to AltStream: its chat joins Twitch's on the live screen and in the stream's chat,
     * marked AltStream, and is read aloud by the same rule. Read only: mod commands and replies stay on Twitch. Its
     * support (tips, memberships, raids, rewards) shows in chat on the phone with a buzz, not as an alert on stream.
     */
    fun startAltStream(channel: String) {
        altStreamJob?.cancel()
        altStreamJob = scope.launch {
            // The status changes in the log, without the channel name.
            launch {
                ChatFeed.altStreamStatus.collect { s ->
                    if (s != null) log(
                        "AltStream chat: " + when (s) {
                            AltStreamChatClient.CONNECTED -> "connected"
                            AltStreamChatClient.RECONNECTING -> "reconnecting"
                            else -> "channel not found"
                        },
                    )
                }
            }
            altStreamChat.events(channel) { ChatFeed.setAltStreamStatus(it) }.collect { onAltStreamEvent(it) }
        }
    }

    private fun onAltStreamEvent(e: AltStreamEvent) {
        val now = System.currentTimeMillis()
        when (e) {
            // What was missed while the connection was down goes in chat quietly: no voice, no buzz.
            is AltStreamEvent.Message -> {
                ChatFeed.addLine(AltStreamLines.of(e, now))
                if (!e.missed && ChatSpeechText.shouldRead(e.text, readAloudMode(), isCommand = false, fromStreamer = e.broadcaster, trusted = e.trusted)) {
                    ChatSpeechText.utterance(e.name, e.text, null, speech.blockedWords())?.let { chatSpeaker().say(it) }
                }
            }
            // Support goes the way Twitch's does (alert on stream, Support list, notice, buzz, recap), through
            // AlertQueue, which tells onAlertArrived. A shop purchase has no alert kind: listed and buzzed here instead.
            // What was missed while reconnecting is listed for the recap, quietly, and never drawn late on stream.
            is AltStreamEvent.Support -> {
                val s = AltStreamLines.safe(e, speech.blockedWords())
                val alert = AltStreamAlerts.of(s)
                when {
                    s.missed -> {
                        ChatFeed.addLine(AltStreamLines.of(s, now))
                        SupportLog.add(AltStreamAlerts.entry(s, big = false, atMs = now))
                        log("AltStream support (missed while reconnecting)")
                    }
                    alert != null -> AlertQueue.post(alert)
                    else -> {
                        val entry = AltStreamAlerts.entry(s, big = false, atMs = now)
                        SupportLog.add(entry)
                        ChatFeed.addSupport(entry)
                        log("support: shop on AltStream")
                        app.irlsupreme.ui.theme.FbHaptics.play(ctx, app.irlsupreme.ui.theme.HapticPattern.ALERT)
                        if (readAloudMode() != ReadAloud.OFF) chatSpeaker().say("${entry.name} ${entry.did}")
                    }
                }
            }
            is AltStreamEvent.Delete -> ChatFeed.remove(AltStreamLines.lineId(e.targetId))
            AltStreamEvent.Clear -> ChatFeed.clear(ChatPlatform.ALTSTREAM)
        }
    }

    /**
     * The streamer's raid: requests from the live screen and mods ([RaidState.requests]), and Twitch saying it went.
     * Ends the stream by itself only after Twitch confirms a raid started here ([RaidRules.END_AFTER_MS] later, unless
     * the streamer taps Keep streaming): whether going offline during the countdown cancels a raid isn't documented.
     */
    private suspend fun runRaids(twitch: app.irlsupreme.twitch.TwitchClient, broadcasterId: String) = kotlinx.coroutines.coroutineScope {
        suspend fun chat(text: String) { runCatching { twitch.chat.sendChatMessage(broadcasterId, broadcasterId, text) } }
        suspend fun start(target: RaidTarget, fromChat: Boolean) {
            val p = RaidState.phase.value
            if (p is RaidPhase.Pending || p is RaidPhase.Starting) {
                if (fromChat) chat("A raid is already counting down. !unraid first.")
                return
            }
            RaidState.set(RaidPhase.Starting(target))
            try {
                twitch.startRaid(target.id)
                val now = System.currentTimeMillis()
                val confirmable = twitch.chat.alertSubscriptions.value.raids is SubscriptionStatus.Active
                val pending = RaidPhase.Pending(target, now, now + RaidRules.COUNTDOWN_MS, confirmable)
                RaidState.set(pending)
                log("raid: started (90 s countdown${if (confirmable) "" else "; Twitch won't confirm it, so no automatic end"})")
                // Twitch should have said by now: the streamer, who may have walked off, is told firmly so they can end.
                launch {
                    delay(pending.goesAtMs + RaidRules.OVERDUE_MS - System.currentTimeMillis() + 500)
                    if (RaidState.phase.value == pending) {
                        log("raid: Twitch hasn't confirmed it went; offering to end")
                        app.irlsupreme.ui.theme.FbHaptics.play(ctx, app.irlsupreme.ui.theme.HapticPattern.ALERT_BIG)
                    }
                }
                if (RaidSettings.endingCard(ctx)) engine.setScene(Scene.ENDING)
                RaidRules.chatMessage(RaidSettings.message(ctx), target)?.let { chat(it) }
                if (fromChat) chat("Raiding ${target.name} in 90 seconds. !unraid to cancel.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: TwitchException) {
                val why = app.irlsupreme.twitch.raidRefusal(e)
                RaidState.set(RaidPhase.Failed(target, why, System.currentTimeMillis()))
                log("raid: refused (${why.name.lowercase()})")
                if (fromChat) chat(RaidRules.refusalWords(why, target.name))
            }
        }
        fun went(t: RaidTarget, viewers: Int) {
                if (!t.id.startsWith("debug-")) RaidFriends.remember(ctx, t)
                val now = System.currentTimeMillis()
                // Only a raid started here ends the stream by itself; one started on Twitch just offers to.
                val startedHere = RaidState.phase.value.let { it is RaidPhase.Pending && it.target.id == t.id }
                val endAt = if (startedHere) RaidRules.endAt(now, RaidSettings.autoEnd(ctx)) else null
                RaidState.set(RaidPhase.Sent(t, viewers, endAt))
                log("raid: sent ($viewers viewers)" + if (endAt != null) "; ending in ${RaidRules.END_AFTER_MS / 1000} s" else "")
                // The 10 s to Keep streaming start now: felt, whatever is on screen.
                if (endAt != null) app.irlsupreme.ui.theme.FbHaptics.play(ctx, app.irlsupreme.ui.theme.HapticPattern.ALERT_BIG)
                if (endAt != null) launch {
                    delay(endAt - now)
                    val p = RaidState.phase.value
                    if (p is RaidPhase.Sent && p.endAtMs == endAt) endRaid(true)
                }
        }
        launch { twitch.chat.raidsOut.collect { out -> went(RaidTarget(out.toId, out.toLogin, out.toName), out.viewers) } }
        for (r in RaidState.requests) when (r) {
            is RaidRequest.Start -> start(r.target, fromChat = false)
            is RaidRequest.StartByLogin -> {
                val u = runCatching { twitch.userByLogin(r.login) }.getOrNull()
                if (u == null) {
                    RaidState.set(RaidPhase.Failed(null, app.irlsupreme.twitch.RaidRefusal.NOT_FOUND, System.currentTimeMillis()))
                    chat(RaidRules.refusalWords(app.irlsupreme.twitch.RaidRefusal.NOT_FOUND, r.login))
                } else {
                    start(RaidTarget(u.id, u.login, u.displayName), fromChat = true)
                }
            }
            RaidRequest.Cancel -> {
                val p = RaidState.phase.value
                if (p is RaidPhase.Pending || p is RaidPhase.Starting) {
                    runCatching { twitch.cancelRaid() }
                    RaidState.set(RaidPhase.Idle)
                    log("raid: cancelled")
                }
            }
            RaidRequest.KeepStreaming -> (RaidState.phase.value as? RaidPhase.Sent)?.let {
                RaidState.set(it.copy(endAtMs = null))
                log("raid: kept streaming")
            }
            // The streamer's own button: their end, not one made for them.
            RaidRequest.EndNow -> endRaid(false)
            is RaidRequest.SimulateSent -> if ((ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) went(r.target, r.viewers)
            RaidRequest.Dismiss -> RaidState.phase.value.let { if (it is RaidPhase.Failed || (it is RaidPhase.Sent && it.endAtMs == null)) RaidState.set(RaidPhase.Idle) }
        }
    }

    private var speaker: ChatSpeaker? = null

    /** The one chat speaker, made when first needed. Locked: Twitch chat, AltStream chat and support can ask at once. */
    @Synchronized private fun chatSpeaker(): ChatSpeaker = speaker ?: ChatSpeaker(ctx).also { speaker = it }

    /** Reads [m] into the streamer's headphones if Settings › Twitch › Read chat aloud says so (and headphones are on). */
    private fun readAloudMode(): ReadAloud =
        ReadAloud.entries.firstOrNull { it.name == ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("read_aloud", null) } ?: ReadAloud.OFF

    private fun readAloud(m: app.irlsupreme.twitch.ChatMessage, isCommand: Boolean) {
        val mode = readAloudMode()
        if (!ChatSpeechText.shouldRead(m, mode, isCommand)) return
        val text = ChatSpeechText.utterance(m, speech.blockedWords()) ?: return
        chatSpeaker().say(text)
    }

    /**
     * Support arriving, told to the streamer at once, who is usually looking at the camera, not the phone: into the
     * Support list and the on-screen chat, a buzz from here (felt whatever is on screen: another app, the Pocket screen)
     * and the sentence read aloud when chat is. It doesn't wait for the card's turn on stream, or for a card at all:
     * a held, filtered or turned-off alert is still listed. Buzzes for what shows on stream, every channel points
     * redemption (they often ask for something), and big moments, which get the longer buzz; a hype train its own.
     * On the first real stream a 5-sub gift went unnoticed, and later a whole hype train. Main thread.
     */
    private fun onAlertArrived(a: app.irlsupreme.twitch.TwitchAlert) {
        if (!live()) return
        val kind = AlertKind.of(a)
        val o = AlertOptionsStore.state(ctx).value.of(kind)
        val shows = SampleAlert.isSample(a) || AlertFilter.verdict(a, o) == AlertVerdict.SHOW
        val big = AlertFilter.isBig(a, o)
        val entry = SupportWords.entry(a, big, System.currentTimeMillis())
        SupportLog.add(entry)
        ChatFeed.addSupport(entry)
        val hype = a as? app.irlsupreme.twitch.TwitchAlert.HypeTrain
        // The kind only: who sent it stays out of the log.
        log(
            if (hype != null) "hype train: " + when (hype.phase) {
                app.irlsupreme.twitch.HypePhase.BEGIN -> "started at level ${hype.level}"
                app.irlsupreme.twitch.HypePhase.LEVEL -> "reached level ${hype.level}"
                app.irlsupreme.twitch.HypePhase.END -> "ended at level ${hype.level}"
            }
            else "support: ${kind.name.lowercase()}" + (if (entry.platform == ChatPlatform.ALTSTREAM) " on AltStream" else "") +
                (if (big) " (big)" else "") + (if (shows) "" else " (not shown on stream)"),
        )
        if (shows || big || kind == AlertKind.REWARD || hype != null) {
            val pattern = when {
                hype != null && hype.phase != app.irlsupreme.twitch.HypePhase.END -> app.irlsupreme.ui.theme.HapticPattern.HYPE_TRAIN
                big -> app.irlsupreme.ui.theme.HapticPattern.ALERT_BIG
                else -> app.irlsupreme.ui.theme.HapticPattern.ALERT
            }
            app.irlsupreme.ui.theme.FbHaptics.play(ctx, pattern)
            if (readAloudMode() != ReadAloud.OFF) chatSpeaker().say("${entry.name} ${entry.did}")
        }
        if (entry.canThank && !SampleAlert.isSample(a) && ThankSettings.auto(ctx)) SupportLog.thank(entry.id)
        // A raider is someone to raid back one day.
        if (a is app.irlsupreme.twitch.TwitchAlert.Raid && !SampleAlert.isSample(a) && a.userId != null && a.login != null) {
            RaidFriends.remember(ctx, RaidTarget(a.userId!!, a.login!!, a.user))
        }
    }

    /** Install support callbacks before the first alert can be posted. */
    fun begin() {
        RaidState.reset()
        HypeTrainNow.clear()
        AdBreaks.clear()
        AlertQueue.onPosted = { a -> main.post { onAlertArrived(a) } }
        altDebugJob?.cancel()
        altDebugJob = scope.launch { for (e in AltStreamDebug.events) onAltStreamEvent(e) }
    }

    fun stopTwitch() {
        AlertQueue.onPosted = null
        HypeTrainNow.clear()
        AdBreaks.clear()
        twitchJob?.cancel(); twitchJob = null
    }

    @Synchronized fun stopSpeaker() {
        speaker?.shutdown(); speaker = null
    }

    fun stopAltStream() {
        altStreamJob?.cancel(); altStreamJob = null
        altDebugJob?.cancel(); altDebugJob = null
        ChatFeed.clear()
    }

    private companion object {
        const val TAG = "Engine"
        /** Between thank-yous sent to chat. */
        private const val THANKS_GAP_MS = 2_000L
    }
}
