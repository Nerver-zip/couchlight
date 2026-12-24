package dev.cloudtv.app

import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.concurrent.thread

/** Deterministic documents whose every byte is a function of its offset. */
class FixtureProvider : DocumentsProvider() {

    enum class Kind { SEEKABLE, PIPE, BROKEN }

    data class Fixture(
        val id: String,
        val name: String,
        val size: Long,
        val kind: Kind = Kind.SEEKABLE,
        val reportsSize: Boolean = true,
        val parent: String = ROOT,
    )

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: ROOT_COLUMNS).apply {
            newRow()
                .add(Root.COLUMN_ROOT_ID, ROOT)
                .add(Root.COLUMN_DOCUMENT_ID, ROOT)
                .add(Root.COLUMN_TITLE, "Fixture")
                .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD)
                .add(Root.COLUMN_ICON, R.drawable.ic_movie)
        }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        documentId == parentDocumentId || parentDocumentId == ROOT ||
            FIXTURES.any { it.id == documentId && it.parent == parentDocumentId }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply { addDocument(documentId) }

    override fun queryChildDocuments(parentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        object : MatrixCursor(projection ?: DOCUMENT_COLUMNS) {
            override fun getExtras() = Bundle().apply {
                putBoolean(DocumentsContract.EXTRA_LOADING, parentId == NESTED)
            }
        }.apply {
            if (parentId == ROOT) addDocument(NESTED)
            FIXTURES.filter { it.parent == parentId }.forEach { addDocument(it.id) }
        }

    private fun MatrixCursor.addDocument(id: String) {
        val row = newRow().add(Document.COLUMN_DOCUMENT_ID, id)
        if (id == ROOT || id == NESTED) {
            row.add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
                .add(Document.COLUMN_DISPLAY_NAME, if (id == ROOT) "Fixture" else "Séries & Ação")
                .add(Document.COLUMN_FLAGS, 0)
            return
        }
        val fixture = find(id)
        row.add(Document.COLUMN_MIME_TYPE, "video/mp4")
            .add(Document.COLUMN_DISPLAY_NAME, fixture.name)
            .add(Document.COLUMN_SIZE, fixture.size.takeIf { fixture.reportsSize })
            .add(Document.COLUMN_LAST_MODIFIED, 1_700_000_000_000L)
            .add(Document.COLUMN_FLAGS, 0)
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val fixture = find(documentId)
        return when (fixture.kind) {
            Kind.BROKEN -> throw FileNotFoundException("fixture is broken")
            Kind.PIPE -> pipe(fixture)
            Kind.SEEKABLE -> proxy(fixture)
        }
    }

    private fun proxy(fixture: Fixture): ParcelFileDescriptor {
        val storage = context!!.getSystemService(StorageManager::class.java)
        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = fixture.size
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                val count = minOf(size.toLong(), fixture.size - offset).coerceAtLeast(0).toInt()
                for (i in 0 until count) data[i] = byteAt(offset + i)
                return count
            }
            override fun onRelease() = Unit
        }
        return storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, handler)
    }

    private fun pipe(fixture: Fixture): ParcelFileDescriptor {
        val (read, write) = ParcelFileDescriptor.createPipe()
        thread(name = "fixture-pipe") {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                    val block = ByteArray(8192)
                    var position = 0L
                    while (position < fixture.size) {
                        val count = minOf(block.size.toLong(), fixture.size - position).toInt()
                        for (i in 0 until count) block[i] = byteAt(position + i)
                        out.write(block, 0, count)
                        position += count
                    }
                }
            } catch (_: IOException) {
                // The reader closed first.
            }
        }
        return read
    }

    companion object {
        const val ROOT = "root"
        const val NESTED = "nested"
        val FIXTURES = listOf(
            Fixture("plain", "plain.mp4", 64L shl 20),
            Fixture("huge", "huge.mp4", (5L shl 30) + 12_345),
            Fixture("empty", "empty.mp4", 0),
            Fixture("nosize", "nosize.mp4", 3L shl 20, reportsSize = false),
            Fixture("pipe", "pipe.mp4", 8L shl 20, Kind.PIPE),
            Fixture("broken", "broken.mp4", 1L shl 20, Kind.BROKEN),
            Fixture("twin1", "same name.mp4", 1000, parent = NESTED),
            Fixture("twin2", "same name.mp4", 2000, parent = NESTED),
        )
        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS, Root.COLUMN_ICON,
        )
        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )
        private val handler by lazy { Handler(HandlerThread("fixture-fd").apply { start() }.looper) }

        /** Mirrored by the host scripts. Distinct at neighbouring blocks, so wrong offsets show. */
        fun byteAt(position: Long): Byte = ((position * -7046029254386353131L) ushr 56).toByte()

        private fun find(id: String): Fixture =
            FIXTURES.firstOrNull { it.id == id } ?: throw FileNotFoundException("no such fixture")
    }
}
