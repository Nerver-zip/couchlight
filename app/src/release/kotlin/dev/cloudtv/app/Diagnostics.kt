package dev.cloudtv.app

import android.app.Activity
import android.content.Context
import android.view.ViewGroup
import dev.cloudtv.core.TraceEvent

/** Diagnostics exist only in debug builds. */
@Suppress("UNUSED_PARAMETER")
object Diagnostics {
    fun attach(activity: Activity, container: ViewGroup, access: AccessStore) = Unit
    fun onTrace(context: Context, event: TraceEvent) = Unit
}
