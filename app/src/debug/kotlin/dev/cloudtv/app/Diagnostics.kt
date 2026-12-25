package dev.cloudtv.app

import android.content.Context
import android.os.SystemClock
import dev.cloudtv.core.TraceEvent
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONObject

/** Records what TVs ask for, without names or addresses. */
object Diagnostics {
    private val writer = Executors.newSingleThreadExecutor()

    /** Appends to a private file that scripts/lan_check.py and the owner can read through `run-as`. */
    fun onTrace(context: Context, event: TraceEvent) {
        val time = SystemClock.elapsedRealtime()
        writer.execute {
            val line = JSONObject().put("t", time).put("kind", event.kind.name).put("status", event.status)
            if (event.client.isNotEmpty()) line.put("client", event.client)
            if (event.detail.isNotEmpty()) line.put("detail", event.detail)
            event.transfer?.let {
                line.put("method", it.method).put("first", it.first).put("last", it.last).put("sent", it.sent)
                    .put("ms", it.millis).put("firstByteMs", it.firstByteMillis).put("completed", it.completed)
            }
            val file = File(context.filesDir, "trace.jsonl")
            if (file.length() < MAX_TRACE_BYTES) file.appendText(line.toString() + "\n")
        }
    }

    private const val MAX_TRACE_BYTES = 4L shl 20
}
