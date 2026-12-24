package dev.cloudtv.app

import android.accounts.Account
import android.app.PendingIntent
import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import dev.cloudtv.core.AccessLostException
import dev.cloudtv.core.AccessTokens
import dev.cloudtv.core.DriveApiSource
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Google's own authorization UI and token store. The app holds tokens in memory only.
 *
 * Google recognises the app by package name and signing certificate, so there is no client id or
 * secret here. Until the developer registers them, every request fails and the rest of the app
 * keeps working.
 */
class DriveAuth(context: Context) : AccessTokens {
    private val access = AccessStore(context)
    private val client = Identity.getAuthorizationClient(context.applicationContext)

    /** Blocking. Returns the consent screen to show, or null when access is already granted. */
    @Throws(IOException::class)
    fun request(): PendingIntent? {
        val result = authorize()
        if (result.hasResolution()) return result.pendingIntent
        if (access.driveAccount == null) access.driveAccount = source(DriveApiSource.MY_DRIVE).accountEmail()
        return null
    }

    fun source(folderId: String) = DriveApiSource(folderId, this)

    override fun token(refused: String?): String {
        if (refused != null) await(client.clearToken(ClearTokenRequest.builder().setToken(refused).build()))
        val result = authorize()
        if (result.hasResolution()) throw AccessLostException("consent is needed again")
        return result.accessToken ?: throw AccessLostException("no token was issued")
    }

    private fun authorize(): AuthorizationResult {
        val request = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE)))
        access.driveAccount?.let { request.setAccount(Account(it, "com.google")) }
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
        /** `drive.file` is not documented to cover videos that already are in a chosen folder. */
        const val SCOPE = "https://www.googleapis.com/auth/drive.readonly"
    }
}
