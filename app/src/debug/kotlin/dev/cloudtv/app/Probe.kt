package dev.cloudtv.app

import android.content.Context
import android.net.TrafficStats
import android.net.Uri
import android.os.CancellationSignal
import android.os.Debug
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Measures whether a document supports bounded remote random access.
 *
 * The report never contains names, URIs, document ids or content. Samples are compared in memory.
 * The app keeps no cache here, so every read reaches the provider.
 */
class Probe(private val context: Context, private val uri: Uri, private val options: Options) {

    data class Options(
        val baselineSeconds: Int = 15,
        val afterCloseSeconds: Int = 30,
        val operationTimeoutSeconds: Long = 30,
        val maxExcessBytes: Long = 64L shl 20,
        val minFreeBytes: Long = 2L shl 30,
        val sampleBytes: Int = 256 * 1024,
        /** Read the tail before anything else, for a second untouched document. */
        val tailFirst: Boolean = false,
        /** Expected byte at each offset, when the document is deterministic. */
        val expected: ((Long) -> Byte)? = null,
    )

    private class Breach(val reason: String) : Exception(reason)

    private val signal = CancellationSignal()
    @Volatile private var abortReason: String? = null
    @Volatile private var openReader: SafReader? = null
    @Volatile private var offsetsCorrect = true
    private val steps = JSONArray()
    private val worker: ExecutorService = Executors.newCachedThreadPool()

    fun cancel(reason: String) {
        if (abortReason == null) abortReason = reason
        signal.cancel()
        // Closing cannot always unblock a pread that is already inside the provider. The step
        // timeout reports that case instead of waiting for it.
        worker.execute { openReader?.close() }
    }

    fun run(): JSONObject {
        val report = JSONObject()
        val freeBefore = freeBytes()
        report.put("source", authorityClass())
        report.put("startMs", SystemClock.elapsedRealtime())
        report.put("freeBefore", freeBefore)
        try {
            val meta = step("metadata") { SafDocuments(context.contentResolver).metadata(uri, signal) }
            report.put("mime", meta.mimeType)
            report.put("metadataSize", meta.size ?: JSONObject.NULL)

            val baseline = idle("baseline", options.baselineSeconds)
            report.put("baselineRxPerSecond", baseline / options.baselineSeconds.coerceAtLeast(1))

            val limit = meta.size?.takeIf { it > 0 }?.let { minOf(options.maxExcessBytes, it / 10) }
                ?: options.maxExcessBytes
            report.put("excessRxLimit", limit)
            val guard = Guard(baseline / options.baselineSeconds.coerceAtLeast(1), limit)
            guard.start()
            try {
                val heads = readPass("cold", meta.size, options.tailFirst, report)
                val again = readPass("warm", meta.size, options.tailFirst, report)
                report.put("reopenMatches", heads.contentEquals(again))
            } finally {
                guard.stop()
                report.put("peakExcessRx", guard.peakExcess)
            }
        } catch (e: Breach) {
            report.put("aborted", e.reason)
        } catch (e: Exception) {
            report.put("error", describe(e))
        } finally {
            openReader?.close()
        }
        if (options.expected != null) report.put("offsetsCorrect", offsetsCorrect)
        report.put("afterCloseRx", idle("afterClose", options.afterCloseSeconds))
        report.put("freeDelta", freeBytes() - freeBefore)
        report.put("pssKb", Debug.getPss())
        report.put("steps", steps)
        report.put("endMs", SystemClock.elapsedRealtime())
        worker.shutdownNow()
        return report
    }

    private fun readPass(pass: String, size: Long?, tailFirst: Boolean, report: JSONObject): ByteArray {
        val reader = step("$pass.open") {
            SafReader.open(context.contentResolver, uri, size, "probe", signal)
        }
        openReader = reader
        try {
            report.put("$pass.kind", reader.kind.name)
            report.put("$pass.length", reader.length)
            val n = options.sampleBytes
            val tail = (reader.length - n).coerceAtLeast(0)
            if (tailFirst) step("$pass.tail") { sample(reader, tail, n) }
            val head = step("$pass.head") { sample(reader, 0, n) }
            if (!tailFirst) step("$pass.tail") { sample(reader, tail, n) }
            step("$pass.middle") { sample(reader, reader.length / 2, n) }
            val headAgain = step("$pass.headAgain") { sample(reader, 0, n) }
            report.put("$pass.headStable", head.contentEquals(headAgain))
            return head
        } finally {
            openReader = null
            step("$pass.close") { reader.close() }
        }
    }

    /** Reads exactly [count] bytes unless the document ends, tolerating short reads. */
    private fun sample(reader: SafReader, position: Long, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var done = 0
        while (done < count) {
            val read = reader.readAt(position + done, buffer, done, count - done)
            if (read < 0) break
            done += read
        }
        options.expected?.let { expected ->
            for (i in 0 until done) if (buffer[i] != expected(position + i)) offsetsCorrect = false
        }
        return if (done == count) buffer else buffer.copyOf(done)
    }

    private fun <T> step(name: String, block: () -> T): T {
        abortReason?.let { throw Breach(it) }
        val entry = JSONObject().put("name", name).put("startMs", SystemClock.elapsedRealtime())
        val rxBefore = TrafficStats.getTotalRxBytes()
        val startNs = SystemClock.elapsedRealtimeNanos()
        try {
            val result = worker.submit(Callable(block)).get(options.operationTimeoutSeconds, TimeUnit.SECONDS)
            if (result is ByteArray) entry.put("bytes", result.size)
            entry.put("ok", true)
            return result
        } catch (_: TimeoutException) {
            entry.put("ok", false).put("error", "timeout")
            cancel("timeout in $name")
            throw Breach("timeout in $name")
        } catch (e: ExecutionException) {
            entry.put("ok", false).put("error", describe(e.cause ?: e))
            abortReason?.let { throw Breach(it) }
            throw e.cause as? Exception ?: e
        } finally {
            entry.put("ms", (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000)
            entry.put("deviceRx", TrafficStats.getTotalRxBytes() - rxBefore)
            steps.put(entry)
        }
    }

    private fun idle(name: String, seconds: Int): Long {
        val before = TrafficStats.getTotalRxBytes()
        val start = SystemClock.elapsedRealtime()
        SystemClock.sleep(seconds * 1000L)
        val rx = TrafficStats.getTotalRxBytes() - before
        steps.put(JSONObject().put("name", name).put("startMs", start).put("ms", seconds * 1000L).put("deviceRx", rx))
        return rx
    }

    /** Cancels the probe when device traffic exceeds the budget or storage runs low. */
    private inner class Guard(private val baselinePerSecond: Long, private val limit: Long) {
        @Volatile var peakExcess = 0L
        @Volatile private var active = true

        fun start() {
            val rx0 = TrafficStats.getTotalRxBytes()
            val t0 = SystemClock.elapsedRealtime()
            worker.execute {
                while (active) {
                    val seconds = (SystemClock.elapsedRealtime() - t0) / 1000
                    val excess = TrafficStats.getTotalRxBytes() - rx0 - baselinePerSecond * seconds
                    if (excess > peakExcess) peakExcess = excess
                    if (excess > limit) return@execute cancel("rx budget exceeded")
                    if (freeBytes() < options.minFreeBytes) return@execute cancel("low storage")
                    try {
                        Thread.sleep(200)
                    } catch (_: InterruptedException) {
                        return@execute
                    }
                }
            }
        }

        fun stop() {
            active = false
        }
    }

    private fun freeBytes(): Long = StatFs(context.filesDir.path).availableBytes

    private fun authorityClass(): String = when {
        uri.authority == null -> "none"
        uri.authority!!.startsWith("com.google.android.apps.docs") -> "drive"
        uri.authority!!.startsWith("com.android.") -> "platform"
        uri.authority!!.startsWith(context.packageName) -> "fixture"
        else -> "other"
    } + if (Process.is64Bit()) "" else " (32-bit)"

    /** Exception classes only. Provider messages may carry names or ids. */
    private fun describe(error: Throwable): String =
        generateSequence(error) { it.cause }.take(4).joinToString(" <- ") { it.javaClass.simpleName }
}
