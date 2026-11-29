package app.irlsupreme.dji

import app.irlsupreme.dji.WifiChannels.Band
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiChannelsTest {
    @Test fun `frequencies read as their band and channel`() {
        assertEquals(Band.GHZ_2_4, WifiChannels.band(2437))
        assertEquals(6, WifiChannels.channel(2437))
        assertEquals(14, WifiChannels.channel(2484))
        assertEquals(36, WifiChannels.channel(5180))
        assertEquals(100, WifiChannels.channel(5500))
        assertEquals(165, WifiChannels.channel(5825))
        assertEquals(Band.GHZ_6, WifiChannels.band(5955))
        assertEquals(1, WifiChannels.channel(5955))
        assertEquals(2, WifiChannels.channel(5935))
        assertNull(WifiChannels.band(60_480))
        assertNull(WifiChannels.channel(0))
    }

    @Test fun `the hotspot joins the station on a non-DFS 5 GHz channel`() {
        assertEquals(36, WifiChannels.pinFor(5180))
        assertEquals(48, WifiChannels.pinFor(5240))
        assertEquals(149, WifiChannels.pinFor(5745))
        assertEquals(165, WifiChannels.pinFor(5825))
    }

    @Test fun `on DFS, 6 GHz, 2_4 GHz or no Wi-Fi, Android picks the 5 GHz channel`() {
        // The stream of 2026-11-28: the station on 5500 MHz, channel 100, a radar channel.
        assertNull(WifiChannels.pinFor(5500))
        assertNull(WifiChannels.pinFor(5260)) // ch 52, the first DFS one
        assertNull(WifiChannels.pinFor(5720)) // ch 144, the last DFS one
        assertNull(WifiChannels.pinFor(5865)) // ch 173: past what the Pocket 3 does
        assertNull(WifiChannels.pinFor(5955)) // 6 GHz
        assertNull(WifiChannels.pinFor(2437)) // never 2.4 GHz for the Pocket
        assertNull(WifiChannels.pinFor(null))
        assertTrue(WifiChannels.isDfs(100))
        assertFalse(WifiChannels.isDfs(48))
        assertFalse(WifiChannels.isDfs(149))
    }

    @Test fun `the log says frequency, band, channel and DFS, and never more`() {
        assertEquals("5500 MHz (5 GHz ch 100, DFS)", WifiChannels.describe(5500))
        assertEquals("5180 MHz (5 GHz ch 36)", WifiChannels.describe(5180))
        assertEquals("2437 MHz (2.4 GHz ch 6)", WifiChannels.describe(2437))
        assertEquals("no station Wi-Fi", WifiChannels.describeStations(emptyList()))
        assertEquals("station 5500 MHz (5 GHz ch 100, DFS), Wi-Fi 6", WifiChannels.describeStations(listOf(5500 to 6)))
        assertEquals(
            "station 5180 MHz (5 GHz ch 36) and 2412 MHz (2.4 GHz ch 1), Wi-Fi 4",
            WifiChannels.describeStations(listOf(5180 to 0, 2412 to 4)),
        )
    }

    @Test fun `the hotspot's requested channels read from SoftApConfiguration's bands`() {
        assertEquals("5 GHz ch 36", WifiChannels.describeRequest(WifiChannels.softApBands(listOf(2 to 36))))
        assertEquals("5 GHz, Android picks the channel", WifiChannels.describeRequest(WifiChannels.softApBands(listOf(2 to 0))))
        assertEquals(
            "2.4 GHz, Android picks the channel or 5 GHz, Android picks the channel",
            WifiChannels.describeRequest(WifiChannels.softApBands(listOf(3 to 0))),
        )
        assertEquals("Android's choice", WifiChannels.describeRequest(emptyMap()))
    }
}
