package dev.cloudtv.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** The same function as the Android fixture provider and the host scripts. */
fun byteAt(position: Long): Byte = ((position * -7046029254386353131L) ushr 56).toByte()

fun expectedBytes(first: Long, count: Int) = ByteArray(count) { byteAt(first + it) }

/** A document of any size that needs no storage and counts what is read from it. */
class VirtualReader(
    override val length: Long,
    override val version: String = "v1",
    private val maxRead: Int = Int.MAX_VALUE,
    private val beforeRead: (position: Long) -> Unit = {},
) : OffsetReader {
    val bytesRead = AtomicLong()
    val openStreams = AtomicInteger()
    val streamsOpened = AtomicInteger()
    @Volatile var closed = false
    @Volatile var notCurrent: IOException? = null

    override fun ensureCurrent() {
        notCurrent?.let { throw it }
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        if (closed) throw IOException("closed")
        beforeRead(position)
        if (position >= length) return -1
        val n = minOf(count.toLong(), length - position, maxRead.toLong()).toInt()
        for (i in 0 until n) buffer[offset + i] = byteAt(position + i)
        bytesRead.addAndGet(n.toLong())
        return n
    }

    override fun openStream(position: Long, count: Long): RangeStream {
        val inner = super.openStream(position, count)
        openStreams.incrementAndGet()
        streamsOpened.incrementAndGet()
        return object : RangeStream by inner {
            private var open = true
            override fun close() {
                if (open) openStreams.decrementAndGet()
                open = false
                inner.close()
            }
        }
    }

    override fun close() {
        closed = true
    }
}

class FakeSource(
    private val tree: Map<String?, Listing> = emptyMap(),
    private val opener: (String) -> OffsetReader = { throw IOException("missing") },
) : MediaSource {
    val opens = AtomicInteger()
    val lists = AtomicInteger()
    override val capabilities = SourceCapabilities(folderListing = true, randomAccess = true, persistentAccess = true)
    override fun list(containerId: String?): Listing {
        lists.incrementAndGet()
        return tree[containerId] ?: throw IOException("missing")
    }
    override fun entry(id: String): MediaEntry = tree.values.flatMap { it.entries }.first { it.id == id }
    override fun open(id: String): OffsetReader {
        opens.incrementAndGet()
        return opener(id)
    }
}

val loopback: Lan by lazy {
    val address = InetAddress.getByName("127.0.0.1") as Inet4Address
    Lan(address, 8, NetworkInterface.getByInetAddress(address))
}

class RawResponse(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
    val text get() = body.decodeToString()
}

/** A client that shows exactly what is on the wire. */
class RawClient(port: Int, private val host: String = "127.0.0.1:$port") : AutoCloseable {
    val socket = Socket("127.0.0.1", port).apply { soTimeout = 10_000 }
    private val input: InputStream = socket.getInputStream().buffered()

    fun send(method: String, path: String, headers: Map<String, String> = emptyMap(), body: ByteArray = ByteArray(0)) {
        val head = buildString {
            append("$method $path HTTP/1.1\r\nHost: $host\r\n")
            headers.forEach { (name, value) -> append("$name: $value\r\n") }
            if (body.isNotEmpty()) append("Content-Length: ${body.size}\r\n")
            append("\r\n")
        }
        socket.getOutputStream().apply {
            write(head.toByteArray() + body)
            flush()
        }
    }

    fun sendRaw(text: String) = socket.getOutputStream().run { write(text.toByteArray()); flush() }

    fun readHead(): RawResponse {
        val head = ByteArrayOutputStream()
        while (!head.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) throw IOException("closed after ${head.size()} bytes")
            head.write(b)
        }
        val lines = head.toString("ISO-8859-1").trimEnd().split("\r\n")
        return RawResponse(
            lines[0].split(' ')[1].toInt(),
            lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() },
            ByteArray(0),
        )
    }

    fun readBody(count: Int): ByteArray = input.readNBytes(count)

    fun read(): Int = input.read()

    fun exchange(method: String, path: String, headers: Map<String, String> = emptyMap(), body: ByteArray = ByteArray(0)): RawResponse {
        send(method, path, headers, body)
        val head = readHead()
        val length = if (method == "HEAD") 0 else head.headers.getValue("content-length").toInt()
        return RawResponse(head.status, head.headers, readBody(length))
    }

    override fun close() = socket.close()
}

fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < end) {
        if (condition()) return true
        Thread.sleep(20)
    }
    return condition()
}
