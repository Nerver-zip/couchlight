package dev.cloudtv.core

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpMediaTest {
    private val length = (5L shl 30) + 12_345
    private var reader = VirtualReader(length)
    private var opener: () -> OffsetReader = { reader }
    private val transfers = CopyOnWriteArrayList<TransferEvent>()
    private val lost = AtomicInteger()
    private val handler = MediaHandler(
        { token -> if (token == "ok") PublishedMedia("s", "d", "video/mp4", "a.mp4") { opener() } else null },
        BlockCache(),
        onTransfer = transfers::add,
        onAccessLost = { lost.incrementAndGet() },
        maxTransfers = 3,
    )
    private val server = HttpServer(loopback.address, loopback::contains, "test/1", { request ->
        if (request.path == "/boom") throw IllegalStateException("private detail")
        handler.handle(request, request.path.removePrefix("/m/"))
    }).apply { start() }

    @After
    fun stop() {
        server.stop()
        handler.stop()
    }

    private fun client() = RawClient(server.port)

    private fun get(range: String?, method: String = "GET", extra: Map<String, String> = emptyMap()) =
        client().use { it.exchange(method, "/m/ok", extra + (range?.let { r -> mapOf("Range" to r) } ?: emptyMap())) }

    @Test
    fun `answers every single range form exactly`() {
        val block = BlockCache.BLOCK_BYTES.toLong()
        val cases = mapOf(
            "bytes=0-0" to (0L to 0L),
            "bytes=${length - 1}-" to (length - 1 to length - 1),
            "bytes=-1000" to (length - 1000 to length - 1),
            "bytes=${block - 5}-${block + 4}" to (block - 5 to block + 4),
            "bytes=${length - 10}-${length + 500}" to (length - 10 to length - 1),
            "bytes=4294967290-4294967310" to (4294967290 to 4294967310),
        )
        for ((header, range) in cases) {
            val (first, last) = range
            val response = get(header)
            assertEquals(header, 206, response.status)
            assertEquals("bytes $first-$last/$length", response.headers["content-range"])
            assertEquals("${last - first + 1}", response.headers["content-length"])
            assertEquals("bytes", response.headers["accept-ranges"])
            assertEquals("video/mp4", response.headers["content-type"])
            assertArrayEquals(header, expectedBytes(first, (last - first + 1).toInt()), response.body)
        }
    }

    @Test
    fun `answers HEAD with the metadata of GET and no body`() {
        client().use { client ->
            client.send("HEAD", "/m/ok", mapOf("Range" to "bytes=0-1"))
            val head = client.readHead()
            assertEquals(200, head.status)
            assertEquals("$length", head.headers["content-length"])
            assertEquals("bytes", head.headers["accept-ranges"])
            assertNull(head.headers["content-range"])
            // The connection is still in step, so no stray body was sent.
            val next = client.exchange("GET", "/m/ok", mapOf("Range" to "bytes=7-9"))
            assertArrayEquals(expectedBytes(7, 3), next.body)
            assertEquals(head.headers["etag"], next.headers["etag"])
        }
        assertEquals("HEAD reads nothing", true, reader.bytesRead.get() <= BlockCache.BLOCK_BYTES)
    }

    @Test
    fun `streams a full response from the start`() {
        client().use { client ->
            client.send("GET", "/m/ok")
            val head = client.readHead()
            assertEquals(200, head.status)
            assertEquals("$length", head.headers["content-length"])
            assertArrayEquals(expectedBytes(0, 1_000_000), client.readBody(1_000_000))
        }
    }

    @Test
    fun `rejects ranges past the end and ignores unusable ones`() {
        val past = get("bytes=$length-")
        assertEquals(416, past.status)
        assertEquals("bytes */$length", past.headers["content-range"])
        for (header in listOf("bytes=0-1,5-6", "bytes=9-2", "nonsense")) {
            client().use {
                it.send("GET", "/m/ok", mapOf("Range" to header))
                val head = it.readHead()
                assertEquals(header, 200, head.status)
                assertEquals("$length", head.headers["content-length"])
            }
        }
    }

    @Test
    fun `serves an empty document`() {
        reader = VirtualReader(0)
        val full = get(null)
        assertEquals(200, full.status)
        assertEquals("0", full.headers["content-length"])
        val range = get("bytes=0-")
        assertEquals(416, range.status)
        assertEquals("bytes */0", range.headers["content-range"])
    }

    @Test
    fun `honours If-Range only for the current version`() {
        val etag = get("bytes=0-0").headers.getValue("etag")
        assertEquals(206, get("bytes=0-0", extra = mapOf("If-Range" to etag)).status)
        client().use {
            it.send("GET", "/m/ok", mapOf("Range" to "bytes=0-0", "If-Range" to "\"other\""))
            assertEquals(200, it.readHead().status)
        }
    }

    @Test
    fun `follows DLNA rules for transfer modes and content features`() {
        val streaming = get("bytes=0-0", extra = mapOf("transferMode.dlna.org" to "Streaming", "getcontentFeatures.dlna.org" to "1"))
        assertEquals("Streaming", streaming.headers["transfermode.dlna.org"])
        assertEquals(Dlna.CONTENT_FEATURES, streaming.headers["contentfeatures.dlna.org"])
        assertNull(get("bytes=0-0").headers["contentfeatures.dlna.org"])
        assertEquals(406, get(null, extra = mapOf("transferMode.dlna.org" to "Interactive")).status)
        assertEquals(406, get(null, extra = mapOf("TimeSeekRange.dlna.org" to "npt=10-")).status)
        assertEquals(400, get(null, extra = mapOf("getcontentFeatures.dlna.org" to "2")).status)
    }

    @Test
    fun `overlapping requests and repeated seeks never share a cursor`() {
        val errors = CopyOnWriteArrayList<Throwable>()
        val threads = (0 until 3).map { n ->
            thread {
                try {
                    client().use { client ->
                        repeat(40) { i ->
                            val first = ((i * 7919L + n * 104_729L) * 1_000_003L) % (length - 70_000)
                            val response = client.exchange("GET", "/m/ok", mapOf("Range" to "bytes=$first-${first + 69_999}"))
                            assertArrayEquals(expectedBytes(first, 70_000), response.body)
                        }
                    }
                } catch (e: Throwable) {
                    errors += e
                }
            }
        }
        threads.forEach(Thread::join)
        assertEquals(emptyList<Throwable>(), errors)
        assertTrue(waitUntil { reader.openStreams.get() == 0 })
    }

    @Test
    fun `releases the upstream when a client leaves in the middle`() {
        client().use {
            it.send("GET", "/m/ok")
            it.readHead()
            it.readBody(100_000)
            assertEquals(1, reader.openStreams.get())
        }
        assertTrue(waitUntil { reader.openStreams.get() == 0 })
        assertTrue(waitUntil { transfers.any { !it.completed } })
    }

    @Test
    fun `notices a departed client while the source is stalled`() {
        val release = CountDownLatch(1)
        reader = VirtualReader(length, beforeRead = { if (it >= 1 shl 20) release.await(20, TimeUnit.SECONDS) })
        client().use {
            it.send("GET", "/m/ok")
            it.readHead()
            it.readBody(1 shl 20)
        }
        assertTrue("upstream closed while its read is still blocked", waitUntil { reader.openStreams.get() == 0 })
        release.countDown()
    }

    @Test
    fun `a paused client limits the upstream and can continue`() {
        client().use {
            it.send("GET", "/m/ok")
            it.readHead()
            Thread.sleep(2_500)
            val buffered = reader.bytesRead.get()
            assertTrue("only socket buffers are filled, got $buffered", buffered < 16L shl 20)
            assertEquals("a paused stream is not reaped", 1, reader.openStreams.get())
            assertArrayEquals(expectedBytes(0, 20 shl 20), it.readBody(20 shl 20))
        }
    }

    @Test
    fun `the stalest transfer gives way when too many are active`() {
        val paused = (1..3).map { client().also { c -> c.send("GET", "/m/ok"); c.readHead(); Thread.sleep(50) } }
        assertArrayEquals(expectedBytes(5, 10), get("bytes=5-14").body)
        assertThrows(IOException::class.java) {
            repeat(3) { index -> paused[index].readBody(64 shl 20).also { if (it.size < (64 shl 20)) throw IOException("evicted") } }
        }
        paused.forEach(RawClient::close)
    }

    @Test
    fun `reports sources that cannot be served without advertising them`() {
        opener = { throw NotSeekableException("pipe") }
        assertEquals(503, get("bytes=0-0").status)
        opener = { throw IOException("down") }
        assertEquals(502, get("bytes=0-0").status)
        opener = { throw AccessLostException("revoked") }
        assertEquals(404, get("bytes=0-0").status)
        assertEquals(1, lost.get())
    }

    @Test
    fun `access lost in the middle ends the stream and reopens later`() {
        reader = VirtualReader(length, beforeRead = { if (it >= 1 shl 20) throw AccessLostException("revoked") })
        client().use {
            it.send("GET", "/m/ok")
            it.readHead()
            assertEquals(1 shl 20, it.readBody(2 shl 20).size)
        }
        assertTrue(waitUntil { lost.get() == 1 && reader.closed })
        reader = VirtualReader(length)
        assertEquals(206, get("bytes=0-0").status)
    }

    @Test
    fun `access revoked between requests is refused before any header`() {
        assertEquals(206, get("bytes=0-0").status)
        reader.notCurrent = AccessLostException("revoked")
        val refused = get("bytes=0-0")
        assertEquals(404, refused.status)
        assertNull(refused.headers["content-range"])
        assertEquals(1, lost.get())
        assertTrue(reader.closed)
    }

    @Test
    fun `a replaced document is served as a new version`() {
        val old = get("bytes=0-0")
        reader.notCurrent = ContentChangedException("edited")
        val before = reader
        reader = VirtualReader(500, "v2")
        val fresh = get("bytes=-1")
        assertEquals("bytes 499-499/500", fresh.headers["content-range"])
        assertNotEquals(old.headers["etag"], fresh.headers["etag"])
        assertTrue(before.closed)
        assertEquals(0, lost.get())
    }

    private fun request() = HttpRequest("GET", "/m/ok", emptyMap(), ByteArray(0), loopback.address)

    @Test
    fun `a reader is released when the body is never written`() {
        val quick = MediaHandler({ PublishedMedia("s", "d", "video/mp4", "a.mp4") { reader } }, BlockCache(), idleReaderMs = 100)
        val response = quick.handle(request(), "any")
        Thread.sleep(1_000)
        assertEquals("a pending response keeps its reader", false, reader.closed)
        response.body.close()
        response.body.close()
        assertTrue(waitUntil { reader.closed })
        quick.stop()
    }

    @Test
    fun `finishing an old version does not release the new one`() {
        val old = reader
        val quick = MediaHandler({ PublishedMedia("s", "d", "video/mp4", "a.mp4") { reader } }, BlockCache(), idleReaderMs = 100)
        val first = quick.handle(request(), "any")
        old.notCurrent = ContentChangedException("edited")
        val fresh = VirtualReader(500, "v2")
        reader = fresh
        val second = quick.handle(request(), "any")
        first.body.close()
        Thread.sleep(1_200)
        assertEquals("still in use by the second request", false, fresh.closed)
        second.body.close()
        assertTrue(waitUntil { fresh.closed })
        quick.stop()
    }

    @Test
    fun `refuses other methods, paths, hosts and oversized input`() {
        assertEquals(405, client().use { it.exchange("DELETE", "/m/ok") }.status)
        assertEquals(404, client().use { it.exchange("GET", "/m/guess") }.status)
        assertEquals(403, RawClient(server.port, host = "evil.example").use { it.exchange("GET", "/m/ok") }.status)
        assertEquals(431, client().use { it.exchange("GET", "/m/ok", mapOf("X" to "a".repeat(20_000))) }.status)
        assertEquals(413, client().use { it.sendRaw("POST / HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 9999999\r\n\r\n"); it.readHead() }.status)
        assertEquals(400, client().use { it.sendRaw("GET /m/ok HTTP/1.1\r\n\r\n"); it.readHead() }.status)
        assertEquals(400, client().use { it.sendRaw("garbage\r\n\r\n"); it.readHead() }.status)
        val failure = client().use { it.exchange("GET", "/boom") }
        assertEquals(500, failure.status)
        assertEquals("", failure.text)
    }

    @Test
    fun `stop closes active clients and the source`() {
        val client = client()
        client.send("GET", "/m/ok")
        client.readHead()
        val port = server.port
        server.stop()
        handler.stop()
        assertTrue(waitUntil { reader.closed && reader.openStreams.get() == 0 })
        assertThrows(IOException::class.java) { while (true) if (client.readBody(1 shl 20).isEmpty()) throw IOException("closed") }
        // The system frees the port once the waiting thread wakes up. Until then a client may connect, but gets no answer.
        assertTrue(waitUntil {
            val late = try { RawClient(port) } catch (_: IOException) { return@waitUntil true }
            late.use { assertThrows(IOException::class.java) { it.send("GET", "/m/ok"); it.readHead() } }
            false
        })
        assertNotEquals(0, port)
    }
}
