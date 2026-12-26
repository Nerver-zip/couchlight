package dev.cloudtv.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer as MockHttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** End-to-end integration of Dropbox through Library, MediaServer, BlockCache and local HTTP. */
class DropboxIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val rootId = "id:root"
    private val movieA = "id:moviea"
    private val movieB = "id:movieb"
    private val movieEmpty = "id:empty"
    private val movieSize = 600_000L
    private val downloads = AtomicInteger()
    private var movieAPath = "/movies/shared.mp4"
    private var movieARev = "rev1"
    private val lost = CopyOnWriteArrayList<String>()

    private val origin = MockHttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { exchange ->
            try {
                answer(exchange)
            } catch (_: IOException) {
                // Disconnected.
            } finally {
                exchange.close()
            }
        }
        start()
    }
    private val base = "http://127.0.0.1:${origin.address.port}"
    private val api = DropboxCloudApi({ "token" }, { "dbid:user-1" }, base, base, maxRetries = 1, backoffMs = 1)
    private val phone = FakeSource(
        mapOf(null to Listing(listOf(MediaEntry("p1", "shared.mp4", "video/mp4", false, 2_000)))),
    ) { VirtualReader(2_000) }
    private val roots = listOf(
        SharedRoot("dropbox-1", "Movies", CloudSource(rootId, api, metadataTtlMs = 0)),
        SharedRoot("phone-1", "Movies", phone),
    )
    private val library = Library(roots, "Couchlight", ByteArray(32))
    private val server = MediaServer(loopback, "uuid-test", "Phone", "0.1", library, onAccessLost = lost::add)

    @After
    fun stop() {
        server.stop()
        origin.stop(0)
    }

    private fun HttpExchange.reply(status: Int, body: String) {
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.write(bytes)
    }

    private fun fileJson(id: String, name: String, pathLower: String, rev: String, size: Long = movieSize) =
        """{".tag":"file","id":"$id","name":"$name","path_lower":"$pathLower","rev":"$rev","size":$size,"is_downloadable":true}"""

    private fun answer(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes().decodeToString()
        when (exchange.requestURI.path) {
            "/2/files/list_folder" -> exchange.reply(
                200,
                """{"entries":[${fileJson(movieA, "shared.mp4", movieAPath, movieARev)},${fileJson(movieB, "second.mp4", "/movies/second.mp4", "rev1")},${fileJson(movieEmpty, "empty.mp4", "/movies/empty.mp4", "rev1", 0)}],"has_more":false}""",
            )
            "/2/files/get_metadata" -> {
                val id = (json.parseToJsonElement(body) as JsonObject)["path"]?.let { (it as JsonPrimitive).contentOrNull }
                when (id) {
                    rootId -> exchange.reply(200, """{".tag":"folder","id":"$rootId","name":"Movies","path_lower":"/movies"}""")
                    movieA -> exchange.reply(200, fileJson(movieA, "shared.mp4", movieAPath, movieARev))
                    movieB -> exchange.reply(200, fileJson(movieB, "second.mp4", "/movies/second.mp4", "rev1"))
                    movieEmpty -> exchange.reply(200, fileJson(movieEmpty, "empty.mp4", "/movies/empty.mp4", "rev1", 0))
                    else -> exchange.reply(409, """{"error":{".tag":"path","path":{".tag":"not_found"}}}""")
                }
            }
            "/2/files/download" -> {
                downloads.incrementAndGet()
                val arg = json.parseToJsonElement(exchange.requestHeaders.getFirst("Dropbox-API-Arg")) as JsonObject
                val id = (arg["path"] as JsonPrimitive).contentOrNull!!
                val rev = if (id == movieA) movieARev else "rev1"
                val (first, last) = Regex("bytes=(\\d+)-(\\d+)").matchEntire(exchange.requestHeaders.getFirst("Range"))!!.destructured
                val start = first.toLong()
                val end = last.toLong()
                exchange.responseHeaders["Content-Range"] = "bytes $start-$end/$movieSize"
                exchange.responseHeaders["Dropbox-API-Result"] = fileJson(id, "shared.mp4", if (id == movieA) movieAPath else "/movies/second.mp4", rev)
                exchange.sendResponseHeaders(206, end - start + 1)
                exchange.responseBody.write(expectedBytes(start, (end - start + 1).toInt()))
            }
            else -> exchange.reply(404, "")
        }
    }

    private fun request(method: String, path: String, headers: Map<String, String> = emptyMap()) =
        RawClient(server.baseUrl.substringAfterLast(':').toInt()).use { it.exchange(method, path, headers) }

    @Test
    fun `serves dropbox beside same-named phone folder, caches blocks, isolates moved child and disconnect`() {
        val topFolders = library.children("0")
        assertEquals(2, topFolders.size)
        val dropboxFolder = topFolders.first { it.sourceId == "dropbox-1" }
        val phoneFolder = topFolders.first { it.sourceId == "phone-1" }

        val dropboxFiles = library.children(dropboxFolder.id)
        val phoneFile = library.children(phoneFolder.id).single()
        val firstMovie = dropboxFiles.first { it.entry?.id == movieA }
        val secondMovie = dropboxFiles.first { it.entry?.id == movieB }
        val emptyMovie = dropboxFiles.first { it.entry?.id == movieEmpty }
        val moviePath = server.mediaUrl(firstMovie).substringAfter(server.baseUrl)
        val secondPath = server.mediaUrl(secondMovie).substringAfter(server.baseUrl)
        val emptyPath = server.mediaUrl(emptyMovie).substringAfter(server.baseUrl)
        val phonePath = server.mediaUrl(phoneFile).substringAfter(server.baseUrl)

        // Repeated small reads hit cache.
        assertEquals(200, request("HEAD", moviePath).status)
        val r1 = request("GET", moviePath, mapOf("Range" to "bytes=0-999"))
        assertEquals(206, r1.status)
        assertArrayEquals(expectedBytes(0, 1000), r1.body)
        val callsAfterFirst = downloads.get()
        val r2 = request("GET", moviePath, mapOf("Range" to "bytes=500-1499"))
        assertEquals(206, r2.status)
        assertArrayEquals(expectedBytes(500, 1000), r2.body)
        assertEquals("cached block should avoid upstream fetch", callsAfterFirst, downloads.get())

        // Suffix range, open range, and zero-length file over local HTTP.
        val suffix = request("GET", moviePath, mapOf("Range" to "bytes=-500"))
        assertEquals(206, suffix.status)
        assertArrayEquals(expectedBytes(movieSize - 500, 500), suffix.body)
        val open = request("GET", moviePath, mapOf("Range" to "bytes=599500-"))
        assertEquals(206, open.status)
        assertArrayEquals(expectedBytes(599_500, 500), open.body)
        val empty = request("GET", emptyPath)
        assertEquals(200, empty.status)
        assertEquals(0, empty.body.size)

        // Revision change invalidates stale cached version.
        val callsBeforeRev2 = downloads.get()
        movieARev = "rev2"
        val r3 = request("GET", moviePath, mapOf("Range" to "bytes=0-999"))
        assertEquals(206, r3.status)
        assertArrayEquals(expectedBytes(0, 1000), r3.body)
        assertEquals("revision change must refetch upstream", callsBeforeRev2 + 1, downloads.get())

        // Moved child returns 404 without dropping the whole root or affecting sibling movie.
        movieAPath = "/outside/shared.mp4"
        assertEquals(404, request("GET", moviePath, mapOf("Range" to "bytes=0-9")).status)
        assertTrue("moving one child must not mark root lost", lost.isEmpty())
        assertEquals(206, request("GET", secondPath, mapOf("Range" to "bytes=0-9")).status)

        // Withdrawing Dropbox invalidates its URLs while phone keeps working.
        server.publish(roots.drop(1), removed = listOf("dropbox-1"))
        assertNull(library.media(secondMovie.token!!))
        assertNotNull(library.media(phoneFile.token!!))
        assertEquals(404, request("GET", secondPath, mapOf("Range" to "bytes=0-9")).status)
        assertEquals(206, request("GET", phonePath, mapOf("Range" to "bytes=0-9")).status)

        // Stopping the server invalidates remaining URLs.
        server.stop()
        val failedAfterStop = runCatching { request("GET", phonePath, mapOf("Range" to "bytes=0-9")) }
        assertTrue("stale URL must fail after stop", failedAfterStop.isFailure || failedAfterStop.getOrNull()?.status == 404)
    }

    @Test
    fun `block cache removeSource evicts only target source`() {
        val cache = BlockCache()
        cache.put(BlockKey("dropbox-1", "a", "v1", 0), ByteArray(100))
        cache.put(BlockKey("phone-1", "b", "v1", 0), ByteArray(50))
        cache.removeSource("dropbox-1")
        assertNull(cache.get(BlockKey("dropbox-1", "a", "v1", 0)))
        assertNotNull(cache.get(BlockKey("phone-1", "b", "v1", 0)))
        assertEquals(50, cache.sizeBytes)
    }
}
