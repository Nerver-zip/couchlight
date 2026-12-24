package dev.cloudtv.core

import java.io.Closeable
import java.io.IOException

/** What a source can really do, as measured. HTTP and UPnP only advertise what is true here. */
data class SourceCapabilities(
    val folderListing: Boolean,
    val randomAccess: Boolean,
    val persistentAccess: Boolean,
)

/** One listed item. [id] is opaque: only the source that produced it may interpret it. */
data class MediaEntry(
    val id: String,
    val title: String,
    val mimeType: String,
    val isContainer: Boolean,
    val size: Long? = null,
    val modifiedAt: Long? = null,
)

/** [loading] is true when the provider reported that the listing is still incomplete. */
data class Listing(val entries: List<MediaEntry>, val loading: Boolean = false)

/** Access was revoked, expired or never granted. */
class AccessLostException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The content cannot be read at an offset, or its length is unknown, so it cannot be served. */
class NotSeekableException(message: String) : IOException(message)

/** The content behind an id changed while it was being served. */
class ContentChangedException(message: String) : IOException(message)

/**
 * Positional reads over one immutable version of a document.
 *
 * [readAt] has no shared cursor, so it is safe for concurrent callers. Implementations must never
 * reach a distant offset by consuming the bytes before it.
 */
interface OffsetReader : Closeable {
    val length: Long

    /** Changes whenever the content does. Part of every cache key. */
    val version: String

    /** Returns the number of bytes read, or -1 at or past the end. Short reads are allowed. */
    @Throws(IOException::class)
    fun readAt(position: Long, buffer: ByteArray, offset: Int, count: Int): Int
}

/** Blocking calls. Callers run them off the main thread. */
interface MediaSource {
    val capabilities: SourceCapabilities

    /** Lists one level. A null [containerId] is the root of what the user granted. */
    @Throws(IOException::class)
    fun list(containerId: String?): Listing

    @Throws(IOException::class)
    fun open(id: String): OffsetReader
}
