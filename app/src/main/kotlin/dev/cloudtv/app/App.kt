package dev.cloudtv.app

import android.app.Application
import android.content.Context

/** Holds what the screen and the service share. */
class App : Application() {
    val settings by lazy { AppSettings(this) }
    val sources by lazy { SourceStore(this) }
    val providers by lazy { Providers(this) }
}

val Context.app: App get() = applicationContext as App
