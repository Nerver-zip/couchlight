package dev.cloudtv.core

import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Google Drive through its official v3 API.
 *
 * Ids are `fileId` or `fileId/resourceKey`. Tokens are sent only to [baseUrl].
 */
class GoogleDriveApi(
    tokens: AccessTokens,
    private val baseUrl: String = "https://www.googleapis.com/drive/v3",
    maxRetries: Int = 2,
    backoffMs: Long = 500,
) : CloudApi {
    override val http = CloudHttp(tokens, maxRetries, backoffMs, classify = ::explain)

    override fun children(folderId: String): List<CloudFile> =
        if (folderId == SHARED_WITH_ME) query("sharedWithMe = true and mimeType = '$FOLDER' and trashed = false", "")
        else query("'${fileId(folderId)}' in parents and trashed = false", folderId)

    override fun file(id: String): CloudFile =
        parse(http.json(request("$baseUrl/files/${fileId(id)}?supportsAllDrives=true&fields=${encode(FILE_FIELDS)}", id)))

    override fun content(id: String) = request("$baseUrl/files/${fileId(id)}?alt=media&supportsAllDrives=true", id)

    override fun account(): String? =
        (http.json(request("$baseUrl/about?fields=user(emailAddress)", ""))["user"] as? JsonObject)?.text("emailAddress")

    private fun query(q: String, keyOwner: String): List<CloudFile> {
        val files = ArrayList<CloudFile>()
        val seen = HashSet<String>()
        var pageToken: String? = null
        do {
            val url = "$baseUrl/files?q=${encode(q)}&pageSize=1000&orderBy=${encode("folder,name_natural")}" +
                "&supportsAllDrives=true&includeItemsFromAllDrives=true" +
                "&fields=${encode("nextPageToken,files($FILE_FIELDS)")}" +
                (pageToken?.let { "&pageToken=${encode(it)}" } ?: "")
            val page = http.json(request(url, keyOwner))
            (page["files"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapTo(files, ::parse)
            pageToken = page.text("nextPageToken")
            if (pageToken != null && !seen.add(pageToken)) throw IOException("listing does not advance")
        } while (pageToken != null)
        return files
    }

    private fun parse(file: JsonObject): CloudFile {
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
        return CloudFile(entry, version, entry.isContainer || canDownload, target)
    }

    /** Files shared by link need their resource key on every request. */
    private fun request(url: String, keyOwner: String) =
        CloudRequest(url, if ('/' in keyOwner) mapOf("X-Goog-Drive-Resource-Keys" to keyOwner) else emptyMap())

    /** Drive also reports some limits as 403. */
    private fun explain(status: Int, body: String): CloudHttp.Failure? {
        if (status != 403) return null
        val error = http.parse(body)?.get("error") as? JsonObject
        val reason = ((error?.get("errors") as? JsonArray)?.firstOrNull() as? JsonObject)?.text("reason")
        return if (reason in RATE_LIMITS) CloudHttp.Failure.BUSY else null
    }

    private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull

    private fun fileId(id: String): String =
        id.substringBefore('/').also { if (!FILE_ID.matches(it)) throw IOException("invalid id") }

    private fun join(id: String, resourceKey: String?) = if (resourceKey == null) id else "$id/$resourceKey"

    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")

    companion object {
        /** Alias the API accepts for the top of My Drive. */
        const val MY_DRIVE = "root"

        /** Not a folder: the list of folders that other people shared with this account. */
        const val SHARED_WITH_ME = "shared with me"
        private const val FOLDER = "application/vnd.google-apps.folder"
        private const val FILE_FIELDS = "id,name,mimeType,size,modifiedTime,md5Checksum,headRevisionId,resourceKey," +
            "capabilities(canDownload),shortcutDetails(targetId,targetMimeType,targetResourceKey)"
        private val RATE_LIMITS = setOf("rateLimitExceeded", "userRateLimitExceeded")
        private val FILE_ID = Regex("[A-Za-z0-9_-]+")
    }
}
