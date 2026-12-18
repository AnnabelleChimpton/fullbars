package app.irlsupreme.service

import android.content.Context
import android.util.Log
import app.irlsupreme.engine.StreamEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class ViewerSpeech(
    private val ctx: Context,
    private val engine: StreamEngine,
    private val scope: CoroutineScope,
    private val active: () -> Boolean,
    private val log: (String) -> Unit,
    private val sideLoopFailed: (String, Throwable, Int) -> Unit,
) {
    // --- Viewer TTS ---------------------------------------------------------------------------------------------------

    private var ttsJob: Job? = null
    private var ttsSpeaker: TtsSpeaker? = null
    private var ttsEarbuds: SoundPlayer? = null
    /** The channel's Twitch blocked terms, fetched as the stream starts (empty without the scope). */
    @Volatile private var ttsTwitchTerms: List<String> = emptyList()
    /** Includes points waiting in the player after they leave the queue. */
    private val redemptions = RedemptionLedger()

    /** The streamer's own blocked words and, when they've asked for them, the channel's Twitch blocked terms. */
    fun blockedWords(): List<String> = TtsSettings.current(ctx).let { it.ownList + (if (it.twitchTerms) ttsTwitchTerms else emptyList()) }

    /**
     * An alert the streamer wants said out loud ([AlertSay], per kind), handed to viewer TTS as its card comes in: a
     * thank-you goes at once (after the chime), said over its own card; with the viewer's message it waits the
     * streamer's wait like any viewer text, so a mod can !skip it. Only while viewer TTS is on.
     */
    fun sayAlert(a: app.irlsupreme.twitch.TwitchAlert, card: AlertCard) {
        val tts = TtsSettings.current(ctx)
        if (!tts.on) return
        val o = AlertOptionsStore.state(ctx).value.of(AlertKind.of(a))
        if (!AlertFilter.says(a, o)) return
        val blocked = tts.ownList + (if (tts.twitchTerms) ttsTwitchTerms else emptyList())
        if (AlertSpeech.messageBlocked(a, o.say, blocked)) log("tts: alert message left out (blocked word)")
        val line = AlertSpeech.line(a, o.say, blocked) ?: return
        val withWords = o.say == AlertSay.MESSAGE && line.length > (AlertSpeech.line(a, AlertSay.THANKS, blocked)?.length ?: 0)
        TtsQueue.post(
            TtsRequest(
                "alert-${card.id}", TtsSource.ALERT, card.name, line, alertId = card.id,
                waitS = if (withWords) null else 0, notBeforeMs = System.currentTimeMillis() + ALERT_SAY_DELAY_MS,
            ),
        )
    }

    private fun settleTts(r: TtsRequest, spoken: Boolean) {
        if (r.source != TtsSource.POINTS) return
        val id = r.redemptionId ?: return
        redemptions.finish(id, spoken)?.let { sendDecision(it) }
    }

    private fun sendDecision(decision: RewardDecision) {
        val app = ctx.applicationContext
        TtsPending.save(app, decision)
        ttsAfterScope.launch { TtsPending.send(app, decision) }
    }

    /** The reward this stream unpaused, paused again when the stream ends. */
    @Volatile private var ttsRewardUp: String? = null

    /**
     * Twitch's side of viewer TTS for this stream, following the settings as they change (Scenes' switch included):
     * the channel's blocked terms once; Fullbars' "Make me talk" reward found or made, matched to the price, cooldown
     * and prompt, unpaused, and its redemptions queued; paused again when TTS or channel points go off, and when the
     * stream ends ([pauseTtsReward]). Failures are logged and leave TTS on bits only.
     */
    suspend fun runTtsTwitch(twitch: app.irlsupreme.twitch.TwitchClient) = kotlinx.coroutines.coroutineScope {
        launch {
            twitch.chat.redemptions.collect { r ->
                if (!redemptions.accept(r.id, r.rewardId) { TtsPending.save(ctx.applicationContext, it) }) return@collect
                TtsQueue.post(TtsRequest("points-${r.id}", TtsSource.POINTS, r.user, r.text, redemptionId = r.id, rewardId = r.rewardId))
            }
        }
        var termsTried = false
        val test = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("live_test", false)
        val public = engine.state.map { rewardAllowed(it.preview, test, it.liveSinceMs) }.distinctUntilChanged()
        combine(TtsSettings.state(ctx), public) { settings, allowed ->
            TtsReward.wanted(settings) to allowed
        }.distinctUntilChanged().collect { (w, allowed) ->
            if (w.on && w.twitchTerms && !termsTried) {
                termsTried = true
                runCatching { twitch.blockedTerms() }
                    .onSuccess { ttsTwitchTerms = it; log("tts: ${it.size} Twitch blocked terms") }
                    .onFailure { log("tts: Twitch blocked terms unavailable (${it.javaClass.simpleName})") }
            }
            if (!allowed || !w.on || !w.pointsOn) {
                twitch.chat.setRedemptionReward(null)
                pauseTtsReward(leftover = true)
                return@collect
            }
            val reward = runCatching { ensureTtsReward(twitch, w) }
                .onFailure { log("tts: no channel points reward (${it.javaClass.simpleName})") }
                .getOrNull() ?: return@collect
            TtsSettings.update(ctx) { it.copy(rewardId = reward) }
            ttsRewardUp = reward
            TtsRewardUp.mark(ctx, reward)
            if (!isActive || !active()) {
                pauseTtsReward()
                return@collect
            }
            twitch.chat.setRedemptionReward(reward)
            log("tts: channel points reward up")
        }
    }

    /** Fullbars' reward, made if it's gone, set to [w] and unpaused; its id. */
    private suspend fun ensureTtsReward(twitch: app.irlsupreme.twitch.TwitchClient, w: TtsReward): String {
        val saved = TtsSettings.current(ctx).rewardId
        val mine = twitch.customRewards(onlyManageable = true)
        val found = mine.firstOrNull { it.id == saved } ?: mine.firstOrNull { it.title == TtsReward.TITLE }
        return if (found == null) {
            twitch.createCustomReward(TtsReward.TITLE, w.cost, w.prompt, userInputRequired = true, globalCooldownSec = w.cooldownS, isPaused = false).id
        } else {
            twitch.updateCustomReward(found.id, isPaused = false, cost = w.cost, globalCooldownSec = w.cooldownS, prompt = w.prompt, isEnabled = true).id
        }
    }

    /** Pauses the reward this stream unpaused, so viewers can't spend points while nobody will hear them. */
    /**
     * [leftover]: also a reward an earlier stream left open (the app was killed before it could pause it). Tried a few
     * times, on a scope that outlives the service, and given up on if this stream puts a reward up again meanwhile.
     */
    private fun pauseTtsReward(leftover: Boolean = false) {
        val id = ttsRewardUp ?: (if (leftover) TtsRewardUp.marked(ctx) else null) ?: return
        ttsRewardUp = null
        val app = ctx.applicationContext
        ttsAfterScope.launch {
            if (!TtsRewardUp.pause(app, id) { ttsRewardUp == null }) Log.w(TAG, "tts: pausing the reward failed; it's tried again when the app next opens")
        }
    }

    fun stopTts() {
        ttsJob?.cancel(); ttsJob = null
        pauseTtsReward()
        engine.stopSpeech()
        ttsEarbuds?.stop(); ttsEarbuds = null
        ttsSpeaker?.shutdown(); ttsSpeaker = null
        // Points still waiting go back to the viewers who spent them.
        TtsQueue.clear().forEach { settleTts(it, spoken = false) }
        TtsQueue.show(null)
        TtsQueue.onDropped { }
        redemptions.close().forEach(::sendDecision)
        ttsTwitchTerms = emptyList()
    }

    /**
     * Viewer TTS, one message at a time ([TtsQueue]): filtered ([TtsText.prepare]: a drop is logged by reason and
     * refunded), held for the streamer's wait (mods can !skip meanwhile) and until no alert card is up and alerts may
     * show (not on Privacy, a weak signal, a lost camera or a held card) with the mic on, then mixed into the stream in
     * its own slot ([StreamEngine.playSpeech]) and, in headphones only, played to the streamer at the same moment.
     * Synthesis runs during the wait. The log has the source and the voice, never who or what.
     */
    fun startTts() {
        stopTts()
        redemptions.open()
        val speaker = TtsSpeaker(ctx).also { ttsSpeaker = it }
        val earbuds = SoundPlayer(ctx).also { ttsEarbuds = it }
        val audio = ctx.getSystemService(android.media.AudioManager::class.java)
        val testStream = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("live_test", false)
        TtsQueue.onDropped { r ->
            log("tts: dropped (queue full)${if (r.source == TtsSource.POINTS) ", refunded" else ""}")
            settleTts(r, spoken = false)
        }
        // The message being worked on when the loop fails: refunded, and cleared off the screen, before it starts again.
        var inFlight: TtsRequest? = null
        val ttsFailed = { e: Throwable, n: Int ->
            sideLoopFailed("tts", e, n)
            inFlight?.let { settleTts(it, spoken = false) }
            inFlight = null
            TtsQueue.show(null)
            runCatching { engine.stopSpeech() }
            Unit
        }
        ttsJob = scope.launch { keepGoing(onFailure = ttsFailed) {
            var skipsSeen = TtsQueue.skips.value
            fun skipped() = TtsQueue.skips.value != skipsSeen
            fun refundWord(r: TtsRequest) = if (r.source == TtsSource.POINTS) ", refunded" else ""
            fun afterSkip(r: TtsRequest, p: TtsPrefs) {
                skipsSeen = TtsQueue.skips.value
                log("tts: skipped${refundWord(r)}")
                settleTts(r, spoken = false)
                if (p.skipClearsQueue) TtsQueue.clear().forEach {
                    log("tts: cleared by a skip${refundWord(it)}")
                    settleTts(it, spoken = false)
                }
            }
            fun canSpeak(r: TtsRequest): Boolean {
                val st = engine.state.value
                return AlertQueue.current.value.let { it == null || it.id == r.alertId } && engine.alertsAllowed && AlertHold.allowed(st) && !st.micMuted
            }
            while (isActive) {
                inFlight = null
                val r = TtsQueue.next()
                inFlight = r
                if (r == null) {
                    skipsSeen = TtsQueue.skips.value // a skip with nothing up doesn't carry over to the next one
                    delay(TTS_POLL_MS)
                    continue
                }
                val p = TtsSettings.current(ctx)
                if (!p.on && r.source != TtsSource.TEST) { settleTts(r, spoken = false); continue }
                val blocked = p.ownList + (if (p.twitchTerms) ttsTwitchTerms else emptyList())
                val prep = TtsText.prepare(r.text, blocked)
                if (prep is TtsPrepared.Drop) {
                    log("tts: dropped (${prep.why.reason})${refundWord(r)}")
                    settleTts(r, spoken = false)
                    continue
                }
                prep as TtsPrepared.Speak
                val speakAt = maxOf(System.currentTimeMillis() + (r.waitS ?: p.waitS) * 1000L, r.notBeforeMs)
                TtsQueue.show(TtsNow(r.user, speaking = false, speakAtMs = speakAt, waiting = TtsQueue.waiting()))
                val clip = async { speaker.synthesize(prep.text) }
                while (!skipped() && (System.currentTimeMillis() < speakAt || !canSpeak(r))) delay(TTS_POLL_MS)
                if (skipped()) {
                    clip.cancel()
                    afterSkip(r, p)
                    TtsQueue.show(null)
                    continue
                }
                val c = clip.await()
                if (c == null) {
                    log("tts: dropped (the phone couldn't speak it)${refundWord(r)}")
                    settleTts(r, spoken = false)
                    TtsQueue.show(null)
                    continue
                }
                engine.playSpeech(c, p.gainDb.toFloat())
                val heard = TtsHeard.of(Headphones.connected(audio), p.earbuds, testStream)
                if (heard != TtsHeard.NOT_HERE) earbuds.play(c.toPcmClip())
                TtsQueue.show(TtsNow(r.user, speaking = true, speakAtMs = speakAt, waiting = TtsQueue.waiting()))
                log("tts: spoken (${r.source.word}; ${heard.words})")
                while (engine.speechPlaying && !skipped()) delay(TTS_POLL_MS)
                if (skipped()) {
                    engine.stopSpeech()
                    earbuds.stop()
                    afterSkip(r, p)
                } else {
                    settleTts(r, spoken = true)
                }
                TtsQueue.show(null)
                delay(TTS_GAP_MS)
            }
        } }
    }

    private companion object {
        const val TAG = "Engine"
        /** How often the TTS player looks at its queue, the skip and the speech (ms), and its gap after a message. */
        private const val TTS_POLL_MS = 100L
        private const val TTS_GAP_MS = 600L
        /** A thank-you starts this long after its card is in, once the chime has landed. */
        private const val ALERT_SAY_DELAY_MS = 900L
        /**
         * Settling viewer TTS on Twitch (refunds, pausing the reward) as a stream ends: short calls that must outlive
         * the service's own scope, which is cancelled when it's destroyed.
         */
        private val ttsAfterScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
