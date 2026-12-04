package app.irlsupreme.service

import app.irlsupreme.engine.video.AlertTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertOptionsCodecTest {
    private fun decode(m: Map<String, Any?>) = AlertOptionsCodec.decode(MapReader(m))

    @Test fun `with nothing stored everything is as it always was`() {
        val o = decode(emptyMap())
        assertEquals(AlertPlace.AUTO, o.place)
        assertEquals(AlertSize.NORMAL, o.size)
        for (k in AlertKind.entries) {
            assertEquals(AlertKindOptions.defaults(k), o.of(k))
            assertFalse(o.of(k).isCustom(k))
            assertEquals(AlertKindOptions.defaults(k), AlertOptions().of(k))
        }
        assertEquals(AlertKindOptions(), o.of(AlertKind.FOLLOW))
        // Bigger moments buzz harder: 5 gift subs, 500 bits, 20 raiders, 10.00 in tips; rewards don't show on stream.
        assertEquals(5L, o.of(AlertKind.GIFT).bigFrom)
        assertEquals(500L, o.of(AlertKind.BITS).bigFrom)
        assertEquals(20L, o.of(AlertKind.RAID).bigFrom)
        assertEquals(1_000L, o.of(AlertKind.TIP).bigFrom)
        assertFalse(o.of(AlertKind.REWARD).on)
    }

    @Test fun `Bits are said with their message from 100 bits unless the streamer changes it`() {
        val bits = decode(emptyMap()).of(AlertKind.BITS)
        assertEquals(AlertSay.MESSAGE, bits.say)
        assertEquals(100L, bits.sayFrom)
        // Every other kind stays quiet by default.
        for (k in AlertKind.entries - AlertKind.BITS) assertEquals(AlertSay.OFF, decode(emptyMap()).of(k).say)
        // The general defaults are a change for Bits, and are stored as one.
        assertTrue(AlertKindOptions().isCustom(AlertKind.BITS))
        assertFalse(AlertKindOptions().isCustom(AlertKind.FOLLOW))
        val off = AlertKindOptions.defaults(AlertKind.BITS).copy(say = AlertSay.OFF)
        assertEquals(mapOf<String, Any?>("alert_bits_say" to "OFF"), AlertOptionsCodec.encodeKind(AlertKind.BITS, off).filterValues { it != null })
        assertEquals(off, AlertOptionsCodec.normalize(AlertKind.BITS, off))
        val everyCheer = AlertKindOptions.defaults(AlertKind.BITS).copy(sayFrom = 0)
        assertEquals(mapOf<String, Any?>("alert_bits_say_from" to 0L), AlertOptionsCodec.encodeKind(AlertKind.BITS, everyCheer).filterValues { it != null })
        assertEquals(everyCheer, AlertOptionsCodec.normalize(AlertKind.BITS, everyCheer))
        assertTrue(everyCheer.isCustom(AlertKind.BITS))
    }

    @Test fun `an install from before keeps its words and gets the defaults for the rest`() {
        val o = decode(mapOf("alert_raid_label" to "Incoming", "alert_raid_message" to "{name} is here", "alerts_on" to true))
        assertEquals(AlertKindOptions.defaults(AlertKind.RAID), o.of(AlertKind.RAID))
        assertEquals(AlertKindOptions.defaults(AlertKind.BITS), o.of(AlertKind.BITS))
    }

    @Test fun `buzz-harder values and a reward turned on are stored and read back`() {
        val gift = AlertKindOptions.defaults(AlertKind.GIFT).copy(bigFrom = 20)
        assertEquals(mapOf<String, Any?>("alert_gift_big_from" to 20L), AlertOptionsCodec.encodeKind(AlertKind.GIFT, gift).filterValues { it != null })
        assertEquals(gift, AlertOptionsCodec.normalize(AlertKind.GIFT, gift))
        val reward = AlertKindOptions.defaults(AlertKind.REWARD).copy(on = true)
        assertEquals(mapOf<String, Any?>("alert_reward_on" to true), AlertOptionsCodec.encodeKind(AlertKind.REWARD, reward).filterValues { it != null })
        assertEquals(reward, AlertOptionsCodec.normalize(AlertKind.REWARD, reward))
        // No amount, no buzz-harder value.
        assertEquals(0L, AlertOptionsCodec.normalize(AlertKind.FOLLOW, AlertKindOptions(bigFrom = 9)).bigFrom)
    }

    @Test fun `what's stored reads back`() {
        val raid = AlertKindOptions(
            on = false, minimum = 25, length = AlertLength.LONG,
            paint = AlertPaint(plate = 0xFF1F3A5F.toInt(), text = 0xFFFFC2DA.toInt(), accent = AlertAccent.STRIPE, accentColor = 0xFFFF5FA2.toInt()),
        )
        val sub = AlertKindOptions(skipPrime = true, resubMonths = 6, length = AlertLength.SHORT)
        val stored = AlertOptionsCodec.encodeKind(AlertKind.RAID, raid) + AlertOptionsCodec.encodeKind(AlertKind.SUB, sub) +
            AlertOptionsCodec.encodeGlobal(AlertPlace.TOP_CENTER, AlertSize.LARGE)
        val o = decode(stored.filterValues { it != null })
        assertEquals(raid, o.of(AlertKind.RAID))
        assertEquals(sub, o.of(AlertKind.SUB))
        assertEquals(AlertPlace.TOP_CENTER, o.place)
        assertEquals(AlertSize.LARGE, o.size)
        assertEquals(AlertKindOptions(), o.of(AlertKind.FOLLOW))
    }

    @Test fun `defaults take no space`() {
        for (k in AlertKind.entries) assertTrue(AlertOptionsCodec.encodeKind(k, AlertKindOptions.defaults(k)).values.all { it == null })
        assertTrue(AlertOptionsCodec.encodeGlobal(AlertPlace.AUTO, AlertSize.NORMAL).values.all { it == null })
    }

    @Test fun `numbers are held to their bounds`() {
        val o = decode(
            mapOf(
                "alert_bits_min" to -5L, "alert_raid_min" to 9_999_999_999L, "alert_tip_min" to 9_999_999_999L,
                "alert_sub_resub_months" to 1, "alert_gift_min" to 3L,
            ),
        )
        assertEquals(0L, o.of(AlertKind.BITS).minimum)
        assertEquals(AlertOptionsCodec.MAX_COUNT, o.of(AlertKind.RAID).minimum)
        assertEquals(AlertOptionsCodec.MAX_TIP, o.of(AlertKind.TIP).minimum)
        assertEquals(2, o.of(AlertKind.SUB).resubMonths)
        assertEquals(3L, o.of(AlertKind.GIFT).minimum)
        assertEquals(AlertOptionsCodec.MAX_MONTHS, AlertOptionsCodec.boundMonths(10_000))
        assertEquals(0, AlertOptionsCodec.boundMonths(-1))
    }

    @Test fun `odd stored values read as the default`() {
        val o = decode(
            mapOf(
                "alert_place" to "SOMEWHERE", "alert_size" to "HUGE", "alert_follow_length" to "FOREVER",
                "alert_follow_accent" to "GLITTER", "alert_follow_on" to "yes",
            ),
        )
        assertEquals(AlertOptions(kinds = o.kinds), o)
        assertEquals(AlertKindOptions(), o.of(AlertKind.FOLLOW))
    }

    @Test fun `options that don't apply to a kind are dropped`() {
        val follow = AlertOptionsCodec.normalize(AlertKind.FOLLOW, AlertKindOptions(minimum = 50, skipPrime = true, resubMonths = 4))
        assertEquals(AlertKindOptions(), follow)
        val bitsDefault = AlertKindOptions.defaults(AlertKind.BITS)
        val bits = AlertOptionsCodec.normalize(AlertKind.BITS, bitsDefault.copy(minimum = 50, skipPrime = true))
        assertEquals(bitsDefault.copy(minimum = 50), bits)
        val colour = AlertOptionsCodec.normalize(AlertKind.TIP, AlertKindOptions(paint = AlertPaint(plate = 0x00ABCDEF)))
        assertEquals(0xFFABCDEF.toInt(), colour.paint.plate)
    }

    @Test fun `length scales the dwell, Normal being today's and Short and Long about 0_6 and 1_6 times`() {
        assertEquals(4_000L, AlertTiming.dwellMs(AlertTier.QUIET, AlertLength.NORMAL))
        assertEquals(6_000L, AlertTiming.dwellMs(AlertTier.MEDIUM, AlertLength.NORMAL))
        assertEquals(7_200L, AlertTiming.dwellMs(AlertTier.LOUD, AlertLength.NORMAL))
        assertEquals(2_400L, AlertTiming.dwellMs(AlertTier.QUIET, AlertLength.SHORT))
        assertEquals(4_320L, AlertTiming.dwellMs(AlertTier.LOUD, AlertLength.SHORT))
        assertEquals(9_600L, AlertTiming.dwellMs(AlertTier.MEDIUM, AlertLength.LONG))
        assertEquals(11_520L, AlertTiming.dwellMs(AlertTier.LOUD, AlertLength.LONG))
        val card = AlertText.card(SampleAlert.RAID.alert(1), AlertLook(), AlertKindOptions(length = AlertLength.LONG))
        assertEquals(11_520L, card.dwellMs)
    }
}
