package dev.cloudtv.core

import java.io.IOException

/** Names shared by descriptions, control and discovery. */
object Upnp {
    const val DEVICE = "urn:schemas-upnp-org:device:MediaServer:1"
    const val CONTENT_DIRECTORY = "urn:schemas-upnp-org:service:ContentDirectory:1"
    const val CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:1"

    fun deviceDescription(uuid: String, friendlyName: String, version: String): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:dlna="urn:schemas-dlna-org:device-1-0">
        <specVersion><major>1</major><minor>0</minor></specVersion>
        <device>
        <deviceType>$DEVICE</deviceType>
        <friendlyName>${xmlEscape(friendlyName)}</friendlyName>
        <manufacturer>Cloud TV Bridge</manufacturer>
        <modelDescription>UPnP media server for user-selected videos</modelDescription>
        <modelName>Cloud TV Bridge</modelName>
        <modelNumber>${xmlEscape(version)}</modelNumber>
        <UDN>uuid:$uuid</UDN>
        <dlna:X_DLNADOC>DMS-1.50</dlna:X_DLNADOC>
        <serviceList>
        <service>
        <serviceType>$CONTENT_DIRECTORY</serviceType>
        <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
        <SCPDURL>/upnp/cds.xml</SCPDURL>
        <controlURL>/upnp/cds/control</controlURL>
        <eventSubURL>/upnp/cds/event</eventSubURL>
        </service>
        <service>
        <serviceType>$CONNECTION_MANAGER</serviceType>
        <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
        <SCPDURL>/upnp/cms.xml</SCPDURL>
        <controlURL>/upnp/cms/control</controlURL>
        <eventSubURL>/upnp/cms/event</eventSubURL>
        </service>
        </serviceList>
        </device>
        </root>
    """.trimIndent()

    private class Argument(val name: String, val isInput: Boolean, val variable: String)

    private fun input(name: String, variable: String) = Argument(name, true, variable)
    private fun output(name: String, variable: String) = Argument(name, false, variable)

    private fun scpd(actions: Map<String, List<Argument>>, variables: List<Triple<String, String, Boolean>>, enums: Map<String, List<String>> = emptyMap()) = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">")
        append("<specVersion><major>1</major><minor>0</minor></specVersion><actionList>")
        actions.forEach { (name, arguments) ->
            append("<action><name>").append(name).append("</name><argumentList>")
            arguments.forEach {
                append("<argument><name>").append(it.name).append("</name><direction>").append(if (it.isInput) "in" else "out")
                append("</direction><relatedStateVariable>").append(it.variable).append("</relatedStateVariable></argument>")
            }
            append("</argumentList></action>")
        }
        append("</actionList><serviceStateTable>")
        variables.forEach { (name, type, evented) ->
            append("<stateVariable sendEvents=\"").append(if (evented) "yes" else "no").append("\"><name>").append(name)
            append("</name><dataType>").append(type).append("</dataType>")
            enums[name]?.let { values ->
                append("<allowedValueList>")
                values.forEach { append("<allowedValue>").append(it).append("</allowedValue>") }
                append("</allowedValueList>")
            }
            append("</stateVariable>")
        }
        append("</serviceStateTable></scpd>")
    }

    val contentDirectoryScpd: String = scpd(
        linkedMapOf(
            "GetSearchCapabilities" to listOf(output("SearchCaps", "SearchCapabilities")),
            "GetSortCapabilities" to listOf(output("SortCaps", "SortCapabilities")),
            "GetSystemUpdateID" to listOf(output("Id", "SystemUpdateID")),
            "Browse" to listOf(
                input("ObjectID", "A_ARG_TYPE_ObjectID"),
                input("BrowseFlag", "A_ARG_TYPE_BrowseFlag"),
                input("Filter", "A_ARG_TYPE_Filter"),
                input("StartingIndex", "A_ARG_TYPE_Index"),
                input("RequestedCount", "A_ARG_TYPE_Count"),
                input("SortCriteria", "A_ARG_TYPE_SortCriteria"),
                output("Result", "A_ARG_TYPE_Result"),
                output("NumberReturned", "A_ARG_TYPE_Count"),
                output("TotalMatches", "A_ARG_TYPE_Count"),
                output("UpdateID", "A_ARG_TYPE_UpdateID"),
            ),
        ),
        listOf(
            Triple("SearchCapabilities", "string", false),
            Triple("SortCapabilities", "string", false),
            Triple("SystemUpdateID", "ui4", true),
            Triple("A_ARG_TYPE_ObjectID", "string", false),
            Triple("A_ARG_TYPE_BrowseFlag", "string", false),
            Triple("A_ARG_TYPE_Filter", "string", false),
            Triple("A_ARG_TYPE_Index", "ui4", false),
            Triple("A_ARG_TYPE_Count", "ui4", false),
            Triple("A_ARG_TYPE_SortCriteria", "string", false),
            Triple("A_ARG_TYPE_Result", "string", false),
            Triple("A_ARG_TYPE_UpdateID", "ui4", false),
        ),
        mapOf("A_ARG_TYPE_BrowseFlag" to listOf("BrowseMetadata", "BrowseDirectChildren")),
    )

    val connectionManagerScpd: String = scpd(
        linkedMapOf(
            "GetProtocolInfo" to listOf(output("Source", "SourceProtocolInfo"), output("Sink", "SinkProtocolInfo")),
            "GetCurrentConnectionIDs" to listOf(output("ConnectionIDs", "CurrentConnectionIDs")),
            "GetCurrentConnectionInfo" to listOf(
                input("ConnectionID", "A_ARG_TYPE_ConnectionID"),
                output("RcsID", "A_ARG_TYPE_RcsID"),
                output("AVTransportID", "A_ARG_TYPE_AVTransportID"),
                output("ProtocolInfo", "A_ARG_TYPE_ProtocolInfo"),
                output("PeerConnectionManager", "A_ARG_TYPE_ConnectionManager"),
                output("PeerConnectionID", "A_ARG_TYPE_ConnectionID"),
                output("Direction", "A_ARG_TYPE_Direction"),
                output("Status", "A_ARG_TYPE_ConnectionStatus"),
            ),
        ),
        listOf(
            Triple("SourceProtocolInfo", "string", true),
            Triple("SinkProtocolInfo", "string", true),
            Triple("CurrentConnectionIDs", "string", true),
            Triple("A_ARG_TYPE_ConnectionStatus", "string", false),
            Triple("A_ARG_TYPE_ConnectionManager", "string", false),
            Triple("A_ARG_TYPE_Direction", "string", false),
            Triple("A_ARG_TYPE_ProtocolInfo", "string", false),
            Triple("A_ARG_TYPE_ConnectionID", "i4", false),
            Triple("A_ARG_TYPE_AVTransportID", "i4", false),
            Triple("A_ARG_TYPE_RcsID", "i4", false),
        ),
        mapOf(
            "A_ARG_TYPE_ConnectionStatus" to listOf("OK", "ContentFormatMismatch", "InsufficientBandwidth", "UnreliableChannel", "Unknown"),
            "A_ARG_TYPE_Direction" to listOf("Input", "Output"),
        ),
    )

    val sourceProtocolInfo: String = VideoTypes.advertised.joinToString(",", transform = Dlna::protocolInfo)
}

private class UpnpError(val code: Int, description: String) : Exception(description)

/** Answers SOAP control requests. Returns the HTTP status and body. */
class ControlHandler(
    private val library: Library,
    private val mediaUrl: (LibraryNode) -> String,
    private val onAccessLost: (sourceId: String) -> Unit = {},
) {
    fun handle(service: String, call: SoapCall): Pair<Int, String> = try {
        if (call.service != service) throw UpnpError(401, "Invalid Action")
        val values = when (service) {
            Upnp.CONTENT_DIRECTORY -> contentDirectory(call)
            else -> connectionManager(call)
        }
        200 to Soap.response(service, call.action, values)
    } catch (e: UpnpError) {
        500 to Soap.fault(e.code, e.message!!)
    } catch (e: SourceLostException) {
        onAccessLost(e.sourceId)
        500 to Soap.fault(720, "Cannot process the request")
    } catch (_: IOException) {
        500 to Soap.fault(720, "Cannot process the request")
    }

    private fun contentDirectory(call: SoapCall): List<Pair<String, String>> = when (call.action) {
        "Browse" -> browse(call)
        "GetSearchCapabilities" -> listOf("SearchCaps" to "")
        "GetSortCapabilities" -> listOf("SortCaps" to "dc:title")
        "GetSystemUpdateID" -> listOf("Id" to library.updateId.toString())
        else -> throw UpnpError(401, "Invalid Action")
    }

    private fun connectionManager(call: SoapCall): List<Pair<String, String>> = when (call.action) {
        "GetProtocolInfo" -> listOf("Source" to Upnp.sourceProtocolInfo, "Sink" to "")
        "GetCurrentConnectionIDs" -> listOf("ConnectionIDs" to "0")
        "GetCurrentConnectionInfo" -> {
            if (call.arguments["ConnectionID"]?.trim() != "0") throw UpnpError(706, "Invalid connection reference")
            listOf(
                "RcsID" to "-1", "AVTransportID" to "-1", "ProtocolInfo" to "", "PeerConnectionManager" to "",
                "PeerConnectionID" to "-1", "Direction" to "Output", "Status" to "OK",
            )
        }
        else -> throw UpnpError(401, "Invalid Action")
    }

    private fun browse(call: SoapCall): List<Pair<String, String>> {
        val id = call.arguments["ObjectID"]?.trim() ?: throw UpnpError(402, "Invalid Args")
        val start = count(call, "StartingIndex")
        val requested = count(call, "RequestedCount")
        val node = library.node(id) ?: throw UpnpError(701, "No such object")
        val (page, total) = when (call.arguments["BrowseFlag"]?.trim()) {
            "BrowseMetadata" -> listOf(node) to 1
            "BrowseDirectChildren" -> {
                val children = sorted(library.children(id), call.arguments["SortCriteria"].orEmpty())
                val from = minOf(start, children.size.toLong()).toInt()
                val size = if (requested == 0L) children.size else minOf(requested, children.size.toLong()).toInt()
                children.subList(from, minOf(from + size, children.size)) to children.size
            }
            else -> throw UpnpError(402, "Invalid Args")
        }
        return listOf(
            "Result" to didl(page),
            "NumberReturned" to page.size.toString(),
            "TotalMatches" to total.toString(),
            "UpdateID" to library.updateId.toString(),
        )
    }

    private fun count(call: SoapCall, name: String): Long {
        val text = call.arguments[name]?.trim().orEmpty().ifEmpty { "0" }
        return text.toLongOrNull()?.takeIf { it in 0..0xFFFF_FFFFL } ?: throw UpnpError(402, "Invalid Args")
    }

    /** Honours `dc:title`. Other keys are ignored because renderers send them unasked. */
    private fun sorted(nodes: List<LibraryNode>, criteria: String): List<LibraryNode> {
        val byTitle = compareBy(String.CASE_INSENSITIVE_ORDER, LibraryNode::title)
        return when {
            criteria.split(',').any { it.trim() == "-dc:title" } -> nodes.sortedWith(byTitle.reversed())
            criteria.split(',').any { it.trim() == "+dc:title" || it.trim() == "dc:title" } -> nodes.sortedWith(byTitle)
            else -> nodes
        }
    }

    private fun didl(nodes: List<LibraryNode>): String = buildString {
        append("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" ")
        append("xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\">")
        nodes.forEach { node ->
            val tag = if (node.isContainer) "container" else "item"
            append('<').append(tag).append(" id=\"").append(xmlEscape(node.id)).append("\" parentID=\"")
            append(xmlEscape(node.parentId)).append("\" restricted=\"1\"")
            if (node.isContainer) append(" searchable=\"0\"")
            append("><dc:title>").append(xmlEscape(node.title)).append("</dc:title><upnp:class>")
            append(if (node.isContainer) "object.container.storageFolder" else "object.item.videoItem").append("</upnp:class>")
            if (!node.isContainer) {
                append("<res protocolInfo=\"").append(Dlna.protocolInfo(node.mimeType!!)).append('"')
                node.entry?.size?.let { append(" size=\"").append(it).append('"') }
                append('>').append(xmlEscape(mediaUrl(node))).append("</res>")
            }
            append("</").append(tag).append('>')
        }
        append("</DIDL-Lite>")
    }
}
