package app.irlsupreme.service

import androidx.core.content.edit
import android.content.Context
import app.irlsupreme.twitch.RedemptionStatus

internal fun rewardAllowed(preview: Boolean, test: Boolean, liveSinceMs: Long) =
    !preview && !test && liveSinceMs > 0

internal data class RewardDecision(val id: String, val reward: String, val spoken: Boolean)

/** Includes the request already taken out of the playback queue, even during synthesis. */
internal class RedemptionLedger {
    private val pending = mutableMapOf<String, RewardDecision>()
    private var accepting = false

    @Synchronized fun open() { accepting = true }

    @Synchronized fun accept(id: String, reward: String, save: (RewardDecision) -> Unit): Boolean {
        if (!accepting || id in pending) return false
        val refund = RewardDecision(id, reward, false)
        save(refund)
        pending[id] = refund
        return true
    }

    @Synchronized fun finish(id: String, spoken: Boolean) = pending.remove(id)?.copy(spoken = spoken)

    @Synchronized fun close(): List<RewardDecision> {
        accepting = false
        return pending.values.toList().also { pending.clear() }
    }
}

/** Only IDs and the intended outcome survive a process exit. Never persist viewer text. */
internal object TtsPending {
    private val sending = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("tts_pending", Context.MODE_PRIVATE)

    fun save(ctx: Context, d: RewardDecision) {
        prefs(ctx).edit { putString(d.id, (if (d.spoken) "1" else "0") + d.reward) }
    }

    suspend fun send(ctx: Context, d: RewardDecision) {
        if (!sending.add(d.id)) return
        try {
            val done = retrying(last = { android.util.Log.w("TTS", "Redemption pending after retries") }) {
                Twitch.get(ctx).updateRedemptionStatus(d.reward, d.id, if (d.spoken) RedemptionStatus.FULFILLED else RedemptionStatus.CANCELED)
                true
            }
            if (done == true) prefs(ctx).edit { remove(d.id) }
        } finally {
            sending.remove(d.id)
        }
    }

    suspend fun resume(ctx: Context) {
        for ((id, value) in prefs(ctx).all) {
            if (StreamService.sessionActive) return
            if (value is String && value.length > 1) send(ctx, RewardDecision(id, value.drop(1), value.first() == '1'))
        }
    }
}
