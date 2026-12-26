package dev.cloudtv.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** Minimal read-only scopes for browsing existing folders and streaming video bytes. */
const val DROPBOX_SCOPES = "files.metadata.read files.content.read"

/** Public OAuth configuration for Dropbox PKCE. Never holds an app secret. */
data class DropboxOAuthConfig(
    val appKey: String,
    val redirectUri: String,
    val authorizeUrl: String = "https://www.dropbox.com/oauth2/authorize",
    val tokenUrl: String = "https://api.dropboxapi.com/oauth2/token",
    val revokeUrl: String = "https://api.dropboxapi.com/2/auth/token/revoke",
)

/** One in-flight OAuth transaction. Consumed once and expired after a short TTL. */
data class PendingDropboxAuth(
    val state: String,
    val codeVerifier: String,
    val redirectUri: String,
    val createdAtMs: Long,
)

/** Persisted long-lived credentials. Short-lived access tokens stay in memory only. */
data class DropboxCredential(
    val accountId: String,
    val refreshToken: String,
    val scopes: String,
)

data class DropboxTokenResponse(
    val accessToken: String,
    val expiresInSeconds: Long,
    val refreshToken: String? = null,
    val accountId: String? = null,
    val scopes: String? = null,
)

/** Storage abstraction for encrypted Dropbox refresh credentials. */
interface DropboxCredentialStore {
    fun load(): DropboxCredential?
    fun save(credential: DropboxCredential)
    fun clear()
}

/** HTTP operations against Dropbox OAuth endpoints. */
interface DropboxTokenClient {
    @Throws(IOException::class)
    fun exchangeCode(code: String, codeVerifier: String, redirectUri: String): DropboxTokenResponse

    @Throws(IOException::class)
    fun refreshToken(refreshToken: String): DropboxTokenResponse

    @Throws(IOException::class)
    fun revokeToken(accessToken: String)
}

/** Result of validating an incoming OAuth redirect URI against the pending transaction. */
sealed interface DropboxCallbackResult {
    data class Authorized(val code: String) : DropboxCallbackResult
    data object Cancelled : DropboxCallbackResult
    data class Failed(val reason: String) : DropboxCallbackResult
    data object Ignored : DropboxCallbackResult
}

/** PKCE S256 generation, authorization URL building and strict callback validation. */
object DropboxPkce {
    const val DEFAULT_TTL_MS = 600_000L
    private val URL_SAFE = Base64.getUrlEncoder().withoutPadding()

    fun generateVerifier(random: SecureRandom = SecureRandom()): String =
        URL_SAFE.encodeToString(ByteArray(32).also(random::nextBytes))

    fun generateState(random: SecureRandom = SecureRandom()): String =
        URL_SAFE.encodeToString(ByteArray(32).also(random::nextBytes))

    fun challengeS256(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return URL_SAFE.encodeToString(digest)
    }

    fun newPending(redirectUri: String, nowMs: Long, random: SecureRandom = SecureRandom()): PendingDropboxAuth =
        PendingDropboxAuth(
            state = generateState(random),
            codeVerifier = generateVerifier(random),
            redirectUri = redirectUri,
            createdAtMs = nowMs,
        )

    fun buildAuthorizeUrl(config: DropboxOAuthConfig, pending: PendingDropboxAuth): String {
        val params = listOf(
            "client_id" to config.appKey,
            "response_type" to "code",
            "code_challenge" to challengeS256(pending.codeVerifier),
            "code_challenge_method" to "S256",
            "token_access_type" to "offline",
            "scope" to DROPBOX_SCOPES,
            "redirect_uri" to pending.redirectUri,
            "state" to pending.state,
        )
        return config.authorizeUrl + "?" + params.joinToString("&") { (key, value) ->
            "${encode(key)}=${encode(value)}"
        }
    }

    fun parseCallback(
        callbackUri: String,
        expectedRedirectUri: String,
        pending: PendingDropboxAuth?,
        nowMs: Long,
        ttlMs: Long = DEFAULT_TTL_MS,
    ): DropboxCallbackResult {
        if (pending == null) return DropboxCallbackResult.Ignored
        if (nowMs < pending.createdAtMs || nowMs - pending.createdAtMs > ttlMs) return DropboxCallbackResult.Ignored
        val callback = runCatching { URI(callbackUri) }.getOrNull() ?: return DropboxCallbackResult.Ignored
        val expected = runCatching { URI(expectedRedirectUri) }.getOrNull() ?: return DropboxCallbackResult.Ignored
        if (!matchesRedirect(callback, expected)) return DropboxCallbackResult.Ignored
        if (!matchesRedirect(expected, runCatching { URI(pending.redirectUri) }.getOrNull() ?: return DropboxCallbackResult.Ignored)) {
            return DropboxCallbackResult.Ignored
        }

        val query = parseQuery(callback.rawQuery)
        val returnedState = query["state"] ?: return DropboxCallbackResult.Ignored
        if (!constantTimeEquals(returnedState, pending.state)) return DropboxCallbackResult.Ignored

        val error = query["error"]
        if (error != null) {
            return if (error == "access_denied") DropboxCallbackResult.Cancelled
            else DropboxCallbackResult.Failed("provider_error")
        }

        val code = query["code"]?.takeIf { it.isNotBlank() } ?: return DropboxCallbackResult.Failed("missing_code")
        return DropboxCallbackResult.Authorized(code)
    }

    private fun matchesRedirect(actual: URI, expected: URI): Boolean {
        val schemeOk = actual.scheme != null && actual.scheme.equals(expected.scheme, ignoreCase = true)
        val hostOk = actual.host != null && actual.host.equals(expected.host, ignoreCase = true)
        val portOk = actual.port == expected.port
        val pathOk = (actual.rawPath ?: "") == (expected.rawPath ?: "")
        return schemeOk && hostOk && portOk && pathOk
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            val separator = pair.indexOf('=')
            if (separator <= 0) continue
            val key = decode(pair.substring(0, separator))
            val value = decode(pair.substring(separator + 1))
            result.putIfAbsent(key, value)
        }
        return result
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun decode(value: String): String = URLDecoder.decode(value, "UTF-8")
}

/** Standard-library HTTP client for Dropbox OAuth token exchange, refresh and revocation. */
class HttpDropboxTokenClient(private val config: DropboxOAuthConfig) : DropboxTokenClient {
    private val json = Json { ignoreUnknownKeys = true }
    private val allowedTokenHost = hostOf(config.tokenUrl)
    private val allowedRevokeHost = hostOf(config.revokeUrl)

    override fun exchangeCode(code: String, codeVerifier: String, redirectUri: String): DropboxTokenResponse {
        val form = formBody(
            "grant_type" to "authorization_code",
            "code" to code,
            "client_id" to config.appKey,
            "code_verifier" to codeVerifier,
            "redirect_uri" to redirectUri,
        )
        return parseTokenResponse(postForm(config.tokenUrl, allowedTokenHost, form))
    }

    override fun refreshToken(refreshToken: String): DropboxTokenResponse {
        val form = formBody(
            "grant_type" to "refresh_token",
            "refresh_token" to refreshToken,
            "client_id" to config.appKey,
        )
        return parseTokenResponse(postForm(config.tokenUrl, allowedTokenHost, form))
    }

    override fun revokeToken(accessToken: String) {
        val uri = URI(config.revokeUrl)
        verifyHost(uri, allowedRevokeHost)
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.useCaches = false
            connection.requestMethod = "POST"
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Authorization", "Bearer $accessToken")
            connection.setRequestProperty("Content-Type", "application/json")
            val payload = "null".toByteArray(Charsets.UTF_8)
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }

            val status = connection.responseCode
            if (status in 200..299) return
            val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
            drainQuietly(connection.errorStream)
            when (status) {
                401 -> throw AccessLostException("authorization revoked")
                429 -> throw RateLimitedException("token revoke rate limited", retryAfter)
                else -> throw IOException("token revoke failed: $status")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun postForm(url: String, expectedHost: String, body: ByteArray): JsonObject {
        val uri = URI(url)
        verifyHost(uri, expectedHost)
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.useCaches = false
            connection.requestMethod = "POST"
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }

            val status = connection.responseCode
            if (status in 200..299) {
                val text = connection.inputStream.use { it.readUpTo(MAX_TOKEN_BYTES) }.decodeToString()
                return parseJson(text) ?: throw IOException("invalid token response")
            }

            val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
            val errorText = connection.errorStream?.use { runCatching { it.readUpTo(MAX_ERROR_BYTES) }.getOrNull() }?.decodeToString().orEmpty()
            val errorTag = parseJson(errorText)?.text("error")
            when {
                status == 401 -> throw AccessLostException("authorization revoked")
                status == 400 && errorTag == "invalid_grant" -> throw AccessLostException("authorization revoked")
                status == 429 -> throw RateLimitedException("token endpoint rate limited", retryAfter)
                else -> throw IOException("token request failed: $status")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun parseTokenResponse(obj: JsonObject): DropboxTokenResponse {
        val accessToken = obj.text("access_token")?.takeIf { it.isNotBlank() }
            ?: throw IOException("missing access token")
        val expiresIn = (obj["expires_in"] as? JsonPrimitive)?.longOrNull ?: DEFAULT_EXPIRES_IN_SECONDS
        val refreshToken = obj.text("refresh_token")?.takeIf { it.isNotBlank() }
        val accountId = obj.text("account_id")?.takeIf { it.isNotBlank() }
        val scopes = obj.text("scope")?.takeIf { it.isNotBlank() }
        return DropboxTokenResponse(accessToken, expiresIn, refreshToken, accountId, scopes)
    }

    private fun parseJson(text: String): JsonObject? = try {
        json.parseToJsonElement(text) as? JsonObject
    } catch (_: SerializationException) {
        null
    }

    private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull

    private fun formBody(vararg entries: Pair<String, String>): ByteArray =
        entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }.toByteArray(Charsets.UTF_8)

    private fun verifyHost(uri: URI, expectedHost: String) {
        val actual = uri.host
        if (actual == null || !actual.equals(expectedHost, ignoreCase = true)) {
            throw IOException("disallowed token host")
        }
    }

    private fun drainQuietly(stream: InputStream?) {
        try {
            stream?.use { it.readUpTo(MAX_ERROR_BYTES) }
        } catch (_: IOException) {
            // Best-effort drain on error responses.
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 20_000
        const val MAX_TOKEN_BYTES = 64 * 1024
        const val MAX_ERROR_BYTES = 64 * 1024
        const val DEFAULT_EXPIRES_IN_SECONDS = 14_400L

        fun hostOf(url: String): String = requireNotNull(URI(url).host) { "invalid oauth endpoint url" }

        fun InputStream.readUpTo(limit: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(4 * 1024)
            while (out.size() < limit) {
                val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
                if (read < 0) return out.toByteArray()
                out.write(buffer, 0, read)
            }
            throw IOException("response too large")
        }
    }
}

/**
 * Coordinates single-flight OAuth token refresh, generation-fenced disconnect and revocation.
 *
 * Access tokens live only in memory. Refresh credentials are delegated to [store].
 */
class DropboxTokenManager(
    private val store: DropboxCredentialStore,
    private val client: DropboxTokenClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val expirySkewMs: Long = 120_000L,
    private val onStateChanged: (String?) -> Unit = {},
) : AccessTokens {
    private val stateLock = Any()
    private val refreshLock = Any()

    private var generation: Long = 0L
    private var credential: DropboxCredential? = store.load()
    private var accessToken: String? = null
    private var expiresAtMs: Long = 0L

    val accountId: String?
        get() = synchronized(stateLock) { credential?.accountId }

    val hasCredentials: Boolean
        get() = synchronized(stateLock) { credential != null }

    /** Exchanges a PKCE authorization code for tokens and persists the refresh credential. */
    @Throws(IOException::class)
    fun completeAuth(code: String, codeVerifier: String, redirectUri: String): String {
        val response = client.exchangeCode(code, codeVerifier, redirectUri)
        val accountId = response.accountId?.takeIf { it.isNotBlank() }
            ?: throw IOException("missing account id")
        val refreshToken = response.refreshToken?.takeIf { it.isNotBlank() }
            ?: throw IOException("missing refresh token")
        val scopes = response.scopes?.takeIf { it.isNotBlank() } ?: DROPBOX_SCOPES
        val newCredential = DropboxCredential(accountId, refreshToken, scopes)
        val expiresAt = expiresAt(response.expiresInSeconds)

        synchronized(stateLock) {
            generation++
            store.save(newCredential)
            credential = newCredential
            accessToken = response.accessToken
            expiresAtMs = expiresAt
        }
        onStateChanged(accountId)
        return accountId
    }

    override fun token(refused: String?): String {
        val now = clock()
        synchronized(stateLock) {
            if (credential == null) throw AccessLostException("not connected")
            val cached = accessToken
            if (cached != null && cached != refused && now + expirySkewMs < expiresAtMs) {
                return cached
            }
        }

        synchronized(refreshLock) {
            val capturedGen: Long
            val capturedCred: DropboxCredential
            synchronized(stateLock) {
                val cred = credential ?: throw AccessLostException("not connected")
                val cached = accessToken
                if (cached != null && cached != refused && clock() + expirySkewMs < expiresAtMs) {
                    return cached
                }
                capturedGen = generation
                capturedCred = cred
            }

            val response = try {
                client.refreshToken(capturedCred.refreshToken)
            } catch (e: AccessLostException) {
                var cleared = false
                synchronized(stateLock) {
                    if (generation == capturedGen) {
                        generation++
                        credential = null
                        accessToken = null
                        expiresAtMs = 0L
                        store.clear()
                        cleared = true
                    }
                }
                if (cleared) onStateChanged(null)
                throw e
            }

            val expiresAt = expiresAt(response.expiresInSeconds)
            val replacementRefresh = response.refreshToken?.takeIf { it.isNotBlank() }
            synchronized(stateLock) {
                if (generation != capturedGen) {
                    throw AccessLostException("session changed")
                }
                accessToken = response.accessToken
                expiresAtMs = expiresAt
                if (replacementRefresh != null && replacementRefresh != capturedCred.refreshToken) {
                    val updated = capturedCred.copy(refreshToken = replacementRefresh)
                    store.save(updated)
                    credential = updated
                }
                return response.accessToken
            }
        }
    }

    /**
     * Immediately clears local credentials and invalidates in-flight refreshes, then makes a
     * best-effort call to Dropbox's token revocation endpoint.
     */
    @Throws(IOException::class)
    fun disconnect() {
        val oldAccess: String?
        val oldExpiresAt: Long
        val oldCred: DropboxCredential?
        synchronized(stateLock) {
            generation++
            oldAccess = accessToken
            oldExpiresAt = expiresAtMs
            oldCred = credential
            credential = null
            accessToken = null
            expiresAtMs = 0L
            store.clear()
        }
        onStateChanged(null)

        if (oldCred == null) return
        try {
            val tokenToRevoke = if (oldAccess != null && clock() < oldExpiresAt) {
                oldAccess
            } else {
                client.refreshToken(oldCred.refreshToken).accessToken
            }
            client.revokeToken(tokenToRevoke)
        } catch (_: AccessLostException) {
            // Already revoked remotely.
        }
    }

    private fun expiresAt(expiresInSeconds: Long): Long =
        clock() + expiresInSeconds.coerceAtLeast(0L) * 1000L
}
