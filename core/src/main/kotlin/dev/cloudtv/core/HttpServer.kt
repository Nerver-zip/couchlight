package dev.cloudtv.core

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A small HTTP/1.1 server bound to one address.
 *
 * It accepts only clients that [isAllowed] admits and requests whose `Host` names this address, so
 * a web page cannot reach it through DNS rebinding.
 */
class HttpServer(
    private val address: InetAddress,
    private val isAllowed: (InetAddress) -> Boolean,
    private val serverName: String,
    private val handler: (HttpRequest) -> HttpResponse,
    maxConnections: Int = 24,
    private val idleTimeoutMs: Int = 15_000,
) {
    private val connections = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(0, maxConnections, 10, TimeUnit.SECONDS, SynchronousQueue()) { task ->
        Thread(task, "http-worker").apply { isDaemon = true }
    }
    private val listener = ServerSocket()
    @Volatile private var stopped = false

    val port: Int get() = listener.localPort

    fun start(port: Int = 0) {
        listener.reuseAddress = true
        listener.bind(InetSocketAddress(address, port), 32)
        thread(name = "http-accept", isDaemon = true) { acceptLoop() }
    }

    /** Refuses new clients and closes every open connection. */
    fun stop() {
        stopped = true
        listener.close()
        connections.forEach(::closeQuietly)
        workers.shutdownNow()
    }

    private fun acceptLoop() {
        while (!stopped) {
            val socket = try {
                listener.accept()
            } catch (_: IOException) {
                if (stopped) return
                Thread.sleep(50)
                continue
            }
            if (!isAllowed(socket.inetAddress)) {
                closeQuietly(socket)
                continue
            }
            connections += socket
            // A stop that ran before the line above has not seen this socket.
            if (stopped) closeQuietly(socket)
            try {
                workers.execute { serve(socket) }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                connections -= socket
                closeQuietly(socket)
            }
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            while (!stopped) {
                socket.soTimeout = idleTimeoutMs
                val keepAlive = try {
                    val request = readRequest(input, socket) ?: return
                    respond(socket, input, request)
                } catch (e: HttpRejection) {
                    write(socket, input, HttpResponse(e.status), sendBody = true, keepAlive = false)
                    false
                }
                if (!keepAlive) return
            }
        } catch (_: IOException) {
            // The client left, stalled before finishing a request, or the server stopped.
        } catch (_: InterruptedException) {
            // The server stopped.
        } finally {
            connections -= socket
            closeQuietly(socket)
        }
    }

    private class ParsedRequest(val request: HttpRequest, val keepAlive: Boolean)

    private fun respond(socket: Socket, input: BufferedInputStream, parsed: ParsedRequest): Boolean {
        val response = try {
            handler(parsed.request)
        } catch (e: HttpRejection) {
            HttpResponse(e.status)
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            HttpResponse(500)
        }
        return response.body.use { write(socket, input, response, parsed.request.method != "HEAD", parsed.keepAlive) }
    }

    private fun write(
        socket: Socket,
        input: BufferedInputStream,
        response: HttpResponse,
        sendBody: Boolean,
        keepAlive: Boolean,
    ): Boolean {
        val out = socket.getOutputStream()
        val head = buildString {
            append("HTTP/1.1 ").append(response.status).append(' ').append(reasonPhrase(response.status)).append("\r\n")
            append("Date: ").append(DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC))).append("\r\n")
            append("Server: ").append(serverName).append("\r\n")
            response.headers.forEach { (name, value) -> append(name).append(": ").append(value).append("\r\n") }
            append("Content-Length: ").append(response.body.length).append("\r\n")
            append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        if (!sendBody) return keepAlive
        val connection = SocketConnection(socket, input)
        val counted = ExactOutput(out, response.body.length)
        response.body.writeTo(counted, connection)
        out.flush()
        // A short body leaves the connection unusable, and so does input consumed by the probe.
        return keepAlive && counted.remaining == 0L && !connection.consumedInput
    }

    private fun readRequest(input: BufferedInputStream, socket: Socket): ParsedRequest? {
        val budget = intArrayOf(MAX_HEAD_BYTES)
        var line = readLine(input, budget, eofIsEnd = true) ?: return null
        // From here on the whole head must arrive in time, however slowly it trickles.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(idleTimeoutMs.toLong())
        if (line.isEmpty()) line = readLine(input, budget, eofIsEnd = true) ?: return null
        val parts = line.split(' ')
        if (parts.size != 3) throw HttpRejection(400)
        val (method, target, version) = parts
        if (version != "HTTP/1.1" && version != "HTTP/1.0") throw HttpRejection(505)

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (left <= 0) throw SocketTimeoutException("request head took too long")
            socket.soTimeout = left.toInt().coerceAtLeast(1)
            val header = readLine(input, budget, eofIsEnd = false)!!
            if (header.isEmpty()) break
            val colon = header.indexOf(':')
            if (colon <= 0 || header[0].isWhitespace() || header[colon - 1].isWhitespace()) throw HttpRejection(400)
            val name = header.substring(0, colon).lowercase()
            val value = header.substring(colon + 1).trim()
            headers.merge(name, value) { a, b -> "$a, $b" }
        }
        val host = headers["host"]
        if (host == null && version == "HTTP/1.1") throw HttpRejection(400)
        if (host != null && !isOwnHost(host)) throw HttpRejection(403)

        if (headers.containsKey("transfer-encoding")) throw HttpRejection(411)
        val length = headers["content-length"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw HttpRejection(400) } ?: 0
        if (length > MAX_BODY_BYTES) throw HttpRejection(413)
        socket.soTimeout = idleTimeoutMs
        if (length > 0 && headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
            socket.getOutputStream().write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
        }
        val body = readFully(input, length.toInt())

        val connection = headers["connection"].orEmpty().lowercase()
        val keepAlive = if (version == "HTTP/1.1") "close" !in connection else "keep-alive" in connection
        return ParsedRequest(HttpRequest(method, pathOf(target), headers, body, socket.inetAddress), keepAlive)
    }

    private fun isOwnHost(host: String): Boolean {
        val name = if (host.startsWith("[")) host.substringAfter('[').substringBefore(']') else host.substringBefore(':')
        return name == address.hostAddress?.substringBefore('%')
    }

    private fun pathOf(target: String): String = try {
        URI(target).path?.takeIf { it.startsWith("/") } ?: throw HttpRejection(400)
    } catch (_: java.net.URISyntaxException) {
        throw HttpRejection(400)
    }

    private fun readLine(input: InputStream, budget: IntArray, eofIsEnd: Boolean): String? {
        val line = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0) {
                if (eofIsEnd && line.isEmpty()) return null
                throw EOFException()
            }
            if (--budget[0] < 0) throw HttpRejection(431)
            if (byte == '\n'.code) {
                if (line.endsWith("\r")) line.setLength(line.length - 1)
                return line.toString()
            }
            line.append(byte.toChar())
        }
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val bytes = ByteArray(count)
        var done = 0
        while (done < count) {
            val read = input.read(bytes, done, count - done)
            if (read < 0) throw EOFException()
            done += read
        }
        return bytes
    }

    /** Lets a body notice that its client has gone while the upstream produces nothing. */
    private class SocketConnection(private val socket: Socket, private val input: InputStream) : ClientConnection {
        @Volatile var consumedInput = false
            private set

        @Synchronized
        override fun isGone(): Boolean {
            if (socket.isClosed) return true
            if (consumedInput) return false
            return try {
                socket.soTimeout = 1
                if (input.read() < 0) true else {
                    consumedInput = true
                    false
                }
            } catch (_: SocketTimeoutException) {
                false
            } catch (_: IOException) {
                true
            }
        }

        override fun close() = closeQuietly(socket)
    }

    /** Never lets a body exceed the length that was announced. */
    private class ExactOutput(private val out: java.io.OutputStream, var remaining: Long) : java.io.OutputStream() {
        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

        override fun write(bytes: ByteArray, offset: Int, count: Int) {
            if (count > remaining) throw IOException("body is longer than announced")
            out.write(bytes, offset, count)
            remaining -= count
        }
    }

    private companion object {
        const val MAX_HEAD_BYTES = 16 * 1024
        const val MAX_BODY_BYTES = 64 * 1024

        fun closeQuietly(socket: Socket) {
            try {
                socket.close()
            } catch (_: IOException) {
                // Nothing left to release.
            }
        }
    }
}
