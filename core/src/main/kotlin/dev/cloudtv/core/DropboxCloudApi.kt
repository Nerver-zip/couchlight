package dev.cloudtv.core

import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Dropbox API v2 adapter using scoped read-only endpoints and strict root isolation.
 *
 * Ids are opaque Dropbox file IDs (`id:...`). The empty string [ROOT] is accepted only when
 * browsing the account root during folder selection.
 */
class DropboxCloudApi(
    tokens: AccessTokens,
    private val accountIdProvider: () -> String?,
    private val apiBaseUrl: String = "https://api.dropboxapi.com",
    private val contentBaseUrl: String = "https://content.dropboxapi.com",
    maxRetries: Int = 2,
    backoffMs: Long = 500,
) : CloudApi {
    private class CursorResetException : IOException("cursor reset")

    private class ParsedEntry(
        val cloudFile: CloudFile,
        val pathLower: String,
    )

    override val http = CloudHttp(
        tokens = tokens,
        maxRetries = maxRetries,
        backoffMs = backoffMs,
        classify = ::explain,
        parseRetryAfter = ::retryAfterFromBody,
        allowedHosts = setOf(hostOf(apiBaseUrl), hostOf(contentBaseUrl)),
    )

    override fun children(folderId: String): List<CloudFile> {
        requireBrowsableFolderId(folderId)
        return listFolderRaw(folderId).map { it.cloudFile }
    }

    override fun childrenInRoot(rootId: String, folderId: String): List<CloudFile> {
        requireItemId(rootId)
        requireItemId(folderId)
        val rootMeta = fetchRootMetadata(rootId)
        if (folderId != rootId) {
            val containerMeta = fetchMetadata(folderId)
            if (!containerMeta.cloudFile.entry.isContainer || !isInside(containerMeta.pathLower, rootMeta.pathLower)) {
                throw ItemNotFoundException("folder outside shared tree")
            }
        }
        return listFolderRaw(folderId)
            .filter { isInside(it.pathLower, rootMeta.pathLower) }
            .map { it.cloudFile }
    }

    override fun file(id: String): CloudFile = fetchMetadata(id).cloudFile

    override fun fileInRoot(rootId: String, id: String): CloudFile {
        requireItemId(rootId)
        requireItemId(id)
        val rootMeta = fetchRootMetadata(rootId)
        val itemMeta = fetchMetadata(id)
        if (!isInside(itemMeta.pathLower, rootMeta.pathLower)) {
            throw ItemNotFoundException("item moved outside shared folder")
        }
        return itemMeta.cloudFile
    }

    override fun content(id: String): CloudRequest {
        requireItemId(id)
        val arg = asciiJsonHeader(buildJsonObject { put("path", id) })
        return CloudRequest(
            url = "$contentBaseUrl/2/files/download",
            headers = mapOf("Dropbox-API-Arg" to arg),
            body = null,
            authorized = true,
            method = "POST",
            contentType = "application/octet-stream",
        )
    }

    override fun content(id: String, version: String): CloudRequest = content(id)

    override fun verifyResponse(id: String, expectedVersion: String, expectedLength: Long, headers: Map<String, List<String>>) {
        val raw = headers.entries.firstOrNull { it.key.equals("Dropbox-API-Result", ignoreCase = true) }
            ?.value?.firstOrNull()?.takeIf { it.isNotBlank() } ?: return
        val obj = http.parse(raw) ?: throw IOException("invalid api result header")
        if ((obj["is_downloadable"] as? JsonPrimitive)?.booleanOrNull == false) {
            throw AccessLostException("file is not downloadable")
        }
        val returnedId = obj.text("id")
        if (returnedId != null && returnedId != id) {
            throw ContentChangedException("file id mismatch")
        }
        val returnedSize = (obj["size"] as? JsonPrimitive)?.longOrNull
        if (returnedSize != null && returnedSize != expectedLength) {
            throw ContentChangedException("size changed")
        }
        val returnedRev = obj.text("rev")
        val expectedRev = revOf(expectedVersion)
        if (returnedRev == null || expectedRev.isEmpty() || returnedRev != expectedRev) {
            throw ContentChangedException("revision changed")
        }
    }

    override fun account(): String? = accountIdProvider()

    private fun fetchRootMetadata(rootId: String): ParsedEntry {
        val rootMeta = try {
            fetchMetadata(rootId)
        } catch (e: ItemNotFoundException) {
            throw AccessLostException("shared folder unavailable", e)
        }
        if (!rootMeta.cloudFile.entry.isContainer || !rootMeta.pathLower.startsWith("/") || rootMeta.pathLower == "/") {
            throw AccessLostException("invalid shared root")
        }
        return rootMeta
    }

    private fun fetchMetadata(id: String): ParsedEntry {
        requireItemId(id)
        val body = buildJsonObject {
            put("path", id)
            put("include_deleted", false)
        }.toString()
        val obj = http.json(CloudRequest("$apiBaseUrl/2/files/get_metadata", body = body))
        return parseEntry(obj) ?: throw ItemNotFoundException("item deleted")
    }

    private fun listFolderRaw(folderId: String): List<ParsedEntry> {
        var resets = 0
        while (true) {
            try {
                return listFolderOnce(folderId)
            } catch (e: CursorResetException) {
                if (++resets > MAX_RESETS) throw IOException("listing reset repeatedly", e)
            }
        }
    }

    private fun listFolderOnce(folderId: String): List<ParsedEntry> {
        val collected = LinkedHashMap<String, ParsedEntry>()
        val seenCursors = HashSet<String>()
        var pageCount = 0

        val startBody = buildJsonObject {
            put("path", folderId)
            put("recursive", false)
            put("include_deleted", false)
            put("include_mounted_folders", true)
            put("include_non_downloadable_files", false)
            put("limit", PAGE_LIMIT)
        }.toString()
        var page = http.json(CloudRequest("$apiBaseUrl/2/files/list_folder", body = startBody))

        while (true) {
            if (Thread.currentThread().isInterrupted) throw IOException("cancelled")
            if (++pageCount > MAX_PAGES) throw IOException("too many listing pages")
            val entries = (page["entries"] as? JsonArray).orEmpty()
            for (element in entries) {
                val obj = element as? JsonObject ?: continue
                val parsed = parseEntry(obj) ?: continue
                if (parsed.cloudFile.entry.id !in collected && collected.size >= MAX_ENTRIES) {
                    throw IOException("too many listing entries")
                }
                collected[parsed.cloudFile.entry.id] = parsed
            }
            val hasMore = (page["has_more"] as? JsonPrimitive)?.booleanOrNull ?: false
            if (!hasMore) break
            val cursor = page.text("cursor")?.takeIf { it.isNotEmpty() }
                ?: throw IOException("missing listing cursor")
            if (!seenCursors.add(cursor)) throw IOException("listing does not advance")
            val continueBody = buildJsonObject { put("cursor", cursor) }.toString()
            page = http.json(CloudRequest("$apiBaseUrl/2/files/list_folder/continue", body = continueBody))
        }

        return collected.values.sortedWith(
            compareBy<ParsedEntry> { !it.cloudFile.entry.isContainer }
                .thenBy { it.cloudFile.entry.title.lowercase(Locale.ROOT) }
                .thenBy { it.cloudFile.entry.title },
        )
    }

    private fun parseEntry(obj: JsonObject): ParsedEntry? {
        val tag = obj.text(".tag") ?: return null
        if (tag == "deleted") return null
        val isFolder = tag == "folder"
        if (!isFolder && tag != "file") return null

        val id = obj.text("id")?.takeIf { DROPBOX_ID.matches(it) } ?: return null
        val name = obj.text("name").orEmpty()
        val pathLower = obj.text("path_lower").orEmpty()
        val size = if (isFolder) null else (obj["size"] as? JsonPrimitive)?.longOrNull
        val modified = obj.text("server_modified") ?: obj.text("client_modified")
        val modifiedAt = modified?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
        val downloadable = isFolder || ((obj["is_downloadable"] as? JsonPrimitive)?.booleanOrNull ?: true)
        val rev = obj.text("rev").orEmpty()
        val sharing = obj["sharing_info"] as? JsonObject
        val namespace = sharing?.text("parent_shared_folder_id")
            ?: sharing?.text("shared_folder_id")
            ?: "home"
        val accountHash = shortHash(accountIdProvider().orEmpty())
        val version = if (isFolder) "" else "dropbox:$accountHash:$namespace:$rev"

        val entry = MediaEntry(
            id = id,
            title = name,
            mimeType = if (isFolder) "" else "application/octet-stream",
            isContainer = isFolder,
            size = size,
            modifiedAt = modifiedAt,
        )
        return ParsedEntry(CloudFile(entry, version, downloadable), pathLower)
    }

    private fun explain(status: Int, body: String): CloudHttp.Failure? = when (status) {
        403 -> CloudHttp.Failure.GONE
        429 -> CloudHttp.Failure.RATE_LIMITED
        409 -> classifyConflict(body)
        else -> null
    }

    private fun classifyConflict(body: String): CloudHttp.Failure {
        val error = http.parse(body)?.get("error") as? JsonObject ?: return CloudHttp.Failure.OTHER
        return when (error.text(".tag")) {
            "reset" -> throw CursorResetException()
            "path" -> {
                val pathTag = (error["path"] as? JsonObject)?.text(".tag")
                when (pathTag) {
                    "not_found", "not_folder", "not_file" -> CloudHttp.Failure.NOT_FOUND
                    "restricted_content" -> CloudHttp.Failure.GONE
                    else -> CloudHttp.Failure.OTHER
                }
            }
            "unsupported_file" -> CloudHttp.Failure.GONE
            "too_many_requests" -> CloudHttp.Failure.RATE_LIMITED
            else -> CloudHttp.Failure.OTHER
        }
    }

    private fun retryAfterFromBody(body: String): Long? {
        val root = http.parse(body) ?: return null
        (root["retry_after"] as? JsonPrimitive)?.longOrNull?.let { return it }
        val error = root["error"] as? JsonObject ?: return null
        return (error["retry_after"] as? JsonPrimitive)?.longOrNull
    }

    private fun isInside(childPathLower: String, rootPathLower: String): Boolean =
        childPathLower.startsWith("$rootPathLower/")

    private fun requireBrowsableFolderId(folderId: String) {
        if (folderId != ROOT && !DROPBOX_ID.matches(folderId)) throw IOException("invalid folder id")
    }

    private fun requireItemId(id: String) {
        if (!DROPBOX_ID.matches(id)) throw IOException("invalid id")
    }

    private fun revOf(version: String): String = version.substringAfterLast(':', "")

    private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull

    companion object {
        /** Account root path accepted by Dropbox `/2/files/list_folder` during folder selection only. */
        const val ROOT = ""

        private const val PAGE_LIMIT = 2000
        private const val MAX_PAGES = 200
        private const val MAX_ENTRIES = 20_000
        private const val MAX_RESETS = 2
        private val DROPBOX_ID = Regex("^id:[A-Za-z0-9_\\-]+$")

        /** Encodes a JSON object into an ASCII-safe string suitable for HTTP header values. */
        internal fun asciiJsonHeader(obj: JsonObject): String {
            val raw = obj.toString()
            val out = StringBuilder(raw.length)
            for (ch in raw) {
                if (ch.code < 0x20 || ch.code >= 0x7F) {
                    out.append("\\u%04x".format(Locale.ROOT, ch.code))
                } else {
                    out.append(ch)
                }
            }
            return out.toString()
        }

        internal fun shortHash(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        private fun hostOf(url: String): String = requireNotNull(URI(url).host) { "invalid dropbox url" }
    }
}
