package dev.cloudtv.core

/** The video a TV is reading. Judged from its requests, because a TV never says what it shows. */
data class Playback(val title: String, val paused: Boolean)

/**
 * Turns streams that open and close into one steady answer.
 *
 * TVs read short pieces for previews and open a new stream for every jump, so a video counts as
 * playing once a stream has carried a while, and keeps counting for a moment after it closes.
 */
class PlaybackMonitor(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    /** One request for the bytes of a video. */
    class Stream internal constructor(internal val title: String, internal val openedAt: Long) {
        internal var progressAt = openedAt
        internal var sent = 0L
    }

    private val open = LinkedHashSet<Stream>()
    private var recent: Stream? = null
    private var activeAt = clock()

    @Synchronized
    fun opened(title: String): Stream = Stream(title, clock()).also { open += it }

    @Synchronized
    fun progress(stream: Stream, count: Int) {
        val now = clock()
        stream.sent += count
        stream.progressAt = now
        activeAt = now
        if (stream.sent >= PLAYING_BYTES && now - stream.openedAt >= PLAYING_MS) recent = stream
    }

    @Synchronized
    fun closed(stream: Stream) {
        open -= stream
    }

    /** Somebody opened a folder on the TV. */
    @Synchronized
    fun browsed() {
        activeAt = clock()
    }

    @Synchronized
    fun current(): Playback? {
        val stream = recent ?: return null
        val quiet = clock() - stream.progressAt
        if (stream in open) return Playback(stream.title, paused = quiet > PAUSED_MS)
        // A jump closes the old stream first. The new one has a moment to prove itself.
        if (quiet <= LINGER_MS) return Playback(stream.title, paused = false)
        recent = null
        return null
    }

    /** Time since a video moved or a folder was opened. A TV left on pause counts as idle. */
    @Synchronized
    fun idleMillis(): Long = clock() - activeAt

    private companion object {
        const val PLAYING_BYTES = 1L shl 20
        const val PLAYING_MS = 2_000L
        const val PAUSED_MS = 8_000L
        const val LINGER_MS = 8_000L
    }
}
