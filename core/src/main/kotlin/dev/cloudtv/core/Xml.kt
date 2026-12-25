package dev.cloudtv.core

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.xml.sax.InputSource

/** Escapes text for element content and attributes, dropping characters XML 1.0 forbids. */
fun xmlEscape(text: String): String = buildString(text.length + 16) {
    var i = 0
    while (i < text.length) {
        val code = text.codePointAt(i)
        i += Character.charCount(code)
        when {
            code == '&'.code -> append("&amp;")
            code == '<'.code -> append("&lt;")
            code == '>'.code -> append("&gt;")
            code == '"'.code -> append("&quot;")
            code == '\''.code -> append("&apos;")
            code == 0x9 || code == 0xA || code == 0xD -> append(code.toChar())
            code < 0x20 || code in 0xD800..0xDFFF || code == 0xFFFE || code == 0xFFFF -> Unit
            else -> appendCodePoint(code)
        }
    }
}

class SoapCall(val service: String, val action: String, val arguments: Map<String, String>)

class SoapFormatException(message: String) : IOException(message)

object Soap {
    /**
     * Parses a control request. The body must be UTF-8 without a document type, which rules out
     * external entities and entity expansion on every XML parser.
     */
    fun parse(body: ByteArray, soapAction: String?): SoapCall {
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(body)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw SoapFormatException("body is not UTF-8")
        }
        if (text.contains("<!DOCTYPE", ignoreCase = true) || text.contains("<!ENTITY", ignoreCase = true)) {
            throw SoapFormatException("document types are not accepted")
        }
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val envelope = try {
            factory.newDocumentBuilder().apply {
                setEntityResolver { _, _ -> InputSource(ByteArrayInputStream(ByteArray(0))) }
                setErrorHandler(null)
            }.parse(InputSource(StringReader(text.trimStart('\uFEFF').trimEnd('\u0000')))).documentElement
        } catch (e: org.xml.sax.SAXException) {
            throw SoapFormatException("body is not XML")
        }
        val bodyElement = envelope.children().firstOrNull { it.localName == "Body" }
            ?: throw SoapFormatException("no SOAP body")
        val call = bodyElement.children().firstOrNull() ?: throw SoapFormatException("no action")
        val service = call.namespaceURI ?: throw SoapFormatException("action has no namespace")
        val declared = soapAction?.trim()?.trim('"')
        if (declared != null && declared != "$service#${call.localName}") throw SoapFormatException("SOAPACTION differs")
        return SoapCall(service, call.localName, call.children().associate { it.localName to it.textContent.orEmpty() })
    }

    fun response(service: String, action: String, values: List<Pair<String, String>>): String = envelope(
        buildString {
            append("<u:").append(action).append("Response xmlns:u=\"").append(service).append("\">")
            values.forEach { (name, value) ->
                append('<').append(name).append('>').append(xmlEscape(value)).append("</").append(name).append('>')
            }
            append("</u:").append(action).append("Response>")
        },
    )

    fun fault(code: Int, description: String): String = envelope(
        "<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>" +
            "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>$code</errorCode>" +
            "<errorDescription>${xmlEscape(description)}</errorDescription></UPnPError></detail></s:Fault>",
    )

    private fun envelope(body: String) =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>$body</s:Body></s:Envelope>"

    private fun Element.children(): List<Element> {
        val result = ArrayList<Element>()
        var node = firstChild
        while (node != null) {
            if (node is Element) result += node
            node = node.nextSibling
        }
        return result
    }
}
