package dev.cloudtv.app

import android.accounts.Account
import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import dev.cloudtv.core.AccessLostException
import dev.cloudtv.core.AccessTokens
import dev.cloudtv.core.GoogleDriveApi
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Google Drive with Google's own login and token store. The app holds tokens in memory only.
 *
 * Google recognises the app by package name and signing certificate, so there is no client id or
 * secret here. Until the developer registers them, connecting fails and the rest keeps working.
 */
class GoogleDriveProvider(private val settings: AppSettings, context: Context) : CloudProvider(), AccessTokens {
    private val client = Identity.getAuthorizationClient(context)

    override val id = "google-drive"
    override val name = R.string.provider_google_drive
    override val icon = R.drawable.ic_cloud
    override val explanation = R.string.google_drive_explanation
    override val places = listOf(
        CloudPlace(GoogleDriveApi.MY_DRIVE, R.string.my_drive),
        CloudPlace(GoogleDriveApi.SHARED_WITH_ME, R.string.shared_with_me),
    )
    override val api = GoogleDriveApi(this)
    override val account: String? get() = settings.accounts.value[id]
    override val connectedState: StateFlow<String?> = settings.accounts
        .map { it[id] }
        .stateIn(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), SharingStarted.Eagerly, settings.accounts.value[id])

    override fun connect(): AuthLaunch? {
        val result = authorize()
        if (result.hasResolution()) return AuthLaunch.ConsentIntent(checkNotNull(result.pendingIntent))
        if (account == null) settings.setAccount(id, api.account() ?: throw IOException("no account"))
        return null
    }

    override fun disconnect() {
        val address = account ?: return
        settings.setAccount(id, null)
        val request = RevokeAccessRequest.builder().setAccount(Account(address, GOOGLE)).setScopes(listOf(Scope(SCOPE))).build()
        await(client.revokeAccess(request))
    }

    override fun token(refused: String?): String {
        if (refused != null) await(client.clearToken(ClearTokenRequest.builder().setToken(refused).build()))
        val result = authorize()
        if (result.hasResolution()) throw AccessLostException("consent is needed again")
        return result.accessToken ?: throw AccessLostException("no token was issued")
    }

    private fun authorize(): AuthorizationResult {
        val request = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE)))
        account?.let { request.setAccount(Account(it, GOOGLE)) }
        return await(client.authorize(request.build()))
    }

    private fun <T> await(task: Task<T>): T = try {
        Tasks.await(task, 20, TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
        // Play services messages may name the account, so only the type is kept.
        throw IOException("authorization failed: ${e.cause?.javaClass?.simpleName}")
    } catch (_: TimeoutException) {
        throw IOException("authorization timed out")
    }

    private companion object {
        const val GOOGLE = "com.google"

        /** `drive.file` is not documented to cover videos that already are in a chosen folder. */
        const val SCOPE = "https://www.googleapis.com/auth/drive.readonly"
    }
}
