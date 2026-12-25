package dev.cloudtv.core

import java.io.ByteArrayInputStream
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element

class UpnpTest {
    private fun video(id: String, title: String, size: Long? = 5_000_000_000, mime: String = "video/mp4") =
        MediaEntry(id, title, mime, isContainer = false, size = size)

    private fun folder(id: String, title: String) = MediaEntry(id, title, "dir", isContainer = true)

    private val hostile = "Ação <b>&\"'\u0001\uD83C\uDFAC.mp4"
    private val tree = mutableMapOf<String?, Listing>(
        null to Listing(listOf(folder("sub", "Séries"), video("doc-a", hostile), video("doc-b", "same.mkv"), video("doc-c", "same.mkv"), MediaEntry("txt", "notes.txt", "text/plain", false))),
        "sub" to Listing(listOf(folder("sub", "loop"), video("doc-d", "d.mp4", size = null))),
    )
    private val source = FakeSource(tree) { VirtualReader(5_000_000_000) }
    private var now = 0L
    private val traces = CopyOnWriteArrayList<TraceEvent>()
    private val lost = AtomicInteger()
    private val library = Library(listOf(SharedRoot("s", "Movies", source)), "Filmes", ByteArray(32) { 7 }, clock = { now })
    private val server = MediaServer(loopback, UUID, "Fone & Cia", "0.1", library, traces::add, { lost.incrementAndGet() })
    private val port = server.baseUrl.substringAfterLast(':').toInt()

    @After
    fun stop() = server.stop()

    private fun xml(text: String): Document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(ByteArrayInputStream(text.toByteArray()))

    private fun Document.all(name: String): List<Element> =
        getElementsByTagNameNS("*", name).let { list -> (0 until list.length).map { list.item(it) as Element } }

    private fun soap(service: String, action: String, arguments: Map<String, String> = emptyMap(), path: String = "/upnp/cds/control"): RawResponse {
        val body = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>" +
            "<u:$action xmlns:u=\"$service\">" + arguments.entries.joinToString("") { "<${it.key}>${xmlEscape(it.value)}</${it.key}>" } +
            "</u:$action></s:Body></s:Envelope>"
        return RawClient(port).use {
            it.exchange("POST", path, mapOf("SOAPACTION" to "\"$service#$action\"", "User-Agent" to "Linux/4 UPnP/1.0 LGE WebOS TV"), body.toByteArray())
        }
    }

    private class Page(val document: Document, val returned: Int, val total: Int)

    private fun browse(id: String, flag: String = "BrowseDirectChildren", start: Int = 0, count: Int = 0, sort: String = ""): Page {
        val response = soap(
            Upnp.CONTENT_DIRECTORY, "Browse",
            mapOf("ObjectID" to id, "BrowseFlag" to flag, "Filter" to "*", "StartingIndex" to "$start", "RequestedCount" to "$count", "SortCriteria" to sort),
        )
        assertEquals(200, response.status)
        val outer = xml(response.text)
        return Page(xml(outer.all("Result").single().textContent), outer.all("NumberReturned").single().textContent.toInt(), outer.all("TotalMatches").single().textContent.toInt())
    }

    private fun errorCode(response: RawResponse): String {
        assertEquals(500, response.status)
        return xml(response.text).all("errorCode").single().textContent
    }

    @Test
    fun `descriptions are well formed and every advertised action works`() {
        val device = RawClient(port).use { it.exchange("GET", "/device.xml") }
        val document = xml(device.text)
        assertEquals("Fone & Cia", document.all("friendlyName").single().textContent)
        assertEquals("uuid:$UUID", document.all("UDN").single().textContent)
        for (service in document.all("service")) {
            fun text(name: String) = service.getElementsByTagNameNS("*", name).item(0).textContent
            val scpd = xml(RawClient(port).use { it.exchange("GET", text("SCPDURL")) }.text)
            val variables = scpd.all("stateVariable").map { it.getElementsByTagNameNS("*", "name").item(0).textContent }.toSet()
            assertTrue(variables.containsAll(scpd.all("relatedStateVariable").map { it.textContent }))
            for (action in scpd.all("action")) {
                val name = action.getElementsByTagNameNS("*", "name").item(0).textContent
                val arguments = mapOf("ObjectID" to "0", "BrowseFlag" to "BrowseMetadata", "ConnectionID" to "0")
                val response = soap(text("serviceType"), name, arguments, text("controlURL"))
                assertEquals(name, 200, response.status)
                val expected = action.getElementsByTagNameNS("*", "argument").let { l -> (0 until l.length).map { l.item(it) as Element } }
                    .filter { it.getElementsByTagNameNS("*", "direction").item(0).textContent == "out" }
                    .map { it.getElementsByTagNameNS("*", "name").item(0).textContent }
                val answer = xml(response.text).all(name + "Response").single()
                val actual = (0 until answer.childNodes.length).map { answer.childNodes.item(it).localName }
                assertEquals(name, expected, actual)
            }
        }
    }

    @Test
    fun `browses one level with correct ids, escaping and resources`() {
        assertEquals(0, source.lists.get())
        val page = browse("0")
        assertEquals(1, source.lists.get())
        assertEquals("text file is hidden", 4, page.total)
        assertEquals(4, page.returned)
        val titles = page.document.all("title").map { it.textContent }
        assertEquals(listOf("Séries", "Ação <b>&\"'\uD83C\uDFAC.mp4", "same.mkv", "same.mkv"), titles)
        val items = page.document.all("item")
        assertTrue(items.all { it.getAttribute("parentID") == "0" })
        assertEquals("duplicate names stay distinct", 3, items.map { it.getAttribute("id") }.toSet().size)
        assertFalse(page.document.all("res").any { "doc-" in it.textContent })

        val resource = page.document.all("res").first()
        assertEquals("5000000000", resource.getAttribute("size"))
        assertEquals("http-get:*:video/mp4:" + Dlna.CONTENT_FEATURES, resource.getAttribute("protocolInfo"))
        assertEquals("video/x-matroska", page.document.all("res")[1].getAttribute("protocolInfo").split(':')[2])

        val path = resource.textContent.removePrefix(server.baseUrl)
        val media = RawClient(port).use { it.exchange("GET", path, mapOf("Range" to "bytes=4999999999-", "getcontentFeatures.dlna.org" to "1")) }
        assertEquals(206, media.status)
        assertArrayEquals(expectedBytes(4_999_999_999, 1), media.body)
        assertEquals("advertised and served features agree", resource.getAttribute("protocolInfo").substringAfter("video/mp4:"), media.headers["contentfeatures.dlna.org"])
    }

    @Test
    fun `metadata agrees with listings`() {
        val root = browse("0", "BrowseMetadata").document.all("container").single()
        assertEquals("0", root.getAttribute("id"))
        assertEquals("-1", root.getAttribute("parentID"))
        val sub = browse("0").document.all("container").single().getAttribute("id")
        val item = browse(sub).document.all("item").single()
        assertEquals("unknown size is omitted", "", item.getElementsByTagNameNS("*", "res").item(0).let { (it as Element).getAttribute("size") })
        val metadata = browse(item.getAttribute("id"), "BrowseMetadata").document.all("item").single()
        assertEquals(sub, metadata.getAttribute("parentID"))
        assertEquals(item.textContent, metadata.textContent)
    }

    @Test
    fun `pages do not overlap and stop at the end`() {
        val all = browse("0").document.all("title").size
        val seen = (0 until all).flatMap { browse("0", start = it, count = 1).document.let { d -> d.all("item") + d.all("container") } }.map { it.getAttribute("id") }
        assertEquals(all, seen.toSet().size)
        val past = browse("0", start = 99, count = 5)
        assertEquals(0, past.returned)
        assertEquals(all, past.total)
        assertEquals(listOf("same.mkv", "same.mkv", "Séries", "Ação <b>&\"'\uD83C\uDFAC.mp4").sortedWith(String.CASE_INSENSITIVE_ORDER), browse("0", sort = "+dc:title").document.all("title").map { it.textContent })
    }

    @Test
    fun `a folder that contains itself is listed lazily`() {
        val sub = browse("0").document.all("container").single().getAttribute("id")
        repeat(3) { assertEquals(sub, browse(sub).document.all("container").single().getAttribute("id")) }
        assertEquals("two levels, each listed once", 2, source.lists.get())
    }

    @Test
    fun `changes raise the update id and incomplete listings are not kept`() {
        val before = library.updateId
        browse("0")
        tree[null] = Listing(listOf(video("doc-z", "z.mp4")), loading = true)
        assertEquals("snapshot keeps pages consistent", 4, browse("0").total)
        now += 60_000
        assertEquals(1, browse("0").total)
        assertTrue(library.updateId > before)
        val lists = source.lists.get()
        browse("0")
        assertEquals(lists + 1, source.lists.get())
    }

    @Test
    fun `reports UPnP errors`() {
        val cds = Upnp.CONTENT_DIRECTORY
        assertEquals("701", errorCode(soap(cds, "Browse", mapOf("ObjectID" to "nope", "BrowseFlag" to "BrowseMetadata"))))
        assertEquals("402", errorCode(soap(cds, "Browse", mapOf("ObjectID" to "0", "BrowseFlag" to "Everything"))))
        assertEquals("402", errorCode(soap(cds, "Browse", mapOf("ObjectID" to "0", "BrowseFlag" to "BrowseMetadata", "StartingIndex" to "-1"))))
        assertEquals("401", errorCode(soap(cds, "Search")))
        assertEquals("401", errorCode(soap(cds, "DestroyObject")))
        assertEquals("706", errorCode(soap(Upnp.CONNECTION_MANAGER, "GetCurrentConnectionInfo", mapOf("ConnectionID" to "9"), "/upnp/cms/control")))
        tree.remove(null)
        assertEquals("720", errorCode(soap(cds, "Browse", mapOf("ObjectID" to "0", "BrowseFlag" to "BrowseDirectChildren"))))
    }

    @Test
    fun `refuses document types, other encodings and mismatched actions`() {
        val bomb = "<!DOCTYPE x [<!ENTITY a SYSTEM \"file:///etc/hostname\">]><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:Browse xmlns:u=\"${Upnp.CONTENT_DIRECTORY}\"><ObjectID>&a;</ObjectID></u:Browse></s:Body></s:Envelope>"
        for (body in listOf(bomb.toByteArray(), bomb.toByteArray(Charsets.UTF_16), "not xml".toByteArray(), "<a/>".toByteArray())) {
            assertEquals(400, RawClient(port).use { it.exchange("POST", "/upnp/cds/control", body = body) }.status)
            assertThrows(SoapFormatException::class.java) { Soap.parse(body, null) }
        }
        val fine = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:Browse xmlns:u=\"x\"/></s:Body></s:Envelope>".toByteArray()
        assertThrows(SoapFormatException::class.java) { Soap.parse(fine, "\"x#Other\"") }
        assertEquals("Browse", Soap.parse(fine, "\"x#Browse\"").action)
        assertEquals("Browse", Soap.parse(fine, null).action)
    }

    @Test
    fun `ids survive a restart but media urls do not`() {
        browse("0")
        val first = library.children("0").first { !it.isContainer }
        val again = Library(listOf(SharedRoot("s", "Movies", source)), "Filmes", ByteArray(32) { 7 })
        val second = again.children("0").first { !it.isContainer }
        assertEquals(first.id, second.id)
        assertNotEquals(first.token, second.token)
        assertNull(again.media(first.token!!))
        assertNotNull(library.media(first.token))
        val other = Library(listOf(SharedRoot("s", "Movies", source)), "Filmes", ByteArray(32) { 8 })
        assertNotEquals(first.id, other.children("0").first { !it.isContainer }.id)
    }

    @Test
    fun `publishes only what was selected`() {
        val chosen = Library(listOf(SharedRoot("s", "Movies", source, only = listOf(video("doc-b", "one.mp4")))), "Filmes", ByteArray(32))
        assertEquals(listOf("one.mp4"), chosen.children("0").map { it.title })
        assertEquals("nothing is listed at the source", 0, source.lists.get())
    }

    @Test
    fun `subscribers get an initial event and foreign callbacks are refused`() {
        ServerSocket(0, 1, loopback.address).use { listener ->
            listener.soTimeout = 5_000
            val subscribe = mapOf("NT" to "upnp:event", "CALLBACK" to "<http://127.0.0.1:${listener.localPort}/cb>")
            val response = RawClient(port).use { it.exchange("SUBSCRIBE", "/upnp/cds/event", subscribe) }
            assertEquals(200, response.status)
            val sid = response.headers.getValue("sid")
            val event = listener.accept().use { socket ->
                val bytes = ByteArray(4096)
                var count = 0
                while ("</e:propertyset>" !in String(bytes, 0, count)) count += socket.getInputStream().read(bytes, count, bytes.size - count)
                socket.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                String(bytes, 0, count)
            }
            assertTrue(event.startsWith("NOTIFY /cb HTTP/1.1"))
            assertTrue("SID: $sid" in event && "SEQ: 0" in event && "<SystemUpdateID>" in event)
            assertEquals(200, RawClient(port).use { it.exchange("SUBSCRIBE", "/upnp/cds/event", mapOf("SID" to sid)) }.status)
            assertEquals(200, RawClient(port).use { it.exchange("UNSUBSCRIBE", "/upnp/cds/event", mapOf("SID" to sid)) }.status)
            assertEquals(412, RawClient(port).use { it.exchange("UNSUBSCRIBE", "/upnp/cds/event", mapOf("SID" to sid)) }.status)
        }
        val foreign = mapOf("NT" to "upnp:event", "CALLBACK" to "<http://192.0.2.1:80/>")
        assertEquals(412, RawClient(port).use { it.exchange("SUBSCRIBE", "/upnp/cds/event", foreign) }.status)
    }

    @Test
    fun `stopping right after an event does not crash the process`() {
        val crashes = CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes += e }
        try {
            val eventing = Eventing(loopback) { emptyList() }
            val subscribe = HttpRequest("SUBSCRIBE", "/", mapOf("nt" to "upnp:event", "callback" to "<http://127.0.0.1:9/>"), ByteArray(0), loopback.address)
            assertEquals(200, eventing.handle("cds", subscribe).status)
            Thread.sleep(20)
            eventing.stop()
            Thread.sleep(300)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
        assertEquals(emptyList<Throwable>(), crashes.toList())
    }

    @Test
    fun `traces carry no names, ids, urls or addresses`() {
        browse("0")
        val token = library.children("0").first { !it.isContainer }.token
        RawClient(port).use { it.exchange("GET", "/m/$token.mp4", mapOf("Range" to "bytes=0-9")) }
        assertTrue(waitUntil { traces.any { it.kind == TraceEvent.Kind.MEDIA } })
        val text = traces.joinToString()
        assertTrue("client=lg" in text)
        for (secret in listOf("doc-", "same", "Séries", token!!, "127.0.0.1", "http://")) assertFalse(secret, secret in text)
    }

    private companion object {
        const val UUID = "00000000-0000-4000-8000-000000000001"
    }
}
