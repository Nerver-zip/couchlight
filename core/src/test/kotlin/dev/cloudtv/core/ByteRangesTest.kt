package dev.cloudtv.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ByteRangesTest {
    private fun check(header: String?, length: Long, expected: RangeResult) =
        assertEquals("$header of $length", expected, resolveRange(header, length))

    @Test
    fun `resolves single ranges`() {
        check("bytes=0-0", 10, RangeResult.Partial(0, 0))
        check("bytes=2-5", 10, RangeResult.Partial(2, 5))
        check("bytes=9-", 10, RangeResult.Partial(9, 9))
        check("bytes=0-", 10, RangeResult.Partial(0, 9))
        check("BYTES= 3-4 ", 10, RangeResult.Partial(3, 4))
    }

    @Test
    fun `clamps ends to the last byte`() {
        check("bytes=5-999", 10, RangeResult.Partial(5, 9))
        check("bytes=5-99999999999999999999999", 10, RangeResult.Partial(5, 9))
        check("bytes=-3", 10, RangeResult.Partial(7, 9))
        check("bytes=-99", 10, RangeResult.Partial(0, 9))
    }

    @Test
    fun `keeps offsets above four gibibytes`() {
        val length = (5L shl 30) + 7
        check("bytes=4294967296-4294967299", length, RangeResult.Partial(4294967296, 4294967299))
        check("bytes=-1", length, RangeResult.Partial(length - 1, length - 1))
    }

    @Test
    fun `reports ranges outside the document`() {
        check("bytes=10-", 10, RangeResult.Unsatisfiable)
        check("bytes=99999999999999999999999-", 10, RangeResult.Unsatisfiable)
        check("bytes=-0", 10, RangeResult.Unsatisfiable)
        check("bytes=0-", 0, RangeResult.Unsatisfiable)
        check("bytes=-5", 0, RangeResult.Full)
    }

    @Test
    fun `ignores what RFC 9110 lets a server ignore`() {
        listOf(null, "", "bytes", "bytes=", "bytes=-", "bytes=5-2", "bytes=a-b", "bytes=1-2-3", "bytes=+1-2", "items=0-1", "bytes=0-1,4-5", "bytes=0-1,")
            .forEach { check(it, 10, RangeResult.Full) }
    }
}
