package app.irlsupreme.service

import androidx.core.content.edit
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * Runs [block], a side feature's loop for the whole stream (the overlay, alerts, viewer TTS), and starts it again if
 * it ever fails: one exception, or running out of memory drawing a frame, used to end the loop for the rest of the
 * stream with nothing said (chat frozen on the video, alerts gone). [onFailure] gets what failed and how many times
 * in a row; the wait before the next start grows with that ([keepGoingBackoffMs]), and a loop that then ran for
 * [HEALTHY_MS] counts as working again. Returns only if [block] does; cancelling it ends it as usual.
 */
internal suspend fun keepGoing(
    onFailure: (Throwable, Int) -> Unit,
    backoffMs: (Int) -> Long = ::keepGoingBackoffMs,
    nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    block: suspend CoroutineScope.() -> Unit,
) {
    var failures = 0
    while (true) {
        val t0 = nowMs()
        val failure: Throwable = try {
            coroutineScope(block)
            return
        } catch (e: CancellationException) {
            // Ours (the stream is ending) goes on up; a stray one from something the loop itself cancelled is a failure.
            currentCoroutineContext().ensureActive()
            e
        } catch (e: Exception) {
            e
        } catch (e: OutOfMemoryError) {
            e
        }
        failures = if (nowMs() - t0 >= HEALTHY_MS) 1 else failures + 1
        runCatching { onFailure(failure, failures) }
        delay(backoffMs(failures))
    }
}

/** The wait before starting a failed loop again: 1 s, doubling, at most 30 s. */
internal fun keepGoingBackoffMs(failures: Int): Long = (1_000L shl (failures - 1).coerceIn(0, 10)).coerceAtMost(30_000L)

private const val HEALTHY_MS = 60_000L

/**
 * [block] tried up to [waitsMs].size times, waiting that long before each try: for the one-off calls to Twitch that
 * matter after a stream (pausing the TTS reward, refunding points), which were made once and then forgotten, often
 * from a dead zone. Null if none worked; [last] gets the final failure.
 */
internal suspend fun <T : Any> retrying(
    waitsMs: LongArray = RETRY_WAITS_MS,
    last: (Throwable) -> Unit = {},
    block: suspend () -> T,
): T? {
    for ((i, wait) in waitsMs.withIndex()) {
        if (wait > 0) delay(wait)
        try {
            return block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (i == waitsMs.lastIndex) last(e)
        }
    }
    return null
}

internal val RETRY_WAITS_MS = longArrayOf(0, 3_000, 15_000, 45_000)

/**
 * Which channel points reward this app has unpaused and not yet paused again, kept on disk: if Android kills the app
 * mid-stream the reward would otherwise stay open, taking viewers' points for TTS nobody will play. Cleared once a
 * pause gets through; checked when the app next opens ([pauseLeftover]) and when TTS is switched off.
 */
internal object TtsRewardUp {
    private const val KEY = "tts_reward_up"

    fun mark(context: Context, rewardId: String?) {
        prefs(context).edit { if (rewardId == null) remove(KEY) else putString(KEY, rewardId) }
    }

    fun marked(context: Context): String? = prefs(context).getString(KEY, null)

    /** Pauses [rewardId], trying a few times while [stillWanted]; true if it's paused. */
    suspend fun pause(context: Context, rewardId: String, stillWanted: () -> Boolean = { true }): Boolean {
        val twitch = Twitch.get(context)
        val done = retrying {
            if (stillWanted()) twitch.updateCustomReward(rewardId, isPaused = true)
            true
        } != null
        if (done && stillWanted() && marked(context) == rewardId) mark(context, null)
        return done
    }

    /** A reward left open by a stream that ended without saying goodbye. Call only while no stream is running. */
    suspend fun pauseLeftover(context: Context) {
        val id = marked(context) ?: return
        pause(context, id) { !StreamService.sessionActive }
    }

    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
}
