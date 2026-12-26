package dev.cloudtv.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer as MockHttpServer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DropboxCloudApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val rootId = "id:rootfolder1"
    private val fileId = "id:movie1"
    private val fileSize = (5L shl 30) + 123
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val sentBytes = AtomicLong()

    private var validToken = "at-1"
    private var issuedToken = "at-1"
    private var currentRev = "0123456789abcdef"
    private var currentPathLower = "/movies/a.mp4"
    private var currentDownloadable = true
    private var intercept: (HttpExchange, String) -> Boolean = { _, _ -> false }

    private data class RecordedRequest(
        val method: String,
        val path: String,
        val body: String,
        val headers: Map<String, String>,
    )

    private val origin = MockHttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            val headerMap = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.firstOrNull().orEmpty() }
            requests += RecordedRequest(exchange.requestMethod, exchange.requestURI.path, body, headerMap)
            try {
                if (!intercept(exchange, body)) answer(exchange, body)
            } catch (_: IOException) {
                // Client disconnected.
            } finally {
                exchange.close()
            }
        }
        start()
    }
    private val base = "http://127.0.0.1:${origin.address.port}"
    private val tokenCalls = CopyOnWriteArrayList<String?>()
    private val api = DropboxCloudApi(
        tokens = { refused -> tokenCalls += refused; issuedToken },
        accountIdProvider = { "dbid:account-123" },
        apiBaseUrl = base,
        contentBaseUrl = base,
        maxRetries = 2,
        backoffMs = 1,
    )

    private fun source(ttlMs: Long = 60_000) = CloudSource(rootId, api, metadataTtlMs = ttlMs)

    @After
    fun stop() = origin.stop(0)

    private fun HttpExchange.reply(status: Int, body: String, headers: Map<String, String> = emptyMap()) {
        headers.forEach(responseHeaders::set)
        val bytes = body.toByteArray()
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.write(bytes)
    }

    private fun HttpExchange.stream(status: Int, first: Long, last: Long, apiResult: String? = null) {
        if (apiResult != null) responseHeaders["Dropbox-API-Result"] = apiResult
        sendResponseHeaders(status, last - first + 1)
        var pos = first
        while (pos <= last) {
            val chunk = expectedBytes(pos, minOf(64L * 1024, last - pos + 1).toInt())
            responseBody.write(chunk)
            sentBytes.addAndGet(chunk.size.toLong())
            pos += chunk.size
        }
    }

    private fun metadataJson(id: String, name: String, pathLower: String, rev: String = currentRev, size: Long = fileSize, downloadable: Boolean = currentDownloadable) =
        """{".tag":"file","id":"$id","name":"$name","path_lower":"$pathLower","rev":"$rev","size":$size,"is_downloadable":$downloadable,"sharing_info":{"parent_shared_folder_id":"ns-1"}}"""

    private fun folderJson(id: String, name: String, pathLower: String) =
        """{".tag":"folder","id":"$id","name":"$name","path_lower":"$pathLower"}"""

    private fun answer(exchange: HttpExchange, body: String) {
        if (exchange.requestHeaders.getFirst("Authorization") != "Bearer $validToken") {
            return exchange.reply(401, """{"error_summary":"expired_access_token/"}""")
        }
        when (exchange.requestURI.path) {
            "/2/files/get_metadata" -> {
                val id = (json.parseToJsonElement(body) as JsonObject)["path"]?.let { (it as JsonPrimitive).contentOrNull }
                if (id == rootId) {
                    exchange.reply(200, folderJson(rootId, "Movies", "/movies"))
                } else {
                    exchange.reply(200, metadataJson(fileId, "a.mp4", currentPathLower))
                }
            }
            "/2/files/download" -> {
                val range = exchange.requestHeaders.getFirst("Range")
                val (first, last) = Regex("bytes=(\\d+)-(\\d+)").matchEntire(range)!!.destructured
                exchange.responseHeaders["Content-Range"] = "bytes $first-$last/$fileSize"
                exchange.stream(206, first.toLong(), last.toLong(), metadataJson(fileId, "a.mp4", currentPathLower))
            }
            else -> exchange.reply(404, "")
        }
    }

    private fun copy(first: Long, last: Long, src: CloudSource = source()): ByteArray = src.open(fileId).use { reader ->
        ByteArrayOutputStream().also {
            MediaTransfer(reader, "dropbox", fileId, BlockCache(), retryDelayMs = 1).copy(first, last, it)
        }.toByteArray()
    }

    @Test
    fun `ascii json header escapes unicode and control characters`() {
        val header = DropboxCloudApi.asciiJsonHeader(
            kotlinx.serialization.json.buildJsonObject {
                put("path", JsonPrimitive("/Séries/映画/🎬.mp4"))
            },
        )
        assertTrue(header.all { it.code in 0x20..0x7E })
        assertTrue("\\u00e9" in header)
        assertTrue("\\u6620" in header)
    }

    @Test
    fun `lists multiple pages including empty intermediate page and deduplicates`() {
        val call = AtomicInteger()
        intercept = { exchange, _ ->
            if (exchange.requestURI.path == "/2/files/list_folder") {
                exchange.reply(
                    200,
                    """{"entries":[${folderJson("id:sub1", "Séries", "/movies/séries")},${metadataJson("id:dup", "one.mp4", "/movies/one.mp4", "r1", 10)}],"cursor":"c1","has_more":true}""",
                )
                true
            } else if (exchange.requestURI.path == "/2/files/list_folder/continue") {
                when (call.incrementAndGet()) {
                    1 -> exchange.reply(200, """{"entries":[],"cursor":"c2","has_more":true}""")
                    else -> exchange.reply(
                        200,
                        """{"entries":[${metadataJson("id:dup", "one.mp4", "/movies/one.mp4", "r2", 10)},${metadataJson("id:nodl", "doc.paper", "/movies/doc.paper", "r1", 10, false)},{".tag":"deleted","id":"id:gone","name":"gone.mp4","path_lower":"/movies/gone.mp4"}],"cursor":"c3","has_more":false}""",
                    )
                }
                true
            } else false
        }
        val entries = source().list(null).entries
        assertEquals(listOf("id:sub1", "id:dup"), entries.map { it.id })
        assertEquals("Séries", entries[0].title)
    }

    @Test
    fun `handles cursor reset with bounded retries and prevents cursor loops`() {
        val resets = AtomicInteger()
        intercept = { exchange, body ->
            when (exchange.requestURI.path) {
                "/2/files/list_folder" -> {
                    exchange.reply(200, """{"entries":[${metadataJson("id:f1", "a.mp4", "/movies/a.mp4", "r1", 5)}],"cursor":"c1","has_more":true}""")
                    true
                }
                "/2/files/list_folder/continue" -> {
                    if (resets.incrementAndGet() == 1) {
                        exchange.reply(409, """{"error":{".tag":"reset"}}""")
                    } else {
                        exchange.reply(200, """{"entries":[${metadataJson("id:f2", "b.mp4", "/movies/b.mp4", "r1", 5)}],"cursor":"c2","has_more":false}""")
                    }
                    true
                }
                else -> false
            }
        }
        assertEquals(listOf("id:f1", "id:f2"), source().list(null).entries.map { it.id })

        // Duplicate cursor fails instead of looping.
        intercept = { exchange, _ ->
            when (exchange.requestURI.path) {
                "/2/files/list_folder" -> { exchange.reply(200, """{"entries":[],"cursor":"loop","has_more":true}"""); true }
                "/2/files/list_folder/continue" -> { exchange.reply(200, """{"entries":[],"cursor":"loop","has_more":true}"""); true }
                else -> false
            }
        }
        assertThrows(IOException::class.java) { source().list(null) }
    }

    @Test
    fun `enforces root isolation and rejects moved or invalid ids`() {
        // Account root is rejected for CloudSource.
        assertThrows(IOException::class.java) { CloudSource("", api).list(null) }
        for (bad in listOf("/movies/a.mp4", "../secret", "rev:123", "")) {
            assertThrows(IOException::class.java) { source().open(bad) }
        }
        assertTrue(requests.isEmpty())

        // Child moved outside root fails with ItemNotFoundException (not AccessLostException).
        val fresh = source(ttlMs = 0)
        fresh.open(fileId).use { reader ->
            currentPathLower = "/other-folder/a.mp4"
            Thread.sleep(2)
            assertThrows(ItemNotFoundException::class.java) { reader.openStream(0, 10) }
        }

        // Deleted root fails with AccessLostException.
        intercept = { exchange, body ->
            if (exchange.requestURI.path == "/2/files/get_metadata" && rootId in body) {
                exchange.reply(409, """{"error":{".tag":"path","path":{".tag":"not_found"}}}""")
                true
            } else false
        }
        assertThrows(AccessLostException::class.java) { source().list(null) }
    }

    @Test
    fun `reads exact ranges including above 4 GiB, tail and final byte`() {
        for (first in listOf(0L, 1L shl 32, fileSize - 1000, fileSize - 1)) {
            val last = minOf(first + 999, fileSize - 1)
            val expected = expectedBytes(first, (last - first + 1).toInt())
            assertArrayEquals("at $first", expected, copy(first, last))
        }
        val downloads = requests.filter { it.path == "/2/files/download" }
        assertTrue(downloads.all { it.method == "POST" })
        assertTrue(downloads.all { it.headers["content-type"] == "application/octet-stream" })
        assertTrue(downloads.all { it.headers["accept-encoding"] == "identity" })
        assertTrue(downloads.all { it.headers["dropbox-api-arg"].orEmpty().contains(fileId) })
    }

    @Test
    fun `rejects ignored range, bad headers, gzip, redirect, early eof and revision change`() {
        val badAnswers = listOf<(HttpExchange) -> Unit>(
            { it.stream(200, 0, fileSize - 1) },
            { it.responseHeaders["Content-Range"] = "bytes 0-9/$fileSize"; it.stream(206, 0, 9) },
            { it.responseHeaders["Content-Range"] = "bytes 100-109/77"; it.stream(206, 100, 109) },
            { it.responseHeaders["Content-Encoding"] = "gzip"; it.responseHeaders["Content-Range"] = "bytes 100-109/$fileSize"; it.stream(206, 100, 109) },
            { it.reply(302, "", mapOf("Location" to "$base/redirected")) },
            { it.responseHeaders["Content-Range"] = "bytes 100-109/$fileSize"; it.stream(206, 100, 109, metadataJson(fileId, "a.mp4", currentPathLower, rev = "differentrev")) },
        )
        for (bad in badAnswers) {
            intercept = { exchange, _ ->
                if (exchange.requestURI.path == "/2/files/download") { bad(exchange); true } else false
            }
            source().open(fileId).use { reader ->
                assertThrows(IOException::class.java) { reader.openStream(100, 10) }
            }
        }
        assertFalse("redirects must never be followed", requests.any { it.path == "/redirected" })

        // Early EOF.
        intercept = { exchange, _ ->
            if (exchange.requestURI.path == "/2/files/download") {
                exchange.responseHeaders["Content-Range"] = "bytes 0-99/$fileSize"
                exchange.sendResponseHeaders(206, 100)
                exchange.responseBody.write(expectedBytes(0, 20))
                true
            } else false
        }
        source().open(fileId).use { reader ->
            val stream = reader.openStream(0, 100)
            val buf = ByteArray(100)
            val first = stream.read(buf, 0, 100)
            assertEquals(20, first)
            assertThrows(IOException::class.java) { stream.read(buf, 20, 80) }
        }
    }

    @Test
    fun `classifies 401, 403, 409 tags, 416 and 429 correctly`() {
        // 401 refreshes once and succeeds.
        validToken = "at-2"
        issuedToken = "at-1"
        intercept = { exchange, _ ->
            if (exchange.requestHeaders.getFirst("Authorization") == "Bearer at-1") issuedToken = "at-2"
            false
        }
        source().open(fileId).close()
        assertEquals(listOf(null, "at-1", null), tokenCalls.toList())
        assertEquals("at-2", issuedToken)

        // 409 restricted_content -> AccessLostException without retry.
        val calls = AtomicInteger()
        intercept = { exchange, _ ->
            if (exchange.requestURI.path == "/2/files/get_metadata" && fileId in requests.last().body) {
                calls.incrementAndGet()
                exchange.reply(409, """{"error":{".tag":"path","path":{".tag":"restricted_content"}}}""")
                true
            } else false
        }
        assertThrows(AccessLostException::class.java) { source().open(fileId) }
        assertEquals(1, calls.get())

        // 409 unknown tag -> generic IOException (NOT ItemNotFoundException or AccessLostException).
        intercept = { exchange, _ ->
            if (exchange.requestURI.path == "/2/files/get_metadata" && fileId in requests.last().body) {
                exchange.reply(409, """{"error":{".tag":"other_error"}}""")
                true
            } else false
        }
        val otherError = assertThrows(IOException::class.java) { source().open(fileId) }
        assertFalse(otherError is ItemNotFoundException)
        assertFalse(otherError is AccessLostException)

        // 429 exhausts retries -> RateLimitedException.
        calls.set(0)
        intercept = { exchange, _ ->
            if (exchange.requestURI.path == "/2/files/get_metadata" && fileId in requests.last().body) {
                calls.incrementAndGet()
                exchange.reply(429, """{"error":{"retry_after":0}}""", mapOf("Retry-After" to "0"))
                true
            } else false
        }
        assertThrows(RateLimitedException::class.java) { source().open(fileId) }
        assertEquals(3, calls.get())

        // 416 -> ContentChangedException.
        intercept = { exchange, _ ->
            if (exchange.requestURI.path == "/2/files/download") {
                exchange.reply(416, "")
                true
            } else false
        }
        source().open(fileId).use { reader ->
            assertThrows(ContentChangedException::class.java) { reader.openStream(0, 10) }
        }

        // 403 permission error -> AccessLostException without retrying.
        calls.set(0)
        intercept = { exchange, _ ->
            if (exchange.requestURI.path == "/2/files/get_metadata" && fileId in requests.last().body) {
                calls.incrementAndGet()
                exchange.reply(403, "")
                true
            } else false
        }
        assertThrows(AccessLostException::class.java) { source().open(fileId) }
        assertEquals(1, calls.get())

        // 409 unsupported_file -> AccessLostException without retrying.
        calls.set(0)
        intercept = { exchange, _ ->
            if (exchange.requestURI.path == "/2/files/get_metadata" && fileId in requests.last().body) {
                calls.incrementAndGet()
                exchange.reply(409, """{"error":{".tag":"unsupported_file"}}""")
                true
            } else false
        }
        assertThrows(AccessLostException::class.java) { source().open(fileId) }
        assertEquals(1, calls.get())

        // 503 transient failure -> bounded retries and recovers.
        calls.set(0)
        intercept = { exchange, _ ->
            if (exchange.requestURI.path == "/2/files/get_metadata" && fileId in requests.last().body && calls.incrementAndGet() <= 2) {
                exchange.reply(503, "")
                true
            } else false
        }
        source().open(fileId).close()
        assertEquals(3, calls.get())
    }

    @Test
    fun `handles zero-length file, renamed root, read-only shared folder, disallowed host and stream cancel`() {
        // Zero-length file returns -1 on readAt.
        intercept = { exchange, body ->
            when {
                exchange.requestURI.path == "/2/files/get_metadata" && fileId in body -> {
                    exchange.reply(200, metadataJson(fileId, "empty.mp4", currentPathLower, size = 0))
                    true
                }
                else -> false
            }
        }
        source().open(fileId).use { reader ->
            assertEquals(0L, reader.length)
            assertEquals(-1, reader.readAt(0, ByteArray(10), 0, 10))
        }

        // Mounted read-only shared folder & renamed root still work via stable id.
        var rootPath = "/renamed movies"
        intercept = { exchange, body ->
            when {
                exchange.requestURI.path == "/2/files/get_metadata" && rootId in body -> {
                    exchange.reply(200, """{".tag":"folder","id":"$rootId","name":"Renamed Movies","path_lower":"$rootPath","sharing_info":{"read_only":true,"shared_folder_id":"sf-1"}}""")
                    true
                }
                exchange.requestURI.path == "/2/files/list_folder" -> {
                    exchange.reply(200, """{"entries":[${metadataJson(fileId, "shared.mp4", "$rootPath/shared.mp4", size = 100)}],"has_more":false}""")
                    true
                }
                else -> false
            }
        }
        assertEquals(listOf(fileId), source().list(null).entries.map { it.id })

        // Disallowed host rejected with zero requests sent.
        val before = requests.size
        assertThrows(IOException::class.java) {
            api.http.open(CloudRequest("http://evil.example.invalid/2/files/download", method = "POST", contentType = "application/octet-stream"), "bytes=0-9")
        }
        assertEquals(before, requests.size)

        // Closing an open RangeStream stops upstream bytes promptly without draining.
        intercept = { _, _ -> false }
        sentBytes.set(0)
        source().open(fileId).use { reader ->
            val stream = reader.openStream(0, fileSize)
            stream.read(ByteArray(1000), 0, 1000)
            stream.close()
        }
        Thread.sleep(300)
        val afterClose = sentBytes.get()
        Thread.sleep(300)
        assertEquals(afterClose, sentBytes.get())
        assertTrue("only socket buffers were filled, got $afterClose", afterClose < 32L shl 20)
    }
}
