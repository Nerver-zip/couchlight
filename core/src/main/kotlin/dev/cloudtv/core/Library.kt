package dev.cloudtv.core

import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * One source the user chose to show on the network: a folder with everything playable below it, or
 * [only] the videos that were picked one by one.
 */
class SharedRoot(
    /** Stable across restarts and unique among the shared sources. */
    val sourceId: String,
    val title: String,
    val source: MediaSource,
    val only: List<MediaEntry>? = null,
)

/** Access to one source ended. The others are not affected. */
class SourceLostException(val sourceId: String, cause: Throwable) : IOException("source lost", cause)

class LibraryNode(
    val id: String,
    val parentId: String,
    val title: String,
    /** Null for the root of the library and for the root of a source. */
    val entry: MediaEntry?,
    val mimeType: String?,
    /** Random per session. Null for containers. */
    val token: String?,
    /** Null for the root of the library. */
    val sourceId: String?,
) {
    val isContainer: Boolean get() = token == null
}

/**
 * Maps the shared sources to UPnP objects. A single source is shown directly, and several get one
 * folder each.
 *
 * Object ids are a keyed hash of the document id: stable across restarts, but meaningless to
 * clients. Media tokens are random and die with this instance.
 */
class Library(
    @Volatile private var roots: List<SharedRoot>,
    rootTitle: String,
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
        nodes[ROOT] = LibraryNode(ROOT, "-1", rootTitle, null, null, null, null)
    }

    /** Grows whenever a listing is seen to differ from the previous one. */
    val updateId: Long get() = updates.get()

    fun node(id: String): LibraryNode? = nodes[id]

    /** Replaces the shared sources. Videos of the ones that stay keep their addresses. */
    fun publish(next: List<SharedRoot>) {
        val kept = next.mapTo(HashSet()) { it.sourceId }
        synchronized(snapshots) {
            roots = next
            snapshots.clear()
        }
        nodes.values.removeIf { it.sourceId != null && it.sourceId !in kept }
        byToken.values.removeIf { it.sourceId !in kept }
        updates.incrementAndGet()
    }

    @Throws(IOException::class)
    fun children(id: String): List<LibraryNode> {
        val container = nodes[id]?.takeIf { it.isContainer } ?: return emptyList()
        val shared = roots
        synchronized(snapshots) {
            snapshots[id]?.takeIf { clock() - it.at < listingTtlMs }?.let { return it.children }
        }
        val root = if (container.sourceId == null) shared.singleOrNull() else rootOf(container.sourceId)
        var complete = true
        val children = when {
            root != null -> list(root, container.entry?.id).also { complete = !it.loading }.entries.mapNotNull { toNode(root, it, id) }
            container.sourceId == null -> shared.map(::toFolder)
            else -> return emptyList()
        }
        synchronized(snapshots) {
            // The sources may have changed meanwhile, and then this listing is already outdated.
            if (roots !== shared) return children
            val previous = snapshots[id]
            if (previous != null && previous.children.map { it.id } != children.map { it.id }) updates.incrementAndGet()
            // An incomplete listing is shown once and asked for again.
            if (complete) snapshots[id] = Snapshot(children, clock())
        }
        return children
    }

    fun media(token: String): PublishedMedia? {
        val node = byToken[token] ?: return null
        val entry = node.entry ?: return null
        val root = rootOf(node.sourceId) ?: return null
        return PublishedMedia(root.sourceId, entry.id, node.mimeType!!, node.title) { root.source.open(entry.id) }
    }

    private fun rootOf(sourceId: String?): SharedRoot? = roots.firstOrNull { it.sourceId == sourceId }

    private fun list(root: SharedRoot, containerId: String?): Listing = try {
        root.only?.let { Listing(it) } ?: root.source.list(containerId)
    } catch (e: AccessLostException) {
        throw SourceLostException(root.sourceId, e)
    }

    private fun toFolder(root: SharedRoot): LibraryNode {
        val id = objectId(root.sourceId, "")
        return LibraryNode(id, ROOT, root.title.ifBlank { "?" }, null, null, null, root.sourceId).also { nodes[id] = it }
    }

    private fun toNode(root: SharedRoot, entry: MediaEntry, parentId: String): LibraryNode? {
        val mime = if (entry.isContainer) null else VideoTypes.resolve(entry.mimeType, entry.title) ?: return null
        val id = objectId(root.sourceId, entry.id)
        nodes[id]?.takeIf { it.parentId == parentId && it.entry == entry }?.let { return it }
        val token = if (entry.isContainer) null else nodes[id]?.token ?: newToken()
        val node = LibraryNode(id, parentId, entry.title.ifBlank { "?" }, entry, mime, token, root.sourceId)
        nodes[id] = node
        if (token != null) byToken[token] = node
        return node
    }

    private fun objectId(sourceId: String, documentId: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
        return URL_SAFE.encodeToString(mac.doFinal("$sourceId\n$documentId".toByteArray()).copyOf(12))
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
