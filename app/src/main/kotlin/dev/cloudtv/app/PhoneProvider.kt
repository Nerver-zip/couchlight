package dev.cloudtv.app

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.CancellationSignal
import android.os.Process
import android.provider.DocumentsContract
import dev.cloudtv.core.AccessLostException
import dev.cloudtv.core.NotSeekableException
import dev.cloudtv.core.SharedRoot
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** The app behind a document downloads all of it before the first byte can be read. */
class DownloadsFirstException : IOException("downloads before opening")

/** Folders and videos chosen in Android's own picker. */
class PhoneProvider(private val context: Context) : SourceProvider {
    private val resolver: ContentResolver = context.contentResolver
    private val probes = Executors.newCachedThreadPool { Thread(it, "source-check").apply { isDaemon = true } }

    override val id = "phone"
    override val name = R.string.provider_phone
    override val icon = R.drawable.ic_phone

    /** Blocking. Keeps the permission that came with a picked folder. */
    @Throws(IOException::class)
    fun folder(tree: Uri, offeredFlags: Int): SourceRef {
        if (SafSource.downloadsBeforeOpening(tree)) throw DownloadsFirstException()
        keep(tree, offeredFlags)
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        return SourceRef.folder(id, tree.toString(), SafDocuments(resolver).metadata(root).title)
    }

    @Throws(IOException::class)
    fun videos(uris: List<Uri>, offeredFlags: Int): SourceRef {
        if (uris.any(SafSource::downloadsBeforeOpening)) throw DownloadsFirstException()
        uris.forEach { keep(it, offeredFlags) }
        return SourceRef.videos(id, uris.map(Uri::toString))
    }

    override fun open(ref: SourceRef): SharedRoot {
        val uris = urisOf(ref).filter(::isReadable)
        if (uris.isEmpty()) throw AccessLostException("no permission left")
        if (uris.any(SafSource::downloadsBeforeOpening)) throw DownloadsFirstException()
        if (ref.folder != null) {
            return SharedRoot(ref.id, ref.title, SafSource.folder(resolver, uris.single(), isPersisted(uris.single())))
        }
        val source = SafSource.documents(resolver, uris, uris.all(::isPersisted))
        val entries = uris.map(source::describe)
        entries.forEach { requireSeekable(source, it.id) }
        return SharedRoot(ref.id, context.getString(R.string.single_videos), source, entries)
    }

    override fun hasAccess(ref: SourceRef) = urisOf(ref).any(::isReadable)

    override fun release(ref: SourceRef, remaining: List<SourceRef>) {
        val needed = remaining.flatMapTo(HashSet(), ::urisOf)
        urisOf(ref).filter { it !in needed }.forEach(::giveUp)
    }

    /** Drops permissions that no source uses, such as one whose removal was interrupted. */
    fun releaseUnused(sources: List<SourceRef>) {
        val needed = sources.filter { it.provider == id }.flatMapTo(HashSet(), ::urisOf)
        resolver.persistedUriPermissions.map { it.uri }.filter { it !in needed }.forEach(::giveUp)
    }

    private fun urisOf(ref: SourceRef): List<Uri> = (listOfNotNull(ref.folder) + ref.videos).map(Uri::parse)

    private fun isPersisted(uri: Uri) = resolver.persistedUriPermissions.any { it.isReadPermission && it.uri == uri }

    private fun isReadable(uri: Uri) = isPersisted(uri) || PackageManager.PERMISSION_GRANTED ==
        context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)

    /** Without a lasting offer the source works until the app closes, and then asks to be chosen again. */
    private fun keep(uri: Uri, offeredFlags: Int) {
        val wanted = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        if (offeredFlags and wanted != wanted) return
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // The offer was not real. The temporary permission still counts.
        }
    }

    private fun giveUp(uri: Uri) {
        try {
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Already gone.
        }
    }

    /** Reads the last byte, within a time limit, so that pipes and staging providers are caught. */
    private fun requireSeekable(source: SafSource, id: String) {
        val signal = CancellationSignal()
        val check = probes.submit(
            Callable {
                source.open(id, signal).use { reader ->
                    if (reader.length > 0 && reader.readAt(reader.length - 1, ByteArray(1), 0, 1) != 1) {
                        throw NotSeekableException("last byte is not readable")
                    }
                }
            },
        )
        try {
            check.get(OPEN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            signal.cancel()
            throw DownloadsFirstException()
        } catch (e: ExecutionException) {
            throw e.cause as? IOException ?: IOException("source failed", e.cause)
        }
    }

    private companion object {
        const val OPEN_TIMEOUT_SECONDS = 10L
    }
}
