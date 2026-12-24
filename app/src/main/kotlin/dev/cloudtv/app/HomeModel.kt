package dev.cloudtv.app

import android.app.Application
import android.content.IntentSender
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.cloudtv.core.AccessLostException
import dev.cloudtv.core.MediaEntry
import dev.cloudtv.core.VideoTypes
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a folder holds at its first level. */
data class Contents(val videos: Int, val folders: Int)

/** One chosen source as the screen shows it. */
data class SourceRow(
    val ref: SourceRef,
    @param:StringRes val provider: Int,
    val icon: Int,
    /** Null while it is being counted. */
    val contents: Contents?,
    val problem: Problem?,
)

/** Choosing a folder at an online provider, one level at a time. An empty [path] shows the places. */
data class Browser(
    val provider: CloudProvider,
    val path: List<Crumb> = emptyList(),
    val level: Level = Level.Loading,
) {
    data class Crumb(val id: String, val title: String)

    sealed interface Level {
        data object Loading : Level
        data object Failed : Level
        data class Loaded(val folders: List<MediaEntry>, val videos: Int) : Level
    }

    /** Whole places are refused on purpose: the user has to pick a folder. */
    val canChoose: Boolean get() = path.size > 1 && level is Level.Loaded
}

/** A one-time message at the bottom of the screen. */
sealed interface Message {
    /** [text] may name the [provider]. */
    data class Note(@param:StringRes val text: Int, val provider: CloudProvider? = null) : Message
    data class Removed(val ref: SourceRef, val index: Int) : Message
    /** A place that would be downloaded first was refused. [provider] can stream instead, if there is one. */
    data class DownloadsFirst(val provider: CloudProvider?) : Message
}

class HomeModel(application: Application) : AndroidViewModel(application) {
    private val app: App = application.app
    private val counted = MutableStateFlow<Map<SourceRef, Result<Contents>>>(emptyMap())
    private val messageQueue = Channel<Message>(Channel.UNLIMITED)
    private val consentQueue = Channel<IntentSender>(Channel.UNLIMITED)
    private val browsing = MutableStateFlow<Browser?>(null)
    private val waiting = MutableStateFlow<CloudProvider?>(null)
    private var loading: Job? = null

    /** The place that a picker or a login was opened to repair. */
    private var repairing: String? = null

    val share: StateFlow<ShareState> = ShareStatus.state
    val messages: Flow<Message> = messageQueue.receiveAsFlow()

    /** Provider screens the activity has to open. */
    val consents: Flow<IntentSender> = consentQueue.receiveAsFlow()
    val browser: StateFlow<Browser?> = browsing

    /** The provider whose login is in progress. */
    val connecting: StateFlow<CloudProvider?> = waiting

    val sources: StateFlow<List<SourceRow>> = combine(app.sources.sources, counted, share) { refs, counts, state ->
        refs.map { row(it, counts[it], state) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, app.sources.sources.value.map { row(it, null, share.value) })

    init {
        viewModelScope.launch(Dispatchers.IO) { app.providers.phone.releaseUnused(app.sources.sources.value) }
        viewModelScope.launch { app.sources.sources.collect { count(it.filter { ref -> ref !in counted.value }) } }
    }

    private fun row(ref: SourceRef, count: Result<Contents>?, state: ShareState): SourceRow {
        val provider = app.providers[ref.provider]
        val problem = when {
            provider?.hasAccess(ref) != true || count?.exceptionOrNull() is AccessLostException -> Problem.ACCESS_LOST
            state is ShareState.On -> state.unavailable[ref.id]
            count?.isFailure == true -> Problem.SOURCE_FAILED
            else -> null
        }
        return SourceRow(ref, provider?.name ?: R.string.provider_phone, provider?.icon ?: R.drawable.ic_phone, count?.getOrNull(), problem)
    }

    /** Folders change outside the app, so they are counted again whenever the screen comes back. */
    fun refresh() = count(app.sources.sources.value)

    private fun count(refs: List<SourceRef>) = refs.forEach { ref ->
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val provider = app.providers[ref.provider] ?: throw IOException("unknown provider")
                    if (ref.folder == null) {
                        Result.success(Contents(ref.videos.size, 0))
                    } else {
                        val entries = provider.open(ref).source.list(null).entries
                        Result.success(Contents(entries.count(::isVideo), entries.count { it.isContainer }))
                    }
                } catch (e: IOException) {
                    Result.failure(e)
                }
            }
            counted.update { known -> known.filterKeys { it in app.sources.sources.value } + (ref to result) }
        }
    }

    private fun isVideo(entry: MediaEntry) = !entry.isContainer && VideoTypes.resolve(entry.mimeType, entry.title) != null

    /** Call before a picker or a login opens. A pick then replaces [repaired], if there is one. */
    fun choosing(repaired: SourceRef? = null) {
        repairing = repaired?.id
    }

    private fun save(ref: SourceRef) {
        app.sources.add(ref, repairing)
        accessChanged()
    }

    /** The same place chosen again changes nothing in the list, but what it allows is new. */
    private fun accessChanged() {
        repairing = null
        refresh()
        ShareService.retry(app)
    }

    fun addPhoneFolder(uri: Uri, flags: Int) = addFromPhone { app.providers.phone.folder(uri, flags) }

    fun addPhoneVideos(uris: List<Uri>, flags: Int) = addFromPhone { app.providers.phone.videos(uris, flags) }

    private fun addFromPhone(choose: () -> SourceRef) {
        viewModelScope.launch {
            try {
                save(withContext(Dispatchers.IO) { choose() })
            } catch (_: DownloadsFirstException) {
                messageQueue.send(Message.DownloadsFirst(app.providers.clouds.firstOrNull()))
            } catch (_: IOException) {
                messageQueue.send(Message.Note(R.string.problem_source))
            }
        }
    }

    fun remove(id: String) {
        val index = app.sources.sources.value.indexOfFirst { it.id == id }
        if (index < 0) return
        val ref = app.sources.sources.value[index]
        app.sources.remove(id)
        messageQueue.trySend(Message.Removed(ref, index))
    }

    fun undoRemove(message: Message.Removed) = app.sources.insert(message.index, message.ref)

    /** The permission is kept until the chance to undo has passed. */
    fun confirmRemove(message: Message.Removed) {
        viewModelScope.launch(Dispatchers.IO) {
            app.providers[message.ref.provider]?.release(message.ref, app.sources.sources.value)
        }
    }

    /** Opens the folder chooser, after the provider's login when that is still needed. */
    fun connect(provider: CloudProvider) = connect(provider, mayAsk = true)

    fun consentGiven() = waiting.value?.let { connect(it, mayAsk = false) }

    fun consentRefused() {
        waiting.value = null
        messageQueue.trySend(Message.Note(R.string.cloud_not_connected))
    }

    private fun connect(provider: CloudProvider, mayAsk: Boolean) {
        waiting.value = provider
        viewModelScope.launch {
            val consent = try {
                withContext(Dispatchers.IO) { provider.connect() }
            } catch (_: IOException) {
                waiting.value = null
                messageQueue.send(Message.Note(R.string.cloud_setup_failed, provider))
                return@launch
            }
            when {
                consent == null -> {
                    waiting.value = null
                    // A folder chosen before only needed the login.
                    val known = app.sources.sources.value.any { it.id == repairing && it.provider == provider.id }
                    if (known) accessChanged() else openLevel(Browser(provider))
                }
                mayAsk -> consentQueue.send(consent.intentSender)
                else -> consentRefused()
            }
        }
    }

    fun disconnect(provider: CloudProvider) {
        app.sources.removeProvider(provider.id)
        viewModelScope.launch {
            val text = try {
                withContext(Dispatchers.IO) { provider.disconnect() }
                R.string.cloud_disconnected
            } catch (_: IOException) {
                R.string.cloud_disconnected_locally
            }
            messageQueue.send(Message.Note(text, provider))
        }
    }

    fun openFolder(folder: MediaEntry) {
        val current = browsing.value ?: return
        openLevel(current.copy(path = current.path + Browser.Crumb(folder.id, folder.title)))
    }

    /** One level up, or out of the chooser. */
    fun browseBack() {
        val current = browsing.value ?: return
        if (current.path.isEmpty()) closeBrowser() else openLevel(current.copy(path = current.path.dropLast(1)))
    }

    fun retryLevel() = browsing.value?.let(::openLevel)

    fun closeBrowser() {
        loading?.cancel()
        browsing.value = null
    }

    fun chooseFolder() {
        val current = browsing.value?.takeIf { it.canChoose } ?: return
        val folder = current.path.last()
        save(SourceRef.folder(current.provider.id, folder.id, folder.title))
        closeBrowser()
    }

    private fun openLevel(target: Browser) {
        loading?.cancel()
        val folder = target.path.lastOrNull()
        if (folder == null) {
            val places = target.provider.places.map { MediaEntry(it.folderId, app.getString(it.name), "", isContainer = true) }
            browsing.value = target.copy(level = Browser.Level.Loaded(places, 0))
            return
        }
        browsing.value = target.copy(level = Browser.Level.Loading)
        loading = viewModelScope.launch {
            val level = withContext(Dispatchers.IO) {
                try {
                    val files = target.provider.api.children(folder.id)
                    // A shortcut is offered here because the user then follows it knowingly.
                    val folders = files.map { it.target ?: it.entry }.filter { it.isContainer }
                    Browser.Level.Loaded(folders, files.count { it.target == null && isVideo(it.entry) })
                } catch (_: IOException) {
                    Browser.Level.Failed
                }
            }
            browsing.update { if (it?.path == target.path) it.copy(level = level) else it }
        }
    }

    fun noPicker() {
        messageQueue.trySend(Message.Note(R.string.picker_missing))
    }

    /** Looks at a place once more, and tells the service, which may have given up on it. */
    fun retry(ref: SourceRef) {
        count(listOf(ref))
        ShareService.retry(app)
    }

    fun startSharing() = ShareService.start(app)

    fun stopSharing() = ShareService.stop(app)
}
