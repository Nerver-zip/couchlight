package dev.cloudtv.core

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Supplies OAuth access tokens. Blocking, and never called on the main thread. */
fun interface AccessTokens {
    /** [refused] is a token the server just rejected, or null to accept a cached one. */
    @Throws(IOException::class)
    fun token(refused: String?): String
}

/**
 * Reads one Drive folder through the official v3 API with HTTP ranges.
 *
 * Ids are `fileId` or `fileId/resourceKey`. Listing stays inside [rootId]: shortcuts found on the
 * way are hidden, because their targets may lie outside what the user chose. Tokens are sent only
 * to [baseUrl] and redirects are never followed.
 */
class DriveApiSource(
    private val rootId: String,
    private val tokens: AccessTokens,
    private val baseUrl: String = "https://www.googleapis.com/drive/v3",
    /** Kept low because a running transfer retries on top of this. */
    private val maxRetries: Int = 2,
    private val backoffMs: Long = 500,
    private val metadataTtlMs: Long = 60_000,
) : MediaSource {
    private val json = Json { ignoreUnknownKeys = true }

    override val capabilities = SourceCapabilities(folderListing = true, randomAccess = true, persistentAccess = true)

    override fun list(containerId: String?): Listing {
        val entries = children(containerId ?: rootId)
        return Listing(entries.filter { it.downloadable && it.shortcutTarget == null }.map { it.entry })
    }

    /** Folders the user can choose from, including shortcuts, which the user then follows knowingly. */
    fun folders(parentId: String): List<MediaEntry> =
        children(parentId).map { it.shortcutTarget ?: it.entry }.filter { it.isContainer }

    /** Folders other people shared with this account. */
    fun sharedFolders(): List<MediaEntry> =
        query("sharedWithMe = true and mimeType = '$FOLDER' and trashed = false", "").map { it.entry }

    /** The signed-in address, needed to ask for the same account again. */
    fun accountEmail(): String? =
        (get("$baseUrl/about?fields=user(emailAddress)", "")["user"] as? JsonObject)?.text("emailAddress")

    override fun entry(id: String): MediaEntry = metadata(id).entry

    override fun open(id: String): OffsetReader {
        val file = metadata(id)
        if (!file.downloadable) throw AccessLostException("the owner does not allow downloads")
        val size = file.entry.size ?: throw NotSeekableException("not a stored file")
        return DriveReader(id, size, file.version)
    }

    private class DriveFile(
        val entry: MediaEntry,
        val version: String,
        val downloadable: Boolean,
        val shortcutTarget: MediaEntry?,
    )

    private fun metadata(id: String): DriveFile = parse(get("$baseUrl/files/${fileId(id)}?supportsAllDrives=true&fields=${encode(FILE_FIELDS)}", id))

    private fun children(id: String): List<DriveFile> =
        query("'${fileId(id)}' in parents and trashed = false", id)

    private fun query(q: String, keyOwner: String): List<DriveFile> {
        val files = ArrayList<DriveFile>()
        val seen = HashSet<String>()
        var pageToken: String? = null
        do {
            val url = "$baseUrl/files?q=${encode(q)}&pageSize=1000&orderBy=${encode("folder,name_natural")}" +
                "&supportsAllDrives=true&includeItemsFromAllDrives=true" +
                "&fields=${encode("nextPageToken,files($FILE_FIELDS)")}" +
                (pageToken?.let { "&pageToken=${encode(it)}" } ?: "")
            val page = get(url, keyOwner)
            (page["files"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapTo(files, ::parse)
            pageToken = page.text("nextPageToken")
            if (pageToken != null && !seen.add(pageToken)) throw IOException("listing does not advance")
        } while (pageToken != null)
        return files
    }

    private fun parse(file: JsonObject): DriveFile {
        val mime = file.text("mimeType") ?: "application/octet-stream"
        val title = file.text("name").orEmpty()
        val modified = file.text("modifiedTime")
        val entry = MediaEntry(
            id = join(file.text("id") ?: throw IOException("file without id"), file.text("resourceKey")),
            title = title,
            mimeType = mime,
            isContainer = mime == FOLDER,
            size = file.text("size")?.toLongOrNull(),
            modifiedAt = modified?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() },
        )
        val target = (file["shortcutDetails"] as? JsonObject)?.let { details ->
            details.text("targetId")?.let { targetId ->
                val targetMime = details.text("targetMimeType").orEmpty()
                MediaEntry(join(targetId, details.text("targetResourceKey")), title, targetMime, targetMime == FOLDER)
            }
        }
        val canDownload = ((file["capabilities"] as? JsonObject)?.get("canDownload") as? JsonPrimitive)?.booleanOrNull ?: true
        val version = file.text("md5Checksum") ?: file.text("headRevisionId") ?: modified.orEmpty()
        return DriveFile(entry, version, entry.isContainer || canDownload, target)
    }

    private inner class DriveReader(
        private val id: String,
        override val length: Long,
        override val version: String,
    ) : OffsetReader {
        @Volatile private var checkedAt = System.nanoTime()
        @Volatile private var closed = false

        /** A range alone cannot tell whether the bytes still belong to the version being served. */
        override fun ensureCurrent() {
            if (System.nanoTime() - checkedAt <= TimeUnit.MILLISECONDS.toNanos(metadataTtlMs)) return
            val now = metadata(id)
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
            val connection = request("$baseUrl/files/${fileId(id)}?alt=media&supportsAllDrives=true", id, "bytes=$position-$last")
            try {
                validate(connection, position, last)
                return DriveStream(connection, connection.inputStream, count)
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
        }

        override fun close() {
            closed = true
        }
    }

    private class DriveStream(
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

    private fun get(url: String, keyOwner: String): JsonObject {
        val connection = request(url, keyOwner, null)
        try {
            val text = connection.inputStream.use { it.readNBytesCompat(MAX_JSON_BYTES) }.decodeToString()
            return json.parseToJsonElement(text) as? JsonObject ?: throw IOException("unexpected response")
        } catch (e: SerializationException) {
            throw IOException("unreadable response", e)
        } finally {
            connection.disconnect()
        }
    }

    /** Returns a successful response. Retries only what may succeed later, a bounded number of times. */
    private fun request(url: String, keyOwner: String, range: String?): HttpURLConnection {
        var refused: String? = null
        var attempt = 0
        while (true) {
            val token = tokens.token(refused)
            val connection = URI(url).toURL().openConnection() as HttpURLConnection
            val status = try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 20_000
                connection.useCaches = false
                connection.setRequestProperty("Authorization", "Bearer $token")
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (range != null) connection.setRequestProperty("Range", range)
                if ('/' in keyOwner) connection.setRequestProperty("X-Goog-Drive-Resource-Keys", keyOwner)
                connection.responseCode
            } catch (e: IOException) {
                connection.disconnect()
                if (attempt++ >= maxRetries) throw e
                pause(attempt, null)
                continue
            }
            if (status == 200 || status == 206) return connection

            val reason = reasonOf(connection)
            val retryAfter = connection.getHeaderField("Retry-After")?.toLongOrNull()
            connection.disconnect()
            when {
                status == 401 && refused == null -> refused = token
                status == 401 -> throw AccessLostException("authorization ended")
                status == 416 -> throw ContentChangedException("range no longer exists")
                status == 429 || status >= 500 || (status == 403 && reason in RATE_LIMITS) -> {
                    if (attempt++ >= maxRetries) throw IOException("Drive answered $status")
                    pause(attempt, retryAfter)
                }
                status == 403 || status == 404 -> throw AccessLostException("Drive answered $status")
                else -> throw IOException("Drive answered $status")
            }
        }
    }

    private fun reasonOf(connection: HttpURLConnection): String? = try {
        val body = connection.errorStream?.use { it.readNBytesCompat(64 * 1024) }?.decodeToString().orEmpty()
        val error = (json.parseToJsonElement(body) as? JsonObject)?.get("error") as? JsonObject
        ((error?.get("errors") as? JsonArray)?.firstOrNull() as? JsonObject)?.text("reason")
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }

    private fun pause(attempt: Int, retryAfterSeconds: Long?) {
        val delay = retryAfterSeconds?.coerceIn(0, 10)?.times(1000)
            ?: ((backoffMs shl (attempt - 1)) + Random.nextLong(backoffMs.coerceAtLeast(1)))
        Thread.sleep(delay)
    }

    private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull

    private fun fileId(id: String): String =
        id.substringBefore('/').also { if (!FILE_ID.matches(it)) throw IOException("invalid id") }

    private fun join(id: String, resourceKey: String?) = if (resourceKey == null) id else "$id/$resourceKey"

    companion object {
        /** Alias the API accepts for the top of My Drive. */
        const val MY_DRIVE = "root"
        private const val FOLDER = "application/vnd.google-apps.folder"
        private const val FILE_FIELDS = "id,name,mimeType,size,modifiedTime,md5Checksum,headRevisionId,resourceKey," +
            "capabilities(canDownload),shortcutDetails(targetId,targetMimeType,targetResourceKey)"
        private const val MAX_JSON_BYTES = 16 * 1024 * 1024
        private val RATE_LIMITS = setOf("rateLimitExceeded", "userRateLimitExceeded")
        private val FILE_ID = Regex("[A-Za-z0-9_-]+")
        private val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+)")

        private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")

        /** `InputStream.readNBytes` needs API 33. */
        private fun InputStream.readNBytesCompat(limit: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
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
