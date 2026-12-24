package dev.cloudtv.core

import java.io.IOException

/** One step of a conversation with a renderer. Carries no addresses, names, ids or URLs. */
data class TraceEvent(
    val kind: Kind,
    val status: Int = 0,
    val client: String = "",
    val detail: String = "",
    val transfer: TransferEvent? = null,
) {
    enum class Kind { SEARCH, DESCRIPTION, CONTROL, EVENT, MEDIA, OTHER }
}

/** Who has found this server so far. Televisions do not say when they leave. */
enum class Viewer { NONE, DEVICE, LG_TV }

/** Ties discovery, browsing and streaming together for one library on one network. */
class MediaServer(
    private val lan: Lan,
    uuid: String,
    friendlyName: String,
    private val version: String,
    private val library: Library,
    private val onTrace: (TraceEvent) -> Unit = {},
    onAccessLost: (sourceId: String) -> Unit = {},
) {
    private val description = Upnp.deviceDescription(uuid, friendlyName, version)
    private val serverName = "Android/1.0 UPnP/1.0 CloudTvBridge/$version"
    private val cache = BlockCache()
    private val monitor = PlaybackMonitor()
    private val media = MediaHandler(
        library::media,
        cache,
        onTransfer = { onTrace(TraceEvent(TraceEvent.Kind.MEDIA, it.status, transfer = it)) },
        onAccessLost = onAccessLost,
        monitor = monitor,
    )
    private val control = ControlHandler(library, ::mediaUrl, onAccessLost)
    private val events = Eventing(lan) { service ->
        if (service == Upnp.CONTENT_DIRECTORY) listOf("SystemUpdateID" to library.updateId.toString())
        else listOf("SourceProtocolInfo" to Upnp.sourceProtocolInfo, "SinkProtocolInfo" to "", "CurrentConnectionIDs" to "0")
    }
    private val http = HttpServer(lan.address, lan::contains, serverName, ::route)
    private val ssdp: SsdpServer

    init {
        try {
            http.start()
        } catch (e: IOException) {
            media.stop()
            events.stop()
            throw e
        }
        ssdp = SsdpServer(lan, SsdpMessages(uuid, "$baseUrl/device.xml", serverName)) {
            onTrace(TraceEvent(TraceEvent.Kind.SEARCH))
        }
    }

    @Volatile
    var viewer = Viewer.NONE
        private set

    /** What is being watched right now, or null. */
    val playback: Playback? get() = monitor.current()

    /** Time since somebody last watched or browsed. */
    val idleMillis: Long get() = monitor.idleMillis()

    val baseUrl: String get() = "http://${lan.address.hostAddress}:${http.port}"

    fun mediaUrl(node: LibraryNode): String = "$baseUrl/m/${node.token}.${VideoTypes.extensionFor(node.mimeType!!)}"

    /** Makes the server visible. HTTP already answers by now, so the location is never dead. */
    @Throws(IOException::class)
    fun start() {
        try {
            ssdp.start()
        } catch (e: IOException) {
            stop()
            throw e
        }
    }

    /** Changes what is shared while the server runs. Streams of sources that stay are not disturbed. */
    fun publish(roots: List<SharedRoot>, removed: Collection<String>) {
        library.publish(roots)
        removed.forEach(media::withdraw)
        events.publish(Upnp.CONTENT_DIRECTORY)
    }

    /** Withdraws the device, closes every connection and invalidates every URL. */
    fun stop() {
        ssdp.stop()
        http.stop()
        media.stop()
        events.stop()
    }

    private fun route(request: HttpRequest): HttpResponse {
        val client = clientKind(request.header("user-agent"))
        val path = request.path
        if (path.startsWith("/m/")) {
            val response = media.handle(request, path.removePrefix("/m/").substringBefore('.'))
            if (response.status !in 200..299) {
                onTrace(TraceEvent(TraceEvent.Kind.MEDIA, response.status, client, request.method))
            }
            return response
        }
        val (kind, detail, response) = when (path) {
            "/device.xml" -> document("device", request, description)
            "/upnp/cds.xml" -> document("cds", request, Upnp.contentDirectoryScpd)
            "/upnp/cms.xml" -> document("cms", request, Upnp.connectionManagerScpd)
            "/upnp/cds/control" -> controlled(Upnp.CONTENT_DIRECTORY, request)
            "/upnp/cms/control" -> controlled(Upnp.CONNECTION_MANAGER, request)
            "/upnp/cds/event" -> Triple(TraceEvent.Kind.EVENT, request.method, events.handle(Upnp.CONTENT_DIRECTORY, request))
            "/upnp/cms/event" -> Triple(TraceEvent.Kind.EVENT, request.method, events.handle(Upnp.CONNECTION_MANAGER, request))
            else -> Triple(TraceEvent.Kind.OTHER, request.method, HttpResponse(404))
        }
        val browsing = detail.endsWith("BrowseDirectChildren")
        if (browsing) monitor.browsed()
        // Any computer on the network reads the description, so only browsing counts for those.
        if (client == "lg") viewer = Viewer.LG_TV else if (browsing && viewer == Viewer.NONE) viewer = Viewer.DEVICE
        onTrace(TraceEvent(kind, response.status, client, detail))
        return response
    }

    private fun document(name: String, request: HttpRequest, xml: String): Triple<TraceEvent.Kind, String, HttpResponse> =
        Triple(
            TraceEvent.Kind.DESCRIPTION,
            name,
            if (request.method == "GET" || request.method == "HEAD") HttpResponse.text(200, XML, xml)
            else HttpResponse(405, listOf("Allow" to "GET, HEAD")),
        )

    private fun controlled(service: String, request: HttpRequest): Triple<TraceEvent.Kind, String, HttpResponse> {
        if (request.method != "POST") {
            return Triple(TraceEvent.Kind.CONTROL, request.method, HttpResponse(405, listOf("Allow" to "POST")))
        }
        val call = try {
            Soap.parse(request.body, request.header("soapaction"))
        } catch (_: SoapFormatException) {
            return Triple(TraceEvent.Kind.CONTROL, "malformed", HttpResponse(400))
        }
        val before = library.updateId
        val (status, body) = control.handle(service, call)
        if (library.updateId != before) events.publish(Upnp.CONTENT_DIRECTORY)
        val known = call.action.takeIf { it in KNOWN_ACTIONS } ?: "unknown"
        val flag = call.arguments["BrowseFlag"]?.trim()?.takeIf { it == "BrowseMetadata" || it == "BrowseDirectChildren" }
        return Triple(
            TraceEvent.Kind.CONTROL,
            if (flag != null) "$known/$flag" else known,
            HttpResponse.text(status, XML, body, listOf("EXT" to "")),
        )
    }

    private fun clientKind(userAgent: String?): String {
        val agent = userAgent.orEmpty()
        return when {
            agent.contains("webos", ignoreCase = true) || LG.containsMatchIn(agent) -> "lg"
            agent.isEmpty() -> "none"
            else -> "other"
        }
    }

    private companion object {
        const val XML = "text/xml; charset=\"utf-8\""
        val LG = Regex("\\bLGE?\\b")
        val KNOWN_ACTIONS = setOf(
            "Browse", "Search", "GetSearchCapabilities", "GetSortCapabilities", "GetSystemUpdateID",
            "GetProtocolInfo", "GetCurrentConnectionIDs", "GetCurrentConnectionInfo",
        )
    }
}
