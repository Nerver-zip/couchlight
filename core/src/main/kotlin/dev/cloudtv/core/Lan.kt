package dev.cloudtv.core

import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket

/** Pins outgoing sockets to one network where the platform can route them through a VPN instead. */
interface SocketBinder {
    fun bind(socket: Socket)
    fun bind(socket: DatagramSocket)

    object None : SocketBinder {
        override fun bind(socket: Socket) = Unit
        override fun bind(socket: DatagramSocket) = Unit
    }
}

/** The one local network a server instance is allowed to use. IPv4 only, as SSDP renderers expect. */
class Lan(
    val address: Inet4Address,
    val prefixLength: Int,
    val networkInterface: NetworkInterface,
    val binder: SocketBinder = SocketBinder.None,
) {
    init {
        require(prefixLength in 1..32) { "bad prefix" }
    }

    private val mask: Int = if (prefixLength == 32) -1 else (-1 shl (32 - prefixLength))

    fun contains(other: InetAddress): Boolean =
        other is Inet4Address && (toInt(other) and mask) == (toInt(address) and mask)

    private fun toInt(ip: Inet4Address): Int = ip.address.fold(0) { acc, byte -> (acc shl 8) or (byte.toInt() and 0xFF) }
}
