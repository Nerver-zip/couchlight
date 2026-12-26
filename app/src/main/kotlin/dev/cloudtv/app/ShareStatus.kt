package dev.cloudtv.app

import androidx.annotation.StringRes
import dev.cloudtv.core.Playback
import dev.cloudtv.core.Viewer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** Why sharing is off, or why one source is missing. Each says what the user can do next. */
enum class Problem(
    @param:StringRes val title: Int,
    @param:StringRes val message: Int,
    /** The same in one line, for the row of the source that has it. */
    @param:StringRes val inRow: Int = message,
) {
    NOTHING_SELECTED(R.string.problem_nothing_title, R.string.problem_nothing),
    NO_WIFI(R.string.problem_no_wifi_title, R.string.problem_no_wifi),
    NETWORK_CHANGED(R.string.problem_network_changed_title, R.string.problem_network_changed),
    ACCESS_LOST(R.string.problem_access_lost_title, R.string.problem_access_lost, R.string.row_access_lost),
    RATE_LIMITED(R.string.problem_rate_limited_title, R.string.problem_rate_limited, R.string.row_rate_limited),
    DOWNLOADS_FIRST(R.string.problem_downloads_first_title, R.string.problem_downloads_first, R.string.row_downloads_first),
    NOT_SEEKABLE(R.string.problem_not_seekable_title, R.string.problem_not_seekable, R.string.row_not_seekable),
    SOURCE_FAILED(R.string.problem_source_title, R.string.problem_source, R.string.row_source),
    SERVER_FAILED(R.string.problem_server_title, R.string.problem_server),
    IDLE(R.string.problem_idle_title, R.string.problem_idle),
}

sealed interface ShareState {
    /** [problem] is null when the user turned sharing off. */
    data class Off(val problem: Problem? = null) : ShareState

    data object Starting : ShareState

    data class On(
        /** The name the TV shows. */
        val name: String,
        val metered: Boolean,
        val viewer: Viewer = Viewer.NONE,
        val playback: Playback? = null,
        /** Chosen sources that cannot be watched right now, by id. */
        val unavailable: Map<String, Problem> = emptyMap(),
    ) : ShareState
}

/** The sharing state of this process. Nothing survives a restart, so sharing never resumes alone. */
object ShareStatus {
    private val current = MutableStateFlow<ShareState>(ShareState.Off())
    val state: StateFlow<ShareState> = current

    fun set(next: ShareState) {
        current.value = next
    }

    /** Does nothing unless sharing is on, so a late report cannot revive a stopped share. */
    fun whileOn(change: (ShareState.On) -> ShareState.On) = current.update { if (it is ShareState.On) change(it) else it }
}
