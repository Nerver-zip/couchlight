package dev.cloudtv.core

import java.io.IOException
import java.io.OutputStream

/**
 * Copies one byte range from a source to a client.
 *
 * Bytes are forwarded as they arrive, so the client's own reading speed limits the upstream. Blocks
 * that were read completely are kept in [cache]. At most one block is buffered per transfer.
 */
class MediaTransfer(
    private val reader: OffsetReader,
    private val sourceId: String,
    private val documentId: String,
    private val cache: BlockCache,
    private val maxRetries: Int = 3,
    private val retryDelayMs: Long = 250,
) {
    @Volatile private var cancelled = false
    @Volatile private var upstream: RangeStream? = null

    /** Stops the transfer from any thread and releases the upstream. */
    fun cancel() {
        cancelled = true
        upstream?.close()
    }

    @Throws(IOException::class)
    fun copy(first: Long, last: Long, out: OutputStream) {
        val blockSize = BlockCache.BLOCK_BYTES.toLong()
        val singleBlock = first / blockSize == last / blockSize
        var position = first
        var upstreamPosition = -1L
        try {
            while (position <= last) {
                if (cancelled) throw IOException("transfer cancelled")
                val index = position / blockSize
                val blockStart = index * blockSize
                val blockEnd = minOf(blockStart + blockSize, reader.length)
                val key = BlockKey(sourceId, documentId, reader.version, index)

                if (upstreamPosition != blockStart) {
                    val cached = cache.get(key)
                    if (cached != null) {
                        closeUpstream()
                        upstreamPosition = -1
                        val from = (position - blockStart).toInt()
                        val to = (minOf(last + 1, blockEnd) - blockStart).toInt()
                        out.write(cached, from, to - from)
                        position = blockStart + to
                        continue
                    }
                }

                // Short requests load their whole block, so repeated index reads hit the cache.
                // Long requests stop exactly at the requested end.
                val fetchEnd = if (singleBlock) blockEnd else minOf(blockEnd, last + 1)
                val streamEnd = if (singleBlock) blockEnd else last + 1
                val block = ByteArray((fetchEnd - blockStart).toInt())
                position = copyBlock(block, blockStart, upstreamPosition, streamEnd, position, last, out)
                upstreamPosition = fetchEnd
                if (fetchEnd == blockEnd) cache.put(key, block)
            }
        } finally {
            closeUpstream()
        }
    }

    /** Fills [block] and forwards the requested part. Returns the next position to send. */
    private fun copyBlock(
        block: ByteArray,
        blockStart: Long,
        openAt: Long,
        streamEnd: Long,
        startPosition: Long,
        last: Long,
        out: OutputStream,
    ): Long {
        var position = startPosition
        var filled = 0
        var failures = 0
        var opened = openAt == blockStart && upstream != null
        while (filled < block.size) {
            val read = try {
                if (cancelled) throw IOException("transfer cancelled")
                if (!opened) {
                    closeUpstream()
                    upstream = reader.openStream(blockStart + filled, streamEnd - blockStart - filled)
                    opened = true
                    if (cancelled) throw IOException("transfer cancelled")
                }
                val count = upstream!!.read(block, filled, minOf(CHUNK_BYTES, block.size - filled))
                if (count < 0) throw IOException("source ended early")
                count
            } catch (e: IOException) {
                val permanent = e is AccessLostException || e is ContentChangedException ||
                    e is NotSeekableException || e is ItemNotFoundException
                if (cancelled || permanent || ++failures > maxRetries) throw e
                opened = false
                Thread.sleep(retryDelayMs shl (failures - 1))
                continue
            }
            val chunkStart = blockStart + filled
            filled += read
            val sendFrom = maxOf(position, chunkStart)
            val sendTo = minOf(last + 1, chunkStart + read)
            if (sendTo > sendFrom) {
                // Failures here belong to the client and are never retried.
                out.write(block, (sendFrom - blockStart).toInt(), (sendTo - sendFrom).toInt())
                position = sendTo
            }
        }
        return position
    }

    private fun closeUpstream() {
        upstream?.close()
        upstream = null
    }

    private companion object {
        const val CHUNK_BYTES = 64 * 1024
    }
}
