package dev.cloudtv.core

/** Identifies one block of one immutable version of a document. */
data class BlockKey(val source: String, val document: String, val version: String, val index: Long)

/** A small in-memory LRU of fixed-size blocks. Nothing is written to storage. */
class BlockCache(private val maxBytes: Int = DEFAULT_MAX_BYTES) {
    private val blocks = LinkedHashMap<BlockKey, ByteArray>(16, 0.75f, true)
    private var bytes = 0

    @Synchronized
    fun get(key: BlockKey): ByteArray? = blocks[key]

    /** Stores [block], which the caller must not modify afterwards. */
    @Synchronized
    fun put(key: BlockKey, block: ByteArray) {
        if (block.size > maxBytes) return
        blocks.put(key, block)?.let { bytes -= it.size }
        bytes += block.size
        val oldest = blocks.entries.iterator()
        while (bytes > maxBytes && oldest.hasNext()) {
            bytes -= oldest.next().value.size
            oldest.remove()
        }
    }

    @Synchronized
    fun removeSource(sourceId: String) {
        val iterator = blocks.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.source == sourceId) {
                bytes -= entry.value.size
                iterator.remove()
            }
        }
    }

    @Synchronized
    fun clear() {
        blocks.clear()
        bytes = 0
    }

    @get:Synchronized
    val sizeBytes: Int get() = bytes

    companion object {
        const val BLOCK_BYTES = 256 * 1024
        const val DEFAULT_MAX_BYTES = 8 * 1024 * 1024
    }
}
