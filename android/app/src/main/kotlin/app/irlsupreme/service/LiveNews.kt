package app.irlsupreme.service

import androidx.core.content.edit
import android.content.Context
import app.irlsupreme.twitch.AdBreak
import app.irlsupreme.twitch.HypeTrainState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The channel's hype train for the live screen's panel: set by the stream service from Twitch, kept for a short while
 * after it ends so the streamer sees how far it got, then cleared.
 */
object HypeTrainNow {
    /** How long an ended train stays on the panel. */
    const val ENDED_SHOWN_MS = 20_000L

    private val _state = MutableStateFlow<HypeTrainState?>(null)
    val state: StateFlow<HypeTrainState?> = _state.asStateFlow()

    fun set(t: HypeTrainState?) { _state.value = t }

    /** Clears [id]'s train if it's still the one shown and has ended. */
    fun clearEnded(id: String) { if (_state.value?.let { it.id == id && it.ended } == true) _state.value = null }

    fun clear() { _state.value = null }
}

/** An ad break running on the channel: when it ends, for the live screen's countdown. */
data class AdBreakNow(val endsAtMs: Long, val durationSeconds: Int, val automatic: Boolean)

object AdBreaks {
    private val _now = MutableStateFlow<AdBreakNow?>(null)
    val now: StateFlow<AdBreakNow?> = _now.asStateFlow()

    fun started(a: AdBreak, atMs: Long) {
        _now.value = AdBreakNow(atMs + a.durationSeconds.coerceIn(0, 600) * 1000L, a.durationSeconds, a.automatic)
    }

    fun clear() { _now.value = null }
}

/** The ad break countdown in words: "Ad break · 1:30 · viewers are away"; null once it's over. Pure, for tests. */
fun adBreakNotice(a: AdBreakNow?, nowMs: Long): String? {
    if (a == null) return null
    val left = ((a.endsAtMs - nowMs + 999) / 1000).toInt()
    if (left <= 0) return null
    return "Ad break · ${left / 60}:${"%02d".format(left % 60)} · viewers are away"
}

/**
 * The streamer's thank-you settings (Settings › Alerts): the message sent to chat, and whether every new supporter is
 * thanked automatically (off by default: many channels already have a bot that does it).
 */
object ThankSettings {
    private const val TEMPLATE = "thanks_template"
    private const val AUTO = "thanks_auto"

    fun template(context: Context): String =
        prefs(context).getString(TEMPLATE, null)?.takeIf { it.isNotBlank() } ?: ThankText.DEFAULT

    fun auto(context: Context): Boolean = prefs(context).getBoolean(AUTO, false)

    fun setTemplate(context: Context, value: String) {
        val v = value.trim().take(MAX_TEMPLATE)
        prefs(context).edit { if (v.isEmpty() || v == ThankText.DEFAULT) remove(TEMPLATE) else putString(TEMPLATE, v) }
    }

    fun setAuto(context: Context, on: Boolean) = prefs(context).edit { putBoolean(AUTO, on) }

    const val MAX_TEMPLATE = 200

    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
}
