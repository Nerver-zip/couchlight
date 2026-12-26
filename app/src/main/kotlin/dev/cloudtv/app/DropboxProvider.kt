package dev.cloudtv.app

import android.content.Context
import android.net.Uri
import dev.cloudtv.core.AccessLostException
import dev.cloudtv.core.CloudSource
import dev.cloudtv.core.DropboxCallbackResult
import dev.cloudtv.core.DropboxCloudApi
import dev.cloudtv.core.DropboxOAuthConfig
import dev.cloudtv.core.DropboxPkce
import dev.cloudtv.core.DropboxTokenManager
import dev.cloudtv.core.HttpDropboxTokenClient
import dev.cloudtv.core.SharedRoot
import java.io.IOException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow

/** Outcome delivered by [DropboxAuthCallbackActivity] after validating the pending PKCE transaction. */
sealed interface DropboxAuthOutcome {
    data class Authorized(
        val code: String,
        val codeVerifier: String,
        val redirectUri: String,
        val repairingSourceId: String?,
    ) : DropboxAuthOutcome

    data object Cancelled : DropboxAuthOutcome
    data object Failed : DropboxAuthOutcome
}

/**
 * Dropbox provider using OAuth 2.0 authorization code flow with PKCE S256 and a public app key.
 *
 * No app secret is ever embedded or requested. Refresh credentials are encrypted with the Android
 * Keystore; short-lived access tokens stay in memory only.
 */
class DropboxProvider(context: Context) : CloudProvider() {
    private val config = DropboxOAuthConfig(
        appKey = BuildConfig.DROPBOX_APP_KEY,
        redirectUri = BuildConfig.DROPBOX_REDIRECT_URI,
    )
    private val pendingStore = PendingDropboxAuthStore(context)
    private val accountState = MutableStateFlow<String?>(null)
    private val callbackQueue = Channel<DropboxAuthOutcome>(Channel.UNLIMITED)

    val tokens = DropboxTokenManager(
        store = EncryptedDropboxCredentialStore(context),
        client = HttpDropboxTokenClient(config),
        onStateChanged = { next -> accountState.value = next },
    ).also { accountState.value = it.accountId }

    override val id = ID
    override val name = R.string.provider_dropbox
    override val icon = R.drawable.ic_dropbox
    override val explanation = R.string.dropbox_explanation
    override val places = listOf(CloudPlace(DropboxCloudApi.ROOT, R.string.dropbox_root))
    override val api = DropboxCloudApi(tokens, { tokens.accountId })
    override val connectedState: StateFlow<String?> = accountState
    override val account: String? get() = tokens.accountId
    override val accountId: String? get() = tokens.accountId

    val callbacks: Flow<DropboxAuthOutcome> = callbackQueue.receiveAsFlow()

    override fun accountLabel(context: Context): String? =
        if (tokens.hasCredentials) context.getString(R.string.connected) else null

    override fun connect(): AuthLaunch? = connect(repairingSourceId = null)

    fun connect(repairingSourceId: String?): AuthLaunch? {
        if (tokens.hasCredentials) return null
        val pending = DropboxPkce.newPending(config.redirectUri, System.currentTimeMillis())
        pendingStore.save(PendingDropboxAuthStore.Record(pending, repairingSourceId))
        return AuthLaunch.BrowserUrl(DropboxPkce.buildAuthorizeUrl(config, pending))
    }

    /** Consumes the pending transaction at most once and leaves it intact for unrelated URIs. */
    fun deliverCallback(uri: Uri) {
        val nowMs = System.currentTimeMillis()
        val (record, parsed) = pendingStore.consumeIfMatched(nowMs) { pending ->
            DropboxPkce.parseCallback(
                callbackUri = uri.toString(),
                expectedRedirectUri = config.redirectUri,
                pending = pending,
                nowMs = nowMs,
            )
        } ?: return
        val outcome = when (parsed) {
            is DropboxCallbackResult.Authorized -> DropboxAuthOutcome.Authorized(
                code = parsed.code,
                codeVerifier = record.auth.codeVerifier,
                redirectUri = record.auth.redirectUri,
                repairingSourceId = record.repairingSourceId,
            )
            DropboxCallbackResult.Cancelled -> DropboxAuthOutcome.Cancelled
            is DropboxCallbackResult.Failed -> DropboxAuthOutcome.Failed
            DropboxCallbackResult.Ignored -> return
        }
        callbackQueue.trySend(outcome)
    }

    @Throws(IOException::class)
    fun completeAuthorization(outcome: DropboxAuthOutcome.Authorized): String =
        tokens.completeAuth(outcome.code, outcome.codeVerifier, outcome.redirectUri)

    override fun cancelPendingAuth() {
        pendingStore.clear()
    }

    fun hasPendingAuth(): Boolean = pendingStore.hasPending()

    override fun open(ref: SourceRef): SharedRoot {
        val currentAccount = tokens.accountId ?: throw AccessLostException("not connected")
        if (ref.account != null && ref.account != currentAccount) {
            throw AccessLostException("different account")
        }
        val folder = requireNotNull(ref.folder) { "cloud sources are folders" }
        return SharedRoot(ref.id, ref.title, CloudSource(folder, api))
    }

    override fun disconnect() {
        pendingStore.clear()
        tokens.disconnect()
    }

    companion object {
        const val ID = "dropbox"
    }
}
