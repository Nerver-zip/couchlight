package dev.cloudtv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackMonitorTest {
    private var now = 0L
    private val monitor = PlaybackMonitor { now }

    /** Feeds [seconds] of video at about the speed a TV reads it. */
    private fun PlaybackMonitor.Stream.play(seconds: Int) = repeat(seconds * 2) {
        now += 500
        monitor.progress(this, 256 * 1024)
    }

    @Test
    fun `short reads for previews are not playback`() {
        repeat(12) {
            val stream = monitor.opened("a.mp4")
            now += 100
            monitor.progress(stream, 500_000)
            monitor.closed(stream)
            now += 100
            assertNull(monitor.current())
        }
    }

    @Test
    fun `a jump does not interrupt playback`() {
        val first = monitor.opened("a.mp4")
        first.play(5)
        assertEquals(Playback("a.mp4", paused = false), monitor.current())
        monitor.closed(first)
        now += 1_000
        val second = monitor.opened("a.mp4")
        assertEquals(Playback("a.mp4", paused = false), monitor.current())
        second.play(5)
        assertEquals(Playback("a.mp4", paused = false), monitor.current())
        monitor.closed(second)
        now += 10_000
        assertNull("it ends some seconds after the last stream", monitor.current())
    }

    @Test
    fun `a quiet open stream is a pause and the next video replaces it`() {
        val stream = monitor.opened("a.mp4")
        stream.play(5)
        now += 50_000
        assertEquals(Playback("a.mp4", paused = true), monitor.current())
        stream.play(1)
        assertEquals(Playback("a.mp4", paused = false), monitor.current())
        monitor.opened("b.mp4").play(5)
        assertEquals("b.mp4", monitor.current()?.title)
    }

    @Test
    fun `a pause counts as idle but watching and browsing do not`() {
        now += 5_000
        assertEquals(5_000, monitor.idleMillis())
        val stream = monitor.opened("a.mp4")
        stream.play(5)
        assertEquals(0, monitor.idleMillis())
        now += 60_000
        assertEquals(60_000, monitor.idleMillis())
        monitor.browsed()
        assertEquals(0, monitor.idleMillis())
    }
}
