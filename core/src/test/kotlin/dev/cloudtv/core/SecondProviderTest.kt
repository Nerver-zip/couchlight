package dev.cloudtv.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer as MockHttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A provider unlike Drive: JSON posts, cursors, paths as ids, temporary links and its own error
 * code. It proves that a new provider needs an adapter and no change anywhere else.
 */
class SecondProviderTest {
    private class PathApi(tokens: AccessTokens, private val base: String) : CloudApi {
        override val http = CloudHttp(tokens, maxRetries = 2, backoffMs = 1) { status, body ->
            if (status == 409 && "not_found" in body) CloudHttp.Failure.GONE else null
        }

        override fun children(folderId: String): List<CloudFile> {
            val files = ArrayList<CloudFile>()
            var page = post("/list", """{"path":"$folderId"}""")
            while (true) {
                (page["entries"] as JsonArray).mapTo(files) { parse(it as JsonObject) }
                val cursor = page.text("cursor") ?: return files
                page = post("/list/continue", """{"cursor":"$cursor"}""")
            }
        }

        override fun file(id: String) = parse(post("/metadata", """{"path":"$id"}"""))

        override fun content(id: String) =
            CloudRequest(post("/link", """{"path":"$id"}""").text("link")!!, authorized = false)

        override fun account(): String? = null

        private fun post(path: String, body: String) = http.json(CloudRequest(base + path, body = body))

        private fun parse(file: JsonObject): CloudFile {
            val folder = file.text("tag") == "folder"
            val name = file.text("name")!!
            return CloudFile(MediaEntry(file.text("path")!!, name, "", folder, file.text("size")?.toLong()), file.text("rev").orEmpty())
        }

        private fun JsonObject.text(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull
    }

    private val size = (4L shl 30) + 12_345
    private val links = AtomicInteger()
    private val linkRequests = CopyOnWriteArrayList<HttpExchange>()
    private var goodLinks = 1
    private var gone = false

    private val origin = MockHttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { exchange ->
            try {
                answer(exchange)
            } catch (_: IOException) {
                // The client disconnected.
            } finally {
                exchange.close()
            }
        }
        start()
    }
    private val base = "http://127.0.0.1:${origin.address.port}"
    private val lost = CopyOnWriteArrayList<String>()
    private val phone = FakeSource(mapOf(null to Listing(listOf(MediaEntry("p1", "phone.mp4", "video/mp4", false, 3_000))))) { VirtualReader(3_000) }
    private val roots = listOf(SharedRoot("cloud", "Trips", CloudSource("/trips", PathApi({ "secret" }, base))), SharedRoot("phone", "Camera", phone))
    private val library = Library(roots, "Movies", ByteArray(32))
    private val server = MediaServer(loopback, "uuid", "Phone", "0.1", library, onAccessLost = lost::add)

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

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        if (path.startsWith("/temporary/")) {
            linkRequests += exchange
            // Every link stops working after the first request.
            if (path.substringAfterLast('/').toInt() < goodLinks) return exchange.reply(410, "expired")
            val (first, last) = Regex("bytes=(\\d+)-(\\d+)").matchEntire(exchange.requestHeaders.getFirst("Range"))!!.destructured
            exchange.responseHeaders["Content-Range"] = "bytes $first-$last/$size"
            exchange.sendResponseHeaders(206, last.toLong() - first.toLong() + 1)
            exchange.responseBody.write(expectedBytes(first.toLong(), (last.toLong() - first.toLong() + 1).toInt()))
            return
        }
        assertEquals("Bearer secret", exchange.requestHeaders.getFirst("Authorization"))
        val body = exchange.requestBody.readBytes().decodeToString()
        if (gone) return exchange.reply(409, """{"error_summary":"path/not_found/"}""")
        val movie = """{"tag":"file","path":"/trips/ice land.mkv","name":"ice land.mkv","size":"$size","rev":"r1"}"""
        when (path) {
            "/list" -> exchange.reply(200, """{"entries":[{"tag":"folder","path":"/trips/2025","name":"2025"}],"cursor":"c1"}""")
            "/list/continue" -> exchange.reply(200, if ("c1" in body) """{"entries":[$movie]}""" else "{}")
            "/metadata" -> exchange.reply(200, movie)
            "/link" -> exchange.reply(200, """{"link":"$base/temporary/${links.incrementAndGet()}"}""")
            else -> exchange.reply(404, "")
        }
    }

    private fun fetch(node: LibraryNode, range: String) =
        RawClient(server.baseUrl.substringAfterLast(':').toInt()).use {
            it.exchange("GET", server.mediaUrl(node).substringAfter(server.baseUrl), mapOf("Range" to range))
        }

    private fun folder(title: String) = library.children("0").single { it.title == title }

    @Test
    fun `serves another kind of provider next to the phone`() {
        assertEquals(listOf("Trips", "Camera"), library.children("0").map { it.title })
        val trips = library.children(folder("Trips").id)
        assertEquals(listOf("2025", "ice land.mkv"), trips.map { it.title })
        val first = (4L shl 30) + 5
        val response = fetch(trips[1], "bytes=$first-${first + 999}")
        assertEquals(206, response.status)
        assertArrayEquals(expectedBytes(first, 1000), response.body)
        assertTrue("the login stays with the provider", linkRequests.none { "Authorization" in it.requestHeaders })
        assertArrayEquals(expectedBytes(0, 3_000), fetch(library.children(folder("Camera").id).single(), "bytes=0-").body)
    }

    @Test
    fun `asks for a new link when the old one expired`() {
        goodLinks = 3
        val movie = library.children(folder("Trips").id)[1]
        assertArrayEquals(expectedBytes(0, 1000), fetch(movie, "bytes=0-999").body)
        assertEquals(3, links.get())
    }

    @Test
    fun `losing one source leaves the others alone`() {
        val trips = folder("Trips")
        val movie = library.children(trips.id)[1]
        val camera = library.children(folder("Camera").id).single()
        gone = true
        assertEquals(404, fetch(movie, "bytes=0-9").status)
        assertEquals(listOf("cloud"), lost.toList())
        server.publish(roots.drop(1), removed = listOf("cloud"))
        assertNull(library.media(movie.token!!))
        assertNull(library.node(trips.id))
        assertNotNull("the address of a video that stays is kept", library.media(camera.token!!))
        assertEquals("a single source needs no folder of its own", listOf("phone.mp4"), library.children("0").map { it.title })
    }

    @Test
    fun `a source that fails while browsing is named`() {
        val trips = folder("Trips")
        gone = true
        assertEquals("cloud", assertThrows(SourceLostException::class.java) { library.children(trips.id) }.sourceId)
    }

    @Test
    fun `reports what is watched and by whom`() {
        assertEquals(Viewer.NONE, server.viewer)
        assertNull(server.playback)
        RawClient(server.baseUrl.substringAfterLast(':').toInt()).use {
            it.exchange("GET", "/device.xml", mapOf("User-Agent" to "Microsoft-Windows/10.0 UPnP/1.0"))
            assertEquals("reading the description is not watching", Viewer.NONE, server.viewer)
            it.exchange("GET", "/device.xml", mapOf("User-Agent" to "Linux/4 UPnP/1.0 LGE WebOS TV"))
        }
        assertEquals(Viewer.LG_TV, server.viewer)
    }
}
