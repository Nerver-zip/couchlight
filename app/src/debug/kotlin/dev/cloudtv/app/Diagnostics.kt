package dev.cloudtv.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import dev.cloudtv.core.TraceEvent
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import org.json.JSONObject

/** Adds the probe controls to the debug screen. Results are redacted before they are shown. */
object Diagnostics {
    @SuppressLint("StaticFieldLeak") // Holds the application context only.
    @Volatile private var running: Probe? = null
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

    fun attach(activity: Activity, container: ViewGroup, access: AccessStore) {
        val output = TextView(activity).apply {
            setText(R.string.probe_idle)
            setTextIsSelectable(true)
        }
        val run = Button(activity).apply { setText(R.string.run_probe) }
        val cancel = Button(activity).apply { setText(R.string.cancel_probe) }
        run.setOnClickListener {
            val target = access.videos.lastOrNull() ?: (access.folder as? FolderRef.Saf)?.let { folder ->
                access.folderVideo?.let { DocumentsContract.buildDocumentUriUsingTree(folder.tree, it) }
            }
            if (target == null) {
                output.setText(R.string.probe_no_target)
                return@setOnClickListener
            }
            if (running != null) return@setOnClickListener
            val probe = Probe(activity.applicationContext, target, Probe.Options())
            running = probe
            output.setText(R.string.probe_running)
            thread(name = "probe") {
                val report = probe.run()
                running = null
                activity.runOnUiThread { output.text = report.toString(2) }
            }
        }
        cancel.setOnClickListener { running?.cancel("user") }
        listOf(run, cancel, output).forEach(container::addView)
    }

    private const val MAX_TRACE_BYTES = 4L shl 20
}
