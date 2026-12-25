package dev.cloudtv.core

/** How a `Range` header applies to a representation of known length. Ends are inclusive. */
sealed interface RangeResult {
    /** Send the whole representation with status 200. */
    data object Full : RangeResult

    data class Partial(val first: Long, val last: Long) : RangeResult {
        val count: Long get() = last - first + 1
    }

    /** Answer 416, naming only the total length in `Content-Range`. */
    data object Unsatisfiable : RangeResult
}

/**
 * Resolves a `Range` header per RFC 9110 section 14.
 *
 * Malformed headers, other units and multiple ranges are ignored, which the RFC allows and which
 * yields a complete, correct 200 response. A multipart reply would not help any media renderer.
 */
fun resolveRange(header: String?, length: Long): RangeResult {
    require(length >= 0) { "negative length" }
    val value = header?.trim() ?: return RangeResult.Full
    if (!value.startsWith("bytes=", ignoreCase = true)) return RangeResult.Full
    val spec = value.substring("bytes=".length).trim()
    val match = SINGLE_RANGE.matchEntire(spec) ?: return RangeResult.Full
    val (firstText, lastText) = match.destructured

    if (firstText.isEmpty()) {
        if (lastText.isEmpty()) return RangeResult.Full
        val suffix = saturatingLong(lastText)
        if (suffix == 0L) return RangeResult.Unsatisfiable
        if (length == 0L) return RangeResult.Full
        return RangeResult.Partial((length - suffix).coerceAtLeast(0), length - 1)
    }

    val first = saturatingLong(firstText)
    val last = if (lastText.isEmpty()) Long.MAX_VALUE else saturatingLong(lastText)
    if (last < first) return RangeResult.Full
    if (first >= length) return RangeResult.Unsatisfiable
    return RangeResult.Partial(first, minOf(last, length - 1))
}

private val SINGLE_RANGE = Regex("([0-9]*)-([0-9]*)")

private fun saturatingLong(digits: String): Long = digits.toLongOrNull() ?: Long.MAX_VALUE
