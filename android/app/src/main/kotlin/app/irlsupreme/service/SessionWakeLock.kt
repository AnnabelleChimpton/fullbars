package app.irlsupreme.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/** Main thread only. Renew during long broadcasts, but let a forgotten lock expire after work stops. */
internal class SessionWakeLock(context: Context, tag: String, private val active: () -> Boolean) {
    private val handler = Handler(Looper.getMainLooper())
    private val lock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply { setReferenceCounted(false) }
    private val renew = Runnable { if (active()) acquire() else release() }

    fun acquire() {
        handler.removeCallbacks(renew)
        lock.acquire(TIMEOUT_MS)
        handler.postDelayed(renew, TIMEOUT_MS / 2)
    }

    fun release() {
        handler.removeCallbacks(renew)
        if (lock.isHeld) lock.release()
    }

    private companion object {
        const val TIMEOUT_MS = 10 * 60_000L
    }
}
