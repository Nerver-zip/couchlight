package dev.cloudtv.app

import android.app.PendingIntent
import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import dev.cloudtv.core.CloudApi
import dev.cloudtv.core.CloudSource
import dev.cloudtv.core.SharedRoot
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** How a cloud provider launches its consent flow. */
sealed interface AuthLaunch {
    data class ConsentIntent(val pendingIntent: PendingIntent) : AuthLaunch
    data class BrowserUrl(val url: String) : AuthLaunch
}

/** Where movies can come from. Calls that may block say so and never run on the main thread. */
interface SourceProvider {
    /** Stored with every source, so it must never change. */
    val id: String

    @get:StringRes
    val name: Int

    @get:DrawableRes
    val icon: Int

    /** Blocking. Fails when [ref] cannot be streamed, and never downloads a movie to find out. */
    @Throws(IOException::class)
    fun open(ref: SourceRef): SharedRoot

    /** Quick, and answered without the network. */
    fun hasAccess(ref: SourceRef): Boolean

    /** Gives up the permission behind [ref], unless one of [remaining] still needs it. */
    fun release(ref: SourceRef, remaining: List<SourceRef>)
}

/** A place where choosing a folder starts, such as "My Drive". It cannot be shared as a whole. */
class CloudPlace(val folderId: String, @param:StringRes val name: Int)

/**
 * An online storage service.
 *
 * To add one, implement [CloudApi] for its web interface and this class for its login, then list it
 * in [Providers]. The screens, the service and the server need no change.
 */
abstract class CloudProvider : SourceProvider {
    abstract val places: List<CloudPlace>

    /** Says what the login will ask for and why, before the provider's own screen appears. */
    @get:StringRes
    abstract val explanation: Int

    abstract val api: CloudApi

    /** The connected account, or null. */
    abstract val account: String?

    /** Stable account identifier persisted with saved places. */
    open val accountId: String? get() = account

    /** Reactive connection state observed by settings and home screens. */
    open val connectedState: StateFlow<String?> = MutableStateFlow(null)

    /** Display-safe account status for settings; avoids exposing raw opaque identifiers. */
    open fun accountLabel(context: Context): String? = account

    /** Blocking. Returns the provider's consent launch, or null when access is already granted. */
    @Throws(IOException::class)
    abstract fun connect(): AuthLaunch?

    /** Clears any pending browser-based login transaction. */
    open fun cancelPendingAuth() = Unit

    /** Blocking. */
    abstract fun disconnect()

    override fun open(ref: SourceRef) =
        SharedRoot(ref.id, ref.title, CloudSource(requireNotNull(ref.folder) { "cloud sources are folders" }, api))

    override fun hasAccess(ref: SourceRef) = accountId != null && (ref.account == null || ref.account == accountId)

    override fun release(ref: SourceRef, remaining: List<SourceRef>) = Unit
}

/** Every provider that works. An unfinished one does not belong here. */
class Providers(context: Context) {
    val phone = PhoneProvider(context)
    val dropbox: DropboxProvider? = if (BuildConfig.DROPBOX) DropboxProvider(context) else null
    val clouds: List<CloudProvider> = listOfNotNull(
        dropbox,
        if (BuildConfig.GOOGLE_DRIVE) GoogleDriveProvider(context.app.settings, context) else null,
    )
    private val all = clouds + phone

    operator fun get(id: String): SourceProvider? = all.firstOrNull { it.id == id }
}
