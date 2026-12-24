package dev.cloudtv.app

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import dev.cloudtv.core.AccessLostException
import dev.cloudtv.core.Listing
import dev.cloudtv.core.MediaEntry
import java.io.IOException

/** Metadata queries over SAF. Document ids stay opaque and are never turned into paths. */
class SafDocuments(private val resolver: ContentResolver) {

    fun metadata(uri: Uri, signal: CancellationSignal? = null): MediaEntry =
        query(uri, signal) { cursor ->
            if (!cursor.moveToFirst()) throw IOException("document has no metadata")
            cursor.toEntry()
        }

    /** Lists the direct children of [documentId] inside the granted [tree]. */
    fun children(tree: Uri, documentId: String, signal: CancellationSignal? = null): Listing {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
        return query(uri, signal) { cursor ->
            val entries = ArrayList<MediaEntry>(cursor.count.coerceAtLeast(0))
            while (cursor.moveToNext()) entries += cursor.toEntry()
            Listing(entries, cursor.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true)
        }
    }

    private fun <T> query(uri: Uri, signal: CancellationSignal?, block: (Cursor) -> T): T {
        val cursor = try {
            resolver.query(uri, PROJECTION, null, null, null, signal)
        } catch (e: SecurityException) {
            throw AccessLostException("grant is not valid", e)
        } catch (e: RuntimeException) {
            throw IOException("provider query failed: ${e.javaClass.simpleName}", e)
        } ?: throw IOException("provider returned no cursor")
        return cursor.use(block)
    }

    private fun Cursor.toEntry(): MediaEntry {
        val mime = text(Document.COLUMN_MIME_TYPE) ?: "application/octet-stream"
        return MediaEntry(
            id = text(Document.COLUMN_DOCUMENT_ID) ?: throw IOException("document without id"),
            title = text(Document.COLUMN_DISPLAY_NAME) ?: "",
            mimeType = mime,
            isContainer = mime == Document.MIME_TYPE_DIR,
            size = number(Document.COLUMN_SIZE),
            modifiedAt = number(Document.COLUMN_LAST_MODIFIED),
        )
    }

    private fun Cursor.text(column: String): String? {
        val index = getColumnIndex(column)
        return if (index < 0 || isNull(index)) null else getString(index)
    }

    private fun Cursor.number(column: String): Long? {
        val index = getColumnIndex(column)
        return if (index < 0 || isNull(index)) null else getLong(index)
    }

    private companion object {
        val PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )
    }
}
