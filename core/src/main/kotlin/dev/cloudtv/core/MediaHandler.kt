package dev.cloudtv.core

import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One document that may be fetched through a random URL. */
class PublishedMedia(
    val sourceId: String,
    val documentId: String,
    val mimeType: String,
    val title: String = "",
    val open: () -> OffsetReader,
)

/** What a transfer did, without names, addresses or URLs. */
data class TransferEvent(
    val method: String,
    val status: Int,
    val first: Long,
    val last: Long,
    val sent: Long,
    val millis: Long,
    val firstByteMillis: Long,
    val completed: Boolean,
)

/**
 * Serves byte ranges of published documents to renderers.
 *
 * Concurrent requests share one reader per document but never a cursor. When too many transfers are
 * active, the one that has been idle longest gives way, because renderers abandon streams.
 */
class MediaHandler(
    private val lookup: (token: String) -> PublishedMedia?,
    private val cache: BlockCache,
    private val onTransfer: (TransferEvent) -> Unit = {},
    private val onAccessLost: (sourceId: String) -> Unit = {},
    private val monitor: PlaybackMonitor = PlaybackMonitor(),
    private val maxTransfers: Int = 6,
    private val idleReaderMs: Long = 60_000,
) {
    private class SharedReader {
        /** Opened under this object's own lock, so a slow provider never blocks other documents. */
        @Volatile var reader: OffsetReader? = null
        var users = 0
        var idleSince = System.nanoTime()
    }

    /** One request's claim on a reader. Released exactly once, whatever happens to the pool. */
    private inner class Lease(private val shared: SharedReader, val reader: OffsetReader) : AutoCloseable {
        private var open = true

        override fun close() = synchronized(this@MediaHandler) {
            if (open) {
                open = false
                shared.users--
                shared.idleSince = System.nanoTime()
            }
        }
    }

    private inner class Active(val transfer: MediaTransfer, val connection: ClientConnection, val sourceId: String) {
        @Volatile var lastProgress = System.nanoTime()
        fun abort() {
            transfer.cancel()
            connection.close()
        }
    }

    private val readers = HashMap<String, SharedReader>()
    private val active = LinkedHashSet<Active>()
    @Volatile private var stopped = false
    private val reaper = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "media-reaper").apply { isDaemon = true }
    }.also { it.scheduleWithFixedDelay(::reap, 500, 500, TimeUnit.MILLISECONDS) }

    fun handle(request: HttpRequest, token: String): HttpResponse {
        if (request.method != "GET" && request.method != "HEAD") {
            return HttpResponse(405, listOf("Allow" to "GET, HEAD"))
        }
        val media = lookup(token) ?: return HttpResponse(404)
        // Only byte seeking exists. DLNA requires refusing the rest instead of ignoring it.
        if (request.header("timeseekrange.dlna.org") != null) return HttpResponse(406)
        val mode = request.header("transfermode.dlna.org") ?: "Streaming"
        if (mode != "Streaming" && mode != "Background") return HttpResponse(406)
        val features = request.header("getcontentfeatures.dlna.org")
        if (features != null && features != "1") return HttpResponse(400)

        val lease = try {
            acquireCurrent(media)
        } catch (_: AccessLostException) {
            onAccessLost(media.sourceId)
            return HttpResponse(404)
        } catch (_: ItemNotFoundException) {
            return HttpResponse(404)
        } catch (_: NotSeekableException) {
            return HttpResponse(503)
        } catch (_: IOException) {
            return HttpResponse(502)
        }
        val reader = lease.reader
        var handedOver = false
        try {
            val etag = etagOf(media, reader)
            val headers = mutableListOf(
                "Content-Type" to media.mimeType,
                "Accept-Ranges" to "bytes",
                "ETag" to etag,
                "transferMode.dlna.org" to mode,
            )
            if (features != null) headers += "contentFeatures.dlna.org" to Dlna.CONTENT_FEATURES

            val condition = request.header("if-range")
            // RFC 9110 defines ranges for GET only, so HEAD always describes the whole document.
            val rangeHeader = request.header("range").takeIf { request.method == "GET" && (condition == null || condition == etag) }
            val body = when (val range = resolveRange(rangeHeader, reader.length)) {
                RangeResult.Unsatisfiable -> {
                    return HttpResponse(416, headers + ("Content-Range" to "bytes */${reader.length}"))
                }
                RangeResult.Full -> RangeBody(media, lease, request.method, 200, 0, reader.length - 1)
                is RangeResult.Partial -> {
                    headers += "Content-Range" to "bytes ${range.first}-${range.last}/${reader.length}"
                    RangeBody(media, lease, request.method, 206, range.first, range.last)
                }
            }
            if (request.method == "HEAD") {
                onTransfer(TransferEvent("HEAD", 200, 0, reader.length - 1, 0, 0, 0, true))
            } else {
                handedOver = true
            }
            return HttpResponse(body.status, headers, body)
        } finally {
            if (!handedOver) lease.close()
        }
    }

    /** Ends everything that belongs to one source. The others keep streaming. */
    fun withdraw(sourceId: String) {
        val transfers: List<Active>
        val open: List<SharedReader>
        synchronized(this) {
            transfers = active.filter { it.sourceId == sourceId }
            val keys = readers.keys.filter { it.startsWith("$sourceId\n") }
            open = keys.mapNotNull(readers::remove)
        }
        transfers.forEach(Active::abort)
        open.forEach { it.reader?.close() }
        cache.removeSource(sourceId)
    }

    /** Aborts every transfer and closes every reader. */
    fun stop() {
        val transfers: List<Active>
        val open: List<SharedReader>
        synchronized(this) {
            stopped = true
            transfers = active.toList()
            open = readers.values.toList()
            readers.clear()
        }
        reaper.shutdownNow()
        transfers.forEach(Active::abort)
        open.forEach { it.reader?.close() }
        cache.clear()
    }

    private inner class RangeBody(
        private val media: PublishedMedia,
        private val lease: Lease,
        private val method: String,
        val status: Int,
        private val first: Long,
        private val last: Long,
    ) : HttpBody {
        override val length = last - first + 1
        private val reader get() = lease.reader

        override fun close() = lease.close()

        override fun writeTo(out: OutputStream, connection: ClientConnection) {
            val start = System.nanoTime()
            var sent = 0L
            var firstByte = -1L
            var completed = false
            val entry = Active(MediaTransfer(reader, media.sourceId, media.documentId, cache), connection, media.sourceId)
            val stream = monitor.opened(media.title)
            try {
                register(entry)
                val progress = object : OutputStream() {
                    override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)
                    override fun write(bytes: ByteArray, offset: Int, count: Int) {
                        if (firstByte < 0) firstByte = System.nanoTime()
                        out.write(bytes, offset, count)
                        sent += count
                        entry.lastProgress = System.nanoTime()
                        monitor.progress(stream, count)
                    }
                }
                entry.transfer.copy(first, last, progress)
                completed = true
            } catch (e: AccessLostException) {
                discard(media, reader)
                onAccessLost(media.sourceId)
                throw e
            } catch (e: ItemNotFoundException) {
                discard(media, reader)
                throw e
            } catch (e: ContentChangedException) {
                discard(media, reader)
                throw e
            } finally {
                monitor.closed(stream)
                synchronized(this@MediaHandler) { active -= entry }
                val end = System.nanoTime()
                onTransfer(
                    TransferEvent(
                        method, status, first, last, sent, (end - start) / 1_000_000,
                        if (firstByte < 0) -1 else (firstByte - start) / 1_000_000, completed,
                    ),
                )
            }
        }
    }

    private fun register(entry: Active) {
        val evicted = synchronized(this) {
            if (stopped) throw IOException("server stopped")
            val oldest = if (active.size >= maxTransfers) active.minByOrNull { it.lastProgress } else null
            if (oldest != null) active -= oldest
            active += entry
            oldest
        }
        evicted?.abort()
    }

    /** Checks before any header is sent, because afterwards an error can only break the connection. */
    private fun acquireCurrent(media: PublishedMedia): Lease {
        val lease = acquire(media)
        try {
            lease.reader.ensureCurrent()
            return lease
        } catch (e: IOException) {
            lease.close()
            if (e is AccessLostException || e is ContentChangedException || e is ItemNotFoundException) discard(media, lease.reader)
            if (e !is ContentChangedException) throw e
        }
        // The document was replaced. A new request may have the new version.
        return acquire(media)
    }

    private fun acquire(media: PublishedMedia): Lease {
        val shared = synchronized(this) {
            if (stopped) throw IOException("server stopped")
            readers.getOrPut(keyOf(media), ::SharedReader).also { it.users++ }
        }
        try {
            // A burst of requests opens a document only once.
            val reader = synchronized(shared) { shared.reader ?: media.open().also { shared.reader = it } }
            if (stopped) {
                reader.close()
                throw IOException("server stopped")
            }
            return Lease(shared, reader)
        } catch (e: Exception) {
            synchronized(this) { shared.users-- }
            throw e
        }
    }

    /** Drops a reader whose document changed or whose grant ended, so the next request reopens it. */
    private fun discard(media: PublishedMedia, reader: OffsetReader) {
        synchronized(this) {
            if (readers[keyOf(media)]?.reader === reader) readers -= keyOf(media)
        }
        reader.close()
    }

    private fun keyOf(media: PublishedMedia) = media.sourceId + '\n' + media.documentId

    private fun reap() = try {
        val now = System.nanoTime()
        val quiet = synchronized(this) {
            val idle = readers.entries.iterator()
            while (idle.hasNext()) {
                val shared = idle.next().value
                if (shared.users <= 0 && now - shared.idleSince > idleReaderMs * 1_000_000) {
                    idle.remove()
                    shared.reader?.close()
                }
            }
            active.filter { now - it.lastProgress > 1_000_000_000 }
        }
        // A paused renderer keeps its connection open and is left alone.
        quiet.filter { it.connection.isGone() }.forEach(Active::abort)
    } catch (_: RuntimeException) {
        // A scheduled task that throws never runs again. The next round retries.
    }

    private fun etagOf(media: PublishedMedia, reader: OffsetReader): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${media.sourceId}\n${media.documentId}\n${reader.version}\n${reader.length}".toByteArray())
        return digest.take(12).joinToString("", "\"", "\"") { "%02x".format(it) }
    }
}

object Dlna {
    /**
     * Byte seek only, not transcoded. Flags: streaming and background transfer, connection stalling,
     * DLNA 1.5. No profile name is claimed because none has been verified.
     */
    const val CONTENT_FEATURES = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

    fun protocolInfo(mimeType: String) = "http-get:*:$mimeType:$CONTENT_FEATURES"
}
