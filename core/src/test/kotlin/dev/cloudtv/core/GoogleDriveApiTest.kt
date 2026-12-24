package dev.cloudtv.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer as MockHttpServer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleDriveApiTest {
    private val size = (5L shl 30) + 99
    private val requests = CopyOnWriteArrayList<HttpExchange>()
    private val sent = AtomicLong()
    private var validToken = "t1"
    private var metadata = """{"id":"vid1","name":"a.mp4","mimeType":"video/mp4","size":"$size","md5Checksum":"m1"}"""
    /** Returns true when it answered the request itself. */
    private var intercept: (HttpExchange) -> Boolean = { false }

    private val origin = MockHttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { exchange ->
            requests += exchange
            try {
                if (!intercept(exchange)) answer(exchange)
            } catch (_: IOException) {
                // The client disconnected.
            } finally {
                exchange.close()
            }
        }
        start()
    }
    private val tokenCalls = CopyOnWriteArrayList<String?>()
    private var issued = "t1"
    private val api = GoogleDriveApi(
        { refused -> tokenCalls += refused; issued },
        "http://127.0.0.1:${origin.address.port}",
        maxRetries = 2,
        backoffMs = 1,
    )
    private val source = source()

    private fun source(ttl: Long = 60_000) = CloudSource("root1/key1", api, metadataTtlMs = ttl)

    @After
    fun stop() = origin.stop(0)

    private fun HttpExchange.reply(status: Int, body: String, headers: Map<String, String> = emptyMap()) {
        headers.forEach(responseHeaders::set)
        val bytes = body.toByteArray()
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.write(bytes)
    }

    private fun HttpExchange.query(): Map<String, String> = requestURI.rawQuery.orEmpty().split('&').filter { '=' in it }
        .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }

    private fun HttpExchange.error(status: Int, reason: String) = reply(status, """{"error":{"errors":[{"reason":"$reason"}]}}""")

    private fun answer(exchange: HttpExchange) {
        if (exchange.requestHeaders.getFirst("Authorization") != "Bearer $validToken") return exchange.error(401, "authError")
        if (exchange.query()["alt"] != "media") return exchange.reply(200, metadata)
        val (first, last) = Regex("bytes=(\\d+)-(\\d+)").matchEntire(exchange.requestHeaders.getFirst("Range"))!!.destructured
        exchange.responseHeaders["Content-Range"] = "bytes $first-$last/$size"
        exchange.stream(206, first.toLong(), last.toLong())
    }

    private fun HttpExchange.stream(status: Int, first: Long, last: Long) {
        sendResponseHeaders(status, last - first + 1)
        var position = first
        while (position <= last) {
            val chunk = expectedBytes(position, minOf(64L * 1024, last - position + 1).toInt())
            responseBody.write(chunk)
            sent.addAndGet(chunk.size.toLong())
            position += chunk.size
        }
    }

    private fun copy(first: Long, last: Long, from: CloudSource = source): ByteArray = from.open("vid1").use { reader ->
        ByteArrayOutputStream().also { MediaTransfer(reader, "drive", "vid1", BlockCache(), retryDelayMs = 1).copy(first, last, it) }.toByteArray()
    }

    @Test
    fun `reads distant ranges without the prefix`() {
        for (first in listOf(0L, 1L shl 32, size - 1000)) {
            assertArrayEquals("at $first", expectedBytes(first, 1000), copy(first, first + 999))
        }
        // The last kilobyte crosses into the final block, which holds only 99 bytes.
        assertEquals(3L * BlockCache.BLOCK_BYTES + 99, sent.get())
        val media = requests.filter { it.query()["alt"] == "media" }
        assertTrue(media.all { it.requestHeaders.getFirst("Accept-Encoding") == "identity" })
    }

    @Test
    fun `lists every page inside the folder and nothing else`() {
        intercept = { exchange ->
            val query = exchange.query()
            if (query["pageToken"] == null) {
                exchange.reply(200, """{"nextPageToken":"p2","files":[
                    {"id":"f1","name":"Séries","mimeType":"application/vnd.google-apps.folder"},
                    {"id":"v1","name":"same.mp4","mimeType":"video/mp4","size":"10","resourceKey":"rk"},
                    {"id":"no","name":"locked.mp4","mimeType":"video/mp4","size":"10","capabilities":{"canDownload":false}}]}""")
            } else {
                exchange.reply(200, """{"files":[
                    {"id":"v2","name":"same.mp4","mimeType":"video/mp4","size":"11"},
                    {"id":"s1","name":"link","mimeType":"application/vnd.google-apps.shortcut","shortcutDetails":{"targetId":"out","targetMimeType":"application/vnd.google-apps.folder","targetResourceKey":"tk"}}]}""")
            }
            true
        }
        val entries = source.list(null).entries
        assertEquals(listOf("f1", "v1/rk", "v2"), entries.map { it.id })
        assertEquals("'root1' in parents and trashed = false", requests[0].query()["q"])
        assertEquals("root1/key1", requests[0].requestHeaders.getFirst("X-Goog-Drive-Resource-Keys"))
        assertEquals("p2", requests[1].query()["pageToken"])
        assertEquals("true", requests[1].query()["includeItemsFromAllDrives"])
        assertEquals("a shortcut is offered only when the user is choosing", listOf("f1", "out/tk"), api.children("root").map { it.target ?: it.entry }.filter { it.isContainer }.map { it.id })
    }

    @Test
    fun `renews a rejected token once`() {
        validToken = "t2"
        issued = "t1"
        intercept = { issued = if (tokenCalls.lastOrNull() == null) "t2" else issued; false }
        source.open("vid1").close()
        assertEquals(listOf(null, "t1"), tokenCalls.toList())

        validToken = "never"
        assertThrows(AccessLostException::class.java) { source.open("vid1") }
    }

    @Test
    fun `retries limits and server errors a bounded number of times`() {
        val calls = AtomicInteger()
        for ((status, reason) in listOf(429 to "rateLimitExceeded", 403 to "userRateLimitExceeded", 503 to "backendError")) {
            calls.set(0)
            intercept = { if (calls.incrementAndGet() <= 2) { it.error(status, reason); true } else false }
            source.open("vid1").close()
            assertEquals(3, calls.get())
            calls.set(0)
            intercept = { calls.incrementAndGet(); it.error(status, reason); true }
            assertThrows(IOException::class.java) { source.open("vid1") }
            assertEquals("$status", 3, calls.get())
        }
    }

    @Test
    fun `reports revoked access without retrying`() {
        for ((status, reason) in listOf(403 to "insufficientFilePermissions", 404 to "notFound")) {
            val calls = AtomicInteger()
            intercept = { calls.incrementAndGet(); it.error(status, reason); true }
            assertThrows(AccessLostException::class.java) { source.open("vid1") }
            assertEquals(1, calls.get())
        }
        intercept = { false }
        metadata = """{"id":"vid1","name":"a.mp4","mimeType":"video/mp4","size":"9","capabilities":{"canDownload":false}}"""
        assertThrows(AccessLostException::class.java) { source.open("vid1") }
    }

    @Test
    fun `refuses an origin that ignores the range before using its bytes`() {
        intercept = { if (it.query()["alt"] == "media") { it.stream(200, 0, size - 1); true } else false }
        assertThrows(NotSeekableException::class.java) { copy(1L shl 32, (1L shl 32) + 10) }
        assertTrue(waitUntil { requests.isNotEmpty() })
        val after = sent.get()
        Thread.sleep(300)
        assertTrue("transfer was aborted", sent.get() - after < 4L shl 20 && after < 64L shl 20)
    }

    @Test
    fun `refuses wrong, encoded or missing ranges`() {
        val answers = listOf<(HttpExchange) -> Unit>(
            { it.responseHeaders["Content-Range"] = "bytes 0-9/$size"; it.stream(206, 0, 9) },
            { it.stream(206, 0, 9) },
            { it.responseHeaders["Content-Encoding"] = "gzip"; it.responseHeaders["Content-Range"] = "bytes 100-109/$size"; it.stream(206, 100, 109) },
            { it.reply(302, "", mapOf("Location" to "http://127.0.0.1:${origin.address.port}/elsewhere")) },
        )
        for (answer in answers) {
            intercept = { if (it.query()["alt"] == "media") { answer(it); true } else false }
            source.open("vid1").use { reader -> assertThrows(IOException::class.java) { reader.openStream(100, 10) } }
        }
        assertFalse("the token never follows a redirect", requests.any { it.requestURI.path == "/elsewhere" })
    }

    @Test
    fun `never mixes two versions of a file`() {
        val fresh = source(ttl = 0)
        fresh.open("vid1").use { reader ->
            metadata = metadata.replace("m1", "m2")
            Thread.sleep(2)
            assertThrows(ContentChangedException::class.java) { reader.openStream(0, 10) }
        }
        source.open("vid1").use { reader ->
            intercept = { if (it.query()["alt"] == "media") { it.responseHeaders["Content-Range"] = "bytes 0-9/77"; it.stream(206, 0, 9); true } else false }
            assertThrows(ContentChangedException::class.java) { reader.openStream(0, 10) }
        }
    }

    @Test
    fun `resumes where a broken connection stopped`() {
        val drops = AtomicInteger()
        intercept = { exchange ->
            if (exchange.query()["alt"] == "media" && drops.incrementAndGet() == 1) {
                exchange.responseHeaders["Content-Range"] = "bytes 0-999999/$size"
                exchange.sendResponseHeaders(206, 1_000_000)
                exchange.responseBody.write(expectedBytes(0, 300_000))
                exchange.responseBody.flush()
                true
            } else {
                false
            }
        }
        assertArrayEquals(expectedBytes(0, 1_000_000), copy(0, 999_999))
        assertTrue("the prefix was not fetched again", sent.get() <= 800_000)
    }

    @Test
    fun `closing a stream stops the transfer promptly`() {
        source.open("vid1").use { reader ->
            val stream = reader.openStream(0, size)
            stream.read(ByteArray(1000), 0, 1000)
            stream.close()
        }
        Thread.sleep(300)
        val after = sent.get()
        Thread.sleep(300)
        assertEquals(after, sent.get())
        assertTrue("only socket buffers were filled, got $after", after < 32L shl 20)
    }

    @Test
    fun `rejects ids that are not plain Drive ids`() {
        for (id in listOf("a' or 'b' in parents", "../about", "a?alt=media", "")) {
            assertThrows(IOException::class.java) { source.open(id) }
            assertThrows(IOException::class.java) { source.list(id) }
        }
        assertTrue(requests.isEmpty())
    }
}
