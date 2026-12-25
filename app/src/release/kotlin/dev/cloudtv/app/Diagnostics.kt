package dev.cloudtv.app

import android.content.Context
import dev.cloudtv.core.TraceEvent

/** Diagnostics exist only in debug builds. */
@Suppress("UNUSED_PARAMETER")
object Diagnostics {
    fun onTrace(context: Context, event: TraceEvent) = Unit
}
