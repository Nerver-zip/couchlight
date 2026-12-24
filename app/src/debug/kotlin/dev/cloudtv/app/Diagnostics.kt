package dev.cloudtv.app

import android.app.Activity
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import kotlin.concurrent.thread

/** Adds the probe controls to the debug screen. Results are redacted before they are shown. */
object Diagnostics {
    @Volatile private var running: Probe? = null

    fun attach(activity: Activity, container: ViewGroup, access: AccessStore) {
        val output = TextView(activity).apply {
            setText(R.string.probe_idle)
            setTextIsSelectable(true)
        }
        val run = Button(activity).apply { setText(R.string.run_probe) }
        val cancel = Button(activity).apply { setText(R.string.cancel_probe) }
        run.setOnClickListener {
            val target = access.videos.lastOrNull()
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
}
