package dev.cloudtv.app

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/** Why sharing is off. Each one has a message that tells the user what to do next. */
enum class StopReason(val message: Int) {
    NONE(R.string.status_off),
    NOTHING_SELECTED(R.string.error_nothing_selected),
    NO_WIFI(R.string.error_no_wifi),
    NETWORK_CHANGED(R.string.error_network_changed),
    ACCESS_LOST(R.string.error_access_lost),
    DOWNLOADS_FIRST(R.string.error_downloads_first),
    NOT_SEEKABLE(R.string.error_not_seekable),
    SOURCE_FAILED(R.string.error_source),
    SERVER_FAILED(R.string.error_server),
}

sealed interface ShareState {
    data class Off(val reason: StopReason) : ShareState
    data object Starting : ShareState
    data class On(val deviceName: String, val metered: Boolean) : ShareState
}

/** The current sharing state of this process. Nothing survives a restart, so sharing never resumes alone. */
object ShareStatus {
    private val listeners = CopyOnWriteArraySet<(ShareState) -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    var state: ShareState = ShareState.Off(StopReason.NONE)
        private set

    fun update(next: ShareState) {
        state = next
        main.post { listeners.forEach { it(state) } }
    }

    /** Calls back on the main thread. */
    fun observe(listener: (ShareState) -> Unit) {
        listeners += listener
        listener(state)
    }

    fun remove(listener: (ShareState) -> Unit) {
        listeners -= listener
    }
}
