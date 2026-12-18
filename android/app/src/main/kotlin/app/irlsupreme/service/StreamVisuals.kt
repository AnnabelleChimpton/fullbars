package app.irlsupreme.service

import android.content.Context
import android.util.Log
import app.irlsupreme.engine.Scene
import app.irlsupreme.engine.StreamEngine
import app.irlsupreme.engine.video.SlateAudio
import app.irlsupreme.engine.video.Slates
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class StreamVisuals(
    private val ctx: Context,
    private val engine: StreamEngine,
    private val scope: CoroutineScope,
    private val speech: ViewerSpeech,
    private val sessionLog: () -> SessionLog?,
    private val alertsShown: AtomicInteger,
    private val sideLoopFailed: (String, Throwable, Int) -> Unit,
) {
    private var overlayJob: Job? = null
    private var alertJob: Job? = null

    private var tipsJob: Job? = null

    /**
     * Tips from StreamElements and Streamlabs, if their tokens are set (Settings › Overlays › Tips), as alerts. Any
     * stream, signed in to Twitch or not.
     */
    fun startTips() {
        tipsJob?.cancel()
        AlertQueue.tipProblems.value = emptySet()
        tipsJob = scope.launch {
            val secrets = SecretStore(ctx)
            val se = secrets.get("tips_se_jwt")?.trim()?.takeIf { it.isNotEmpty() }
            val sl = secrets.get("tips_sl_token")?.trim()?.takeIf { it.isNotEmpty() }
            if (se == null && sl == null) return@launch
            val client = app.irlsupreme.twitch.TipsClient()
            fun watch(name: String, flow: kotlinx.coroutines.flow.Flow<app.irlsupreme.twitch.TwitchAlert.Tip>) = launch {
                try {
                    // A tipper types their own name: it's cleaned before it reaches the card, the list or chat.
                    flow.collect { AlertQueue.post(it.copy(user = TipName.safe(it.user, speech.blockedWords()))) }
                } catch (e: app.irlsupreme.twitch.TwitchException.Unauthorized) {
                    Log.w(TAG, "tips: $name refused its token")
                    AlertQueue.tipProblems.value = AlertQueue.tipProblems.value + name
                }
            }
            se?.let { watch("StreamElements", client.streamElements(it)) }
            sl?.let { watch("Streamlabs", client.streamlabs(it)) }
        }
    }

    /**
     * Shows queued alerts one at a time ([AlertQueue]) on a [width] x [height] stream. While viewers see Privacy, Weak
     * signal, Camera lost or nothing at all, the next alert waits, chime and all ([AlertHold], and the engine's own
     * `alertsAllowed`), so nobody hears a chime over a card that hides its alert; the queue keeps the newest
     * [AlertQueue.MAX_WAITING] meanwhile. Alerts turned off in Settings are dropped, as before.
     */
    fun startAlerts(width: Int, height: Int) {
        alertJob?.cancel()
        AlertQueue.clear()
        // Each alert is taken off the queue before it's checked, so the one checked is the one shown.
        val turn = AlertQueue.turn()
        alertJob = scope.launch { keepGoing(onFailure = { e, n -> sideLoopFailed("alerts", e, n) }) {
            while (isActive) {
                val a = turn.next()
                if (a == null) { AlertQueue.awaitPosted(); continue }
                val s = OverlayStore.load(ctx)
                if (!s.alertsOn) { turn.done(); continue }
                // The streamer's on/off and minimums: a filtered alert is dropped at once, never shown or chimed.
                // Test an alert's pretend ones always show, so each kind's look can be checked whatever its minimum.
                if (!SampleAlert.isSample(a)) {
                    val kind = AlertKind.of(a)
                    val verdict = AlertFilter.verdict(a, AlertOptionsStore.state(ctx).value.of(kind))
                    if (verdict != AlertVerdict.SHOW) {
                        turn.done()
                        // The kind and why only: never who sent it.
                        sessionLog()?.line(AlertFilter.logLine(kind, verdict))
                        continue
                    }
                }
                if (!engine.alertsAllowed || !AlertHold.allowed(engine.state.value)) { delay(AlertTiming.HOLD_POLL_MS); continue }
                turn.done()
                showAlert(a, AlertText.card(a), s, width, height)
            }
        } }
    }

    /**
     * One alert: drawn once, handed to the engine's alert layer (which wipes it in, holds it for its
     * dwell and wipes it out), with the chime started so its attack lands on the first fully revealed frame. Returns
     * after the exit and the gap before the next alert.
     */
    private suspend fun showAlert(alert: app.irlsupreme.twitch.TwitchAlert, card: AlertCard, s: OverlaySettings, width: Int, height: Int) {
        val st = engine.state.value
        val onCard = AlertHold.onCard(st.scene)
        // A corner layer only counts where it's drawn: over a card, only if the streamer put the layers on cards too.
        val layers = if (onCard && !s.onCards) emptySet() else OverlayLayout.occupied(s)
        val occupied = LiveElements.alertOccupied(layers, onCard && cardColumnTaken)
        val graphic = OverlayComposer.alertGraphic(card, width, height, onCard, occupied, AlertOptionsStore.state(ctx).value)
        val cut = AlertTiming.cut(st.thermalRung)
        val enterMs = AlertTiming.enterMs(graphic.tier, cut)
        // The kind's own sound (or the chime, or none), read before the alert goes up so it starts on time.
        val sound = if (s.alertSound) AlertSoundChoices.prepare(ctx, card.kind, card.style) else null
        engine.showAlert(graphic)
        // The kind only: who sent it and their message stay out of the log.
        sessionLog()?.line("alert shown: ${card.style.name.lowercase()} (${alertsShown.incrementAndGet()} this stream)")
        sound?.play(engine, enterMs)?.let { sessionLog()?.line(it) }
        try {
            delay(enterMs)
            AlertQueue.show(card) // fully revealed: the Live screen announces it now
            speech.sayAlert(alert, card)
            delay(card.dwellMs)
        } finally {
            AlertQueue.show(null)
        }
        delay(AlertTiming.exitMs(cut) + AlertTiming.GAP_MS)
    }

    /** What the overlay loop redraws on: chat, the overlay settings, emotes arriving, the card on screen, card settings. */
    private data class OverlayInputs(
        val lines: List<ChatLine>, val rev: Int, val emotes: Int, val card: Slates.Card?, val cards: Map<Slates.Card, CardText>,
    )

    /** The card on screen's right-hand column (timers, chat) is taken, so an alert on it keeps left. Any thread. */
    @Volatile private var cardColumnTaken = false

    /**
     * Keeps the stream's overlay (chat, text, image: [OverlaySettings]) drawn while live, plus the live elements of
     * the phone-drawn card on screen ([LiveElements]: countdown, time away, chat, socials). Alerts aren't part of it
     * (the engine's alert layer draws them from their own small bitmaps). Redraws when chat or the settings change, at
     * most every [MIN_REDRAW_MS] (a busy chat still moves, in steps), at once when a card comes or goes, once a second
     * on the second while a card's timer is up (and only then; every 5 s from thermal rung 2, when the engine shows no
     * more), and every [REDRAW_EVERY_MS] regardless so old chat lines go; skips identical frames, so a quiet chat
     * costs nothing.
     *
     * Over a chosen card (BRB, Starting soon, Ending) the engine shows the overlay only with its "on cards" switch. When
     * the streamer left that off but the card has elements, the bitmap holds just those and the switch goes on, but
     * only once that bitmap has had time to be uploaded ([LiveElements.switchSettleMs]: a few frames, or a whole hot
     * upload interval from thermal rung 2), so the Live-only layers never show on the card; the web overlay is held
     * back meanwhile, since the switch would let it through too. Memory: at most two overlay bitmaps of the stream's
     * size exist at once (one held by the engine, one being drawn), as before.
     */
    fun startOverlays(width: Int, height: Int) {
        overlayJob?.cancel()
        overlayJob = scope.launch(Dispatchers.Default) { keepGoing(onFailure = { e, n -> sideLoopFailed("overlay", e, n) }) {
            var lastKey: Any? = null
            var lastBrowser: String? = null
            var image: android.graphics.Bitmap? = null
            var imageStamp = -1L
            val clock = CardClock()
            /** Whether the last pushed bitmap drew anything; it stands while the key is unchanged. */
            var lastDrewSomething = false
            /**
             * When the current run of pushes fit for a card (none of the streamer's Live-only layers) began, on
             * elapsedRealtime; null while the newest push has those layers. The engine starts with no overlay, which
             * is fit, so the run starts "long ago".
             */
            var cardSafeSince: Long? = Long.MIN_VALUE / 2
            val cardShown = engine.state
                .map { LiveElements.cardOnScreen(it.scene, it.weakSignal, it.activeSource) }
                .distinctUntilChanged()
            // Emote images arrive after their messages: a new one redraws the chat with it.
            val inputs = combine(ChatFeed.lines, OverlayStore.changes, EmoteCache.version, cardShown, CardStore.state(ctx)) {
                    lines, rev, emotes, card, cards -> OverlayInputs(lines, rev, emotes, card, cards)
                }
                .stateIn(this)
            while (isActive) {
                val drawn = inputs.value
                val now = android.os.SystemClock.elapsedRealtime()
                val s = OverlayStore.load(ctx)
                val card = drawn.card
                val upFor = clock.update(card, now)
                val plan = card?.let { cardPlan(it, s, upFor) }
                // Over a chosen card without "on cards", the bitmap carries only the card's own elements.
                val cardOnly = card != null && card != Slates.Card.CAMERA_LOST && !s.onCards && plan != null
                cardColumnTaken = plan != null && (plan.timers.isNotEmpty() || plan.chat)

                val file = OverlayStore.imageFile(ctx)
                val stamp = if (s.imageOn && file.exists()) file.lastModified() else -1L
                if (stamp != imageStamp) {
                    image?.recycle()
                    image = if (stamp >= 0) OverlayStore.loadImage(ctx) else null
                    imageStamp = stamp
                }
                val watchesChat = OverlayRefresh.chatVisible(s.chat, cardOnly, plan?.chat == true)
                val chat = if (watchesChat) OverlayLayout.visibleChat(drawn.lines, System.currentTimeMillis()) else emptyList()
                val key = listOf(s, stamp, chat.map { it.id }, if (watchesChat) EmoteCache.version.value else 0, plan, cardOnly)
                val redraw = key != lastKey
                val bmp = if (redraw) OverlayComposer.compose(s, chat, image, width, height, plan, userLayers = !cardOnly) else null
                if (redraw) lastDrewSomething = bmp != null
                val cardElements = cardOnly && lastDrewSomething
                // The page goes before the switch can let it through, and comes back once the card's elements go.
                val hold = LiveElements.holdBrowser(card, s.onCards, cardElements)
                val url = if (s.browserOn && !hold) OverlayStore.browserUrl(ctx) else null
                if (url != lastBrowser) {
                    lastBrowser = url
                    engine.setBrowserOverlay(url?.let { app.irlsupreme.engine.video.BrowserSource.Content.Url(it) })
                }
                val rung = engine.state.value.thermalRung
                if (redraw) {
                    val wanted = LiveElements.overlayOnCards(s.onCards, cardElements)
                    // Hot, the engine uploads a pushed bitmap up to 5 s late, so the wait for it follows the rung.
                    val settle = LiveElements.switchSettleMs(rung)
                    val wait = LiveElements.switchWaitMs(cardSafeSince, now, settle)
                    val switch = LiveElements.safeSwitch(wanted, heldBitmapFitForCards = wait == 0L)
                    engine.setOverlay(bmp, switch)
                    val fit = bmp == null || cardOnly || s.onCards
                    cardSafeSince = if (!fit) null else cardSafeSince ?: now
                    if (switch != wanted) {
                        // Switch held off for now: draw again once this bitmap must be on the render thread, then flip
                        // it. A card change meanwhile ends the wait (the next pass works out the switch afresh).
                        lastKey = null
                        val shown = drawn.card
                        withTimeoutOrNull(LiveElements.switchWaitMs(cardSafeSince, now, settle).coerceAtLeast(1L)) {
                            inputs.first { it.card != shown }
                        }
                        continue
                    }
                    lastKey = key
                }
                // A timer changes on the card's whole seconds (every 5 s when hot); nothing else ticks.
                val untilNext = if (plan?.ticking == true) {
                    LiveElements.msToNextTick(upFor, LiveElements.tickPeriodMs(rung)) + TICK_SLACK_MS
                } else REDRAW_EVERY_MS
                fun left() = untilNext - (android.os.SystemClock.elapsedRealtime() - now)
                // A card coming or going is drawn at once; anything else waits at least MIN_REDRAW_MS, never past a tick.
                withTimeoutOrNull(minOf(OverlayRefresh.interval(rung, MIN_REDRAW_MS), left()).coerceAtLeast(1L)) { inputs.first { it.card != drawn.card } }
                if (inputs.value.card == drawn.card && left() > 0) withTimeoutOrNull(left()) { inputs.first { it != drawn } }
            }
        } }
    }

    /**
     * What the overlay draws over [card], up [upForMs] (null when nothing): its settings from Settings › Scene cards,
     * read fresh each pass so a change mid-stream shows. A failure to read them draws nothing extra rather than
     * stopping the overlay.
     */
    private fun cardPlan(card: Slates.Card, s: OverlaySettings, upForMs: Long): CardOverlayPlan? {
        if (!LiveElements.drawsOn(card)) return null
        return runCatching {
            val style = Slates.style(card)
            val look = LiveElements.look(
                card, background = style.background != null || style.backgroundGif != null, picture = style.picture != null,
                layout = style.layout, web = style.webUrl != null, headline = Slates.copy(card, SlateAudio.ON, style).headline,
            )
            // The streamer's chat layer is already on this card: always on Camera lost (it stands in for Live), and on
            // the chosen cards when they put their layers on cards.
            val userChat = s.chat && (card == Slates.Card.CAMERA_LOST || s.onCards)
            LiveElements.plan(card, CardStore.elements(ctx, card), CardStore.socials(ctx), upForMs, userChat, look)
        }.onFailure { Log.w(TAG, "card elements skipped: ${it.javaClass.simpleName}") }.getOrNull()
    }

    fun stopDrawing() {
        overlayJob?.cancel(); overlayJob = null
        alertJob?.cancel(); alertJob = null
    }

    fun stopTips() {
        tipsJob?.cancel(); tipsJob = null
    }

    private companion object {
        const val TAG = "Engine"
        private const val MIN_REDRAW_MS = 300L
        private const val REDRAW_EVERY_MS = 5_000L
        /** Draw a timer just after its second turns, never just before (which would show the old figure again). */
        private const val TICK_SLACK_MS = 15L
    }
}
