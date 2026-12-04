package app.irlsupreme.service

import app.irlsupreme.twitch.RaidRefusal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RaidRulesTest {
    private val sam = RaidTarget("7", "sam", "Sam")

    @Test fun `the stream ends by itself only when the streamer wants it`() {
        assertEquals(10_000L + 5, RaidRules.endAt(5, autoEnd = true))
        assertNull(RaidRules.endAt(5, autoEnd = false))
    }

    @Test fun `a raid Twitch never confirms is overdue 15 s after its countdown`() {
        val p = RaidPhase.Pending(sam, 0, 90_000, confirmable = false)
        assertFalse(RaidRules.overdue(p, 105_000))
        assertTrue(RaidRules.overdue(p, 105_001))
        assertEquals(90, RaidRules.secondsLeft(90_000, 0))
        assertEquals(1, RaidRules.secondsLeft(90_000, 89_001))
        assertEquals(0, RaidRules.secondsLeft(90_000, 95_000))
        assertEquals("1:05", RaidRules.clock(65))
    }

    @Test fun `refusals in plain words`() {
        assertEquals("Sam doesn't take raids from you right now, or the raid is too big.", RaidRules.refusalWords(RaidRefusal.REFUSED, "Sam"))
        assertEquals("Twitch can't find that channel.", RaidRules.refusalWords(RaidRefusal.NOT_FOUND, null))
        for (r in RaidRefusal.entries) assertTrue(RaidRules.refusalWords(r, "Sam").endsWith("."))
    }

    @Test fun `the raid message names the channel, or is nothing`() {
        assertEquals("We're raiding Sam! Thanks for hanging out.", RaidRules.chatMessage(RaidSettings.DEFAULT_MESSAGE, sam))
        assertNull(RaidRules.chatMessage("", sam))
        assertNull(RaidRules.chatMessage("   ", sam))
    }

    @Test fun `raid friends are newest first, once each, kept to 50`() {
        var list = emptyList<RaidTarget>()
        repeat(60) { list = RaidFriends.add(list, RaidTarget("$it", "c$it", "C$it")) }
        list = RaidFriends.add(list, RaidTarget("30", "c30", "C30"))
        assertEquals(RaidFriends.MAX, list.size)
        assertEquals("30", list.first().id)
        assertEquals(1, list.count { it.id == "30" })
        assertEquals(list, RaidFriends.decode(RaidFriends.encode(list)))
        assertEquals(listOf(RaidTarget("1", "a", "a")), RaidFriends.decode("1|a|\nbad line\n|x|y"))
    }

    @Test fun `the mod remote's raid line`() {
        assertEquals("", raidLineForRemote(RaidPhase.Idle, 0))
        assertEquals("Raiding Sam in 1:30", raidLineForRemote(RaidPhase.Pending(sam, 0, 90_000, true), 0))
        assertEquals("Raided Sam with 34 viewers", raidLineForRemote(RaidPhase.Sent(sam, 34, null), 0))
    }
}
