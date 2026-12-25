package dev.cloudtv.core

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/** Builds and answers SSDP messages. Kept free of sockets so that it can be tested exactly. */
class SsdpMessages(private val uuid: String, private val location: String, private val server: String) {
    private val targets = listOf(ROOT_DEVICE, "uuid:$uuid", Upnp.DEVICE, Upnp.CONTENT_DIRECTORY, Upnp.CONNECTION_MANAGER)

    private fun usn(target: String) = if (target == "uuid:$uuid") target else "uuid:$uuid::$target"

    fun alive(): List<String> = targets.map { target ->
        "NOTIFY * HTTP/1.1\r\nHOST: $HOST\r\nCACHE-CONTROL: max-age=$MAX_AGE_SECONDS\r\nLOCATION: $location\r\n" +
            "NT: $target\r\nNTS: ssdp:alive\r\nSERVER: $server\r\nUSN: ${usn(target)}\r\n\r\n"
    }

    fun byebye(): List<String> = targets.map { target ->
        "NOTIFY * HTTP/1.1\r\nHOST: $HOST\r\nNT: $target\r\nNTS: ssdp:byebye\r\nUSN: ${usn(target)}\r\n\r\n"
    }

    class Answer(val messages: List<String>, val maxDelaySeconds: Int)

    /** Returns null for anything that is not a valid search for something this device offers. */
    fun answer(datagram: String): Answer? {
        val lines = datagram.split("\r\n", "\n")
        if (!lines.first().trim().equals("M-SEARCH * HTTP/1.1", ignoreCase = true)) return null
        val headers = lines.drop(1).filter { ':' in it }
            .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        if (headers["man"]?.trim('"') != "ssdp:discover") return null
        val wanted = headers["st"] ?: return null
        val matches = if (wanted == "ssdp:all") targets else targets.filter { it == wanted }
        if (matches.isEmpty()) return null
        val delay = headers["mx"]?.toIntOrNull()?.coerceIn(0, 3) ?: 0
        return Answer(
            matches.map { target ->
                "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=$MAX_AGE_SECONDS\r\nEXT:\r\nLOCATION: $location\r\n" +
                    "SERVER: $server\r\nST: $target\r\nUSN: ${usn(target)}\r\nContent-Length: 0\r\n\r\n"
            },
            delay,
        )
    }

    companion object {
        const val ROOT_DEVICE = "upnp:rootdevice"
        const val HOST = "239.255.255.250:1900"
        const val MAX_AGE_SECONDS = 1800
    }
}

/** Announces the device on one interface and answers searches from its own network. */
class SsdpServer(
    private val lan: Lan,
    private val messages: SsdpMessages,
    private val rejoinMs: Long = 30_000,
    private val onSearch: () -> Unit = {},
) {
    private val group = InetSocketAddress(InetAddress.getByName("239.255.255.250"), 1900)
    private val listener = MulticastSocket(null)
    private val sender = DatagramSocket(null)
    private val scheduler = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "ssdp-send").apply { isDaemon = true }
    }
    @Volatile private var started = false
    @Volatile private var stopped = false

    @Throws(IOException::class)
    fun start() {
        try {
            listener.reuseAddress = true
            listener.bind(InetSocketAddress(1900))
            listener.joinGroup(group, lan.networkInterface)
            // Bound to the LAN address, so nothing leaves through another interface.
            lan.binder.bind(sender)
            sender.bind(InetSocketAddress(lan.address, 0))
        } catch (e: IOException) {
            listener.close()
            sender.close()
            scheduler.shutdownNow()
            throw e
        }
        started = true
        thread(name = "ssdp-listen", isDaemon = true) { listen() }
        // Renderers may hold a stale entry from a run that ended without saying goodbye.
        scheduler.execute { messages.byebye().forEach { send(it, group) } }
        listOf(300L, 800L, 2_500L).forEach { scheduler.schedule(::announce, it, TimeUnit.MILLISECONDS) }
        scheduler.scheduleWithFixedDelay(::announce, REFRESH_SECONDS, REFRESH_SECONDS, TimeUnit.SECONDS)
        scheduler.scheduleWithFixedDelay(::renewMembership, rejoinMs, rejoinMs, TimeUnit.MILLISECONDS)
    }

    /** Says goodbye and releases the sockets. */
    fun stop() {
        if (stopped) return
        stopped = true
        scheduler.shutdownNow()
        // Before start the sender is unbound, and the system would choose any interface for it.
        if (started) {
            repeat(2) { messages.byebye().forEach { send(it, group) } }
            try {
                listener.leaveGroup(group, lan.networkInterface)
            } catch (_: IOException) {
                // The network may already be gone.
            }
        }
        listener.close()
        sender.close()
    }

    /**
     * Joins again so that the kernel reports the membership. When Wi-Fi roams to another access
     * point the phone stays a member without saying so, and a router that filters multicast then
     * sends it no more searches. Measured on a real router: 0 answers before, all of them after.
     */
    private fun renewMembership() {
        try {
            listener.leaveGroup(group, lan.networkInterface)
        } catch (_: IOException) {
            // Not a member any more. Joining is still worth a try.
        }
        try {
            listener.joinGroup(group, lan.networkInterface)
        } catch (_: IOException) {
            // The network is briefly gone. The next round tries again.
        }
    }

    private fun announce() = messages.alive().forEach { send(it, group) }

    private fun listen() {
        val buffer = ByteArray(2048)
        while (!stopped) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                listener.receive(packet)
            } catch (_: IOException) {
                if (stopped) return
                Thread.sleep(200)
                continue
            }
            val from = packet.socketAddress as? InetSocketAddress ?: continue
            if (!lan.contains(from.address)) continue
            val answer = messages.answer(String(packet.data, 0, packet.length, Charsets.UTF_8)) ?: continue
            onSearch()
            val delay = if (answer.maxDelaySeconds == 0) 0 else Random.nextLong(answer.maxDelaySeconds * 1000L / 2)
            try {
                scheduler.schedule({ answer.messages.forEach { send(it, from) } }, delay, TimeUnit.MILLISECONDS)
            } catch (_: RejectedExecutionException) {
                return
            }
        }
    }

    private fun send(message: String, to: InetSocketAddress) {
        val bytes = message.toByteArray()
        try {
            sender.send(DatagramPacket(bytes, bytes.size, to))
        } catch (_: IOException) {
            // Lost datagrams are normal. Announcements repeat and clients search again.
        }
    }

    private companion object {
        const val REFRESH_SECONDS = 300L
    }
}
