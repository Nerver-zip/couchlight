package dev.cloudtv.app

import android.app.Application
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.cloudtv.core.AccessLostException
import dev.cloudtv.core.ItemNotFoundException
import dev.cloudtv.core.MediaEntry
import dev.cloudtv.core.RateLimitedException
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
import kotlinx.coroutines.flow.merge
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

enum class BrowseError { OFFLINE, ACCESS_LOST, RATE_LIMITED, UNAVAILABLE }

/** Choosing a folder at an online provider, one level at a time. An empty [path] shows the places. */
data class Browser(
    val provider: CloudProvider,
    val path: List<Crumb> = emptyList(),
    val level: Level = Level.Loading,
) {
    data class Crumb(val id: String, val title: String)

    sealed interface Level {
        data object Loading : Level
        data class Failed(val reason: BrowseError) : Level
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
    private val consentQueue = Channel<AuthLaunch>(Channel.UNLIMITED)
    private val browsing = MutableStateFlow<Browser?>(null)
    private val waiting = MutableStateFlow<CloudProvider?>(null)
    private val accountRevision = MutableStateFlow(0)
    private var loading: Job? = null

    /** The place that a picker or a login was opened to repair. */
    private var repairing: String? = null

    val share: StateFlow<ShareState> = ShareStatus.state
    val messages: Flow<Message> = messageQueue.receiveAsFlow()

    /** Provider screens or browser URLs the activity has to open. */
    val consents: Flow<AuthLaunch> = consentQueue.receiveAsFlow()
    val browser: StateFlow<Browser?> = browsing

    /** The provider whose login is in progress. */
    val connecting: StateFlow<CloudProvider?> = waiting

    val sources: StateFlow<List<SourceRow>> = combine(
        app.sources.sources, counted, share, accountRevision,
    ) { refs, counts, state, _ ->
        refs.map { row(it, counts[it], state) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, app.sources.sources.value.map { row(it, null, share.value) })

    init {
        viewModelScope.launch(Dispatchers.IO) { app.providers.phone.releaseUnused(app.sources.sources.value) }
        viewModelScope.launch { app.sources.sources.collect { count(it.filter { ref -> ref !in counted.value }) } }
        if (app.providers.clouds.isNotEmpty()) {
            viewModelScope.launch {
                app.providers.clouds.map { it.connectedState }.merge().collect {
                    accountRevision.update { count -> count + 1 }
                    refresh()
                }
            }
        }
        app.providers.dropbox?.let { dropbox ->
            viewModelScope.launch {
                dropbox.callbacks.collect { outcome -> handleDropboxOutcome(dropbox, outcome) }
            }
        }
    }

    private fun row(ref: SourceRef, count: Result<Contents>?, state: ShareState): SourceRow {
        val provider = app.providers[ref.provider]
        val failure = count?.exceptionOrNull()
        val problem = when {
            provider?.hasAccess(ref) != true || failure is AccessLostException -> Problem.ACCESS_LOST
            state is ShareState.On && ref.id in state.unavailable -> state.unavailable[ref.id]
            failure is RateLimitedException -> Problem.RATE_LIMITED
            failure != null -> Problem.SOURCE_FAILED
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
                val drive = app.providers.clouds.firstOrNull { it.id == "google-drive" }
                messageQueue.send(Message.DownloadsFirst(drive))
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
    fun connect(provider: CloudProvider) {
        if (waiting.value != null) return
        connect(provider, mayAsk = true)
    }

    fun consentGiven() = waiting.value?.let { connect(it, mayAsk = false) }

    fun consentRefused() {
        waiting.value?.cancelPendingAuth()
        waiting.value = null
        messageQueue.trySend(Message.Note(R.string.cloud_not_connected))
    }

    /** Called when returning from the system browser or Custom Tabs. */
    fun onBrowserReturned() {
        val dropbox = app.providers.dropbox ?: return
        if (waiting.value == dropbox && dropbox.hasPendingAuth()) {
            dropbox.cancelPendingAuth()
            waiting.value = null
            messageQueue.trySend(Message.Note(R.string.cloud_not_connected))
        }
    }

    fun noBrowser() {
        waiting.value?.cancelPendingAuth()
        waiting.value = null
        messageQueue.trySend(Message.Note(R.string.browser_missing))
    }

    private fun handleDropboxOutcome(dropbox: DropboxProvider, outcome: DropboxAuthOutcome) {
        when (outcome) {
            DropboxAuthOutcome.Cancelled -> {
                waiting.value = null
                messageQueue.trySend(Message.Note(R.string.cloud_not_connected))
            }
            DropboxAuthOutcome.Failed -> {
                waiting.value = null
                messageQueue.trySend(Message.Note(R.string.cloud_auth_failed, dropbox))
            }
            is DropboxAuthOutcome.Authorized -> {
                waiting.value = dropbox
                viewModelScope.launch {
                    val accountId = try {
                        withContext(Dispatchers.IO) { dropbox.completeAuthorization(outcome) }
                    } catch (_: AccessLostException) {
                        waiting.value = null
                        messageQueue.send(Message.Note(R.string.cloud_auth_failed, dropbox))
                        return@launch
                    } catch (_: RateLimitedException) {
                        waiting.value = null
                        messageQueue.send(Message.Note(R.string.cloud_rate_limited, dropbox))
                        return@launch
                    } catch (_: IOException) {
                        waiting.value = null
                        messageQueue.send(Message.Note(R.string.cloud_connection_failed, dropbox))
                        return@launch
                    }
                    waiting.value = null
                    val repairedId = outcome.repairingSourceId ?: repairing
                    val repaired = app.sources.sources.value.firstOrNull { it.id == repairedId && it.provider == dropbox.id }
                    if (repaired != null && (repaired.account == null || repaired.account == accountId)) {
                        accessChanged()
                    } else {
                        repairing = null
                        openBrowser(dropbox)
                    }
                }
            }
        }
    }

    private fun connect(provider: CloudProvider, mayAsk: Boolean) {
        waiting.value = provider
        viewModelScope.launch {
            val consent = try {
                withContext(Dispatchers.IO) {
                    if (provider is DropboxProvider) provider.connect(repairing) else provider.connect()
                }
            } catch (_: IOException) {
                waiting.value = null
                val note = if (provider is DropboxProvider) R.string.cloud_connection_failed else R.string.cloud_setup_failed
                messageQueue.send(Message.Note(note, provider))
                return@launch
            }
            when {
                consent == null -> {
                    waiting.value = null
                    val known = app.sources.sources.value.any {
                        it.id == repairing && it.provider == provider.id &&
                            (it.account == null || it.account == provider.accountId)
                    }
                    if (known) accessChanged() else openBrowser(provider)
                }
                mayAsk -> consentQueue.send(consent)
                else -> consentRefused()
            }
        }
    }

    fun disconnect(provider: CloudProvider) {
        app.sources.removeProvider(provider.id)
        if (browsing.value?.provider == provider) closeBrowser()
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

    fun reconnectFromBrowser() {
        val provider = browsing.value?.provider ?: return
        closeBrowser()
        connect(provider)
    }

    fun openFolder(folder: MediaEntry) {
        val current = browsing.value ?: return
        openLevel(current.copy(path = current.path + Browser.Crumb(folder.id, folder.title)))
    }

    /** One level up, or out of the chooser. */
    fun browseBack() {
        val current = browsing.value ?: return
        val minDepth = if (current.provider.places.size == 1) 1 else 0
        if (current.path.size <= minDepth) closeBrowser() else openLevel(current.copy(path = current.path.dropLast(1)))
    }

    fun retryLevel() = browsing.value?.let(::openLevel)

    fun closeBrowser() {
        loading?.cancel()
        browsing.value = null
    }

    fun chooseFolder() {
        val current = browsing.value?.takeIf { it.canChoose } ?: return
        val folder = current.path.last()
        save(SourceRef.folder(current.provider.id, folder.id, folder.title, account = current.provider.accountId))
        closeBrowser()
    }

    private fun openBrowser(provider: CloudProvider) {
        val single = provider.places.singleOrNull()
        if (single != null) {
            openLevel(Browser(provider, listOf(Browser.Crumb(single.folderId, app.getString(single.name)))))
        } else {
            openLevel(Browser(provider))
        }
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
                } catch (_: AccessLostException) {
                    Browser.Level.Failed(BrowseError.ACCESS_LOST)
                } catch (_: RateLimitedException) {
                    Browser.Level.Failed(BrowseError.RATE_LIMITED)
                } catch (_: ItemNotFoundException) {
                    Browser.Level.Failed(BrowseError.UNAVAILABLE)
                } catch (_: IOException) {
                    Browser.Level.Failed(BrowseError.OFFLINE)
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
