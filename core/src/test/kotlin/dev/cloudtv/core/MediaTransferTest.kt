package dev.cloudtv.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaTransferTest {
    private val block = BlockCache.BLOCK_BYTES
    private val cache = BlockCache()

    private fun copy(reader: OffsetReader, first: Long, last: Long): ByteArray {
        val out = ByteArrayOutputStream()
        MediaTransfer(reader, "s", "d", cache, retryDelayMs = 1).copy(first, last, out)
        return out.toByteArray()
    }

    @Test
    fun `copies exact bytes at and across block boundaries`() {
        val length = 4L * block + 123
        val reader = VirtualReader(length, maxRead = 10_007)
        val edges = listOf(0L, 1L, block - 1L, block.toLong(), block + 1L, 2L * block, length - 2, length - 1)
        for (first in edges) for (last in edges) if (first <= last) {
            assertArrayEquals("$first-$last", expectedBytes(first, (last - first + 1).toInt()), copy(reader, first, last))
        }
        assertEquals(0, reader.openStreams.get())
    }

    @Test
    fun `reaches offsets above four gibibytes without reading the prefix`() {
        val reader = VirtualReader(5L shl 30)
        val first = (4L shl 30) + 5
        assertArrayEquals(expectedBytes(first, 1000), copy(reader, first, first + 999))
        assertTrue(reader.bytesRead.get() <= block)
    }

    @Test
    fun `serves repeated short reads from memory`() {
        val reader = VirtualReader(10L * block)
        copy(reader, 100, 200)
        val read = reader.bytesRead.get()
        repeat(5) { assertArrayEquals(expectedBytes(300, 50), copy(reader, 300, 349)) }
        assertEquals(read, reader.bytesRead.get())
    }

    @Test
    fun `does not fetch past a long request`() {
        val reader = VirtualReader(100L * block)
        copy(reader, 10, 3L * block + 9)
        assertEquals(3L * block + 10, reader.bytesRead.get())
        assertEquals("one sequential upstream", 1, reader.streamsOpened.get())
    }

    @Test
    fun `resumes at the same offset after a transient failure`() {
        val failures = AtomicInteger()
        val reader = VirtualReader(3L * block, maxRead = 50_000, beforeRead = {
            if (it > block && failures.incrementAndGet() % 4 == 1) throw IOException("flaky")
        })
        assertArrayEquals(expectedBytes(0, 3 * block), copy(reader, 0, 3L * block - 1))
        assertTrue(failures.get() > 1)
    }

    @Test
    fun `gives up on a source that keeps failing or ends early`() {
        val reads = AtomicInteger()
        val broken = VirtualReader(3L * block, beforeRead = { reads.incrementAndGet(); throw IOException("down") })
        assertThrows(IOException::class.java) { copy(broken, 0, 10) }
        assertEquals("first try and three retries", 4, reads.get())

        val short = object : OffsetReader by VirtualReader(1000) {
            override val length = 5000L
            override fun openStream(position: Long, count: Long): RangeStream = VirtualReader(1000).openStream(position, count)
        }
        assertThrows(IOException::class.java) { copy(short, 0, 4999) }
    }

    @Test
    fun `never retries lost access or changed content`() {
        for (error in listOf(AccessLostException("gone"), ContentChangedException("new"))) {
            val reads = AtomicInteger()
            val reader = VirtualReader(3L * block, beforeRead = { reads.incrementAndGet(); throw error })
            assertThrows(error.javaClass) { copy(reader, 0, 10) }
            assertEquals(1, reads.get())
        }
    }

    @Test
    fun `cache never mixes versions and stays within its budget`() {
        copy(VirtualReader(10L * block, "old"), 0, 10)
        val fresh = VirtualReader(10L * block, "new")
        copy(fresh, 0, 10)
        assertTrue(fresh.bytesRead.get() > 0)

        copy(VirtualReader(100L * block), 0, 100L * block - 1)
        assertEquals(BlockCache.DEFAULT_MAX_BYTES, cache.sizeBytes)
        cache.clear()
        assertEquals(0, cache.sizeBytes)
    }
}
