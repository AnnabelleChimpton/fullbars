package app.irlsupreme.dji

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build

/**
 * The phone's own Wi-Fi client link right now (the station), and what its Wi-Fi chip can run beside a hotspot. Only
 * frequencies and capabilities are read: never a network's name, BSSID, MAC or address. ACCESS_NETWORK_STATE only;
 * without location access Android blanks the names anyway, and the frequency is still there.
 */
object StationWifi {
    /** [mhz] and [standard] from the link's WifiInfo; [internet]: Android counts it as an internet network. */
    class Link(val mhz: Int, val standard: Int, val internet: Boolean)

    @Suppress("DEPRECATION") // allNetworks: also Wi-Fi without internet, which still shares the radio with the hotspot
    fun links(ctx: Context): List<Link> = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.allNetworks.mapNotNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@mapNotNull null
            // Android 16 lists the local-only hotspot itself as a Wi-Fi network too: that's ours, not the station.
            if (Build.VERSION.SDK_INT >= 35 && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK)) return@mapNotNull null
            val info = caps.transportInfo as? WifiInfo ?: return@mapNotNull null
            info.frequency.takeIf { it > 0 }?.let { Link(it, info.wifiStandard, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) }
        }.sortedByDescending { it.internet }
    }.getOrDefault(emptyList())

    /** The station's frequency (the internet one first), or null without station Wi-Fi. */
    fun primaryMhz(ctx: Context): Int? = links(ctx).firstOrNull()?.mhz

    /** "station 5500 MHz (5 GHz ch 100, DFS), Wi-Fi 6" or "no station Wi-Fi". */
    fun describe(ctx: Context): String = WifiChannels.describeStations(links(ctx).map { it.mhz to it.standard })

    /**
     * Whether the chip can be a Wi-Fi client and a hotspot at once, and a client and a two-band (bridged) hotspot:
     * "Wi-Fi and hotspot together: yes, with a two-band hotspot: no". Android's own answer to what starting a hotspot
     * would cost (reportCreateInterfaceImpact) needs a permission only system apps get, so it isn't asked.
     */
    fun concurrency(ctx: Context): String {
        val wm = ctx.applicationContext.getSystemService(WifiManager::class.java)
        fun yn(f: () -> Boolean) = runCatching { if (f()) "yes" else "no" }.getOrDefault("unknown")
        return "Wi-Fi and hotspot together: ${yn { wm.isStaApConcurrencySupported }}, " +
            "with a two-band hotspot: ${yn { wm.isStaBridgedApConcurrencySupported }}"
    }
}
