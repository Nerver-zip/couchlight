package dev.cloudtv.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import dev.cloudtv.core.Lan
import dev.cloudtv.core.SocketBinder
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket

/**
 * Finds the Wi-Fi or Ethernet network itself, even while a VPN or cellular is the default route.
 * Reports once when that network goes away or its address changes.
 */
class WifiLan(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null

    @Suppress("DEPRECATION") // The callback API cannot answer synchronously.
    fun current(): Pair<Network, Lan>? = connectivity.allNetworks.firstNotNullOfOrNull { network ->
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
        val isLocal = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (!isLocal || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@firstNotNullOfOrNull null
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@firstNotNullOfOrNull null
        val link = connectivity.getLinkProperties(network) ?: return@firstNotNullOfOrNull null
        val address = ipv4(link) ?: return@firstNotNullOfOrNull null
        val networkInterface = NetworkInterface.getByName(link.interfaceName) ?: return@firstNotNullOfOrNull null
        network to Lan(address.first, address.second, networkInterface, NetworkBinder(network))
    }

    fun isMetered(network: Network): Boolean =
        connectivity.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true

    fun watch(network: Network, lan: Lan, onLost: () -> Unit) {
        val watcher = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(lost: Network) {
                if (lost == network) onLost()
            }

            override fun onLinkPropertiesChanged(changed: Network, link: LinkProperties) {
                if (changed == network && ipv4(link)?.first != lan.address) onLost()
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivity.registerNetworkCallback(request, watcher, Handler(Looper.getMainLooper()))
        callback = watcher
    }

    fun unwatch() {
        callback?.let(connectivity::unregisterNetworkCallback)
        callback = null
    }

    private fun ipv4(link: LinkProperties): Pair<Inet4Address, Int>? = link.linkAddresses
        .firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress && it.prefixLength in 1..31 }
        ?.let { it.address as Inet4Address to it.prefixLength }

    private class NetworkBinder(private val network: Network) : SocketBinder {
        override fun bind(socket: Socket) = network.bindSocket(socket)
        override fun bind(socket: DatagramSocket) = network.bindSocket(socket)
    }
}
