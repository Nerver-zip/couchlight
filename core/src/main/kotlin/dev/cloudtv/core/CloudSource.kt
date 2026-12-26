package dev.cloudtv.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Supplies OAuth access tokens. Blocking, and never called on the main thread. */
fun interface AccessTokens {
    /** [refused] is a token the server just rejected, or null to accept a cached one. */
    @Throws(IOException::class)
    fun token(refused: String?): String
}

/** A file or folder as its provider describes it. */
class CloudFile(
    val entry: MediaEntry,
    /** Changes whenever the content does. */
    val version: String,
    val downloadable: Boolean = true,
    /** Where a shortcut leads. Such files are never listed on the TV, only offered while choosing. */
    val target: MediaEntry? = null,
)

/** One request in a provider's own terms. A [body] makes it a JSON POST by default. */
class CloudRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    /** False for temporary links that carry their own permission. The token is then not sent. */
    val authorized: Boolean = true,
    val method: String = if (body != null) "POST" else "GET",
    val contentType: String? = if (body != null) "application/json" else null,
)

/**
 * All that is specific to one storage provider. Everything else is shared by [CloudSource].
 *
 * Ids are opaque to every caller. Calls block and may throw [IOException].
 */
interface CloudApi {
    val http: CloudHttp

    /** Every file and folder directly inside [folderId], with all result pages joined. */
    @Throws(IOException::class)
    fun children(folderId: String): List<CloudFile>

    /** Lists [folderId] scoped to [rootId]. Defaults to [children] for providers without root isolation. */
    @Throws(IOException::class)
    fun childrenInRoot(rootId: String, folderId: String): List<CloudFile> = children(folderId)

    @Throws(IOException::class)
    fun file(id: String): CloudFile

    /** Describes [id] scoped to [rootId]. Defaults to [file] for providers without root isolation. */
    @Throws(IOException::class)
    fun fileInRoot(rootId: String, id: String): CloudFile = file(id)

    /** Where the bytes of a file are. Asked again for every range, so links may be short-lived. */
    @Throws(IOException::class)
    fun content(id: String): CloudRequest

    /** Content request bound to a specific [version] when supported by the provider. */
    @Throws(IOException::class)
    fun content(id: String, version: String): CloudRequest = content(id)

    /** Optional provider-specific validation of response headers before reading bytes. */
    @Throws(IOException::class)
    fun verifyResponse(id: String, expectedVersion: String, expectedLength: Long, headers: Map<String, List<String>>) = Unit

    /** The signed-in account, to show it and to ask for the same one again. */
    @Throws(IOException::class)
    fun account(): String?
}

/** The authorized HTTP client of one provider. Bounded retries, and redirects are never followed. */
class CloudHttp(
    private val tokens: AccessTokens,
    /** Kept low because a running transfer retries on top of this. */
    private val maxRetries: Int = 2,
    private val backoffMs: Long = 500,
    private val parseRetryAfter: (body: String) -> Long? = { null },
    private val allowedHosts: Set<String> = emptySet(),
    /** Explains an error the provider reports in its own way, or null for the usual meaning. */
    private val classify: (status: Int, body: String) -> Failure? = { _, _ -> null },
) {
    enum class Failure { BUSY, RATE_LIMITED, GONE, NOT_FOUND, OTHER }

    private val json = Json { ignoreUnknownKeys = true }

    @Throws(IOException::class)
    fun json(request: CloudRequest): JsonObject {
        val connection = open(request, null)
        try {
            val text = connection.inputStream.use { it.readUpTo(MAX_JSON_BYTES) }.decodeToString()
            return parse(text) ?: throw IOException("unexpected response")
        } finally {
            connection.disconnect()
        }
    }

    /** Returns null when [text] is not a JSON object. */
    fun parse(text: String): JsonObject? = try {
        json.parseToJsonElement(text) as? JsonObject
    } catch (_: SerializationException) {
        null
    }

    /** Returns a successful response, which the caller must disconnect. */
    @Throws(IOException::class)
    fun open(request: CloudRequest, range: String?): HttpURLConnection {
        val host = URI(request.url).host
        if (request.authorized && allowedHosts.isNotEmpty() && (host == null || !allowedHosts.any { it.equals(host, ignoreCase = true) })) {
            throw IOException("disallowed host")
        }
        var refused: String? = null
        var attempt = 0
        while (true) {
            if (Thread.currentThread().isInterrupted) throw IOException("cancelled")
            val token = if (request.authorized) tokens.token(refused) else null
            val connection = URI(request.url).toURL().openConnection() as HttpURLConnection
            val status = try {
                send(connection, request, token, range)
            } catch (e: IOException) {
                connection.disconnect()
                if (Thread.currentThread().isInterrupted || attempt++ >= maxRetries) throw e
                pause(attempt, null)
                continue
            }
            if (status == 200 || status == 206) return connection

            val body = errorOf(connection)
            val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
            connection.disconnect()
            if (status == 416) throw ContentChangedException("range no longer exists")
            if (token != null && status == 401) {
                if (refused != null) throw AccessLostException("authorization ended")
                refused = token
                continue
            }
            val effectiveRetryAfter = retryAfter ?: parseRetryAfter(body)
            when (classify(status, body) ?: usual(status, request.authorized)) {
                Failure.BUSY -> {
                    if (attempt++ >= maxRetries) throw IOException("provider answered $status")
                    pause(attempt, effectiveRetryAfter)
                }
                Failure.RATE_LIMITED -> {
                    if (attempt++ >= maxRetries) throw RateLimitedException("provider rate limited", effectiveRetryAfter)
                    pause(attempt, effectiveRetryAfter)
                }
                Failure.GONE -> throw AccessLostException("provider answered $status")
                Failure.NOT_FOUND -> throw ItemNotFoundException("provider answered $status")
                Failure.OTHER -> throw IOException("provider answered $status")
            }
        }
    }

    /** A refused temporary link has merely expired. The transfer then asks for a new one. */
    private fun usual(status: Int, authorized: Boolean): Failure = when {
        status == 429 -> Failure.RATE_LIMITED
        status >= 500 -> Failure.BUSY
        authorized && (status == 403 || status == 404) -> Failure.GONE
        else -> Failure.OTHER
    }

    private fun send(connection: HttpURLConnection, request: CloudRequest, token: String?, range: String?): Int {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 10_000
        connection.readTimeout = 20_000
        connection.useCaches = false
        connection.requestMethod = request.method
        connection.setRequestProperty("Accept-Encoding", "identity")
        if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
        if (range != null) connection.setRequestProperty("Range", range)
        request.headers.forEach(connection::setRequestProperty)
        if (request.contentType != null) connection.setRequestProperty("Content-Type", request.contentType)
        if (request.body != null) {
            val bytes = request.body.toByteArray(Charsets.UTF_8)
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
        } else if (request.method == "POST") {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(0)
            connection.outputStream.close()
        }
        return connection.responseCode
    }

    private fun errorOf(connection: HttpURLConnection): String = try {
        connection.errorStream?.use { it.readUpTo(MAX_ERROR_BYTES) }?.decodeToString().orEmpty()
    } catch (_: IOException) {
        ""
    }

    private fun pause(attempt: Int, retryAfterSeconds: Long?) {
        val delay = retryAfterSeconds?.coerceIn(0, 10)?.times(1000)
            ?: ((backoffMs shl (attempt - 1)) + Random.nextLong(backoffMs.coerceAtLeast(1)))
        try {
            Thread.sleep(delay)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("cancelled")
        }
    }

    private companion object {
        const val MAX_JSON_BYTES = 16 * 1024 * 1024
        const val MAX_ERROR_BYTES = 64 * 1024

        /** `InputStream.readNBytes` needs API 33. */
        fun InputStream.readUpTo(limit: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (out.size() < limit) {
                val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
                if (read < 0) return out.toByteArray()
                out.write(buffer, 0, read)
            }
            throw IOException("response too large")
        }
    }
}

/** Serves one folder of any [CloudApi] with exact HTTP ranges. Listing stays inside [rootId]. */
class CloudSource(
    private val rootId: String,
    private val api: CloudApi,
    private val metadataTtlMs: Long = 60_000,
) : MediaSource {
    override val capabilities = SourceCapabilities(folderListing = true, randomAccess = true, persistentAccess = true)

    override fun list(containerId: String?): Listing =
        Listing(api.childrenInRoot(rootId, containerId ?: rootId).filter { it.downloadable && it.target == null }.map { it.entry })

    override fun entry(id: String): MediaEntry = api.fileInRoot(rootId, id).entry

    override fun open(id: String): OffsetReader {
        val file = api.fileInRoot(rootId, id)
        if (!file.downloadable) throw AccessLostException("the owner does not allow downloads")
        val size = file.entry.size ?: throw NotSeekableException("not a stored file")
        return Reader(id, size, file.version)
    }

    private inner class Reader(
        private val id: String,
        override val length: Long,
        override val version: String,
    ) : OffsetReader {
        @Volatile private var checkedAt = System.nanoTime()
        @Volatile private var closed = false

        /** A range alone cannot tell whether the bytes still belong to the version being served. */
        override fun ensureCurrent() {
            if (System.nanoTime() - checkedAt <= TimeUnit.MILLISECONDS.toNanos(metadataTtlMs)) return
            val now = api.fileInRoot(rootId, id)
            if (now.version != version || now.entry.size != length) throw ContentChangedException("file changed")
            checkedAt = System.nanoTime()
        }

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            if (position >= length) return -1
            if (count == 0) return 0
            return openStream(position, minOf(count.toLong(), length - position)).use { it.read(buffer, offset, count) }
        }

        override fun openStream(position: Long, count: Long): RangeStream {
            if (closed) throw IOException("reader closed")
            require(position >= 0 && count > 0 && position + count <= length) { "range outside the file" }
            ensureCurrent()
            val last = position + count - 1
            val connection = api.http.open(api.content(id, version), "bytes=$position-$last")
            try {
                validate(connection, position, last)
                api.verifyResponse(id, version, length, connection.headerFields)
                return Stream(connection, connection.inputStream, count)
            } catch (e: Exception) {
                connection.disconnect()
                throw e
            }
        }

        private fun validate(connection: HttpURLConnection, first: Long, last: Long) {
            val encoding = connection.contentEncoding
            if (encoding != null && !encoding.equals("identity", ignoreCase = true)) throw IOException("encoded response")
            if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                // Without range support only a complete transfer from the start is correct.
                if (first == 0L && last == length - 1 && connection.contentLengthLong == length) return
                throw NotSeekableException("origin ignored the range")
            }
            val match = CONTENT_RANGE.matchEntire(connection.getHeaderField("Content-Range").orEmpty().trim())
                ?: throw IOException("no content range")
            val (from, to, total) = match.destructured
            if (total.toLongOrNull() != length) throw ContentChangedException("size changed")
            if (from.toLongOrNull() != first || to.toLongOrNull() != last) throw IOException("wrong range returned")
            val contentLength = connection.contentLengthLong
            if (contentLength >= 0 && contentLength != last - first + 1) throw IOException("wrong content length")
        }

        override fun close() {
            closed = true
        }
    }

    private class Stream(
        private val connection: HttpURLConnection,
        private val input: InputStream,
        private var remaining: Long,
    ) : RangeStream {
        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            if (remaining <= 0) return -1
            val read = input.read(buffer, offset, minOf(count.toLong(), remaining).toInt())
            if (read < 0) throw IOException("origin ended early")
            remaining -= read
            return read
        }

        /** Disconnecting, unlike closing the stream, never drains what is left of the response. */
        override fun close() = connection.disconnect()
    }

    private companion object {
        val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
    }
}
