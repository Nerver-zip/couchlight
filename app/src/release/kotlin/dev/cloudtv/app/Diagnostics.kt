package dev.cloudtv.app

import android.app.Activity
import android.view.ViewGroup

/** Diagnostics exist only in debug builds. */
object Diagnostics {
    @Suppress("UNUSED_PARAMETER")
    fun attach(activity: Activity, container: ViewGroup, access: AccessStore) = Unit
}
