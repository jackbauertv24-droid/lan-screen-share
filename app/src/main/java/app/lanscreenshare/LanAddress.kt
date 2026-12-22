package app.lanscreenshare

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException

/** Finds the IPv4 address other devices on the Wi-Fi network or phone hotspot can reach. */
object LanAddress {

    fun find(context: Context): Inet4Address? = fromNetworks(context) ?: fromInterfaces()

    private fun fromNetworks(context: Context): Inet4Address? {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        // Not just activeNetwork: with a VPN on, that is the VPN, whose address no PC can reach.
        @Suppress("DEPRECATION")
        return manager.allNetworks.firstNotNullOfOrNull { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            val isLan = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (!isLan || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                return@firstNotNullOfOrNull null
            }
            manager.getLinkProperties(network)?.linkAddresses
                ?.map { it.address }?.filterIsInstance<Inet4Address>()?.firstOrNull(::usable)
        }
    }

    /** A phone acting as hotspot has no [android.net.Network] for it, only an interface. */
    private fun fromInterfaces(): Inet4Address? = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && HOTSPOT_PREFIXES.any(it.name.lowercase()::startsWith) }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull(::usable)
    } catch (_: SocketException) {
        null
    }

    private fun usable(address: Inet4Address) = !address.isLoopbackAddress && !address.isLinkLocalAddress

    private val HOTSPOT_PREFIXES = listOf("wlan", "swlan", "ap", "softap")
}
