package app.irlsupreme.dji

/**
 * Wi-Fi frequencies as channels and bands, and which channel the camera hotspot asks for. Pure, for tests.
 *
 * Why pin: a phone that is a Wi-Fi client (the station) and a hotspot at once on one radio has to share its time
 * between the two channels when they differ, and the station link can stall while the radio is away. Asking for the
 * hotspot on the station's own channel avoids that, but only where the hotspot may go: never a radar (DFS) channel,
 * which hotspots avoid and the Pocket 3 can't use (it does 5.15–5.25 and 5.725–5.85 GHz), never 6 GHz, and never
 * 2.4 GHz, too slow for the Pocket's video.
 */
object WifiChannels {
    enum class Band(val title: String) { GHZ_2_4("2.4 GHz"), GHZ_5("5 GHz"), GHZ_6("6 GHz") }

    fun band(mhz: Int): Band? = when (mhz) {
        in 2401..2495 -> Band.GHZ_2_4
        in 4900..5900 -> Band.GHZ_5
        in 5925..7125 -> Band.GHZ_6
        else -> null
    }

    /** The channel number for [mhz] in its band, or null for a frequency outside the Wi-Fi bands. */
    fun channel(mhz: Int): Int? = when (band(mhz)) {
        Band.GHZ_2_4 -> if (mhz == 2484) 14 else (mhz - 2407) / 5
        Band.GHZ_5 -> (mhz - 5000) / 5
        Band.GHZ_6 -> if (mhz == 5935) 2 else (mhz - 5950) / 5
        null -> null
    }

    /** 5 GHz channels 52–144: radar (DFS) channels, where Android won't put a hotspot. */
    fun isDfs(fiveGhzChannel: Int): Boolean = fiveGhzChannel in 52..144

    /** The 5 GHz channels the hotspot may share with the station: 36–48 and 149–165, both bands the Pocket 3 does. */
    fun isPinnable(fiveGhzChannel: Int): Boolean = fiveGhzChannel in 36..48 || fiveGhzChannel in 149..165

    /**
     * The 5 GHz channel to ask for the hotspot on: the station's own, when it's at [stationMhz] on a channel the hotspot
     * may share ([isPinnable]). Null (no station Wi-Fi, 2.4 GHz, a DFS channel or 6 GHz): ask for 5 GHz and let Android
     * pick the channel, as before.
     */
    fun pinFor(stationMhz: Int?): Int? {
        if (stationMhz == null || band(stationMhz) != Band.GHZ_5) return null
        return channel(stationMhz)?.takeIf(::isPinnable)
    }

    /** "5500 MHz (5 GHz ch 100, DFS)", "2437 MHz (2.4 GHz ch 6)": for the session log. */
    fun describe(mhz: Int): String {
        val b = band(mhz) ?: return "$mhz MHz"
        val ch = channel(mhz)
        val dfs = if (b == Band.GHZ_5 && ch != null && isDfs(ch)) ", DFS" else ""
        return "$mhz MHz (${b.title} ch $ch$dfs)"
    }

    /** WifiInfo.getWifiStandard as people say it: "Wi-Fi 6"; null when unknown. */
    fun standard(wifiStandard: Int): String? = when (wifiStandard) {
        1 -> "legacy Wi-Fi"
        4 -> "Wi-Fi 4"
        5 -> "Wi-Fi 5"
        6 -> "Wi-Fi 6"
        7 -> "WiGig"
        8 -> "Wi-Fi 7"
        else -> null
    }

    /**
     * The phone's own Wi-Fi client links (frequency in MHz and WifiInfo's standard) for the session log, primary
     * first: "station 5500 MHz (5 GHz ch 100, DFS), Wi-Fi 6", or "no station Wi-Fi". Never a network's name or address.
     */
    fun describeStations(links: List<Pair<Int, Int>>): String =
        if (links.isEmpty()) "no station Wi-Fi"
        else "station " + links.joinToString(" and ") { (mhz, std) -> describe(mhz) + (standard(std)?.let { ", $it" } ?: "") }

    /**
     * SoftApConfiguration.getChannels' (band bits to channel) pairs as band to channel: BAND_2GHZ is 1, BAND_5GHZ 2,
     * BAND_6GHZ 4; a key with several bits is each of those bands (60 GHz is left out).
     */
    fun softApBands(pairs: List<Pair<Int, Int>>): Map<Band, Int> = buildMap {
        for ((bits, ch) in pairs) {
            if (bits and 1 != 0) put(Band.GHZ_2_4, ch)
            if (bits and 2 != 0) put(Band.GHZ_5, ch)
            if (bits and 4 != 0) put(Band.GHZ_6, ch)
        }
    }

    /**
     * SoftApConfiguration's requested channels, as band to channel (0: Android picks), for the session log:
     * "5 GHz ch 40", "5 GHz, Android picks the channel", or "Android's choice" when nothing was asked.
     */
    fun describeRequest(channels: Map<Band, Int>): String =
        if (channels.isEmpty()) "Android's choice"
        else channels.entries.sortedBy { it.key.ordinal }.joinToString(" or ") { (b, ch) ->
            if (ch == 0) "${b.title}, Android picks the channel" else "${b.title} ch $ch"
        }
}
