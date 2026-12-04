package app.irlsupreme.service

import app.irlsupreme.twitch.HypePhase
import app.irlsupreme.twitch.TwitchAlert
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SupportLogTest {
    @After fun tearDown() = SupportLog.clear()

    @Test fun `each kind in plain words`() {
        fun did(a: TwitchAlert) = SupportWords.did(a)
        assertEquals("followed", did(TwitchAlert.Follow("1", "Sam")))
        assertEquals("subscribed", did(TwitchAlert.Sub("1", "Sam", "1000", prime = false, months = null)))
        assertEquals("resubscribed for 14 months at Tier 2", did(TwitchAlert.Sub("1", "Sam", "2000", prime = false, months = 14)))
        assertEquals("upgraded their sub", did(TwitchAlert.Sub("1", "Sam", "1000", prime = false, months = null, upgrade = true)))
        assertEquals("gifted 5 subs", did(TwitchAlert.GiftSubs("1", "Sam", 5, "1000")))
        assertEquals("cheered 1,000 bits", did(TwitchAlert.Cheer("1", "Sam", 1000)))
        assertEquals("raided with 1 viewer", did(TwitchAlert.Raid("1", "Sam", 1)))
        assertEquals("used a giant emote (100 bits)", did(TwitchAlert.PowerUp("1", "Sam", 100, "a giant emote")))
        assertEquals("donated $10.00 to Water.org", did(TwitchAlert.Charity("1", "Sam", "$10.00", "Water.org")))
        assertEquals("redeemed Hydrate", did(TwitchAlert.Reward("1", "Sam", "Hydrate", 500)))
        assertEquals("reached level 3", did(TwitchAlert.HypeTrain("1", "Sam", 3, HypePhase.LEVEL, 3000)))
        assertEquals("ended at level 4, led by Sam", did(TwitchAlert.HypeTrain("1", "Sam", 4, HypePhase.END, 4000)))
        assertEquals("ended at level 2", did(TwitchAlert.HypeTrain("1", "Chat", 2, HypePhase.END, 2000)))
    }

    @Test fun `thank-yous name the person and what they did`() {
        fun thanks(a: TwitchAlert, t: String = ThankText.DEFAULT) = ThankText.of(SupportWords.entry(a, false, 0), t)
        assertEquals("Thank you @Sam for the 5 gift subs!", thanks(TwitchAlert.GiftSubs("1", "Sam", 5, "1000")))
        assertEquals("Thank you @Sam for the gift sub!", thanks(TwitchAlert.GiftSubs("1", "Sam", 1, "1000")))
        assertEquals("Thank you @Sam for the $5.00 tip!", thanks(TwitchAlert.Tip("1", "Sam", "$5.00")))
        assertEquals("Thank you @Sam for redeeming Hydrate!", thanks(TwitchAlert.Reward("1", "Sam", "Hydrate", 1)))
        // Anonymous: no name, and no space left before "for".
        assertEquals("Thank you for the 500 bits!", thanks(TwitchAlert.Cheer("1", "Anonymous", 500)))
        assertEquals("ty Sam? no: ty @Sam <3 the follow", thanks(TwitchAlert.Follow("1", "Sam"), "ty Sam? no: ty {name} <3 {what}"))
        // Blank goes back to the default; a hype train isn't one to thank anyone for.
        assertEquals("Thank you @Sam for the raid!", thanks(TwitchAlert.Raid("1", "Sam", 5), "  "))
        assertNull(thanks(TwitchAlert.HypeTrain("1", "Sam", 2, HypePhase.LEVEL, 2000)))
    }

    @Test fun `the log keeps each once, newest first, and counts what's unread`() {
        val a = SupportWords.entry(TwitchAlert.Follow("a", "One"), false, 1)
        val b = SupportWords.entry(TwitchAlert.Cheer("b", "Two", 100), false, 2)
        SupportLog.add(a); SupportLog.add(b); SupportLog.add(a)
        assertEquals(listOf("b", "a"), SupportLog.entries.value.map { it.id })
        assertEquals(2, SupportLog.unread.value)
        SupportLog.markRead()
        assertEquals(0, SupportLog.unread.value)
        SupportLog.markThanked("b")
        assertTrue(SupportLog.entries.value.first().thanked)
        assertFalse(SupportLog.entries.value.last().thanked)
        SupportLog.thank("b")
        assertEquals("b", SupportLog.thankRequests.tryReceive().getOrNull())
    }

    @Test fun `the recap's summary adds up and reads back`() {
        val entries = listOf(
            TwitchAlert.Sub("1", "A", "1000", prime = false, months = null),
            TwitchAlert.Sub("2", "B", "1000", prime = true, months = null),
            TwitchAlert.GiftSubs("3", "C", 5, "1000"),
            TwitchAlert.Cheer("4", "D", 700),
            TwitchAlert.PowerUp("5", "E", 500, "a giant emote"),
            TwitchAlert.Raid("6", "F", 30),
            TwitchAlert.Follow("7", "G"),
            TwitchAlert.Reward("8", "H", "Hydrate", 1),
            TwitchAlert.HypeTrain("9", "D", 3, HypePhase.LEVEL, 3000),
        ).map { SupportWords.entry(it, false, 0) }.reversed()
        val s = SupportSummary.of(entries)
        assertEquals(2, s.subs); assertEquals(5, s.giftSubs); assertEquals(1200L, s.bits); assertEquals(1, s.raids)
        assertEquals(1, s.follows); assertEquals(1, s.rewards); assertEquals(3, s.hypeLevel)
        assertEquals("2 subs · 5 gift subs · 1,200 bits · 1 raid · hype train level 3 · 1 follow · 1 reward", s.headline())
        // Who to thank: not follows, rewards or the hype train.
        assertEquals(listOf("F · raided with 30 viewers", "E · used a giant emote (500 bits)", "D · cheered 700 bits", "C · gifted 5 subs", "B · subscribed with Prime", "A · subscribed"), s.thanks)
        assertEquals(s, SupportSummary.decode(s.encode()))
        assertNull(SupportSummary.decode(SupportSummary().encode()))
        assertNull(SupportSummary.decode("garbage"))
        assertNull(SupportSummary.decode(null))
    }

    @Test fun `big moments`() {
        val o = AlertOptions()
        fun big(a: TwitchAlert) = AlertFilter.isBig(a, o.of(AlertKind.of(a)))
        assertTrue(big(TwitchAlert.GiftSubs("1", "a", 5, "1000")))
        assertFalse(big(TwitchAlert.GiftSubs("1", "a", 4, "1000")))
        assertTrue(big(TwitchAlert.Cheer("1", "a", 500)))
        assertFalse(big(TwitchAlert.Cheer("1", "a", 499)))
        assertTrue(big(TwitchAlert.Tip("1", "a", "$10.00")))
        assertFalse(big(TwitchAlert.Tip("1", "a", "$9.99")))
        assertTrue(big(TwitchAlert.Raid("1", "a", 20)))
        assertFalse(big(TwitchAlert.Follow("1", "a")))
        assertTrue(big(TwitchAlert.HypeTrain("1", "a", 1, HypePhase.BEGIN, 100)))
        assertFalse(big(TwitchAlert.HypeTrain("1", "a", 4, HypePhase.END, 100)))
        // Turned off with a blank value.
        assertFalse(AlertFilter.isBig(TwitchAlert.Cheer("1", "a", 99_999), AlertKindOptions(bigFrom = 0)))
    }

    @Test fun `an ended hype train and rewards are listed but not drawn by default`() {
        val o = AlertOptions()
        assertEquals(AlertVerdict.SHOW, AlertFilter.verdict(TwitchAlert.HypeTrain("1", "a", 2, HypePhase.LEVEL, 1), o.of(AlertKind.HYPE_TRAIN)))
        assertEquals(AlertVerdict.BELOW_MINIMUM, AlertFilter.verdict(TwitchAlert.HypeTrain("1", "a", 2, HypePhase.END, 1), o.of(AlertKind.HYPE_TRAIN)))
        assertEquals(AlertVerdict.TURNED_OFF, AlertFilter.verdict(TwitchAlert.Reward("1", "a", "Hydrate", 1), o.of(AlertKind.REWARD)))
    }

    @Test fun `an ad break counts down`() {
        val a = AdBreakNow(endsAtMs = 90_000, durationSeconds = 90, automatic = false)
        assertEquals("Ad break · 1:30 · viewers are away", adBreakNotice(a, 0))
        assertEquals("Ad break · 0:01 · viewers are away", adBreakNotice(a, 89_500))
        assertNull(adBreakNotice(a, 90_000))
        assertNull(adBreakNotice(null, 0))
    }

    @Test fun `a raider can be shouted out, with their channel's link`() {
        val e = SupportWords.entry(TwitchAlert.Raid("r", "BigStreamer", 30, userId = "9", login = "bigstreamer"), false, 0)
        assertTrue(e.canShoutOut)
        assertEquals("Go check out BigStreamer at twitch.tv/bigstreamer and give them a follow!", ShoutoutText.of(e, ShoutoutText.DEFAULT))
        assertNull(ShoutoutText.of(e, " "))
        // Without the channel (an old notification, a pretend raid) there's nothing to shout out.
        val bare = SupportWords.entry(TwitchAlert.Raid("r", "BigStreamer", 30), false, 0)
        assertFalse(bare.canShoutOut)
        assertNull(ShoutoutText.of(bare, ShoutoutText.DEFAULT))
        SupportLog.add(e)
        SupportLog.markShoutedOut("r", sent = false, note = "x")
        assertFalse(SupportLog.entries.value.first().shoutedOut)
        SupportLog.markShoutedOut("r", sent = true, note = null)
        assertTrue(SupportLog.entries.value.first().shoutedOut)
        assertEquals(
            "Message sent. Twitch's shoutout card only works while you're live (not on a Test stream).",
            shoutoutNote(app.irlsupreme.twitch.ShoutoutRefusal.NOT_LIVE, chatSent = true),
        )
    }
}
