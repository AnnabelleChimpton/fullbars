package app.irlsupreme.ui.live

import app.irlsupreme.service.RaidPhase
import app.irlsupreme.service.RaidTarget
import app.irlsupreme.service.SupportWords
import app.irlsupreme.twitch.HypeContributor
import app.irlsupreme.twitch.HypeTrainState
import app.irlsupreme.twitch.LiveChannel
import app.irlsupreme.twitch.RaidRefusal
import app.irlsupreme.twitch.TwitchAlert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SupportAndRaidTextTest {
    private val sam = RaidTarget("7", "sam", "Sam")

    @Test fun `the raid panel`() {
        assertNull(raidPanelText(RaidPhase.Idle, 0))
        assertEquals("Starting a raid to Sam…", raidPanelText(RaidPhase.Starting(sam), 0))
        assertEquals("RAIDING Sam · 1:12", raidPanelText(RaidPhase.Pending(sam, 0, 90_000, true), 18_000))
        assertEquals("The raid to Sam should have gone, but Twitch hasn't said. Hold END to end the stream.", raidPanelText(RaidPhase.Pending(sam, 0, 90_000, false), 106_000))
        assertEquals("Raid sent with 34 viewers · ending in 8 s", raidPanelText(RaidPhase.Sent(sam, 34, 10_000), 2_000))
        assertEquals("Raided Sam with 34 viewers · hold END to end the stream", raidPanelText(RaidPhase.Sent(sam, 34, null), 0))
        assertEquals("A raid is already counting down. Cancel it first.", raidPanelText(RaidPhase.Failed(sam, RaidRefusal.ALREADY_RAIDING, 0), 0))
    }

    @Test fun `a raid picker row`() {
        val ch = LiveChannel("7", "sam", "Sam", "Just Chatting", "hi", 123, "2026-11-30T08:00:00Z")
        val now = java.time.Instant.parse("2026-11-30T10:05:00Z").toEpochMilli()
        assertEquals("Just Chatting · 123 viewers · live 2 h 5 min", raidRowDetail(ch, now))
        assertEquals("live 5 min", raidRowDetail(ch.copy(category = null, viewers = null, startedAt = "2026-11-30T10:00:00Z"), now))
        assertNull(raidRowDetail(ch.copy(category = null, viewers = null, startedAt = null), now))
    }

    @Test fun `the hype train line`() {
        val t = HypeTrainState("t", 2, 640, 1000, 2640, "2026-11-30T10:03:12Z", "regular", false, listOf(HypeContributor("Sam", "bits", 800)))
        val now = java.time.Instant.parse("2026-11-30T10:00:00Z").toEpochMilli()
        assertEquals("HYPE TRAIN · LV 2 · 64% · 3:12", hypeLine(t, now))
        assertEquals("GOLDEN KAPPA SHARED HYPE TRAIN · LV 2 · 64% · 3:12", hypeLine(t.copy(kind = "golden_kappa", shared = true), now))
        assertEquals("HYPE TRAIN ENDED · LV 4", hypeLine(t.copy(level = 4, ended = true, expiresAt = null), now))
    }

    @Test fun `support in the notice line and how long ago`() {
        assertEquals("Sam gifted 5 subs · tap, then Thank", supportNoticeText(SupportWords.entry(TwitchAlert.GiftSubs("1", "Sam", 5, "1000"), true, 0)))
        assertEquals("Sam followed", supportNoticeText(SupportWords.entry(TwitchAlert.Follow("1", "Sam"), false, 0)))
        assertEquals("Kit tipped $25.00 on AltStream", supportNoticeText(SupportWords.entry(TwitchAlert.Tip("altstream-1", "Kit", "$25.00"), true, 0)))
        assertEquals("Sam raided with 30 viewers · tap, then Shout out", supportNoticeText(SupportWords.entry(TwitchAlert.Raid("1", "Sam", 30, "9", "sam"), true, 0)))
        assertEquals("just now", supportAgo(0, 59_000))
        assertEquals("4 min ago", supportAgo(0, 4 * 60_000))
        assertEquals("1 h 5 min ago", supportAgo(0, 65 * 60_000))
    }
}
