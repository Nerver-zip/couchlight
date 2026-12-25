package dev.cloudtv.core

import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress

class HttpRequest(
    val method: String,
    val path: String,
    /** Names are lower case. Repeated headers are joined with commas. */
    val headers: Map<String, String>,
    val body: ByteArray,
    val client: InetAddress,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

/** The client's side of a response that is being written. */
interface ClientConnection {
    /** True when the client has closed its end. Never blocks for long. */
    fun isGone(): Boolean

    fun close()
}

/** Always closed by the server, even when the client leaves before the body is written. */
interface HttpBody : AutoCloseable {
    val length: Long

    @Throws(IOException::class)
    fun writeTo(out: OutputStream, connection: ClientConnection)

    override fun close() = Unit
}

class BytesBody(private val bytes: ByteArray) : HttpBody {
    override val length get() = bytes.size.toLong()
    override fun writeTo(out: OutputStream, connection: ClientConnection) = out.write(bytes)
}

class HttpResponse(
    val status: Int,
    val headers: List<Pair<String, String>> = emptyList(),
    val body: HttpBody = BytesBody(ByteArray(0)),
) {
    companion object {
        fun text(status: Int, contentType: String, text: String, headers: List<Pair<String, String>> = emptyList()) =
            HttpResponse(status, listOf("Content-Type" to contentType) + headers, BytesBody(text.toByteArray()))
    }
}

/** Rejects a request before it reaches a handler. */
class HttpRejection(val status: Int) : IOException("HTTP $status")

internal fun reasonPhrase(status: Int): String = when (status) {
    200 -> "OK"
    206 -> "Partial Content"
    400 -> "Bad Request"
    403 -> "Forbidden"
    404 -> "Not Found"
    405 -> "Method Not Allowed"
    406 -> "Not Acceptable"
    411 -> "Length Required"
    412 -> "Precondition Failed"
    413 -> "Content Too Large"
    416 -> "Range Not Satisfiable"
    431 -> "Request Header Fields Too Large"
    500 -> "Internal Server Error"
    502 -> "Bad Gateway"
    503 -> "Service Unavailable"
    505 -> "HTTP Version Not Supported"
    else -> "Status"
}
