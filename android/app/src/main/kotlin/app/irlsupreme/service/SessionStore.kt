package app.irlsupreme.service

import androidx.core.content.edit
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import app.irlsupreme.engine.SessionSummary

/** Why a stream ended without the user ending it, in plain words: what happened, and the fix. */
data class UnexpectedEnd(
    val atMs: Long,
    val title: String,
    val body: String,
    /** Show a button to the app's system settings (the "Allow background activity" fix, or a revoked permission). */
    val offerBackgroundFix: Boolean,
    /** That button's label. */
    val fixLabel: String = "Fix in settings",
)

/**
 * Remembers that a stream is supposed to be running ("live intent"), and the last session's recap.
 * If the process dies mid-stream nothing else runs, so the intent is still set on next launch; we then read
 * ApplicationExitInfo to explain what happened (OxygenOS's background killer ends streams ~5 min after screen-off).
 */
class SessionStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)

    /** Returns the start time it stored, which also names the stream's [SessionLog]. */
    fun markLive(): Long {
        val now = System.currentTimeMillis()
        prefs.edit { putBoolean(LIVE, true).putLong(STARTED, now) }
        return now
    }

    fun timeline(): String? = prefs.getString("s_timeline", null)?.takeIf { it.isNotBlank() }

    fun bondedReport(): BondedReport? {
        val check = TestCheck.entries.firstOrNull { it.name == prefs.getString("s_check", null) } ?: return null
        return BondedReport(check, prefs.getLong("s_backup", 0), prefs.getBoolean("s_output", false), prefs.getBoolean("s_mic", false))
    }

    fun markEnded(summary: SessionSummary?, timeline: String? = null, report: BondedReport? = null) {
        prefs.edit {
            putBoolean(LIVE, false)
            if (summary != null) {
                putString("s_timeline", timeline)
                putString("s_check", report?.check?.name).putLong("s_backup", report?.backupMs ?: 0L)
                    .putBoolean("s_output", report?.outputTrouble == true).putBoolean("s_mic", report?.micTrouble == true)
                putString("s_rungs", summary.thermalRungMs.joinToString(","))
                putInt("s_battery_start", summary.batteryStartPct).putInt("s_battery_end", summary.batteryEndPct)
                    .putLong("s_battery_span", summary.batterySpanMs)
                putLong("s_start", summary.startedAtMs).putLong("s_end", summary.endedAtMs)
                    .putLong("s_live", summary.liveSinceMs).putInt("s_drops", summary.recoveredDrops)
                    .putInt("s_enc", summary.encoderRecoveries).putLong("s_bytes", summary.bytesSent)
                    .putInt("s_heat", summary.peakThermalStatus).putInt("s_low", summary.lowestBitrate)
                    .putString("s_err", summary.lastError).putBoolean("s_seen", false)
            }
        }
    }

    /** The last session's recap, until the user dismisses it. */
    fun unseenSummary(): SessionSummary? {
        if (!prefs.contains("s_end") || prefs.getBoolean("s_seen", true)) return null
        return SessionSummary(
            startedAtMs = prefs.getLong("s_start", 0), endedAtMs = prefs.getLong("s_end", 0),
            liveSinceMs = prefs.getLong("s_live", 0), recoveredDrops = prefs.getInt("s_drops", 0),
            encoderRecoveries = prefs.getInt("s_enc", 0), bytesSent = prefs.getLong("s_bytes", 0),
            peakThermalStatus = prefs.getInt("s_heat", 0), lowestBitrate = prefs.getInt("s_low", 0),
            lastError = prefs.getString("s_err", null),
            thermalRungMs = prefs.getString("s_rungs", null)?.split(",")?.mapNotNull { it.toLongOrNull() }.orEmpty(),
            batteryStartPct = prefs.getInt("s_battery_start", -1), batteryEndPct = prefs.getInt("s_battery_end", -1),
            batterySpanMs = prefs.getLong("s_battery_span", 0),
        )
    }

    /** An end the BRB server hasn't confirmed ([ServerEnd]); null clears it. */
    fun setEndUnconfirmed(u: ServerEnd.Unconfirmed?) {
        prefs.edit {
            if (u == null) { remove(END_START); remove(END_STREAM); remove(END_AT); remove(END_PIN) } else {
                putString(END_PIN, u.pin)
                putLong(END_START, u.startMs)
                putLong(END_AT, u.endedAtMs)
                if (u.stream == null) remove(END_STREAM) else putString(END_STREAM, u.stream)
            }
        }
    }

    fun endUnconfirmed(): ServerEnd.Unconfirmed? =
        if (!prefs.contains(END_START)) null else prefs.getLong(END_START, 0).let { start ->
            ServerEnd.Unconfirmed(start, prefs.getString(END_STREAM, null), prefs.getLong(END_AT, start), prefs.getString(END_PIN, null))
        }

    /** This stream's support and how it ended (a raid), for the recap; null or empty clears it. */
    fun saveSupport(summary: SupportSummary?, raid: String?) {
        prefs.edit {
            if (summary == null || summary.isEmpty) remove(SUPPORT) else putString(SUPPORT, summary.encode())
            if (raid.isNullOrBlank()) remove(RAID) else putString(RAID, raid)
        }
    }

    /** The last stream's support, for the recap. */
    fun support(): SupportSummary? = SupportSummary.decode(prefs.getString(SUPPORT, null))

    /** How the last stream ended, if it ended with a raid ("Raided Sam with 34 viewers"). */
    fun raidLine(): String? = prefs.getString(RAID, null)

    fun dismissSummary() = prefs.edit { putBoolean("s_seen", true) }

    /**
     * If a stream was supposed to be running but the app isn't streaming, explain why (once). Call when the
     * engine is known not to be running.
     */
    fun consumeUnexpectedEnd(): UnexpectedEnd? {
        if (!prefs.getBoolean(LIVE, false)) return null
        val started = prefs.getLong(STARTED, 0)
        // The stored recap belongs to an earlier stream; don't show it next to this one's explanation.
        prefs.edit { putBoolean(LIVE, false).putBoolean("s_seen", true) }
        val am = context.getSystemService(ActivityManager::class.java)
        val exit = am.getHistoricalProcessExitReasons(context.packageName, 0, 10)
            .firstOrNull { it.timestamp >= started }
        if (exit == null) return null // No exit record yet.
        val at = exit.timestamp
        // The stream's own log stops wherever the process died; Android's reason is only known now, so it goes there too.
        SessionLog.appendLater(
            context.filesDir, started,
            "after the stream: Android ended the app at ${SessionLogText.timestamp(exit.timestamp, java.time.ZoneId.systemDefault())}, " +
                "reason ${exit.reason}, status ${exit.status}, importance ${exit.importance}" +
                (exit.description?.let { ", \"$it\"" } ?: ""),
        )
        return when (exit.reason) {
            // REASON_SIGNALED: OEM killers (OxygenOS's included) end the process with a signal, not a battery reason.
            ApplicationExitInfo.REASON_OTHER, ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
            ApplicationExitInfo.REASON_FREEZER, ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_SIGNALED,
            -> UnexpectedEnd(
                at, "Your phone stopped the stream",
                "Android's battery manager closed the app while you were live" +
                    (if (exit.reason == ApplicationExitInfo.REASON_LOW_MEMORY) " (low memory)." else ".") +
                    " Turn on “Allow background activity” so it can't happen again.",
                offerBackgroundFix = true,
            )
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR,
            -> UnexpectedEnd(
                at, "The app crashed and your stream ended",
                "Sorry about that. If it keeps happening, please report it.",
                offerBackgroundFix = false,
            )
            ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED,
            -> UnexpectedEnd(
                at, "The app was closed while you were live",
                "Swiping the app away (or force-stopping it) ends the stream on this phone. " +
                    "Use the hold-to-end button to finish, or just lock the screen — the stream keeps going.",
                offerBackgroundFix = false,
            )
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> UnexpectedEnd(
                at, "A permission Fullbars needs was turned off",
                "Android closes the app when camera, microphone or another permission it uses is taken away. " +
                    "Turn it back on in the app's settings, then go live again.",
                offerBackgroundFix = true,
                fixLabel = "Open app settings",
            )
            // The numeric reason means nothing to a streamer; it stays in ApplicationExitInfo for bug reports.
            else -> UnexpectedEnd(
                at, "Your stream ended unexpectedly",
                "Android closed the app. If it keeps happening, check the battery settings.",
                offerBackgroundFix = true,
            )
        }
    }

    private companion object {
        const val LIVE = "live_intent"
        const val STARTED = "started_at"
        const val SUPPORT = "s_support"
        const val RAID = "s_raid"
        const val END_START = "end_unconfirmed_start"
        const val END_STREAM = "end_unconfirmed_stream"
        const val END_PIN = "end_unconfirmed_pin"
        const val END_AT = "end_unconfirmed_at"
    }
}
