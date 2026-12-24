package dev.cloudtv.core

import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** What the user explicitly chose to show on the network. */
sealed interface Publication {
    val source: MediaSource
    val sourceId: String

    /** A flat virtual folder holding only the chosen videos. */
    class Videos(
        override val source: MediaSource,
        override val sourceId: String,
        val entries: List<MediaEntry>,
    ) : Publication

    /** Everything playable under the granted folder, listed one level at a time on demand. */
    class Folder(override val source: MediaSource, override val sourceId: String) : Publication
}

class LibraryNode(
    val id: String,
    val parentId: String,
    val title: String,
    val entry: MediaEntry?,
    val mimeType: String?,
    /** Random per session. Null for containers. */
    val token: String?,
) {
    val isContainer: Boolean get() = token == null
}

/**
 * Maps a publication to UPnP objects.
 *
 * Object ids are a keyed hash of the document id: stable across restarts, but meaningless to
 * clients. Media tokens are random and die with this instance.
 */
class Library(
    private val publication: Publication,
    private val rootTitle: String,
    secret: ByteArray,
    private val listingTtlMs: Long = 30_000,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Snapshot(val children: List<LibraryNode>, val at: Long)

    private val key = SecretKeySpec(secret, "HmacSHA256")
    private val random = SecureRandom()
    private val nodes = ConcurrentHashMap<String, LibraryNode>()
    private val byToken = ConcurrentHashMap<String, LibraryNode>()
    private val snapshots = HashMap<String, Snapshot>()
    private val updates = AtomicLong(1)

    init {
        nodes[ROOT] = LibraryNode(ROOT, "-1", rootTitle, null, null, null)
    }

    /** Grows whenever a listing is seen to differ from the previous one. */
    val updateId: Long get() = updates.get()

    fun node(id: String): LibraryNode? = nodes[id]

    @Throws(IOException::class)
    fun children(id: String): List<LibraryNode> {
        val container = nodes[id]?.takeIf { it.isContainer } ?: return emptyList()
        synchronized(snapshots) {
            snapshots[id]?.takeIf { clock() - it.at < listingTtlMs }?.let { return it.children }
        }
        val listing = when (publication) {
            is Publication.Videos -> Listing(publication.entries)
            is Publication.Folder -> publication.source.list(container.entry?.id)
        }
        val children = listing.entries.mapNotNull { toNode(it, id) }
        synchronized(snapshots) {
            val previous = snapshots[id]
            if (previous != null && previous.children.map { it.id } != children.map { it.id }) updates.incrementAndGet()
            // An incomplete listing is shown once and asked for again.
            if (!listing.loading) snapshots[id] = Snapshot(children, clock())
        }
        return children
    }

    fun media(token: String): PublishedMedia? {
        val node = byToken[token] ?: return null
        val entry = node.entry ?: return null
        return PublishedMedia(publication.sourceId, entry.id, node.mimeType!!) { publication.source.open(entry.id) }
    }

    private fun toNode(entry: MediaEntry, parentId: String): LibraryNode? {
        val mime = if (entry.isContainer) null else VideoTypes.resolve(entry.mimeType, entry.title) ?: return null
        val id = objectId(entry.id)
        nodes[id]?.takeIf { it.parentId == parentId && it.entry == entry }?.let { return it }
        val token = if (entry.isContainer) null else nodes[id]?.token ?: newToken()
        val node = LibraryNode(id, parentId, entry.title.ifBlank { "?" }, entry, mime, token)
        nodes[id] = node
        if (token != null) byToken[token] = node
        return node
    }

    private fun objectId(documentId: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
        return URL_SAFE.encodeToString(mac.doFinal("${publication.sourceId}\n$documentId".toByteArray()).copyOf(12))
    }

    private fun newToken(): String = URL_SAFE.encodeToString(ByteArray(16).also(random::nextBytes))

    companion object {
        const val ROOT = "0"
        private val URL_SAFE = Base64.getUrlEncoder().withoutPadding()
    }
}

/** Video types a renderer may play, with the names renderers expect. */
object VideoTypes {
    private val byExtension = mapOf(
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "mkv" to "video/x-matroska",
        "webm" to "video/webm",
        "avi" to "video/avi",
        "mov" to "video/quicktime",
        "mpg" to "video/mpeg",
        "mpeg" to "video/mpeg",
        "ts" to "video/mp2t",
        "m2ts" to "video/mp2t",
        "wmv" to "video/x-ms-wmv",
        "3gp" to "video/3gpp",
    )
    private val generic = setOf("application/octet-stream", "video/*", "")

    /** Returns null for anything that is not a video. */
    fun resolve(mimeType: String, title: String): String? {
        val byName = byExtension[title.substringAfterLast('.', "").lowercase()]
        return when {
            mimeType.lowercase() in generic -> byName
            mimeType.startsWith("video/", ignoreCase = true) -> byName ?: mimeType.lowercase()
            else -> null
        }
    }

    val advertised: List<String> = byExtension.values.distinct()

    /** Some renderers insist on an extension in the URL. */
    fun extensionFor(mimeType: String): String =
        byExtension.entries.firstOrNull { it.value == mimeType }?.key ?: "bin"
}
