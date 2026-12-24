package dev.cloudtv.app

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.DocumentsContract
import dev.cloudtv.core.ContentChangedException
import dev.cloudtv.core.Listing
import dev.cloudtv.core.MediaEntry
import dev.cloudtv.core.MediaSource
import dev.cloudtv.core.OffsetReader
import dev.cloudtv.core.RangeStream
import dev.cloudtv.core.SourceCapabilities

/** Videos reached through the system picker: one granted folder, or documents picked one by one. */
class SafSource private constructor(
    private val resolver: ContentResolver,
    private val tree: Uri?,
    persistent: Boolean,
    randomAccess: Boolean,
) : MediaSource {
    private val documents = SafDocuments(resolver)

    override val capabilities = SourceCapabilities(
        folderListing = tree != null,
        randomAccess = randomAccess,
        persistentAccess = persistent,
    )

    override fun list(containerId: String?): Listing {
        val root = checkNotNull(tree) { "not a folder" }
        return documents.children(root, containerId ?: DocumentsContract.getTreeDocumentId(root))
    }

    /** Metadata of a picked document, with an id that [open] understands. */
    fun describe(document: Uri): MediaEntry = documents.metadata(document).copy(id = document.toString())

    /** Current metadata of a document that this source listed or described. */
    fun entry(id: String): MediaEntry = documents.metadata(uriOf(id)).copy(id = id)

    override fun open(id: String): OffsetReader = open(id, null)

    fun open(id: String, signal: CancellationSignal?): OffsetReader {
        val uri = uriOf(id)
        val entry = documents.metadata(uri, signal)
        val reader = SafReader.open(resolver, uri, entry.size, versionOf(entry), signal)
        return VerifyingReader(reader) { versionOf(documents.metadata(uri)) }
    }

    private fun uriOf(id: String): Uri =
        if (tree == null) Uri.parse(id) else DocumentsContract.buildDocumentUriUsingTree(tree, id)

    /** Notices edits and revoked grants, which an already open descriptor would hide. */
    private class VerifyingReader(
        private val reader: OffsetReader,
        private val currentVersion: () -> String,
    ) : OffsetReader by reader {
        @Volatile private var checkedAt = SystemClock.elapsedRealtime()

        override fun openStream(position: Long, count: Long): RangeStream {
            if (SystemClock.elapsedRealtime() - checkedAt > CHECK_INTERVAL_MS) {
                if (currentVersion() != reader.version) throw ContentChangedException("document changed")
                checkedAt = SystemClock.elapsedRealtime()
            }
            return reader.openStream(position, count)
        }
    }

    companion object {
        private const val CHECK_INTERVAL_MS = 3_000L

        fun folder(resolver: ContentResolver, tree: Uri, persistent: Boolean) =
            SafSource(resolver, tree, persistent, !downloadsBeforeOpening(tree))

        fun documents(resolver: ContentResolver, uris: List<Uri>, persistent: Boolean) =
            SafSource(resolver, null, persistent, uris.none(::downloadsBeforeOpening))

        private fun versionOf(entry: MediaEntry) = "${entry.size}:${entry.modifiedAt}"

        /**
         * Drive downloads the whole document before it returns a descriptor and keeps going for
         * minutes after a cancellation (docs/FEASIBILITY.md). Opening it just to find out would
         * already cost the user hundreds of megabytes, so it is refused up front.
         */
        fun downloadsBeforeOpening(uri: Uri): Boolean = uri.authority.orEmpty().startsWith("com.google.android.apps.docs.")
    }
}
