package dev.cloudtv.app

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.cloudtv.core.AccessLostException
import dev.cloudtv.core.NotSeekableException
import dev.cloudtv.core.OffsetReader
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** What the provider handed back. Used by diagnostics and to decide whether seeking is real. */
enum class DescriptorKind { REGULAR, PIPE, SOCKET, OTHER }

/**
 * Reads a document through `pread`, which never moves a shared cursor and fails with `ESPIPE` on
 * pipes instead of silently consuming the prefix.
 */
class SafReader private constructor(
    private val descriptor: ParcelFileDescriptor,
    private val baseOffset: Long,
    override val length: Long,
    override val version: String,
    val kind: DescriptorKind,
) : OffsetReader {
    private val closed = AtomicBoolean(false)

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        require(position >= 0) { "negative position" }
        if (closed.get()) throw IOException("reader closed")
        if (position >= length) return -1
        val wanted = minOf(count.toLong(), length - position).toInt()
        if (wanted == 0) return 0
        try {
            val read = Os.pread(descriptor.fileDescriptor, buffer, offset, wanted, baseOffset + position)
            return if (read == 0) -1 else read
        } catch (e: ErrnoException) {
            throw when (e.errno) {
                OsConstants.ESPIPE -> NotSeekableException("descriptor is not seekable")
                OsConstants.EACCES, OsConstants.EPERM -> AccessLostException("read denied", e)
                else -> IOException("pread failed: ${OsConstants.errnoName(e.errno)}", e)
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) descriptor.close()
    }

    companion object {
        /**
         * Opens [uri] read-only. [declaredSize] is the provider's metadata size, used only when the
         * descriptor does not report one.
         */
        fun open(
            resolver: ContentResolver,
            uri: Uri,
            declaredSize: Long?,
            version: String,
            signal: CancellationSignal? = null,
        ): SafReader {
            val asset = try {
                resolver.openAssetFileDescriptor(uri, "r", signal)
            } catch (e: SecurityException) {
                throw AccessLostException("grant is not valid", e)
            } catch (e: FileNotFoundException) {
                throw IOException("document cannot be opened", e)
            } catch (e: OperationCanceledException) {
                throw IOException("open cancelled", e)
            } catch (e: RuntimeException) {
                // Providers may throw anything across binder.
                throw IOException("provider failed to open: ${e.javaClass.simpleName}", e)
            } ?: throw IOException("provider returned no descriptor")

            val descriptor = asset.parcelFileDescriptor
            try {
                val stat = Os.fstat(descriptor.fileDescriptor)
                val kind = when {
                    OsConstants.S_ISREG(stat.st_mode) -> DescriptorKind.REGULAR
                    OsConstants.S_ISFIFO(stat.st_mode) -> DescriptorKind.PIPE
                    OsConstants.S_ISSOCK(stat.st_mode) -> DescriptorKind.SOCKET
                    else -> DescriptorKind.OTHER
                }
                val length = when {
                    asset.declaredLength >= 0 -> asset.declaredLength
                    kind == DescriptorKind.REGULAR && stat.st_size > 0 -> stat.st_size - asset.startOffset
                    declaredSize != null && declaredSize >= 0 -> declaredSize
                    kind == DescriptorKind.REGULAR -> stat.st_size
                    else -> throw NotSeekableException("length is unknown")
                }
                return SafReader(descriptor, asset.startOffset, length, version, kind)
            } catch (e: Exception) {
                descriptor.close()
                throw if (e is ErrnoException) IOException("fstat failed", e) else e
            }
        }
    }
}
